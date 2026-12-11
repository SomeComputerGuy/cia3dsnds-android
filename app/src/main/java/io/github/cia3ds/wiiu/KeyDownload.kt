package io.github.cia3ds.wiiu

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import javax.net.ssl.HttpsURLConnection

// Optional credentials for a key-file URL. Whatever the user types
// here stays in this call: nothing is persisted, and the URL,
// password and token are never logged.
sealed interface UrlAuth {
    data object None : UrlAuth
    data class Basic(val username: String, val password: String) : UrlAuth
    data class Bearer(val token: String) : UrlAuth
}

private const val MAX_BODY_BYTES = 1024 * 1024
private const val TIMEOUT_MS = 15_000
private const val MAX_REDIRECTS = 5

// Downloads a key file as text. https only: credentials would go
// over the wire in clear on http, so http (and https redirects to
// http, or to another host carrying the credentials) are refused.
// The platform TLS validation does the authentication; there are no
// trust overrides. The body is capped at 1 MiB. Failure messages
// are fixed strings naming the problem; they never contain the URL
// or any credential.
suspend fun downloadKeyText(url: String, auth: UrlAuth): Result<String> =
    withContext(Dispatchers.IO) {
        try {
            Result.success(downloadHttps(url, auth))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

private fun downloadHttps(url: String, auth: UrlAuth): String {
    var current = parseHttps(url)
    var currentAuth = auth
    var redirects = 0
    while (true) {
        val connection = (current.toURL().openConnection() as HttpsURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "text/plain, */*")
            when (val a = currentAuth) {
                UrlAuth.None -> Unit
                is UrlAuth.Basic -> {
                    val credentials = "${a.username}:${a.password}"
                        .toByteArray(Charsets.UTF_8)
                    val encoded = Base64.encodeToString(credentials, Base64.NO_WRAP)
                    setRequestProperty("Authorization", "Basic $encoded")
                }
                is UrlAuth.Bearer ->
                    setRequestProperty("Authorization", "Bearer ${a.token}")
            }
        }
        try {
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                    ?: throw IOException("redirect without a location")
                if (++redirects > MAX_REDIRECTS) {
                    throw IOException("too many redirects")
                }
                val next = parseHttpsSafe(current.resolve(location))
                if (next.host != current.host) currentAuth = UrlAuth.None
                current = next
                continue
            }
            if (code !in 200..299) {
                throw IOException("download failed (HTTP $code)")
            }
            val body = connection.inputStream.use { readCapped(it) }
            return body.toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }
}

private fun parseHttps(url: String): URI {
    val uri = runCatching { URI(url.trim()) }.getOrNull()
        ?: throw IOException("not a valid URL")
    return parseHttpsSafe(uri)
}

private fun parseHttpsSafe(uri: URI): URI {
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrEmpty()) {
        throw IOException("only https URLs can be used")
    }
    return uri
}

private fun readCapped(input: java.io.InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > MAX_BODY_BYTES) throw IOException("response is larger than 1 MiB")
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
