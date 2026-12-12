package io.github.cia3ds.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import io.github.cia3ds.wiiu.StreamTooLargeException
import io.github.cia3ds.wiiu.readBytesCapped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

// Optional credentials for a fetched URL. Whatever the user types
// here stays in this call: nothing is persisted, and the URL,
// password and token are never logged. These are plain classes
// with redacted toString()s, not data classes: a data class's
// generated toString() would print the password or token, and
// the safety here is structural, not caller discipline.
sealed interface UrlAuth {
    data object None : UrlAuth

    class Basic(val username: String, val password: String) : UrlAuth {
        override fun toString(): String = "Basic(username=$username, password=***)"
    }

    class Bearer(val token: String) : UrlAuth {
        override fun toString(): String = "Bearer(token=***)"
    }
}

private const val TIMEOUT_MS = 15_000
private const val MAX_REDIRECTS = 5

// Why a fetch failed, in a form the UI maps to its own strings:
// the fetcher names the problem, never how to say it, and the
// kind carries no URL or credential (an HTTP failure carries only
// its status code). Anything else a fetch can hit (DNS, TLS,
// timeouts) is Failed.
enum class UrlFetchErrorKind {
    NotHttps,
    InvalidUrl,
    Offline,
    RedirectNoLocation,
    TooManyRedirects,
    TooLarge,
    Http,
    Failed,
}

class UrlFetchException(val kind: UrlFetchErrorKind, val httpCode: Int = 0) :
    IOException("fetch failed")

// Fetches a URL's bytes. https only: credentials would go over
// the wire in clear on http, so http (and https redirects to
// http, or to another origin carrying the credentials) are
// refused. The platform TLS validation does the authentication;
// there are no trust overrides and no pinning. The body is capped
// at the caller's maxBytes; the bytes are returned as fetched
// (a gzip body stays gzipped for the caller's own importer).
// Cancellation disconnects the in-flight connection, which is
// what stops a blocking read a trickling server would otherwise
// hold open; the failure handed back is a typed
// UrlFetchException, never text.
suspend fun fetchUrlBytes(
    context: Context,
    url: String,
    auth: UrlAuth,
    maxBytes: Int,
): Result<ByteArray> =
    fetchUrlBytes(
        url = url,
        auth = auth,
        maxBytes = maxBytes,
        openConnection = { uri -> uri.toURL().openConnection() as HttpsURLConnection },
        isOnline = { isOnline(context) },
    )

// The opener, the Basic-auth encoder and the online check are
// seams for tests: production opens a real HttpsURLConnection,
// encodes with android.util.Base64 (which a plain JVM test
// cannot run) and asks the ConnectivityManager, a test hands
// back a fake connection, its own encoder and its own answer.
// Cancellation propagates; every other failure becomes a Result
// failure with a typed, credential-free error.
internal suspend fun fetchUrlBytes(
    url: String,
    auth: UrlAuth,
    maxBytes: Int,
    openConnection: (URI) -> HttpsURLConnection,
    encodeBasic: (ByteArray) -> String = { credentials ->
        Base64.encodeToString(credentials, Base64.NO_WRAP)
    },
    isOnline: () -> Boolean = { true },
): Result<ByteArray> {
    val active = AtomicReference<HttpsURLConnection?>(null)
    // Cancelling the caller cannot interrupt a blocking socket
    // read on its own; disconnecting the connection can.
    val job: Job? = currentCoroutineContext()[Job]
    val registration = job?.invokeOnCompletion { active.get()?.disconnect() }
    return try {
        withContext(Dispatchers.IO) {
            try {
                Result.success(
                    downloadHttps(url, auth, maxBytes, openConnection, encodeBasic, isOnline, active)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: UrlFetchException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(UrlFetchException(UrlFetchErrorKind.Failed))
            }
        }
    } finally {
        registration?.dispose()
    }
}

private fun downloadHttps(
    url: String,
    auth: UrlAuth,
    maxBytes: Int,
    openConnection: (URI) -> HttpsURLConnection,
    encodeBasic: (ByteArray) -> String,
    isOnline: () -> Boolean,
    active: AtomicReference<HttpsURLConnection?>,
): ByteArray {
    if (!isOnline()) throw UrlFetchException(UrlFetchErrorKind.Offline)
    var current = parseHttps(url)
    var currentAuth = auth
    var redirects = 0
    while (true) {
        val connection = openConnection(current).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "*/*")
            when (val a = currentAuth) {
                UrlAuth.None -> Unit
                is UrlAuth.Basic -> {
                    val credentials = "${a.username}:${a.password}"
                        .toByteArray(Charsets.UTF_8)
                    setRequestProperty("Authorization", "Basic ${encodeBasic(credentials)}")
                }
                is UrlAuth.Bearer ->
                    setRequestProperty("Authorization", "Bearer ${a.token}")
            }
        }
        active.set(connection)
        try {
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                    ?: throw UrlFetchException(UrlFetchErrorKind.RedirectNoLocation)
                if (++redirects > MAX_REDIRECTS) {
                    throw UrlFetchException(UrlFetchErrorKind.TooManyRedirects)
                }
                val next = parseHttpsSafe(current.resolve(location))
                if (!sameOrigin(next, current)) currentAuth = UrlAuth.None
                current = next
                continue
            }
            if (code !in 200..299) {
                throw UrlFetchException(UrlFetchErrorKind.Http, code)
            }
            try {
                return connection.inputStream.use { it.readBytesCapped(maxBytes) }
            } catch (e: StreamTooLargeException) {
                throw UrlFetchException(UrlFetchErrorKind.TooLarge)
            }
        } finally {
            active.compareAndSet(connection, null)
            connection.disconnect()
        }
    }
}

private fun parseHttps(url: String): URI {
    val uri = try {
        URI(url.trim())
    } catch (e: URISyntaxException) {
        throw UrlFetchException(UrlFetchErrorKind.InvalidUrl)
    }
    return parseHttpsSafe(uri)
}

private fun parseHttpsSafe(uri: URI): URI {
    if (!uri.scheme.equals("https", ignoreCase = true)) {
        throw UrlFetchException(UrlFetchErrorKind.NotHttps)
    }
    if (uri.host.isNullOrEmpty()) {
        throw UrlFetchException(UrlFetchErrorKind.InvalidUrl)
    }
    return uri
}

// Credentials travel only within one origin: scheme, host and
// effective port (an absent port is the https default), so a
// redirect to another port on the same host — another service in
// front of the same name — is treated as a different origin.
private fun sameOrigin(a: URI, b: URI): Boolean =
    a.scheme.equals(b.scheme, ignoreCase = true) &&
        a.host.equals(b.host, ignoreCase = true) &&
        effectivePort(a) == effectivePort(b)

private fun effectivePort(uri: URI): Int =
    if (uri.port >= 0) uri.port else 443

// INTERNET capability alone is the test: VALIDATED would also
// require Android's probe of connectivitycheck.gstatic.com to
// succeed, which fails on networks that block Google but reach
// the fetched host. No active network or no INTERNET capability
// still means offline; a dead network that passes this test
// pays the connect timeout and fails typed, like any other
// unreachable host. No ConnectivityManager (never on Android)
// lets the connect attempt decide instead.
private fun isOnline(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
        as? ConnectivityManager ?: return true
    val net = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(net) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}
