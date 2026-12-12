package io.github.cia3ds.wiiu

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

class KeyDownloadTest {

    // A fake HttpsURLConnection: canned status, headers and body,
    // recording the request headers the downloader sets. Basic
    // auth goes through the injected encoder seam (production
    // encodes with android.util.Base64, which a plain JVM test
    // cannot run; the test encoder is java.util.Base64, an
    // independent oracle for the same bytes).
    private class FakeConnection(
        url: URL,
        private val code: Int,
        private val body: ByteArray = ByteArray(0),
        private val location: String? = null,
        private val bodyStream: InputStream? = null,
    ) : HttpsURLConnection(url) {

        val requestHeaders = LinkedHashMap<String, String>()
        var onDisconnect: () -> Unit = {}

        override fun setRequestProperty(key: String, value: String) {
            requestHeaders[key] = value
        }

        override fun getResponseCode(): Int = code

        override fun getHeaderField(name: String): String? =
            if (name.equals("Location", ignoreCase = true)) location else null

        override fun getInputStream(): InputStream =
            bodyStream ?: ByteArrayInputStream(body)

        override fun disconnect() {
            onDisconnect()
        }

        override fun usingProxy(): Boolean = false

        override fun connect() = Unit

        override fun getCipherSuite(): String = ""

        override fun getLocalCertificates(): Array<java.security.cert.Certificate> = emptyArray()

        override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()

        override fun getSSLSocketFactory(): SSLSocketFactory =
            SSLContext.getDefault().socketFactory

        override fun setSSLSocketFactory(factory: SSLSocketFactory?) = Unit

        override fun getHostnameVerifier(): HostnameVerifier =
            HostnameVerifier { _, _ -> true }

        override fun setHostnameVerifier(verifier: HostnameVerifier?) = Unit
    }

    private fun opener(
        connections: MutableList<FakeConnection>,
        vararg fakes: FakeConnection,
    ): (URI) -> HttpsURLConnection {
        val queue = ArrayDeque(fakes.asList())
        return {
            val fake = queue.removeFirst()
            connections += fake
            fake
        }
    }

    @Test
    fun httpUrlIsRefusedBeforeAnyConnection() = runBlocking {
        var opened = false
        val result = downloadKeyText(
            "http://example.test/keys.txt",
            UrlAuth.None,
            openConnection = {
                opened = true
                throw AssertionError("must not connect")
            },
        )
        assertFalse(opened)
        assertEquals(
            DownloadErrorKind.NotHttps,
            (result.exceptionOrNull() as DownloadException).kind,
        )
    }

    @Test
    fun crossHostRedirectStripsBearerToken() = runBlocking {
        val seen = mutableListOf<FakeConnection>()
        val first = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 302,
            location = "https://second.test/keys.txt",
        )
        val second = FakeConnection(
            URL("https://second.test/keys.txt"),
            code = 200,
            body = "aabbcc\n".toByteArray(Charsets.UTF_8),
        )
        val result = downloadKeyText(
            "https://first.test/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(seen, first, second),
        )
        assertEquals("aabbcc\n", result.getOrThrow())
        assertEquals("Bearer secret-token", first.requestHeaders["Authorization"])
        assertFalse(second.requestHeaders.containsKey("Authorization"))
        assertEquals(2, seen.size)
    }

    @Test
    fun sameHostRedirectKeepsBearerToken() = runBlocking {
        val seen = mutableListOf<FakeConnection>()
        val first = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 302,
            location = "/other/keys.txt",
        )
        val second = FakeConnection(
            URL("https://first.test/other/keys.txt"),
            code = 200,
            body = "ok\n".toByteArray(Charsets.UTF_8),
        )
        val result = downloadKeyText(
            "https://first.test/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(seen, first, second),
        )
        assertEquals("ok\n", result.getOrThrow())
        assertEquals("Bearer secret-token", second.requestHeaders["Authorization"])
    }

    @Test
    fun crossPortRedirectStripsBearerToken() = runBlocking {
        val seen = mutableListOf<FakeConnection>()
        val first = FakeConnection(
            URL("https://nas.example/keys.txt"),
            code = 302,
            location = "https://nas.example:8443/keys.txt",
        )
        val second = FakeConnection(
            URL("https://nas.example:8443/keys.txt"),
            code = 200,
            body = "aabbcc\n".toByteArray(Charsets.UTF_8),
        )
        val result = downloadKeyText(
            "https://nas.example/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(seen, first, second),
        )
        assertEquals("aabbcc\n", result.getOrThrow())
        assertFalse(second.requestHeaders.containsKey("Authorization"))
    }

    @Test
    fun explicitDefaultPortRedirectKeepsBearerToken() = runBlocking {
        val first = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 302,
            location = "https://first.test:443/other/keys.txt",
        )
        val second = FakeConnection(
            URL("https://first.test/other/keys.txt"),
            code = 200,
            body = "ok\n".toByteArray(Charsets.UTF_8),
        )
        val result = downloadKeyText(
            "https://first.test/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(mutableListOf(), first, second),
        )
        assertEquals("ok\n", result.getOrThrow())
        assertEquals("Bearer secret-token", second.requestHeaders["Authorization"])
    }

    @Test
    fun hostlessHttpsUrlIsInvalidNotNotHttps() = runBlocking {
        val result = downloadKeyText(
            "https:///keys.txt",
            UrlAuth.None,
            openConnection = { throw AssertionError("must not connect") },
        )
        assertEquals(
            DownloadErrorKind.InvalidUrl,
            (result.exceptionOrNull() as DownloadException).kind,
        )
    }

    @Test
    fun httpsToHttpRedirectIsRefusedEvenToTheSameHost() = runBlocking {
        val seen = mutableListOf<FakeConnection>()
        val first = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 302,
            location = "http://first.test/keys.txt",
        )
        val result = downloadKeyText(
            "https://first.test/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(seen, first),
        )
        assertEquals(
            DownloadErrorKind.NotHttps,
            (result.exceptionOrNull() as DownloadException).kind,
        )
        // Refused before any second connection: credentials never
        // had the chance to travel to the http URL.
        assertEquals(1, seen.size)
        assertEquals("Bearer secret-token", first.requestHeaders["Authorization"])
    }

    @Test
    fun basicAuthHeaderIsBase64OfUserColonPassword() = runBlocking {
        val only = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 200,
            body = "ok\n".toByteArray(Charsets.UTF_8),
        )
        val result = downloadKeyText(
            "https://first.test/keys.txt",
            UrlAuth.Basic("user", "p@ss"),
            opener(mutableListOf(), only),
            encodeBasic = { credentials ->
                java.util.Base64.getEncoder().encodeToString(credentials)
            },
        )
        assertEquals("ok\n", result.getOrThrow())
        val expected = java.util.Base64.getEncoder()
            .encodeToString("user:p@ss".toByteArray(Charsets.UTF_8))
        assertEquals("Basic $expected", only.requestHeaders["Authorization"])
    }

    @Test
    fun bodyOverTheCapIsRefused() = runBlocking {
        val big = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 200,
            body = ByteArray(1024 * 1024 + 1) { 'a'.code.toByte() },
        )
        val result = downloadKeyText(
            "https://first.test/keys.txt",
            UrlAuth.None,
            opener(mutableListOf(), big),
        )
        assertEquals(
            DownloadErrorKind.TooLarge,
            (result.exceptionOrNull() as DownloadException).kind,
        )
    }

    @Test
    fun httpErrorKindCarriesTheCodeNotTheUrlOrToken() = runBlocking {
        val missing = FakeConnection(
            URL("https://first.test/keys.txt?token=secret-token"),
            code = 404,
        )
        val result = downloadKeyText(
            "https://first.test/keys.txt?token=secret-token",
            UrlAuth.Bearer("secret-token"),
            opener(mutableListOf(), missing),
        )
        val error = result.exceptionOrNull() as DownloadException
        assertEquals(DownloadErrorKind.Http, error.kind)
        assertEquals(404, error.httpCode)
        assertFalse(error.message.orEmpty().contains("secret-token"))
        assertFalse(error.message.orEmpty().contains("first.test"))
    }

    // Cancelling must disconnect the connection: cancelling the
    // coroutine alone cannot interrupt a blocking read, so a
    // trickling server would hold it open indefinitely. The fake
    // body blocks until disconnect() releases it (10 s failsafe).
    @Test
    fun cancellationDisconnectsTheConnection() = runBlocking {
        val latch = CountDownLatch(1)
        var disconnected = false
        val trickling = object : InputStream() {
            override fun read(): Int = read(ByteArray(1), 0, 1)

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                latch.await(10, TimeUnit.SECONDS)
                return -1
            }
        }
        val fake = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 200,
            bodyStream = trickling,
        )
        fake.onDisconnect = {
            disconnected = true
            latch.countDown()
        }
        val job = async {
            downloadKeyText(
                "https://first.test/keys.txt",
                UrlAuth.None,
                opener(mutableListOf(), fake),
            )
        }
        delay(300)
        job.cancel()
        withTimeout(10_000) {
            val cancelled = try {
                job.await()
                false
            } catch (e: CancellationException) {
                true
            }
            assertTrue(cancelled)
        }
        assertTrue(disconnected)
    }

    @Test
    fun authToStringRedactsSecrets() {
        assertFalse(UrlAuth.Bearer("secret-token").toString().contains("secret-token"))
        assertFalse(UrlAuth.Basic("user", "secret-password").toString().contains("secret-password"))
        assertTrue(UrlAuth.Basic("user", "secret-password").toString().contains("user"))
    }
}
