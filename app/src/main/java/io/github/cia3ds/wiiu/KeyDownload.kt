package io.github.cia3ds.wiiu

import android.util.Base64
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

// Optional credentials for a key-file URL. Whatever the user types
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

private const val MAX_BODY_BYTES = 1024 * 1024
private const val TIMEOUT_MS = 15_000
private const val MAX_REDIRECTS = 5

// Why a download failed, in a form the UI maps to its own strings:
// the downloader names the problem, never how to say it, and the
// kind carries no URL or credential (an HTTP failure carries only
// its status code). Anything else a download can hit (DNS, TLS,
// timeouts) is Failed.
enum class DownloadErrorKind {
    NotHttps,
    InvalidUrl,
    RedirectNoLocation,
    TooManyRedirects,
    TooLarge,
    Http,
    Failed,
}

class DownloadException(val kind: DownloadErrorKind, val httpCode: Int = 0) :
    IOException("download failed")

// Downloads a key file as text. https only: credentials would go
// over the wire in clear on http, so http (and https redirects to
// http, or to another origin carrying the credentials) are refused.
// The platform TLS validation does the authentication; there are no
// trust overrides. The body is capped at 1 MiB. Cancellation
// disconnects the in-flight connection, which is what stops a
// blocking read a trickling server would otherwise hold open; the
// failure handed back is a typed DownloadException, never text.
suspend fun downloadKeyText(url: String, auth: UrlAuth): Result<String> =
    downloadKeyText(
        url = url,
        auth = auth,
        openConnection = { uri -> uri.toURL().openConnection() as HttpsURLConnection },
    )

// The opener and the Basic-auth encoder are seams for tests:
// production opens a real HttpsURLConnection and encodes with
// android.util.Base64 (which a plain JVM test cannot run), a test
// hands back a fake connection and its own encoder. Cancellation
// propagates; every other failure becomes a Result failure with a
// typed, credential-free error.
internal suspend fun downloadKeyText(
    url: String,
    auth: UrlAuth,
    openConnection: (URI) -> HttpsURLConnection,
    encodeBasic: (ByteArray) -> String = { credentials ->
        Base64.encodeToString(credentials, Base64.NO_WRAP)
    },
): Result<String> {
    val active = AtomicReference<HttpsURLConnection?>(null)
    // Cancelling the caller cannot interrupt a blocking socket
    // read on its own; disconnecting the connection can.
    val job: Job? = currentCoroutineContext()[Job]
    val registration = job?.invokeOnCompletion { active.get()?.disconnect() }
    return try {
        withContext(Dispatchers.IO) {
            try {
                Result.success(downloadHttps(url, auth, openConnection, encodeBasic, active))
            } catch (e: CancellationException) {
                throw e
            } catch (e: DownloadException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(DownloadException(DownloadErrorKind.Failed))
            }
        }
    } finally {
        registration?.dispose()
    }
}

private fun downloadHttps(
    url: String,
    auth: UrlAuth,
    openConnection: (URI) -> HttpsURLConnection,
    encodeBasic: (ByteArray) -> String,
    active: AtomicReference<HttpsURLConnection?>,
): String {
    var current = parseHttps(url)
    var currentAuth = auth
    var redirects = 0
    while (true) {
        val connection = openConnection(current).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "text/plain, */*")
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
                    ?: throw DownloadException(DownloadErrorKind.RedirectNoLocation)
                if (++redirects > MAX_REDIRECTS) {
                    throw DownloadException(DownloadErrorKind.TooManyRedirects)
                }
                val next = parseHttpsSafe(current.resolve(location))
                if (!sameOrigin(next, current)) currentAuth = UrlAuth.None
                current = next
                continue
            }
            if (code !in 200..299) {
                throw DownloadException(DownloadErrorKind.Http, code)
            }
            val body = try {
                connection.inputStream.use { it.readBytesCapped(MAX_BODY_BYTES) }
            } catch (e: StreamTooLargeException) {
                throw DownloadException(DownloadErrorKind.TooLarge)
            }
            return body.toString(Charsets.UTF_8)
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
        throw DownloadException(DownloadErrorKind.InvalidUrl)
    }
    return parseHttpsSafe(uri)
}

private fun parseHttpsSafe(uri: URI): URI {
    if (!uri.scheme.equals("https", ignoreCase = true)) {
        throw DownloadException(DownloadErrorKind.NotHttps)
    }
    if (uri.host.isNullOrEmpty()) {
        throw DownloadException(DownloadErrorKind.InvalidUrl)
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
