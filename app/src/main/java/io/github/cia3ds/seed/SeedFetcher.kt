package io.github.cia3ds.seed

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class SeedFetcher(private val appCtx: Context) {

    private val seedDir: File = appCtx.cacheDir.resolve("seeds").apply { mkdirs() }

    // isCancelled is the caller's cancellation signal for the
    // native-callback path, where this fetch runs under runBlocking
    // inside a NonCancellable native call: the coroutine context
    // here can never be cancelled (the shield above it), but the
    // caller's own job can -- the callback wires its job in so a
    // cancel lands between country attempts instead of after all
    // of them (~45 s of connect/read timeouts), and inside one
    // country's seed read too (readAtMost polls it per read; the
    // per-recv readTimeout alone would let a slow drip outwait
    // it). Cancellation
    // throws CancellationException, never a null seed: the
    // callback folds it to null at the JNI boundary.
    suspend fun fetch(
        titleIdHex: String,
        log: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            val tid = titleIdHex.lowercase(Locale.US).removePrefix("0x")
            if (tid.length != 16) {
                log("seed: invalid title id '$titleIdHex'")
                return@withContext null
            }

            val cached = File(seedDir, "$tid.bin")
            if (cached.exists()) {
                // Judge the cache by what is actually read, not by
                // length() alone: the length can say 16 while the
                // read returns a short array (a writer truncating
                // the file in place, which writers no longer do --
                // see writeCachedSeed -- or the file changing under
                // us), and only exactly 16 read bytes may be handed
                // on as the seed. The file length is kept only for
                // the corrupt-cache message when nothing could be
                // read at all.
                val cachedLength = cached.length()
                val cachedBytes: ByteArray? = try {
                    // Capped at 17 like the CDN read below: the
                    // only legal cache sizes are 16 and 0, and one
                    // byte past 16 settles "corrupt" without ever
                    // materialising a whole oversized file.
                    cached.inputStream().use { it.readAtMost(17) }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    null
                }
                when (cachedBytes?.size) {
                    16 -> {
                        // An all-zero entry is a torn write or a
                        // bogus body cached by an older build, never
                        // a usable seed: exactly-16-bytes alone must
                        // not make it a permanent cache hit (there
                        // is no TTL on positive entries), so drop it
                        // and re-fetch like any corrupt entry.
                        if (cachedBytes.all { it == 0.toByte() }) {
                            log("seed: zero cache for $tid, re-fetching")
                            deleteCacheEntryChecked(cached, log)
                        } else {
                            log("seed: cache hit for $tid")
                            return@withContext cachedBytes
                        }
                    }
                    0 -> {
                        // The negative cache expires: the CDN can
                        // gain a seed for this title later, and a
                        // permanent 0-byte answer would never look
                        // again. Its age is the file's own mtime
                        // (written by the all-404 path below, and
                        // by older builds the same way); an expired
                        // entry is dropped and the fetch runs again.
                        // A future mtime (the wall clock set back,
                        // or a restored backup from a device whose
                        // clock ran ahead) makes the age negative:
                        // read as expired like any stale entry, not
                        // fresh until wall time passes mtime + TTL.
                        val ageMs =
                            System.currentTimeMillis() - cached.lastModified()
                        if (ageMs >= 0 && ageMs < NEGATIVE_CACHE_TTL_MS) {
                            log("seed: cache says no CDN seed for $tid")
                            return@withContext null
                        }
                        log("seed: expired no-seed cache for $tid, re-fetching")
                        deleteCacheEntryChecked(cached, log)
                    }
                    else -> {
                        log("seed: corrupt cache for $tid (${cachedBytes?.size ?: cachedLength} bytes), re-fetching")
                        deleteCacheEntryChecked(cached, log)
                    }
                }
            }

            // A recent connect-level failure (dead route, DNS,
            // timeout -- see the catch below) is remembered
            // process-wide for a few minutes: without it every
            // title and every preview tile would pay its own
            // failed connect on an INTERNET-but-dead network.
            if (SystemClock.elapsedRealtime() < cdnUnreachableUntilMs) {
                log("seed: CDN unreachable recently; skipping")
                return@withContext null
            }

            if (!isOnline()) {
                log("seed: offline; no seed fetched")
                return@withContext null
            }

            var allCountriesReturned404 = true
            for (country in COUNTRIES) {
                currentCoroutineContext().ensureActive()
                if (isCancelled()) {
                    log("seed: cancelled")
                    throw CancellationException("seed fetch cancelled")
                }
                // Fail closed on the pin: without the pinned
                // factory the connection below would silently use
                // the platform trust manager instead, and any
                // trusted certificate could then serve a wrong
                // seed that gets cached per title. No pinned
                // factory (the asset or the trust store could not
                // be built -- cdnSocketFactory logs why) means no
                // lookup this time: no connection is opened, no
                // negative cache is written and the CDN
                // unreachable note is left alone, so the next
                // lookup retries the pin from scratch. Checked
                // here, after the cancellation test above, so a
                // cancelled fetch still throws rather than
                // answering null; once built the factory is
                // cached, so later countries re-read it for free.
                val pinnedSocketFactory = cdnSocketFactory(log)
                if (pinnedSocketFactory == null) {
                    log("seed: CDN certificate pin unavailable; no seed fetched")
                    Log.w("SeedFetcher", "CDN certificate pin unavailable; no seed fetched")
                    return@withContext null
                }
                val tidUpper = tid.uppercase(Locale.US)
                val url = URL("https://kagiya-ctr.cdn.nintendo.net/title/0x$tidUpper/ext_key?country=$country")
                Log.d("SeedFetcher", "GET $url")
                try {
                    // Bounded DNS first (resolveCdnHost): the
                    // header watchdog below disconnects the
                    // connection, which cannot break a lookup
                    // still in progress -- no socket exists yet
                    // for it to close -- so the resolution gets
                    // its own async bound before any blocking
                    // connect work starts.
                    resolveCdnHost(isCancelled)
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5_000
                        readTimeout = 5_000
                        // Never follow a redirect: the follow-up
                        // would be a fresh platform connection, and
                        // the pinned factory/verifier below are set
                        // on this connection only -- following one
                        // would silently swap the pinned peer for
                        // platform trust exactly when the host
                        // changes. A 3xx lands in the else branch
                        // below (not a 404: no negative cache, the
                        // next lookup retries).
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "cia3dsnds-android")
                        requestMethod = "GET"
                        if (this is HttpsURLConnection) {
                            sslSocketFactory = pinnedSocketFactory
                            hostnameVerifier = cdnHostnameVerifier
                        }
                    }
                    try {
                        // Bound the whole connect+headers phase the
                        // way readAtMost bounds the body: the 5 s
                        // timeouts above are per connect and per
                        // recv, so a header drip just inside each
                        // recv timeout (or a cancel landing during
                        // connect/TLS/headers, where isCancelled
                        // was never polled) could hold the fetch
                        // indefinitely. (DNS is bounded separately
                        // before this, in resolveCdnHost: no socket
                        // exists yet here for the watchdog's
                        // disconnect to break.) The watchdog disconnects the
                        // connection at the phase deadline or on
                        // cancel, which breaks the blocking
                        // responseCode read with an IOException; the
                        // catch below re-checks isCancelled so a
                        // cancel still surfaces as
                        // CancellationException. The deadline fires
                        // like the body read's: a connection-level
                        // failure for this country.
                        val headerDeadlineNs =
                            System.nanoTime() + SEED_HEADER_BUDGET_NS
                        val headerDone = AtomicBoolean(false)
                        // Detached and NonCancellable on purpose: the
                        // cancel this watchdog watches for may be
                        // this fetch's own job, and a child of it
                        // would die before disconnecting.
                        val watchdog = CoroutineScope(
                            currentCoroutineContext() + Dispatchers.IO +
                                NonCancellable,
                        ).launch {
                            while (!headerDone.get()) {
                                if (isCancelled() ||
                                    System.nanoTime() > headerDeadlineNs
                                ) {
                                    conn.disconnect()
                                    break
                                }
                                delay(50)
                            }
                        }
                        try {
                            val code = conn.responseCode
                            headerDone.set(true)
                            watchdog.cancel()
                            when (code) {
                                200 -> {
                                    // Read at most 17 bytes, never to
                                    // EOF: a seed is exactly 16 bytes,
                                    // so a 17th byte already proves an
                                    // oversized body (an error page, a
                                    // captive portal) that the size
                                    // judge below rejects -- without
                                    // allocating however large a body
                                    // the host sends, and without a
                                    // slow drip of body bytes keeping
                                    // this read (and the user's Stop,
                                    // polled between countries and,
                                    // by the deadline and cancellation
                                    // checks inside readAtMost, within
                                    // one country's read too) waiting
                                    // past the bytes a seed could ever
                                    // need.
                                    val bytes = conn.inputStream.use {
                                        it.readAtMost(
                                            17,
                                            isCancelled,
                                            System.nanoTime() + SEED_READ_BUDGET_NS,
                                        )
                                    }
                                    if (bytes.size == 16 &&
                                        !bytes.all { it == 0.toByte() }
                                    ) {
                                        log("seed: got per-title seed from CDN ($country)")
                                        // Caching is best-effort and its
                                        // failure is its own, not the
                                        // fetch's: the seeds dir may have
                                        // been cleared mid-job or the
                                        // cache may be full, and neither
                                        // may discard a seed already in
                                        // hand, pose as a fetch failure,
                                        // or note the CDN unreachable
                                        // (only a connection-level error
                                        // in the catch below does that).
                                        try {
                                            writeCachedSeed(cached, bytes)
                                        } catch (t: Throwable) {
                                            if (t is CancellationException) throw t
                                            Log.w("SeedFetcher", "could not cache seed for $tid", t)
                                            log("seed: could not cache seed for $tid; using the fetched seed")
                                        }
                                        return@withContext bytes
                                    }
                                    // An all-zero 16-byte body is a bogus
                                    // answer, never a seed: reject it like
                                    // a bad size (not cached, not returned,
                                    // next country still tried).
                                    if (bytes.size == 16) {
                                        Log.w("SeedFetcher", "zero seed from $country")
                                    } else {
                                        Log.w("SeedFetcher", "bad response size ${bytes.size} from $country")
                                    }
                                    allCountriesReturned404 = false
                                }
                                404 -> {
                                    Log.d("SeedFetcher", "404 from $country")
                                }
                                else -> {
                                    Log.w("SeedFetcher", "HTTP $code from $country")
                                    allCountriesReturned404 = false
                                }
                            }
                        } finally {
                            headerDone.set(true)
                            watchdog.cancel()
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    // A watchdog disconnect on cancel lands here as
                    // an IOException, not a CancellationException:
                    // honour the caller's cancel all the same.
                    if (isCancelled()) {
                        throw CancellationException("seed fetch cancelled")
                    }
                    Log.w("SeedFetcher", "fetch failed for $tid ($country)", t)
                    allCountriesReturned404 = false
                    // Every country is the same host (only the
                    // country query differs), so a connect-level
                    // failure -- no route, DNS, timeout, TLS --
                    // will fail the same way for each remaining
                    // country: stop after the first instead of
                    // paying its timeout per country, and note the
                    // CDN unreachable process-wide (see the check
                    // above) so later lookups skip the attempt
                    // entirely. A answered HTTP status above still
                    // tries the next country.
                    if (t is IOException) {
                        cdnUnreachableUntilMs =
                            SystemClock.elapsedRealtime() + CDN_UNREACHABLE_TTL_MS
                        break
                    }
                }
            }

            if (allCountriesReturned404) {
                log("seed: not on CDN; no seed fetched")
                try {
                    seedDir.mkdirs()
                    // Refresh a surviving entry's mtime: when the
                    // expired negative entry's delete above was
                    // refused, the file is still here and
                    // createNewFile() is a no-op on it, so without
                    // the touch its mtime stays expired and every
                    // later lookup re-pays the CDN fetch the
                    // negative cache exists to avoid. Entries of
                    // any other size judge by their content on the
                    // next lookup, so touching a survivor of a
                    // refused corrupt/zero delete changes nothing
                    // for them.
                    if (!cached.createNewFile() &&
                        !cached.setLastModified(System.currentTimeMillis())
                    ) {
                        log("seed: could not refresh no-seed cache for $tid")
                        Log.w("SeedFetcher", "could not refresh no-seed cache for $tid")
                    }
                } catch (_: Throwable) {}
            } else {
                log("seed: CDN unreachable for $tid; no seed fetched (no negative cache written)")
            }
            null
        }

    // Resolves the CDN host under an async bound, before the
    // blocking connect: getAllByName blocks its thread in the
    // system resolver with no socket for the header watchdog's
    // disconnect to break, so a slow resolver would hold the
    // fetch (and a user's Stop, polled per country) past every
    // budget below. The lookup runs on its own detached async
    // (NonCancellable replaces the Job, exactly as the header
    // watchdog above: a child Job of this fetch cannot be
    // abandoned, because the parent cannot complete until it
    // does) and this polls it -- isCancelled (the caller's Stop,
    // inside the NonCancellable native callback where it has no
    // other lever) and the SEED_DNS_BUDGET_NS deadline --
    // abandoning it at either: the abandoned thread stays in the
    // resolver until the system lookup times out on its own, but
    // the fetch stops waiting now. A timeout throws IOException,
    // which the
    // caller's catch folds into its connection-failure path like
    // any other (CDN unreachable note and all); a cancel throws
    // CancellationException, which that catch rethrows untouched;
    // a failed lookup (UnknownHostException, an IOException)
    // propagates from the await the same way. A resolved host is
    // cached by the platform, so only the first country can pay
    // this wait -- and a failed one breaks the country loop, so
    // no country pays it twice in one fetch.
    private suspend fun resolveCdnHost(isCancelled: () -> Boolean) {
        val lookup = CoroutineScope(
            currentCoroutineContext() + Dispatchers.IO + NonCancellable,
        ).async {
            InetAddress.getAllByName(CDN_HOST)
        }
        val deadlineNs = System.nanoTime() + SEED_DNS_BUDGET_NS
        try {
            while (!lookup.isCompleted) {
                if (isCancelled()) {
                    lookup.cancel()
                    throw CancellationException("seed fetch cancelled")
                }
                if (System.nanoTime() > deadlineNs) {
                    lookup.cancel()
                    throw IOException("seed DNS lookup timed out")
                }
                delay(50)
            }
            if (lookup.await().isEmpty()) {
                throw IOException("seed DNS lookup returned no address")
            }
        } catch (t: CancellationException) {
            lookup.cancel()
            throw t
        }
    }

    // Reads at most limit bytes, stopping at EOF: a short array
    // (possibly empty) when the stream ends first, exactly limit
    // bytes when it does not. The seed reads pass 17 -- one past
    // the only legal size -- so the size judge tells a complete
    // 16-byte seed from both a truncated stream and an oversized
    // one while never reading, or allocating, past the cap. Hand
    // looped rather than readNBytes: that is not on every API
    // level this app runs on (minSdk 24).
    //
    // The CDN read bounds the loop twice over, because the
    // readTimeout above is per recv, not per read: isCancelled is
    // polled every iteration (the caller's Stop, inside the
    // NonCancellable native callback where it has no other lever --
    // see the class comment), and deadlineNanos (a
    // System.nanoTime deadline the caller sets from
    // SEED_READ_BUDGET_NS) caps the total, so a server dripping
    // one byte just inside each recv timeout -- or a stream
    // returning 0-byte reads forever -- fails this country read
    // instead of holding the fetch past the bytes a seed could
    // ever need. The cache read passes neither (a local file
    // cannot drip) and keeps the defaults. Cancellation throws
    // CancellationException; an expired deadline throws
    // IOException, which the caller's catch folds into its
    // fetch-failed path like any other connection failure.
    private fun InputStream.readAtMost(
        limit: Int,
        isCancelled: () -> Boolean = { false },
        deadlineNanos: Long = Long.MAX_VALUE,
    ): ByteArray {
        val buf = ByteArray(limit)
        var off = 0
        while (off < limit) {
            if (isCancelled()) {
                throw CancellationException("seed fetch cancelled")
            }
            if (System.nanoTime() > deadlineNanos) {
                throw IOException("seed read timed out")
            }
            val n = read(buf, off, limit - off)
            if (n < 0) break
            off += n
        }
        return if (off == limit) buf else buf.copyOf(off)
    }

    // Deletes one cache entry through a checked delete: a
    // delete() that refuses (returns false without throwing)
    // leaves the corrupt, zero or expired entry in place -- for
    // the expired negative cache the all-404 path below refreshes
    // the survivor's mtime, so the negative cache still holds --
    // so log the failure instead of discarding it silently.
    private fun deleteCacheEntryChecked(
        cached: File,
        log: (String) -> Unit,
    ) {
        val deleted = runCatching { cached.delete() }.getOrNull() == true ||
            !cached.exists()
        if (!deleted) {
            log("seed: could not delete cache for ${cached.name}")
            Log.w("SeedFetcher", "could not delete cache ${cached.name}")
        }
    }

    // Writes one cached seed by writing a temp file in the seeds
    // dir, fsyncing it, and renaming it over the cache file, the
    // way ensureSeedDb writes seeddb.bin: a concurrent reader only
    // ever opens the old file or the complete new one, never a
    // half-written one. The fsyncs (file before the rename, then
    // the directory, best-effort) keep a power loss from leaving
    // a zero/torn entry the cache-hit read would otherwise trust
    // forever. The temp name is unique per write because two
    // fetches of the same title can race, and the seeds dir is
    // re-created first because Clear cache can remove it after
    // this fetcher was constructed. Throws on failure (and drops
    // the temp file); the caller logs it and uses the fetched
    // bytes anyway.
    private fun writeCachedSeed(cached: File, bytes: ByteArray) {
        seedDir.mkdirs()
        val tmp = File(seedDir, "${cached.name}.${UUID.randomUUID()}.tmp")
        try {
            tmp.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            if (!tmp.renameTo(cached)) {
                throw IOException("could not rename ${tmp.name} over ${cached.name}")
            }
            // Sync the directory so the rename itself survives the
            // power loss the file fsync above covers. Best-effort:
            // the rename already landed, so a failure here must
            // not pose as a failed cache write.
            try {
                val dirFd = Os.open(
                    seedDir.absolutePath, OsConstants.O_RDONLY, 0,
                )
                try {
                    Os.fsync(dirFd)
                } finally {
                    Os.close(dirFd)
                }
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            // Checked: a refused drop strands the temp in the
            // seeds dir silently otherwise.
            if (runCatching { tmp.delete() }.getOrDefault(false) != true) {
                Log.w("SeedFetcher", "could not delete temp seed cache ${tmp.name}")
            }
            throw t
        }
    }

    private fun isOnline(): Boolean {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        // VALIDATED would also require Android's probe of
        // connectivitycheck.gstatic.com to succeed, which fails on
        // networks that block Google but reach the CDN, so
        // INTERNET alone is the test here; no active network or no
        // INTERNET capability still means offline. A dead network
        // that passes this test pays at most the first lookup's
        // bounded DNS resolution and connect attempt (see
        // resolveCdnHost and the 5 s timeouts above): the catch in
        // fetch() then notes the CDN unreachable process-wide for
        // a few minutes, so later lookups answer offline at once
        // instead of each paying its own failed connect.
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // The pinned single-certificate factory, built once and
    // cached process-wide. A build failure is swallowed for
    // control flow (null here is the fail-closed signal fetch()
    // acts on, and the next lookup retries the build since
    // nothing is cached) but no longer silently: the reason is
    // handed to the caller's log so a broken pin asset is
    // visible instead of masquerading as a CDN outage.
    private fun cdnSocketFactory(log: (String) -> Unit): SSLSocketFactory? {
        cachedFactory?.let { return it }
        return synchronized(SeedFetcher) {
            cachedFactory ?: try {
                val cert = appCtx.assets.open(CDN_CERT_ASSET).use { input ->
                    CertificateFactory.getInstance("X.509")
                        .generateCertificate(input) as X509Certificate
                }
                val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("cdn-nintendo", cert)
                }
                val tmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm()
                ).apply { init(ks) }
                val tms = tmf.trustManagers.filterIsInstance<X509TrustManager>()
                val ctx = SSLContext.getInstance("TLS").apply {
                    init(null, tms.toTypedArray(), null)
                }
                ctx.socketFactory
            } catch (t: Throwable) {
                log("seed: could not build pinned CDN trust store: ${t.message ?: t.javaClass.simpleName}")
                null
            }.also { cachedFactory = it }
        }
    }

    companion object {
        private const val CDN_CERT_ASSET = "cdn-nintendo-leaf.pem"
        private const val CDN_HOST = "kagiya-ctr.cdn.nintendo.net"
        @Volatile private var cachedFactory: SSLSocketFactory? = null

        // Process-wide "CDN unreachable" note (see fetch()): the
        // elapsed-realtime deadline until which lookups answer
        // offline at once. A fresh SeedFetcher is built per job
        // and per preview, so this cannot live on the instance.
        // Expiry alone clears it; a network that comes back is
        // retried after the TTL at the latest.
        @Volatile private var cdnUnreachableUntilMs = 0L
        private const val CDN_UNREACHABLE_TTL_MS = 3 * 60 * 1000L

        // Total budget for one country's 17-byte seed read (the
        // CDN read in fetch()): the connection's 5 s readTimeout
        // bounds each recv only, so the read itself needs this
        // deadline as well -- 17 bytes a real CDN answers in
        // well under a second, and 10 s already leaves a slow
        // link several timeouts of slack before the country is
        // given up on (and noted unreachable like any other
        // connection failure).
        private const val SEED_READ_BUDGET_NS = 10_000_000_000L

        // Total budget for one country's connect+headers phase
        // (connect, TLS, status line and headers -- everything
        // responseCode blocks through after the DNS resolution in
        // resolveCdnHost): the same 10 s the body read gets, for
        // the same reason. The watchdog in fetch() disconnects
        // the connection when it expires (or on cancel), so a
        // header drip inside each 5 s recv timeout cannot hold
        // the fetch past it.
        private const val SEED_HEADER_BUDGET_NS = 10_000_000_000L

        // Total budget for the one DNS resolution (see
        // resolveCdnHost): the same 10 s, for the same reason --
        // a real resolver answers in well under a second, and a
        // lookup still running at 10 s is a dead network the
        // fetch should note unreachable and stop on, not wait
        // out. Only the first country can pay it (the platform
        // caches the answer, and a failure breaks the loop).
        private const val SEED_DNS_BUDGET_NS = 10_000_000_000L

        // How long a 0-byte "no CDN seed" cache entry is trusted
        // (see the cache read in fetch()): long, because a title
        // with no seed on the CDN is the common case and each
        // recheck costs one request per country -- but finite,
        // because the CDN can gain a seed for the title later and
        // a permanent negative answer would never look again
        // until app data is cleared.
        private const val NEGATIVE_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000L

        private val cdnHostnameVerifier = HostnameVerifier { hostname, session: SSLSession ->
            if (hostname != CDN_HOST) return@HostnameVerifier false
            val peer = session.peerCertificates.firstOrNull() as? X509Certificate
                ?: return@HostnameVerifier false
            // SAN dNSNames, when the certificate carries any
            // SANs, are authoritative: accept an exact match for
            // the CDN host or a wildcard SAN matching it (today's
            // pinned certificate has no SANs at all, but a rotated
            // one may carry them, and a CN the SANs contradict
            // must not be trusted). Type 2 is a dNSName (type 7
            // is iPAddress); other SAN types say nothing about
            // this hostname. An unparseable SAN extension fails
            // closed rather than falling back to the CN.
            val sans = try {
                peer.subjectAlternativeNames
            } catch (_: Throwable) {
                return@HostnameVerifier false
            }
            if (!sans.isNullOrEmpty()) {
                val dnsNames = sans.mapNotNull { san ->
                    if (san.size >= 2 && san[0] == 2) san[1] as? String else null
                }
                return@HostnameVerifier dnsNames.any { san ->
                    san.equals(hostname, ignoreCase = true) ||
                        wildcardDnsMatch(san, hostname)
                }
            }
            // No SANs: fall back to the legacy CN check.
            val cn = peer.subjectX500Principal.name
                .split(',').map { it.trim() }
                .firstOrNull { it.startsWith("CN=") }?.removePrefix("CN=")
            cn == "*.cdn.nintendo.net"
        }

        // True when a "*.suffix" dNSName matches hostname with
        // exactly one label in place of the '*':
        // "*.cdn.nintendo.net" matches "kagiya-ctr.cdn.nintendo.net"
        // but neither "cdn.nintendo.net" nor "a.b.cdn.nintendo.net".
        private fun wildcardDnsMatch(pattern: String, hostname: String): Boolean {
            val wild = pattern.lowercase(Locale.US)
            if (!wild.startsWith("*.")) return false
            val suffix = wild.substring(1)
            val host = hostname.lowercase(Locale.US)
            if (!host.endsWith(suffix)) return false
            val prefix = host.dropLast(suffix.length)
            return prefix.isNotEmpty() && '.' !in prefix
        }

        private val COUNTRIES = listOf("US", "JP", "GB", "DE", "FR", "ES", "IT", "NL", "AU")
    }
}
