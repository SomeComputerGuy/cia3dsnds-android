package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

// Leading bytes of a .cia entry kept during the pick-time scan for
// the DSiWare test: the CIA header, cert chain and ticket plus the
// TMD title id (tmd_off + sig size + 0x0C, title id 8 bytes --
// native sniff_cia_twl_prefix) fit well inside this for ordinary
// cert chains, which are a few KiB; a prefix that does not settle it
// falls back to the full sniff of the extracted entry. The prefix is
// dropped once the entry's verdict settles (see scanSettledZip); only
// an unsettled entry keeps its bytes for a later re-check.
const val CIA_PREFIX_BYTES = 16 * 1024

// Leading bytes of a plain-ROM (.nds/.dsi/.srl) entry kept for the
// header-only ROM test: the logo CRC and unitcode the sniff checks
// first live inside the first 0x160 bytes (native nds_core.h).
const val NDS_HEADER_PREFIX_BYTES = 0x160

// One non-directory zip entry from a pick-time scan: its name, its
// uncompressed size in bytes (from the central directory on the
// seekable path, counted while streaming on the fallback path, so
// entries whose local header carries no size still report their true
// size), its index among the archive's non-directory entries in scan
// order -- the identity extraction uses, so entries with duplicate
// names stay distinct and entries the UI filters out keep the index
// extraction counts to -- and, for .cia entries CIA_PREFIX_BYTES of
// leading bytes, for plain-ROM entries NDS_HEADER_PREFIX_BYTES,
// otherwise null. verdict is the classification the pick-time settle
// stamps on the entry (see scanSettledZip); the raw scan leaves it
// Unknown, as does any prefix that settles nothing. The index keeps
// the prefix bytes only while the verdict is Unknown, for the
// settling sniff's re-check.
class ZipEntryInfo(
    val name: String,
    val size: Long,
    val index: Int,
    val prefix: ByteArray? = null,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
)

// A ZipFile over a seekable SAF descriptor, with the descriptor kept
// open for its lifetime. ZipFile needs a real file; /proc/self/fd/<fd>
// (the same trick SpaceCheck uses for StatFs) opens the provider's
// file again under our own offset, with no fd-ownership sharing.
// Providers that hand out pipes are not regular files and never reach
// ZipFile: the streaming fallback below serves them.
private class SeekableZip(private val zip: ZipFile, private val pfd: ParcelFileDescriptor) : Closeable {
    val entries: List<java.util.zip.ZipEntry>
        get() = zip.entries().toList().filter { !it.isDirectory }

    fun open(entry: java.util.zip.ZipEntry) = zip.getInputStream(entry)

    override fun close() {
        runCatching { zip.close() }
        runCatching { pfd.close() }
    }
}

private fun openSeekableZip(ctx: Context, uri: Uri): SeekableZip? {
    val pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
    val file = File("/proc/self/fd/${pfd.fd}")
    if (!file.isFile) {
        runCatching { pfd.close() }
        return null
    }
    return try {
        SeekableZip(ZipFile(file), pfd)
    } catch (t: Throwable) {
        runCatching { pfd.close() }
        null
    }
}

private fun keepBytesFor(entryName: String): Int = when {
    entryName.isCiaName() -> CIA_PREFIX_BYTES
    entryName.isNdsRomName() -> NDS_HEADER_PREFIX_BYTES
    else -> 0
}

private suspend fun readPrefixBytes(input: InputStream, keepBytes: Int): ByteArray {
    val buf = ByteArrayOutputStream()
    val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
    var remaining = keepBytes
    while (remaining > 0) {
        currentCoroutineContext().ensureActive()
        val read = input.read(scratch, 0, minOf(scratch.size, remaining))
        if (read <= 0) break
        buf.write(scratch, 0, read)
        remaining -= read
    }
    return buf.toByteArray()
}

// Single pass over a zip stream building the entry index. Every entry is
// read through (ZipInputStream must decompress-skip skipped entries
// anyway) so sizes are counted, not taken from local headers. A corrupt
// entry stops the scan and the entries gathered so far are returned,
// matching the old listing behaviour. This is the fallback for providers
// whose descriptor cannot seek; scanZip prefers the central directory.
// Suspends so a pick-time scan of a pipe-hosted zip stays cancellable
// between chunks: abandoning the pick must not keep inflating the whole
// archive to its end. CancellationException propagates (never folded
// into the partial index a corrupt entry returns).
suspend fun scanZipEntries(input: InputStream): List<ZipEntryInfo> {
    val out = mutableListOf<ZipEntryInfo>()
    try {
        ZipInputStream(input).use { zin ->
            val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
            var entry = zin.nextEntry
            while (entry != null) {
                currentCoroutineContext().ensureActive()
                if (!entry.isDirectory) {
                    var size = 0L
                    var prefix: ByteArray? = null
                    val keepBytes = keepBytesFor(entry.name)
                    if (keepBytes > 0) {
                        prefix = readPrefixBytes(zin, keepBytes)
                        size += prefix.size
                    }
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = zin.read(scratch)
                        if (read <= 0) break
                        size += read
                    }
                    out.add(ZipEntryInfo(entry.name, size, out.size, prefix))
                }
                zin.closeEntry()
                entry = zin.nextEntry
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        // Corrupt entry: return what was gathered, as before.
    }
    return out
}

// Copies the uncompressed bytes of the non-directory entry at
// entryIndex (scan order, counting the same entries scanZipEntries
// counted) to out. Returns false when the zip has no entry there.
// Identity is the index, not the name: an archive holding two
// entries under one name extracts each entry's own bytes. Fallback
// for providers whose descriptor cannot seek.
suspend fun extractZipEntry(input: InputStream, entryIndex: Int, out: OutputStream): Boolean {
    ZipInputStream(input).use { zin ->
        var index = 0
        var entry = zin.nextEntry
        while (entry != null) {
            if (!entry.isDirectory) {
                if (index == entryIndex) {
                    zin.copyToCancellable(out)
                    return true
                }
                index += 1
                // Read through the skipped entry instead of
                // closeEntry(): closeEntry/nextEntry inflate-skip it
                // in one blocking call with no cancellation point, so
                // a target behind gigabytes of earlier entries would
                // keep inflating for minutes after a cancel. The
                // discard loop checks between chunks, like the copy
                // loop for the target entry itself. (nextEntry closes
                // the current entry itself.)
                zin.discardCancellable()
            }
            entry = zin.nextEntry
        }
    }
    return false
}

// Copies input to out in chunks, checking for cancellation between
// chunks: a multi-gigabyte entry inflates for minutes, and a plain
// copyTo would keep it going (wake lock held, notification up) long
// after the user cancelled. CancellationException propagates; the
// caller deletes the partial output.
private suspend fun InputStream.copyToCancellable(out: OutputStream) {
    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = read(buf)
        if (read <= 0) break
        out.write(buf, 0, read)
    }
}

// Reads the rest of this stream to its end (the current zip entry)
// without writing it, checking for cancellation between chunks --
// the skip half of extractZipEntry, with the same bounds on cancel
// latency as copyToCancellable.
private suspend fun InputStream.discardCancellable() {
    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        currentCoroutineContext().ensureActive()
        if (read(buf) <= 0) break
    }
}

// The entry index over a SAF-readable zip uri. Returns an empty list when
// the uri cannot be opened. A seekable descriptor is read through its
// central directory (sizes included, only the retained prefixes are
// inflated); anything else falls back to the streaming scan. Suspends
// so both paths stay cancellable (per entry on the seekable path, per
// chunk on the streaming fallback); CancellationException propagates
// instead of reading as an empty/corrupt archive.
suspend fun scanZip(ctx: Context, uri: Uri): List<ZipEntryInfo> {
    openSeekableZip(ctx, uri)?.let { seekable ->
        val scanned = try {
            seekable.use { zip ->
                val out = mutableListOf<ZipEntryInfo>()
                for ((index, entry) in zip.entries.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (entry.size < 0) throw IOException("zip entry without size: ${entry.name}")
                    val keepBytes = keepBytesFor(entry.name)
                    out += ZipEntryInfo(
                        entry.name,
                        entry.size,
                        index,
                        prefix = if (keepBytes > 0) {
                            zip.open(entry).use { readPrefixBytes(it, keepBytes) }
                        } else {
                            null
                        },
                    )
                }
                out
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (scanned != null) return scanned
    }
    return try {
        ctx.contentResolver.openInputStream(uri)?.use { scanZipEntries(it) } ?: emptyList()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyList()
    }
}

// Extracts the entry at entryIndex to a fresh temp file under tmpRoot
// (the shared cia3ds-zip-tmp cache dir by default). The temp file is
// named by UUID alone plus the entry's sanitised extension: the raw
// entry name can exceed the 255-byte filename limit (a long CJK name
// from a Windows archiver), and the name is only ever shown in logs,
// never needed at this path. Returns null when the entry is missing
// or the zip cannot be read; no temp file is left behind then. A
// seekable descriptor extracts just this entry (random access by
// enumeration index); a pipe-backed provider falls back to the
// streaming skip. Cancelling the caller aborts the copy between
// chunks, deletes the partial temp and propagates.
suspend fun extractZipEntryToTemp(
    ctx: Context,
    zipUri: Uri,
    entryIndex: Int,
    entryName: String,
    tmpRoot: File = File(ctx.cacheDir, "cia3ds-zip-tmp"),
): File? {
    val extension = entryName.substringAfterLast('/').substringAfterLast('.', "")
        .filter { it.isLetterOrDigit() }.take(10)
    val tmp = File(tmpRoot, UUID.randomUUID().toString() + if (extension.isEmpty()) "" else ".$extension")
    // null = no seekable path, fall back to streaming below.
    var found: Boolean? = null
    openSeekableZip(ctx, zipUri)?.let { seekable ->
        found = try {
            seekable.use { zip ->
                val entry = zip.entries.getOrNull(entryIndex) ?: return@use false
                tmpRoot.mkdirs()
                tmp.outputStream().use { os -> zip.open(entry).use { it.copyToCancellable(os) } }
                true
            }
        } catch (t: CancellationException) {
            runCatching { tmp.delete() }
            throw t
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }
    if (found == null) {
        found = try {
            tmpRoot.mkdirs()
            ctx.contentResolver.openInputStream(zipUri)?.use { input ->
                tmp.outputStream().use { os -> extractZipEntry(input, entryIndex, os) }
            } ?: false
        } catch (t: CancellationException) {
            runCatching { tmp.delete() }
            throw t
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }
    if (found != true) {
        runCatching { tmp.delete() }
        return null
    }
    return tmp
}

// The name/prefix classification for one zip entry: a plain-ROM entry
// whose retained header bytes pass the ROM-header test is Nds (with no
// info -- a prefix test produces none), one whose full 0x160 header
// fails it is NotNds (the full sniff starts with the same test, so the
// verdicts agree), and a plain-ROM entry shorter than the header is
// Unknown; a .cia is decided by the TWL prefix test, Unknown when the
// prefix settles nothing; anything else is NotNds. The one prefix
// classifier: settling, batch prep and naming all read verdicts made
// here (or by the full sniff in settleZipEntryVerdict).
fun classifyZipEntryPrefix(ctx: Context, entry: ZipEntryInfo): NdsVerdict = when {
    entry.name.isNdsRomName() -> {
        val prefix = entry.prefix
        if (prefix == null || prefix.size < NDS_HEADER_PREFIX_BYTES) {
            NdsVerdict.Unknown
        } else when (runCatching { Cia3ds.get(ctx).isNdsRomPrefix(prefix) }.getOrNull()) {
            true -> NdsVerdict.Nds()
            false -> NdsVerdict.NotNds
            null -> NdsVerdict.Unknown
        }
    }
    entry.name.isCiaName() -> when (
        entry.prefix?.let { runCatching { Cia3ds.get(ctx).isTwlCia(it) }.getOrNull() }
    ) {
        1 -> NdsVerdict.Nds()
        0 -> NdsVerdict.NotNds
        else -> NdsVerdict.Unknown
    }
    else -> NdsVerdict.NotNds
}

// The settled verdict for one zip entry: the prefix classification
// when it settles, otherwise the full native sniff of the extracted
// entry. A failed sniff stays Unknown. Used for the pick-time settle
// in scanSettledZip and batch prep's retry of any entry still
// Unknown; the service reuses a carried NdsInfo and sniffs its own
// extracted temp only for a prefix-settled (info-less) verdict.
suspend fun settleZipEntryVerdict(ctx: Context, zipUri: Uri, entry: ZipEntryInfo): NdsVerdict {
    val verdict = classifyZipEntryPrefix(ctx, entry)
    if (verdict != NdsVerdict.Unknown) return verdict
    val tmp = extractZipEntryToTemp(ctx, zipUri, entry.index, entry.name)
        ?: return NdsVerdict.Unknown
    return try {
        when (val sniff = Cia3ds.get(ctx).ndsInfo(Uri.fromFile(tmp))) {
            is NdsSniffResult.Nds -> NdsVerdict.Nds(sniff.info)
            NdsSniffResult.NotNds -> NdsVerdict.NotNds
            is NdsSniffResult.Failed -> NdsVerdict.Unknown
        }
    } catch (t: Throwable) {
        // ndsInfo already folds its own failures into Failed and lets
        // CancellationException through; this catch is the engine
        // load (Cia3ds.get) failing before the sniff could run.
        if (t is CancellationException) throw t
        NdsVerdict.Unknown
    } finally {
        runCatching { tmp.delete() }
    }
}

// The pick-time zip index and its skipped Wii U images: entries is
// the batchable 3DS/NDS entries with settled verdicts; skippedWiiuNames
// is every .wud/.wux entry name in scan order (a zip never batches a
// Wii U image -- it is picked on its own instead).
data class SettledZipScan(
    val entries: List<ZipEntryInfo>,
    val skippedWiiuNames: List<String>,
)

// Pick-time zip index: one scan of the archive, kept in UI state so
// batch prep never re-scans the zip per entry. The scan itself makes
// the one pass over names: Wii U images are partitioned out as
// skipped (never settled -- settling is the 3DS/NDS batch path's
// work), supported 3DS/NDS names are indexed, anything else is not
// indexed at all. Each surviving entry's verdict is settled here,
// once, and stored on the entry: composition, the format rows,
// naming and batch prep then all read the stored verdict instead of
// paying another classification per use. The retained prefix bytes
// are dropped once the verdict settles; only an entry whose settling
// sniff failed (verdict still Unknown) keeps them, for the settling
// sniff's .cia re-check at batch prep.
suspend fun scanSettledZip(ctx: Context, uri: Uri): SettledZipScan {
    val out = mutableListOf<ZipEntryInfo>()
    val skippedWiiuNames = mutableListOf<String>()
    for (entry in scanZip(ctx, uri)) {
        when {
            entry.name.isWiiuImageName() -> skippedWiiuNames += entry.name
            entry.name.isSupportedInputName() -> {
                val verdict = settleZipEntryVerdict(ctx, uri, entry)
                out += ZipEntryInfo(
                    entry.name,
                    entry.size,
                    entry.index,
                    prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                    verdict = verdict,
                )
            }
            else -> Unit
        }
    }
    return SettledZipScan(out, skippedWiiuNames)
}
