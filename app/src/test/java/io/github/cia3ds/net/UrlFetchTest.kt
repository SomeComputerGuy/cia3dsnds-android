package io.github.cia3ds.net

import io.github.cia3ds.wiiu.KeyFilesRead
import io.github.cia3ds.wiiu.readKeyFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

class UrlFetchTest {

    // A fake HttpsURLConnection: canned status, headers and body,
    // recording the request headers the fetcher sets. Basic auth
    // goes through the injected encoder seam (production encodes
    // with android.util.Base64, which a plain JVM test cannot
    // run; the test encoder is java.util.Base64, an independent
    // oracle for the same bytes).
    private class FakeConnection(
        url: URL,
        private val code: Int,
        private val body: ByteArray = ByteArray(0),
        private val location: String? = null,
        private val bodyStream: InputStream? = null,
    ) : HttpsURLConnection(url) {

        val requestHeaders = LinkedHashMap<String, String>()
        var onDisconnect: () -> Unit = {}
        var onLocation: () -> Unit = {}
        var onGetInputStream: () -> Unit = {}

        override fun setRequestProperty(key: String, value: String) {
            requestHeaders[key] = value
        }

        override fun getResponseCode(): Int = code

        override fun getHeaderField(name: String): String? =
            if (name.equals("Location", ignoreCase = true)) {
                onLocation()
                location
            } else {
                null
            }

        override fun getInputStream(): InputStream {
            onGetInputStream()
            return bodyStream ?: ByteArrayInputStream(body)
        }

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
    ): (URI) -> HttpURLConnection {
        val queue = ArrayDeque(fakes.asList())
        return {
            val fake = queue.removeFirst()
            connections += fake
            fake
        }
    }

    // Reads a fetched stream whole, as a test double for a caller
    // that consumes bytes directly.
    private fun Result<InputStream>.bodyBytes(): ByteArray =
        getOrThrow().use { it.readBytes() }

    @Test
    fun httpUrlConnects() = runBlocking {
        val seen = mutableListOf<FakeConnection>()
        val only = FakeConnection(
            URL("http://example.test/keys.txt"),
            code = 200,
            body = "ok\n".toByteArray(Charsets.UTF_8),
        )
        val result = fetchUrlStream(
            "http://example.test/keys.txt",
            UrlAuth.None,
            opener(seen, only),
        )
        assertArrayEquals("ok\n".toByteArray(Charsets.UTF_8), result.bodyBytes())
        assertEquals(1, seen.size)
    }

    @Test
    fun offlineIsItsOwnErrorBeforeAnyConnection() = runBlocking {
        var opened = false
        val result = fetchUrlStream(
            "https://example.test/keys.txt",
            UrlAuth.None,
            openConnection = {
                opened = true
                throw AssertionError("must not connect")
            },
            isOnline = { false },
        )
        assertFalse(opened)
        assertEquals(
            UrlFetchErrorKind.Offline,
            (result.exceptionOrNull() as UrlFetchException).kind,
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
        val result = fetchUrlStream(
            "https://first.test/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(seen, first, second),
        )
        assertArrayEquals("aabbcc\n".toByteArray(Charsets.UTF_8), result.bodyBytes())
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
        val result = fetchUrlStream(
            "https://first.test/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(seen, first, second),
        )
        assertArrayEquals("ok\n".toByteArray(Charsets.UTF_8), result.bodyBytes())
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
        val result = fetchUrlStream(
            "https://nas.example/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(seen, first, second),
        )
        assertArrayEquals("aabbcc\n".toByteArray(Charsets.UTF_8), result.bodyBytes())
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
        val result = fetchUrlStream(
            "https://first.test/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(mutableListOf(), first, second),
        )
        assertArrayEquals("ok\n".toByteArray(Charsets.UTF_8), result.bodyBytes())
        assertEquals("Bearer secret-token", second.requestHeaders["Authorization"])
    }

    @Test
    fun hostlessHttpsUrlIsInvalid() = runBlocking {
        val result = fetchUrlStream(
            "https:///keys.txt",
            UrlAuth.None,
            openConnection = { throw AssertionError("must not connect") },
        )
        assertEquals(
            UrlFetchErrorKind.InvalidUrl,
            (result.exceptionOrNull() as UrlFetchException).kind,
        )
    }

    @Test
    fun httpsToHttpRedirectSucceedsWithoutCredentials() = runBlocking {
        val seen = mutableListOf<FakeConnection>()
        val first = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 302,
            location = "http://first.test/keys.txt",
        )
        val second = FakeConnection(
            URL("http://first.test/keys.txt"),
            code = 200,
            body = "ok\n".toByteArray(Charsets.UTF_8),
        )
        val result = fetchUrlStream(
            "https://first.test/keys.txt",
            UrlAuth.Bearer("secret-token"),
            opener(seen, first, second),
        )
        assertArrayEquals("ok\n".toByteArray(Charsets.UTF_8), result.bodyBytes())
        assertEquals(2, seen.size)
        assertEquals("Bearer secret-token", first.requestHeaders["Authorization"])
        assertFalse(second.requestHeaders.containsKey("Authorization"))
    }

    @Test
    fun basicAuthHeaderIsBase64OfUserColonPassword() = runBlocking {
        val only = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 200,
            body = "ok\n".toByteArray(Charsets.UTF_8),
        )
        var captured: ByteArray? = null
        val result = fetchUrlStream(
            "https://first.test/keys.txt",
            UrlAuth.Basic("user", "p@ss"),
            opener(mutableListOf(), only),
            encodeBasic = { credentials ->
                captured = credentials
                java.util.Base64.getEncoder().encodeToString(credentials)
            },
        )
        assertArrayEquals("ok\n".toByteArray(Charsets.UTF_8), result.bodyBytes())
        val expected = java.util.Base64.getEncoder()
            .encodeToString("user:p@ss".toByteArray(Charsets.UTF_8))
        assertEquals("Basic $expected", only.requestHeaders["Authorization"])
        // The mutable credential copy is wiped once encoded.
        assertTrue(captured!!.all { it == 0.toByte() })
    }

    // The URL import path's second half, streaming: fetched bytes
    // go to the same content-sniffing importer as the key-file
    // picker, which refuses an over-cap text body while streaming
    // (its 1 MiB text cap), instead of the fetcher buffering the
    // whole body first. The importer closes the stream, which
    // disconnects the connection.
    @Test
    fun oversizedTextStreamIsRefusedByTheImporter() = runBlocking {
        var disconnected = false
        val big = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 200,
            body = ByteArray(2 * 1024 * 1024) { 'a'.code.toByte() },
        )
        big.onDisconnect = { disconnected = true }
        val stream = fetchUrlStream(
            "https://first.test/keys.txt",
            UrlAuth.None,
            opener(mutableListOf(), big),
        ).getOrThrow()
        val read = readKeyFiles(listOf("keys.txt" to { stream })) { _, _ -> null }
        assertEquals(KeyFilesRead.TextTooLarge, read)
        assertTrue(disconnected)
    }

    @Test
    fun httpErrorKindCarriesTheCodeNotTheUrlOrToken() = runBlocking {
        val missing = FakeConnection(
            URL("https://first.test/keys.txt?token=secret-token"),
            code = 404,
        )
        val result = fetchUrlStream(
            "https://first.test/keys.txt?token=secret-token",
            UrlAuth.Bearer("secret-token"),
            opener(mutableListOf(), missing),
        )
        val error = result.exceptionOrNull() as UrlFetchException
        assertEquals(UrlFetchErrorKind.Http, error.kind)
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
        // On IO, like the real importer's read: the blocking
        // read must not sit on the cancelling thread.
        val job = async(Dispatchers.IO) {
            fetchUrlStream(
                "https://first.test/keys.txt",
                UrlAuth.None,
                opener(mutableListOf(), fake),
            ).getOrThrow().use { it.readBytes() }
            // A caller that checks cancellation after its read
            // (the importer and the URL-import path both do).
            currentCoroutineContext().ensureActive()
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

    // Cancel lands after the redirect response but before the
    // next request: the previous connection is already cleared
    // from `active`, so the completion handler disconnects
    // nothing; the loop-top recheck is what stops the next
    // request from being issued at all.
    @Test
    fun cancellationBetweenRedirectsIssuesNoNextRequest() = runBlocking {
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
        val selfJob = AtomicReference<Job?>(null)
        first.onLocation = { selfJob.get()?.cancel() }
        val job = async {
            selfJob.set(currentCoroutineContext()[Job])
            fetchUrlStream(
                "https://first.test/keys.txt",
                UrlAuth.None,
                opener(seen, first, second),
            )
        }
        val cancelled = try {
            job.await()
            false
        } catch (e: CancellationException) {
            true
        }
        assertTrue(cancelled)
        assertEquals(1, seen.size)
    }

    // Cancel lands while the body stream is being obtained, and
    // the getter fails because the cancel disconnected the
    // connection: that is a cancellation, not a fetch failure,
    // so it must propagate as CancellationException instead of
    // coming back as a Failed result. The fold mirrors the URL
    // import caller, whose onFailure reports the failure (as
    // "Download failed.") for what was the user's own Cancel:
    // a cancelled download must report nothing.
    @Test
    fun cancellationWhileBodyStreamGetterFailsPropagatesCancellation() = runBlocking {
        var disconnected = false
        val fake = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 200,
            body = "ok\n".toByteArray(Charsets.UTF_8),
        )
        fake.onDisconnect = { disconnected = true }
        val selfJob = AtomicReference<Job?>(null)
        fake.onGetInputStream = {
            selfJob.get()?.cancel()
            throw IOException("connection gone")
        }
        val reported = AtomicReference<String?>(null)
        val job = launch {
            selfJob.set(currentCoroutineContext()[Job])
            fetchUrlStream(
                "https://first.test/keys.txt",
                UrlAuth.None,
                opener(mutableListOf(), fake),
            ).fold(
                onSuccess = { reported.set("success") },
                onFailure = { reported.set("failed") },
            )
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(null, reported.get())
        assertTrue(disconnected)
    }

    // The same getter failure without a cancel is an ordinary
    // fetch failure: the cancellation recheck must not turn a
    // live job's failure into anything else.
    @Test
    fun bodyStreamGetterFailureWithoutCancellationIsFailed() = runBlocking {
        var disconnected = false
        val fake = FakeConnection(
            URL("https://first.test/keys.txt"),
            code = 200,
            body = "ok\n".toByteArray(Charsets.UTF_8),
        )
        fake.onDisconnect = { disconnected = true }
        fake.onGetInputStream = { throw IOException("connection gone") }
        val result = fetchUrlStream(
            "https://first.test/keys.txt",
            UrlAuth.None,
            opener(mutableListOf(), fake),
        )
        assertEquals(
            UrlFetchErrorKind.Failed,
            (result.exceptionOrNull() as UrlFetchException).kind,
        )
        assertTrue(disconnected)
    }

    // The URL import path's second half: fetched bytes go to the
    // same content-sniffing importer as the key-file picker, and
    // the fetcher does not decode gzip — a gzipped text key file
    // arrives still gzipped and the importer handles it.
    @Test
    fun gzippedFetchedBytesGoThroughTheKeyFileImporter() = runBlocking {
        val keyOne = "000102030405060708090a0b0c0d0e0f"
        val keyTwo = "101112131415161718191a1b1c1d1e1f"
        val plain = "$keyOne # Game One\n$keyTwo # Game Two\n"
            .toByteArray(Charsets.UTF_8)
        val gzipped = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(plain) }
        }.toByteArray()

        val rawFake = FakeConnection(
            URL("https://first.test/keys.txt.gz"),
            code = 200,
            body = gzipped,
        )
        val rawFetched = fetchUrlStream(
            "https://first.test/keys.txt.gz",
            UrlAuth.None,
            opener(mutableListOf(), rawFake),
        ).bodyBytes()
        // Still gzipped on arrival: decoding is the importer's job.
        assertArrayEquals(gzipped, rawFetched)

        val fake = FakeConnection(
            URL("https://first.test/keys.txt.gz"),
            code = 200,
            body = gzipped,
        )
        val stream = fetchUrlStream(
            "https://first.test/keys.txt.gz",
            UrlAuth.None,
            opener(mutableListOf(), fake),
        ).getOrThrow()
        val read = readKeyFiles(listOf("keys.txt.gz" to { stream })) { _, _ -> null }
        val success = read as KeyFilesRead.Success
        assertEquals(listOf(keyOne, keyTwo), success.items.map { it.parsed.key })
    }

    @Test
    fun authToStringRedactsSecrets() {
        assertFalse(UrlAuth.Bearer("secret-token").toString().contains("secret-token"))
        assertFalse(UrlAuth.Basic("user", "secret-password").toString().contains("secret-password"))
        assertTrue(UrlAuth.Basic("user", "secret-password").toString().contains("user"))
    }
}
