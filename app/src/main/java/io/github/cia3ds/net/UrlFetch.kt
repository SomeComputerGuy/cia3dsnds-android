package io.github.cia3ds.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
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
    Http,
    Failed,
}

class UrlFetchException(val kind: UrlFetchErrorKind, val httpCode: Int = 0) :
    IOException("fetch failed")

// Fetches a URL as a stream. https only: credentials would go over
// the wire in clear on http, so http (and https redirects to
// http, or to another origin carrying the credentials) are
// refused. The platform TLS validation does the authentication;
// there are no trust overrides and no pinning. The body is not
// buffered or decoded (a gzip body stays gzipped): closing the
// returned stream disconnects the connection, and the caller
// caps what it reads from it while streaming, exactly as it
// would a file. Cancellation disconnects the in-flight
// connection, which is what stops a blocking read a trickling
// server would otherwise hold open; the failure handed back
// before the body starts is a typed UrlFetchException, never
// text.
suspend fun fetchUrlStream(
    context: Context,
    url: String,
    auth: UrlAuth,
): Result<InputStream> =
    fetchUrlStream(
        url = url,
        auth = auth,
        openConnection = { uri -> uri.toURL().openConnection() as HttpsURLConnection },
        isOnline = { isOnline(context) },
    )

// The opener, the Basic-auth encoder and the online check are
// seams for tests: production opens a real HttpsURLConnection,
// encodes with android.util.Base64 (which a plain JVM test
// cannot run) and asks the ConnectivityManager, a test hands
// back a fake connection, its own encoder and its own answer.
// Cancellation propagates; every other failure before the body
// starts becomes a Result failure with a typed,
// credential-free error.
internal suspend fun fetchUrlStream(
    url: String,
    auth: UrlAuth,
    openConnection: (URI) -> HttpsURLConnection,
    encodeBasic: (ByteArray) -> String = { credentials ->
        Base64.encodeToString(credentials, Base64.NO_WRAP)
    },
    isOnline: () -> Boolean = { true },
): Result<InputStream> {
    val active = AtomicReference<HttpsURLConnection?>(null)
    // Cancelling the caller cannot interrupt a blocking socket
    // read on its own; disconnecting the connection can. The
    // registration moves to the returned stream, which disposes
    // it on close.
    val job: Job? = currentCoroutineContext()[Job]
    val registration = job?.invokeOnCompletion { active.get()?.disconnect() }
    val connection = try {
        withContext(Dispatchers.IO) {
            try {
                openHttpsStream(url, auth, openConnection, encodeBasic, isOnline, active)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UrlFetchException) {
                throw e
            } catch (e: Exception) {
                throw UrlFetchException(UrlFetchErrorKind.Failed)
            }
        }
    } catch (e: CancellationException) {
        registration?.dispose()
        throw e
    } catch (e: UrlFetchException) {
        registration?.dispose()
        return Result.failure(e)
    }
    val raw = try {
        connection.inputStream.also { currentCoroutineContext().ensureActive() }
    } catch (e: CancellationException) {
        registration?.dispose()
        active.compareAndSet(connection, null)
        connection.disconnect()
        throw e
    } catch (e: Exception) {
        registration?.dispose()
        active.compareAndSet(connection, null)
        connection.disconnect()
        // A cancel that lands while the getter runs disconnects
        // the connection (see invokeOnCompletion above), so the
        // getter can fail because the job was cancelled: surface
        // that as CancellationException, not a fetch failure.
        currentCoroutineContext().ensureActive()
        return Result.failure(UrlFetchException(UrlFetchErrorKind.Failed))
    }
    return Result.success(FetchStream(raw, connection, registration))
}

// The connection's stream with the cancellation registration on
// it: closing it (the caller owns the stream) ends the
// registration and disconnects the connection.
private class FetchStream(
    raw: InputStream,
    private val connection: HttpsURLConnection,
    private val registration: DisposableHandle?,
) : FilterInputStream(raw) {
    override fun close() {
        registration?.dispose()
        try {
            super.close()
        } finally {
            connection.disconnect()
        }
    }
}

private suspend fun openHttpsStream(
    url: String,
    auth: UrlAuth,
    openConnection: (URI) -> HttpsURLConnection,
    encodeBasic: (ByteArray) -> String,
    isOnline: () -> Boolean,
    active: AtomicReference<HttpsURLConnection?>,
): HttpsURLConnection {
    if (!isOnline()) throw UrlFetchException(UrlFetchErrorKind.Offline)
    var current = parseHttps(url)
    var currentAuth = auth
    var redirects = 0
    while (true) {
        // Cancel can land between iterations, after the previous
        // connection's finally cleared `active`: the completion
        // handler then had nothing to disconnect, so recheck
        // here and again once this connection is the active one,
        // or a cancelled fetch would still issue its next request
        // and hand its body to a dead job.
        currentCoroutineContext().ensureActive()
        val connection = openConnection(current).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "*/*")
            when (val a = currentAuth) {
                UrlAuth.None -> Unit
                is UrlAuth.Basic -> {
                    // The one mutable credential copy: wipe it
                    // once encoded, on every path.
                    val credentials = "${a.username}:${a.password}"
                        .toByteArray(Charsets.UTF_8)
                    try {
                        setRequestProperty(
                            "Authorization",
                            "Basic ${encodeBasic(credentials)}",
                        )
                    } finally {
                        credentials.fill(0)
                    }
                }
                is UrlAuth.Bearer ->
                    setRequestProperty("Authorization", "Bearer ${a.token}")
            }
        }
        active.set(connection)
        var returned = false
        try {
            currentCoroutineContext().ensureActive()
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
            returned = true
            return connection
        } finally {
            if (!returned) {
                active.compareAndSet(connection, null)
                connection.disconnect()
            }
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
