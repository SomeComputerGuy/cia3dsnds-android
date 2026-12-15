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
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.atomic.AtomicReference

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

enum class UrlFetchErrorKind {
    InvalidUrl,
    Offline,
    RedirectNoLocation,
    TooManyRedirects,
    Http,
    Failed,
}

class UrlFetchException(val kind: UrlFetchErrorKind, val httpCode: Int = 0) :
    IOException("fetch failed")

suspend fun fetchUrlStream(
    context: Context,
    url: String,
    auth: UrlAuth,
): Result<InputStream> =
    fetchUrlStream(
        url = url,
        auth = auth,
        openConnection = { uri -> uri.toURL().openConnection() as HttpURLConnection },
        isOnline = { isOnline(context) },
    )

internal suspend fun fetchUrlStream(
    url: String,
    auth: UrlAuth,
    openConnection: (URI) -> HttpURLConnection,
    encodeBasic: (ByteArray) -> String = { credentials ->
        Base64.encodeToString(credentials, Base64.NO_WRAP)
    },
    isOnline: () -> Boolean = { true },
): Result<InputStream> {
    val active = AtomicReference<HttpURLConnection?>(null)
    val closer = currentCoroutineContext()[Job]?.let { Job(it) }
    val registration = closer?.invokeOnCompletion { active.get()?.disconnect() }
    val connection = try {
        withContext(Dispatchers.IO) {
            try {
                openUrlStream(url, auth, openConnection, encodeBasic, isOnline, active)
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
        closer?.cancel()
        throw e
    } catch (e: UrlFetchException) {
        registration?.dispose()
        closer?.cancel()
        currentCoroutineContext().ensureActive()
        return Result.failure(e)
    }
    val raw = try {
        connection.inputStream.also { currentCoroutineContext().ensureActive() }
    } catch (e: CancellationException) {
        registration?.dispose()
        closer?.cancel()
        active.compareAndSet(connection, null)
        connection.disconnect()
        throw e
    } catch (e: Exception) {
        registration?.dispose()
        closer?.cancel()
        active.compareAndSet(connection, null)
        connection.disconnect()
        currentCoroutineContext().ensureActive()
        return Result.failure(UrlFetchException(UrlFetchErrorKind.Failed))
    }
    return Result.success(FetchStream(raw, connection, registration, closer))
}

private class FetchStream(
    raw: InputStream,
    private val connection: HttpURLConnection,
    private val registration: DisposableHandle?,
    private val closer: Job?,
) : FilterInputStream(raw) {
    override fun close() {
        registration?.dispose()
        closer?.cancel()
        try {
            super.close()
        } finally {
            connection.disconnect()
        }
    }
}

private suspend fun openUrlStream(
    url: String,
    auth: UrlAuth,
    openConnection: (URI) -> HttpURLConnection,
    encodeBasic: (ByteArray) -> String,
    isOnline: () -> Boolean,
    active: AtomicReference<HttpURLConnection?>,
): HttpURLConnection {
    if (!isOnline()) throw UrlFetchException(UrlFetchErrorKind.Offline)
    var current = parseUrl(url)
    var currentAuth = auth
    var redirects = 0
    while (true) {
        currentCoroutineContext().ensureActive()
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
                val next = parseUrlSafe(current.resolve(location))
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

private fun parseUrl(url: String): URI {
    val uri = try {
        URI(url.trim().replace(" ", "%20"))
    } catch (e: URISyntaxException) {
        throw UrlFetchException(UrlFetchErrorKind.InvalidUrl)
    }
    return parseUrlSafe(uri)
}

private fun parseUrlSafe(uri: URI): URI {
    if (!uri.scheme.equals("http", ignoreCase = true) &&
        !uri.scheme.equals("https", ignoreCase = true)
    ) {
        throw UrlFetchException(UrlFetchErrorKind.InvalidUrl)
    }
    if (hostOrAuthority(uri).isNullOrEmpty()) {
        throw UrlFetchException(UrlFetchErrorKind.InvalidUrl)
    }
    return uri
}

private fun hostOrAuthority(uri: URI): String? {
    if (!uri.host.isNullOrEmpty()) {
        return uri.host
    }
    val authority = uri.authority ?: return null
    val hostPort = authority.substringAfterLast('@')
    val hostEnd = if (hostPort.startsWith("[")) {
        hostPort.indexOf(']').takeIf { it >= 0 }?.plus(1) ?: hostPort.length
    } else {
        hostPort.indexOf(':').takeIf { it >= 0 } ?: hostPort.length
    }
    return hostPort.substring(0, hostEnd).ifEmpty { null }
}

private fun sameOrigin(a: URI, b: URI): Boolean =
    a.scheme.equals(b.scheme, ignoreCase = true) &&
        hostOrAuthority(a).equals(hostOrAuthority(b), ignoreCase = true) &&
        effectivePort(a) == effectivePort(b)

private fun effectivePort(uri: URI): Int {
    if (uri.port >= 0) {
        return uri.port
    }
    val hostPort = uri.authority?.substringAfterLast('@')
    val host = hostOrAuthority(uri)
    if (hostPort != null && host != null && hostPort.startsWith(host)) {
        hostPort.substring(host.length).removePrefix(":").toIntOrNull()?.let { return it }
    }
    return if (uri.scheme.equals("http", ignoreCase = true)) {
        80
    } else {
        443
    }
}

private fun isOnline(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
        as? ConnectivityManager ?: return true
    val net = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(net) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}
