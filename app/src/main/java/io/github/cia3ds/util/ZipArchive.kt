// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

// The zip reader behind Archives: today's zip code, behaviour
// unchanged for readable zips, plus the refusals a readable scan
// must not fold into an empty or partial index -- an encrypted
// entry (ArchiveRefusal.Encrypted), an entry whose compression
// method java.util.zip cannot read (ArchiveRefusal.Unsupported,
// e.g. Deflate64, LZMA/bzip2/zstd-in-zip, AES), and an entry past
// the per-entry size cap (ArchiveRefusal.EntryTooLarge, the same
// MAX_ARCHIVE_ENTRY_BYTES the native core enforces). Those surface
// from the scan entry points as a ZipScanRefusal, which
// scanZipArchive folds into ArchiveScan.Refused; every other
// corrupt-entry behaviour (partial index on the streaming
// fallback, central directory first) is the old one.

// A zip scan refused for one of the reasons above, carrying the
// refusal Archives reports. Raised inside the streaming and
// seekable scans alike so neither path can read a refused archive
// as merely empty.
internal class ZipScanRefusal(val refusal: ArchiveRefusal) : Exception(refusal.name)

// Which refusal a zip reader failure is, by the reader's own error
// text where the failure is not already typed: an encrypted entry
// or an unreadable compression method, and null for anything else
// (the old partial-index behaviour on a corrupt entry stands then).
// The reader is the platform's own, so its messages are the stable
// signal available; the method check in the scans catches the
// unsupported-method case before any data is read, and the
// encrypted case is the one message that survives.
internal fun zipRefusalForMessage(message: String?): ArchiveRefusal? {
    val text = message?.lowercase() ?: return null
    return when {
        "encrypt" in text -> ArchiveRefusal.Encrypted
        "compression" in text || "method" in text -> ArchiveRefusal.Unsupported
        else -> null
    }
}

// A ZipFile over a seekable SAF descriptor, with the descriptor kept
// open for its lifetime. ZipFile needs a real file; /proc/self/fd/<fd>
// (the same trick SpaceCheck uses for StatFs) opens the provider's
// file again under our own offset, with no fd-ownership sharing.
// Providers that hand out pipes are not regular files and never reach
// ZipFile: the streaming fallback below serves them.
private class SeekableZip(
    private val zip: ZipFile,
    private val pfd: ParcelFileDescriptor,
    // The fd serves reads through a provider round trip (see
    // classifyPickFd): its tile captures take the proxy time budget.
    val proxy: Boolean,
) : Closeable {
    val zipFile: ZipFile
        get() = zip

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
        SeekableZip(ZipFile(file), pfd, classifyPickFd(pfd) == PickFdKind.Proxy)
    } catch (t: Throwable) {
        runCatching { pfd.close() }
        null
    }
}

internal suspend fun readPrefixBytes(input: InputStream, keepBytes: Int): ByteArray {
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

// Reads one entry stream to a tile window: discards the bytes before
// offset (the seekable scan's budgeted read-ahead to a banner end)
// and keeps up to length bytes from there (short at the entry's
// end). Cancellation checks between chunks, like readPrefixBytes.
internal suspend fun readBannerWindow(
    input: InputStream,
    offset: Int,
    length: Int,
): ByteArray {
    val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
    var toSkip = offset.toLong()
    while (toSkip > 0) {
        currentCoroutineContext().ensureActive()
        val read = input.read(scratch, 0, minOf(scratch.size.toLong(), toSkip).toInt())
        if (read <= 0) return ByteArray(0)
        toSkip -= read
    }
    val buf = ByteArrayOutputStream()
    var remaining = length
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
// anyway) so sizes are counted, not taken from local headers. Entry
// names go through sanitizeArchiveEntryName (the native reader's
// policy, fallbackBase its fallback), the index refuses past
// maxEntries entries seen (directories included, as the native core
// counts every header) and past maxEntryBytes counted for one entry
// (EntryTooLarge: the drain aborts there instead of inflating a
// bomb entry to its end just to count it), and retained prefixes
// stop once the aggregate
// prefixBudgetBytes is spent (entries kept, prefix null then). A
// corrupt entry stops the scan and the entries gathered so far are
// returned, matching the old listing behaviour -- except an encrypted
// entry or one whose compression method this reader cannot read,
// which refuse the whole archive (ZipScanRefusal) instead of reading
// as a short list. This is the fallback for providers whose
// descriptor cannot seek; scanZipArchive prefers the central
// directory. Suspends so a pick-time scan of a pipe-hosted zip stays
// cancellable between chunks: abandoning the pick must not keep
// inflating the whole archive to its end. CancellationException
// propagates (never folded into the partial index a corrupt entry
// returns).
internal suspend fun scanZipEntries(
    input: InputStream,
    fallbackBase: String = "archive",
    maxEntries: Int = MAX_ARCHIVE_ENTRIES,
    prefixBudgetBytes: Int = MAX_RETAINED_PREFIX_BYTES,
    maxEntryBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
    tileBudget: TileCaptureBudget = TileCaptureBudget(proxy = false),
): List<ArchiveEntryInfo> {
    val out = mutableListOf<ArchiveEntryInfo>()
    var retainedPrefixBytes = 0
    var headersSeen = 0
    try {
        ZipInputStream(input).use { zin ->
            val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
            var entry = zin.nextEntry
            while (entry != null) {
                currentCoroutineContext().ensureActive()
                // Every entry counts against the cap, directories
                // included -- the native core counts every header
                // the same way, so a million empty directories
                // refuses TooManyEntries here too instead of
                // spinning nextEntry unbounded.
                headersSeen += 1
                if (headersSeen > maxEntries) {
                    throw ZipScanRefusal(ArchiveRefusal.TooManyEntries)
                }
                if (!entry.isDirectory) {
                    if (entry.method != ZipEntry.STORED && entry.method != ZipEntry.DEFLATED) {
                        throw ZipScanRefusal(ArchiveRefusal.Unsupported)
                    }
                    val name = sanitizeArchiveEntryName(entry.name, fallbackBase)
                    var size = 0L
                    var prefix: ByteArray? = null
                    val keepBytes = keepBytesFor(name)
                    if (keepBytes > 0 && retainedPrefixBytes + keepBytes <= prefixBudgetBytes) {
                        prefix = readPrefixBytes(zin, keepBytes)
                        size += prefix.size
                        retainedPrefixBytes += prefix.size
                    }
                    // The tile banner window, collected from this
                    // same read-through (the scan drains every entry
                    // to count it, so the capture reads no extra
                    // bytes): asked against the retained header, kept
                    // only while the aggregate retained budget still
                    // holds its whole length.
                    val window = prefix?.let {
                        tileBudget.windowFor(it, -1L, chargeExtra = false)
                    }
                    val windowBytes = if (window != null &&
                        retainedPrefixBytes + window[1] <= prefixBudgetBytes
                    ) {
                        ByteArrayOutputStream()
                    } else {
                        null
                    }
                    if (size > maxEntryBytes) {
                        throw ZipScanRefusal(ArchiveRefusal.EntryTooLarge)
                    }
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = zin.read(scratch)
                        if (read <= 0) break
                        if (windowBytes != null && window != null) {
                            val from = maxOf(size, window[0].toLong())
                            val to = minOf(size + read, window[0].toLong() + window[1])
                            if (to > from) {
                                windowBytes.write(
                                    scratch, (from - size).toInt(), (to - from).toInt(),
                                )
                            }
                        }
                        size += read
                        if (size > maxEntryBytes) {
                            throw ZipScanRefusal(ArchiveRefusal.EntryTooLarge)
                        }
                    }
                    val banner = windowBytes?.toByteArray()?.takeIf { it.isNotEmpty() }
                    if (banner != null) retainedPrefixBytes += banner.size
                    out.add(ArchiveEntryInfo(name, size, out.size, prefix, banner))
                }
                zin.closeEntry()
                entry = zin.nextEntry
            }
        }
    } catch (e: ZipScanRefusal) {
        throw e
    } catch (e: ZipException) {
        zipRefusalForMessage(e.message)?.let { throw ZipScanRefusal(it) }
        // Corrupt entry: return what was gathered, as before.
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        // Corrupt entry: return what was gathered, as before.
    }
    return out
}

// Copies the uncompressed bytes of the non-directory entry at
// entryIndex (scan order, counting the same entries scanZipEntries
// counted) to out, stopping with ZipCopyLimitExceeded past
// limitBytes (the entry's known size and the per-entry cap, see
// extractZipEntryToTemp). Returns the bytes copied, or -1 when the
// zip has no entry there. Identity is the index, not the name: an
// archive holding two entries under one name extracts each entry's
// own bytes. Fallback for providers whose descriptor cannot seek.
internal suspend fun extractZipEntry(
    input: InputStream,
    entryIndex: Int,
    out: OutputStream,
    limitBytes: Long = Long.MAX_VALUE,
): Long {
    ZipInputStream(input).use { zin ->
        var index = 0
        var entry = zin.nextEntry
        while (entry != null) {
            if (!entry.isDirectory) {
                if (index == entryIndex) {
                    return zin.copyToCancellable(out, limitBytes)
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
    return -1L
}

// A bounded zip copy stopped past its limit, before the chunk that
// crossed it was written -- the zip twin of the native reader
// stopping at its declared size / size cap. The caller picks the
// refusal (see zipCopyLimitRefusal).
internal class ZipCopyLimitExceeded : Exception("zip entry exceeds its size limit")

// The refusal a bounded zip copy reports: data past the entry's
// known size disagrees with its header, so Damaged (the native
// reader's CORRUPT) while the known size itself is within the cap;
// past the cap -- the known size was already over it, or none was
// known -- EntryTooLarge.
private fun zipCopyLimitRefusal(entrySize: Long): ArchiveRefusal =
    if (entrySize in 0..MAX_ARCHIVE_ENTRY_BYTES) {
        ArchiveRefusal.Damaged
    } else {
        ArchiveRefusal.EntryTooLarge
    }

// The bound one zip extraction may write: the entry's known size
// when it has one, and never past the per-entry cap.
private fun zipExtractLimit(entrySize: Long): Long =
    if (entrySize >= 0) minOf(entrySize, MAX_ARCHIVE_ENTRY_BYTES) else MAX_ARCHIVE_ENTRY_BYTES

// Copies input to out in chunks, checking for cancellation between
// chunks: a multi-gigabyte entry inflates for minutes, and a plain
// copyTo would keep it going (wake lock held, notification up) long
// after the user cancelled. Stops with ZipCopyLimitExceeded before
// writing a chunk that would take the total past limitBytes.
// Returns the bytes copied. CancellationException propagates; the
// caller deletes the partial output.
internal suspend fun InputStream.copyToCancellable(
    out: OutputStream,
    limitBytes: Long = Long.MAX_VALUE,
): Long {
    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
    var copied = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = read(buf)
        if (read <= 0) break
        if (copied + read > limitBytes) throw ZipCopyLimitExceeded()
        out.write(buf, 0, read)
        copied += read
    }
    return copied
}

// Reads the rest of this stream to its end (the current zip entry)
// without writing it, checking for cancellation between chunks --
// the skip half of extractZipEntry, with the same bounds on cancel
// latency as copyToCancellable.
internal suspend fun InputStream.discardCancellable() {
    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        currentCoroutineContext().ensureActive()
        if (read(buf) <= 0) break
    }
}

// The entry index over an open ZipFile's central directory: sizes
// come from the directory, only the retained prefixes are inflated,
// and every other entry is probed for one byte so an encrypted entry
// refuses here rather than at extraction (the general-purpose
// encryption flag is not exposed on ZipEntry, and reading is the
// only way the platform reader surfaces it) -- including an entry
// whose prefix the retained budget no longer holds, which is probed
// the same way and kept prefix-less. A probe/prefix failure
// that is not encryption keeps the entry -- its central-directory
// size stands, the prefix is dropped, and extraction fails that one
// entry later -- instead of discarding a good index for one bad
// entry's first byte; an encryption failure refuses the whole
// archive. Names are sanitised as in the streaming scan, every
// entry seen (directories included) counts against maxEntries and
// past it refuses TooManyEntries, an entry whose declared
// size is past maxEntryBytes refuses EntryTooLarge, and retained
// prefixes stop once prefixBudgetBytes is spent. Suspends so the
// scan stays cancellable per entry.
internal suspend fun scanSeekableZipEntries(
    zip: ZipFile,
    fallbackBase: String = "archive",
    maxEntries: Int = MAX_ARCHIVE_ENTRIES,
    prefixBudgetBytes: Int = MAX_RETAINED_PREFIX_BYTES,
    maxEntryBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
    tileBudget: TileCaptureBudget = TileCaptureBudget(proxy = false),
): List<ArchiveEntryInfo> {
    val out = mutableListOf<ArchiveEntryInfo>()
    var retainedPrefixBytes = 0
    var headersSeen = 0
    var measuredFirstRead = false
    val entries = zip.entries()
    while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        currentCoroutineContext().ensureActive()
        // Every entry counts against the cap, directories
        // included, mirroring the streaming scan and the native
        // core's every-header accounting.
        headersSeen += 1
        if (headersSeen > maxEntries) {
            throw ZipScanRefusal(ArchiveRefusal.TooManyEntries)
        }
        if (entry.isDirectory) continue
        if (entry.size < 0) throw IOException("zip entry without size: ${entry.name}")
        if (entry.size > maxEntryBytes) {
            throw ZipScanRefusal(ArchiveRefusal.EntryTooLarge)
        }
        if (entry.method != ZipEntry.STORED && entry.method != ZipEntry.DEFLATED) {
            throw ZipScanRefusal(ArchiveRefusal.Unsupported)
        }
        val name = sanitizeArchiveEntryName(entry.name, fallbackBase)
        val index = out.size
        val keepBytes = keepBytesFor(name)
        val prefix = try {
            when {
                keepBytes > 0 && retainedPrefixBytes + keepBytes <= prefixBudgetBytes -> {
                    // The scan's first retained-prefix read on a
                    // proxy fd is its latency measure: past the
                    // limit, one round trip costs that much and a
                    // banner capture needs dozens, so no capture in
                    // this scan is cheap enough to buy.
                    val started = System.nanoTime()
                    zip.getInputStream(entry).use { readPrefixBytes(it, keepBytes) }
                        .also { retainedPrefixBytes += it.size }
                        .also {
                            if (tileBudget.proxy && !measuredFirstRead) {
                                measuredFirstRead = true
                                val ms = (System.nanoTime() - started) / 1_000_000L
                                if (ms > TILE_FIRST_READ_LIMIT_MS) tileBudget.refuseAll()
                            }
                        }
                }
                else -> {
                    // No retained prefix (nothing asked for, or the
                    // budget is spent): still probe one byte, so an
                    // encrypted entry refuses the whole archive here
                    // whichever branch its prefix would have taken.
                    zip.getInputStream(entry).use { it.read() }
                    null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ZipException) {
            if (zipRefusalForMessage(e.message) == ArchiveRefusal.Encrypted) {
                throw ZipScanRefusal(ArchiveRefusal.Encrypted)
            }
            null
        } catch (_: Throwable) {
            null
        }
        // The tile banner window: a second read of this entry's
        // stream to its banner (the seekable scan's one extra read,
        // budgeted in tileBudget), kept only while the retained
        // budget holds it whole. A capture failure keeps the entry
        // with its prefix, exactly like a failed prefix read above.
        val banner = if (prefix != null && name.isNdsRomName() &&
            retainedPrefixBytes + NDS_BANNER_BYTES <= prefixBudgetBytes
        ) {
            val window = tileBudget.windowFor(prefix, entry.size)
            if (window == null) {
                null
            } else {
                val started = System.nanoTime()
                val captured = try {
                    zip.getInputStream(entry).use { stream ->
                        readBannerWindow(stream, window[0], window[1])
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                tileBudget.noteCaptureTime(
                    (System.nanoTime() - started) / 1_000_000L,
                )
                captured?.also { retainedPrefixBytes += it.size }
            }
        } else {
            null
        }
        out += ArchiveEntryInfo(name, entry.size, index, prefix, banner)
    }
    return out
}

// The entry index over a SAF-readable zip uri, as the one zip scan
// Archives delegates to. Throws IOException when the uri cannot be
// opened at all -- an unreadable zip is a refused scan
// (ArchiveRefusal.Unreadable), not an empty one, and the caller
// reports it as such instead of telling the user the archive holds
// nothing. A seekable descriptor is read through its central
// directory (scanSeekableZipEntries); anything else falls back to
// the streaming scan, whose partial result on a corrupt entry still
// stands. Suspends so both paths stay cancellable (per entry on the
// seekable path, per chunk on the streaming fallback);
// CancellationException propagates instead of reading as an
// empty/corrupt archive.
internal suspend fun scanZipArchive(ctx: Context, uri: Uri, archiveName: String?): ArchiveScan {
    val fallbackBase = archiveGroupedBaseName(archiveName ?: "archive")
    openSeekableZip(ctx, uri)?.let { seekable ->
        val scanned = try {
            seekable.use { zip ->
                scanSeekableZipEntries(
                    zip.zipFile, fallbackBase,
                    tileBudget = TileCaptureBudget(proxy = zip.proxy),
                )
            }
        } catch (e: ZipScanRefusal) {
            throw e
        } catch (e: ZipException) {
            zipRefusalForMessage(e.message)?.let { throw ZipScanRefusal(it) }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (scanned != null) return ArchiveScan.Entries(scanned, stagedArchiveBytes = 0L)
    }
    val input = ctx.contentResolver.openInputStream(uri)
        ?: throw IOException("could not open zip: $uri")
    return try {
        ArchiveScan.Entries(input.use { scanZipEntries(it, fallbackBase) }, stagedArchiveBytes = 0L)
    } catch (e: ZipScanRefusal) {
        ArchiveScan.Refused(e.refusal)
    }
}

// One seekable zip copy's outcome: the bytes copied, or the
// refusal that stopped it -- the stream twin of ArchiveExtract,
// without the temp file (owned by the caller).
internal sealed interface SeekableZipExtract {
    data class Copied(val bytes: Long) : SeekableZipExtract

    data class Refused(val reason: ArchiveRefusal) : SeekableZipExtract
}

// Copies the non-directory entry at entryIndex (scan order, the
// same index scanSeekableZipEntries counts) from an open ZipFile
// to out, bounded the way the native reader bounds an extract
// (see extractZipEntryToTemp): the known size is entrySize when
// scanned, else the entry's central-directory size, and the copy
// stops past it or the per-entry cap (zipCopyLimitRefusal), data
// ending short of a known size refusing Damaged -- so a central
// directory lying small cannot fill the cache temp past the
// space the scan charged. A missing index refuses Unreadable,
// as does any other read failure the reader's own error text
// does not name a refusal for. The caller's own cancellation
// propagates; deciding what happens to any partial output is
// the caller's (extractZipEntryToTemp deletes its temp). The
// stream half of the seekable branch there, split out so the
// limit-vs-Damaged split is unit testable over a plain ZipFile.
internal suspend fun extractSeekableZipEntry(
    zip: ZipFile,
    entryIndex: Int,
    entrySize: Long,
    out: OutputStream,
): SeekableZipExtract {
    // Walk the enumeration counting non-directory entries up to
    // entryIndex instead of materializing the whole central
    // directory into a list per item.
    var seen = 0
    var entry: ZipEntry? = null
    val enumeration = zip.entries()
    while (enumeration.hasMoreElements()) {
        val candidate = enumeration.nextElement()
        if (candidate.isDirectory) continue
        if (seen == entryIndex) {
            entry = candidate
            break
        }
        seen++
    }
    if (entry == null) {
        return SeekableZipExtract.Refused(ArchiveRefusal.Unreadable)
    }
    val knownSize = if (entrySize >= 0) entrySize else entry.size
    return try {
        val copied = zip.getInputStream(entry).use {
            it.copyToCancellable(out, zipExtractLimit(knownSize))
        }
        if (knownSize >= 0 && copied != knownSize) {
            SeekableZipExtract.Refused(ArchiveRefusal.Damaged)
        } else {
            SeekableZipExtract.Copied(copied)
        }
    } catch (t: ZipCopyLimitExceeded) {
        SeekableZipExtract.Refused(zipCopyLimitRefusal(knownSize))
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        SeekableZipExtract.Refused(zipRefusalForMessage(t.message) ?: ArchiveRefusal.Unreadable)
    }
}

// Extracts the entry at entryIndex to a fresh temp file under tmpRoot
// (the shared cia3ds-archive-tmp cache dir by default). The temp file
// is named by the shared archiveEntryTempFile helper: the raw entry
// name can exceed the 255-byte filename limit (a long CJK name from
// a Windows archiver), and the name is only ever shown in logs,
// never needed at this path. The copy is bounded the way the native
// reader bounds it (entrySize is the scanned size, -1 when unknown;
// the seekable path's central-directory size stands in when none was
// scanned): it stops past the known size or the per-entry cap
// (zipCopyLimitRefusal) and refuses data ending short of a known
// size as Damaged, so a central directory lying small cannot fill
// the cache temp past the space the scan charged. Returns
// ArchiveExtract.Refused (the reader's own refusal where its error
// text names one, Unreadable otherwise) when the entry is missing
// or the zip cannot be read; no temp file is left behind then. A
// seekable descriptor extracts just this entry (random access by
// enumeration index); a pipe-backed provider falls back to the
// streaming skip. Cancelling the caller aborts the copy between
// chunks, deletes the partial temp and propagates.
internal suspend fun extractZipEntryToTemp(
    ctx: Context,
    zipUri: Uri,
    entryIndex: Int,
    entryName: String,
    entrySize: Long = -1L,
    tmpRoot: File = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME),
): ArchiveExtract {
    val tmp = archiveEntryTempFile(tmpRoot, entryName)
    // null = no seekable path, fall back to streaming below.
    var found: Boolean? = null
    var refusal = ArchiveRefusal.Unreadable
    openSeekableZip(ctx, zipUri)?.let { seekable ->
        found = try {
            seekable.use { zip ->
                tmpRoot.mkdirs()
                tmp.outputStream().use { os ->
                    when (val result = extractSeekableZipEntry(
                        zip.zipFile, entryIndex, entrySize, os,
                    )) {
                        is SeekableZipExtract.Copied -> true
                        is SeekableZipExtract.Refused -> {
                            refusal = result.reason
                            false
                        }
                    }
                }
            }
        } catch (t: CancellationException) {
            runCatching { tmp.delete() }
            throw t
        } catch (t: Throwable) {
            refusal = zipRefusalForMessage(t.message) ?: ArchiveRefusal.Unreadable
            runCatching { tmp.delete() }
            false
        }
    }
    if (found == null) {
        found = try {
            tmpRoot.mkdirs()
            val copied = ctx.contentResolver.openInputStream(zipUri)?.use { input ->
                tmp.outputStream().use { os ->
                    extractZipEntry(input, entryIndex, os, zipExtractLimit(entrySize))
                }
            } ?: -1L
            if (copied < 0) {
                false
            } else if (entrySize >= 0 && copied != entrySize) {
                refusal = ArchiveRefusal.Damaged
                false
            } else {
                true
            }
        } catch (t: ZipCopyLimitExceeded) {
            refusal = zipCopyLimitRefusal(entrySize)
            runCatching { tmp.delete() }
            false
        } catch (t: CancellationException) {
            runCatching { tmp.delete() }
            throw t
        } catch (t: Throwable) {
            refusal = zipRefusalForMessage(t.message) ?: ArchiveRefusal.Unreadable
            runCatching { tmp.delete() }
            false
        }
    }
    if (found != true) {
        runCatching { tmp.delete() }
        return ArchiveExtract.Refused(refusal)
    }
    return ArchiveExtract.Extracted(tmp)
}
