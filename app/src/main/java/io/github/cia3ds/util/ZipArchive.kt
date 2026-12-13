// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.cia3ds.jni.NdsVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

// The zip reader behind Archives, plus the refusals a readable scan
// must not fold into an empty or partial index -- an encrypted
// entry (ArchiveRefusal.Encrypted), an entry whose compression
// method java.util.zip cannot read (ArchiveRefusal.Unsupported,
// e.g. Deflate64, LZMA/bzip2/zstd-in-zip, AES), an entry past
// the per-entry size cap (ArchiveRefusal.EntryTooLarge, the same
// MAX_ARCHIVE_ENTRY_BYTES the native core enforces), a scan past
// the aggregate decompressed budget (EntryTooLarge likewise, see
// MAX_ARCHIVE_TOTAL_BYTES), and a corrupt entry or stream in the
// streaming scan (ArchiveRefusal.Damaged: entries past it cannot
// be known, so the gathered prefix never reads as a complete
// index). Those surface
// from the scan entry points as a ZipScanRefusal, which
// scanZipArchive folds into ArchiveScan.Refused; the seekable
// scan is the one place a corrupt entry's data does not refuse
// the index, whose central directory still lists every entry.

// A zip scan refused for one of the reasons above, carrying the
// refusal Archives reports. Raised inside the streaming and
// seekable scans alike so neither path can read a refused archive
// as merely empty.
internal class ZipScanRefusal(val refusal: ArchiveRefusal) : Exception(refusal.name)

// Which refusal a zip reader failure is, by the reader's own error
// text where the failure is not already typed: an encrypted entry
// or an unreadable compression method, and null for anything else
// (the streaming scan refuses those Damaged, the seekable paths
// fall back to streaming). The reader is the platform's own, so
// its messages are the stable signal available; the method check
// in the scans catches the unsupported-method case before any
// data is read, and the encrypted case is the one message that
// survives.
internal fun zipRefusalForMessage(message: String?): ArchiveRefusal? {
    val text = message?.lowercase() ?: return null
    return when {
        "encrypt" in text -> ArchiveRefusal.Encrypted
        "compression" in text || "method" in text -> ArchiveRefusal.Unsupported
        else -> null
    }
}

// The refusal one zip extraction failure is: a volume filling
// (ENOSPC, at any depth of the cause chain -- see
// isNoSpaceError in Archives) is NotEnoughSpace; the refusals the
// reader's own error text names (zipRefusalForMessage, checked
// down the cause chain) stand; a ZipException -- corrupt deflate
// data, a CRC mismatch, a smashed local header: the same
// corruption the streaming scan refuses Damaged -- is Damaged;
// anything else (a provider stream dying, the temp volume
// refusing a write for another reason) is Unreadable. The one
// helper every zip extract catch reads through, so an extract
// never reports corruption or a full volume as merely
// unreadable while the scan of the same bytes reports Damaged.
internal fun zipExtractRefusal(t: Throwable): ArchiveRefusal {
    if (isNoSpaceError(t)) return ArchiveRefusal.NotEnoughSpace
    var cause: Throwable? = t
    while (cause != null) {
        zipRefusalForMessage(cause.message)?.let { return it }
        if (cause is ZipException) return ArchiveRefusal.Damaged
        cause = cause.cause
    }
    return ArchiveRefusal.Unreadable
}

// A ZipFile held open for one pick/job (see
// StagedArchiveSession's seekable-zip cache), with everything it
// needs kept open for its lifetime and closed with it: the
// provider descriptor behind a /proc/self/fd path (null when the
// ZipFile sits on the session's staged copy, a plain file), and
// the central directory's non-directory entries in directory
// order -- the enumeration the scan indexed, held so extracts
// index into it directly instead of re-enumerating (and, above
// all, re-parsing the directory by reopening) per entry. ZipFile
// needs a real file; /proc/self/fd/<fd> (the same trick SpaceCheck
// uses for StatFs) opens the provider's file again under our own
// offset, with no fd-ownership sharing. Providers that hand out
// pipes are not regular files and never reach ZipFile this way: a
// session seats ZipFile on the staged copy instead (see
// scanZipArchive / extractZipEntryToTemp), and the streaming
// fallback below serves a pipe with no staged copy.
internal class SeekableZip(
    val zipFile: ZipFile,
    private val pfd: ParcelFileDescriptor?,
    val entries: List<ZipEntry>,
    // The fd serves reads through a provider round trip (see
    // classifyPickFd): its tile captures take the proxy time
    // budget. A staged copy is a plain local file: never a proxy.
    val proxy: Boolean,
) : Closeable {

    override fun close() {
        runCatching { zipFile.close() }
        pfd?.let { runCatching { it.close() } }
    }
}

// The central directory's non-directory entries, in directory
// order: the enumeration a seekable scan indexes (directories
// counted by the scan itself, never listed), held on the
// session's SeekableZip so extracts read the same order.
internal fun nonDirectoryZipEntries(zip: ZipFile): List<ZipEntry> {
    val out = mutableListOf<ZipEntry>()
    val enumeration = zip.entries()
    while (enumeration.hasMoreElements()) {
        val entry = enumeration.nextElement()
        if (!entry.isDirectory) out.add(entry)
    }
    return out
}

// A SeekableZip over an already-open ZipFile (and its provider
// descriptor, when there is one), holding the enumeration the
// scan will index: the one construction every production open
// goes through. Building the SeekableZip enumerates the
// directory and classifies the fd; if either throws, both the
// ZipFile and the descriptor are closed here -- no owner exists
// yet to close them, and a half-open reader leaked on every
// failed open (a ZipFile and an fd per pick) until process
// death. A staged copy (pfd null) is never a proxy.
private fun seekableZipOf(zip: ZipFile, pfd: ParcelFileDescriptor?): SeekableZip {
    try {
        val proxy = pfd != null && classifyPickFd(pfd) == PickFdKind.Proxy
        return SeekableZip(zip, pfd, nonDirectoryZipEntries(zip), proxy)
    } catch (t: Throwable) {
        runCatching { zip.close() }
        if (pfd != null) runCatching { pfd.close() }
        throw t
    }
}

// The session-held seekable zip for uri, opening (and holding) one
// through opener when the session holds none yet: the one ZipFile
// a pick's scan and extracts share. Null when opener could not
// open one (the caller falls back to streaming, as before), when
// the session already recorded this uri streaming-only (an opener
// failure, or an eviction -- see StagedArchiveSession, whose
// record is consulted here instead of re-running opener to relearn
// it), or the session is already closed (opener's reader closed
// with null). A failed opener records the uri streaming-only, so a
// pipe-hosted zip pays the failed open once per pick, not once
// per entry. A ZipScanRefusal from opener propagates as the
// open's own did (streaming would only rediscover it), and is not
// recorded: the refusal stands either way.
private suspend fun sessionSeekableZip(
    session: StagedArchiveSession,
    uri: Uri,
    opener: suspend () -> SeekableZip?,
): SeekableZip? {
    session.cachedSeekableZip(uri)?.let { return it }
    if (session.isStreamingOnly(uri)) return null
    // Checked around the opener: a job cancelled while the opener
    // worked (its ZipFile construction over a proxy descriptor can
    // park on the provider) must not go on to cache the fresh
    // reader -- or, when the opener returned nothing, fall through
    // to the streaming scan -- behind the cancellation. The opener
    // itself awaits its detached open cancellably (see
    // openSeekableZip), so a cancel during it lands here at once.
    currentCoroutineContext().ensureActive()
    val fresh = opener() ?: run {
        currentCoroutineContext().ensureActive()
        session.recordStreamingOnly(uri)
        return null
    }
    try {
        currentCoroutineContext().ensureActive()
    } catch (e: CancellationException) {
        runCatching { fresh.close() }
        throw e
    }
    return session.cacheSeekableZip(uri, fresh)
}

// The most central-directory bytes one zip may carry into
// ZipFile's constructor, which allocates the whole directory
// (byte[cenlen] plus the retained entries) before any entry cap
// in the scans can refuse: 10,000 entries at the 10000-entry cap
// with 64 KiB names would otherwise pass the count at ~640 MiB.
// 16 MiB bounds that allocation while holding far more than a
// capped directory of ordinary names/extras needs.
internal const val MAX_ZIP_CENTRAL_DIRECTORY_BYTES = 16L * 1024 * 1024

// The entry count file's central directory physically holds, or
// the total-entries field of its end-of-central-directory record
// (PK\x05\x06, uint16 at +10; the ZIP64 locator/record pair when
// that field is the 0xFFFF sentinel) when no physical walk can
// settle it, or null when no such record can be read: the
// last-resort tail scan walks back from EOF over the longest
// possible comment (22 + 65535 bytes) for the signature whose
// record ends exactly at EOF -- or, as ZipFile's findEND also
// accepts, with trailing bytes padded after it when the CEN and
// LOC signatures verify at the positions its size/offset fields
// name. The count is the figure a reader
// can refuse on before paying for the directory: ZipFile's
// constructor materializes the whole central directory from the
// physical headers it finds there, so a crafted zip declaring
// five entries over a directory physically holding millions
// forces that allocation before any entry cap in the scans
// (which walk the directory afterwards) can refuse
// TooManyEntries. The declared total therefore stays only a
// fast path (past the cap it refuses without walking); when it
// is under the cap, the physical CEN headers between the
// directory start and its end are counted (46-byte header plus
// name/extra/comment lengths each) and that count stands
// instead, past the cap included. A walk that cannot run clean
// from sane directory geometry (a signature mismatch, the walk
// running past the directory size or the file) refuses Damaged
// (ZipScanRefusal) instead of falling back to the declared
// total: ZipFile would allocate the whole directory array
// before its first CEN signature check threw, which is the
// allocation this count exists to refuse. The declared total
// stands only where ZipFile itself errors before allocating:
// no readable directory geometry or a zero-sized directory. A
// declared directory past MAX_ZIP_CENTRAL_DIRECTORY_BYTES refuses
// Damaged wherever its geometry sits (see the branch below).
// A count past Long.MAX_VALUE saturates there.
internal fun zipCentralDirectoryEntryCount(file: File): Long? {
    fun u16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
    fun u64(bytes: ByteArray, at: Int): ULong {
        var value = 0uL
        for (i in 7 downTo 0) {
            value = (value shl 8) or (bytes[at + i].toInt().toUByte().toULong())
        }
        return value
    }
    fun u32(bytes: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 3 downTo 0) {
            value = (value shl 8) or (bytes[at + i].toInt() and 0xFF).toLong()
        }
        return value
    }
    fun signatureAt(bytes: ByteArray, at: Int, third: Int, fourth: Int): Boolean =
        at + 3 < bytes.size &&
            bytes[at] == 0x50.toByte() && bytes[at + 1] == 0x4B.toByte() &&
            bytes[at + 2] == third.toByte() && bytes[at + 3] == fourth.toByte()
    // The physical CEN headers in [cdStart, cdStart + cdSize):
    // each is a 46-byte header (PK\x01\x02, name/extra/comment
    // lengths at +28/+30/+32) followed by those variable bytes,
    // walked through a small fill buffer so a directory of
    // millions counts without materializing it -- the very
    // allocation this count exists to refuse before ZipFile
    // pays it. The count returns as soon as it passes
    // MAX_ARCHIVE_ENTRIES (the caller refuses there; the exact
    // total past it does not matter), and null when the walk
    // cannot run clean: a signature mismatch, a header running
    // past the directory size, or the file ending mid-directory.
    fun physicalCentralDirectoryCount(
        raf: RandomAccessFile,
        cdStart: Long,
        cdSize: Long,
    ): Long? {
        raf.seek(cdStart)
        val buf = ByteArray(64 * 1024)
        var bufLen = 0
        var bufIdx = 0
        fun nextByte(): Int {
            if (bufIdx >= bufLen) {
                bufLen = raf.read(buf)
                bufIdx = 0
                if (bufLen < 0) return -1
            }
            return buf[bufIdx++].toInt() and 0xFF
        }
        fun skipFully(bytes: Long): Boolean {
            var remain = bytes
            while (remain > 0) {
                when {
                    bufIdx < bufLen -> {
                        val take = minOf(remain, (bufLen - bufIdx).toLong())
                        bufIdx += take.toInt()
                        remain -= take
                    }
                    remain >= buf.size -> {
                        // Nothing buffered: jump the file pointer
                        // past the window instead of reading to skip.
                        raf.seek(raf.filePointer + remain)
                        remain = 0
                    }
                    else -> {
                        bufLen = raf.read(buf)
                        bufIdx = 0
                        if (bufLen < 0) return false
                    }
                }
            }
            return true
        }
        var consumed = 0L
        var count = 0L
        val header = ByteArray(46)
        while (consumed < cdSize) {
            for (i in header.indices) {
                val b = nextByte()
                if (b < 0) return null
                header[i] = b.toByte()
            }
            if (!(header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                    header[2] == 0x01.toByte() && header[3] == 0x02.toByte())
            ) {
                return null
            }
            val entryBytes = 46L + u16(header, 28) + u16(header, 30) + u16(header, 32)
            consumed += entryBytes
            if (consumed > cdSize) return null
            count += 1
            if (count > MAX_ARCHIVE_ENTRIES) return count
            if (!skipFully(entryBytes - 46)) return null
        }
        return if (consumed == cdSize) count else null
    }
    return try {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            if (length < 22) {
                null
            } else {
                val window = minOf(length, 22L + 65535L)
                val start = length - window
                val tail = ByteArray(window.toInt())
                raf.seek(start)
                raf.readFully(tail)
                // A signature at an absolute file position (for
                // the padded-record verification below, whose CEN
                // and LOC positions can sit before the tail
                // window): read those four bytes by seek.
                fun signatureAtAbs(abs: Long, third: Int, fourth: Int): Boolean {
                    if (abs < 0 || abs > length - 4) return false
                    return try {
                        raf.seek(abs)
                        val sig = ByteArray(4)
                        raf.readFully(sig)
                        signatureAt(sig, 0, third, fourth)
                    } catch (_: Throwable) {
                        false
                    }
                }
                // The padded-record check under ZIP64 geometry:
                // with any plain field at its sentinel the plain
                // positions above go negative, so the directory
                // end is the ZIP64 record the locator (right
                // before this end record) names, and its
                // size/offset (adopted only on the double-check
                // the ZIP64 walk below applies) name the CEN/LOC
                // positions to verify -- mirroring ZipFile's
                // findEND, or a padded ZIP64 zip counts null and
                // ZipFile opens its directory unchecked.
                fun paddedZip64(candidateAbs: Long, at: Int): Boolean {
                    val total = u16(tail, at + 10)
                    val size32 = u32(tail, at + 12)
                    val offset32 = u32(tail, at + 16)
                    if (total != 0xFFFF && size32 != 0xFFFFFFFFL &&
                        offset32 != 0xFFFFFFFFL
                    ) {
                        return false
                    }
                    val locatorAbs = candidateAbs - 20
                    if (locatorAbs < 0) return false
                    val recordOffset = try {
                        raf.seek(locatorAbs)
                        val locator = ByteArray(20)
                        raf.readFully(locator)
                        if (!signatureAt(locator, 0, 0x06, 0x07)) return false
                        u64(locator, 8)
                    } catch (_: Throwable) {
                        return false
                    }
                    if (recordOffset > Long.MAX_VALUE.toULong()) return false
                    val record = try {
                        raf.seek(recordOffset.toLong())
                        ByteArray(56).also { raf.readFully(it) }
                    } catch (_: Throwable) {
                        return false
                    }
                    if (!signatureAt(record, 0, 0x06, 0x06)) return false
                    val zip64Total = u64(record, 32)
                    val size64 = u64(record, 40)
                    val offset64 = u64(record, 48)
                    val matches =
                        (size64 == size32.toULong() ||
                            size32 == 0xFFFFFFFFL) &&
                            (offset64 == offset32.toULong() ||
                                offset32 == 0xFFFFFFFFL) &&
                            (zip64Total == total.toULong() ||
                                total == 0xFFFF)
                    if (!matches ||
                        size64 > Long.MAX_VALUE.toULong() ||
                        offset64 > Long.MAX_VALUE.toULong()
                    ) {
                        return false
                    }
                    val cenPos = recordOffset.toLong() - size64.toLong()
                    val locPos = cenPos - offset64.toLong()
                    return cenPos >= 0 && locPos >= 0 &&
                        signatureAtAbs(cenPos, 0x01, 0x02) &&
                        signatureAtAbs(locPos, 0x03, 0x04)
                }
                var eocd = -1
                var at = tail.size - 22
                while (at >= 0) {
                    if (signatureAt(tail, at, 0x05, 0x06)) {
                        val candidateAbs = start + at
                        val exact = candidateAbs + 22 +
                            u16(tail, at + 20) == length
                        // ZipFile's findEND also accepts a record
                        // with trailing bytes padded after it when
                        // the CEN and LOC signatures verify at the
                        // positions its directory size/offset name
                        // (cenpos = endpos - cenlen, locpos =
                        // cenpos - cenoff): mirror that here, or a
                        // one-junk-byte padded zip counts null and
                        // ZipFile materializes the directory this
                        // count exists to refuse first.
                        val paddedPlain = !exact && run {
                            val cenPos = candidateAbs - u32(tail, at + 12)
                            val locPos = cenPos - u32(tail, at + 16)
                            cenPos >= 0 && locPos >= 0 &&
                                signatureAtAbs(cenPos, 0x01, 0x02) &&
                                signatureAtAbs(locPos, 0x03, 0x04)
                        }
                        val padded = paddedPlain ||
                            (!exact && paddedZip64(candidateAbs, at))
                        if (exact || padded) {
                            eocd = at
                            break
                        }
                    }
                    at -= 1
                }
                if (eocd < 0) {
                    null
                } else {
                    val eocdAbs = start + eocd
                    var declaredTotal: Long? = null
                    var cdSize = u32(tail, eocd + 12)
                    var cdOffset = u32(tail, eocd + 16)
                    var cdEnd = eocdAbs
                    val total = u16(tail, eocd + 10)
                    val zip64 = total == 0xFFFF || cdSize == 0xFFFFFFFFL ||
                        cdOffset == 0xFFFFFFFFL
                    if (!zip64) {
                        declaredTotal = total.toLong()
                    } else {
                        // ZIP64: the locator (20 bytes) sits right
                        // before the end record and points at the
                        // ZIP64 end record (total entries, directory
                        // size and directory offset uint64 at
                        // +32/+40/+48), which can sit before the tail
                        // window -- read it by seek, not from tail.
                        // The locator itself can sit before the
                        // window too (a comment past ~64 KiB pushes
                        // it out): read it by seek there as well,
                        // or a crafted long comment would disarm
                        // this count exactly when it matters.
                        val locator = eocd - 20
                        val recordOffset = if (locator >= 0) {
                            if (!signatureAt(tail, locator, 0x06, 0x07)) {
                                null
                            } else {
                                u64(tail, locator + 8)
                            }
                        } else {
                            val at = start + eocd - 20
                            if (at < 0) {
                                null
                            } else {
                                // An unreadable locator (past EOF)
                                // reads as no locator, mirroring
                                // ZipFile's findEND discarding a
                                // record it cannot read: the plain
                                // geometry below then stands instead
                                // of the whole count aborting to null.
                                try {
                                    raf.seek(at)
                                    val bytes = ByteArray(20)
                                    raf.readFully(bytes)
                                    if (!signatureAt(bytes, 0, 0x06, 0x07)) {
                                        null
                                    } else {
                                        u64(bytes, 8)
                                    }
                                } catch (_: Throwable) {
                                    null
                                }
                            }
                        }
                        if (recordOffset != null &&
                            recordOffset <= Long.MAX_VALUE.toULong()
                        ) {
                            // An unreadable record (its locator
                            // offset at or past EOF) reads as no
                            // record, mirroring ZipFile's findEND:
                            // the plain EOCD geometry and the
                            // fallback below stand -- a sentinel
                            // total stays null there, so the
                            // sane-geometry walk counts the physical
                            // directory instead of the whole count
                            // aborting to null and ZipFile opening
                            // a millions-entry directory unchecked.
                            val record = try {
                                raf.seek(recordOffset.toLong())
                                ByteArray(56).also { raf.readFully(it) }
                            } catch (_: Throwable) {
                                null
                            }
                            if (record != null &&
                                signatureAt(record, 0, 0x06, 0x06)) {
                                val zip64Total = u64(record, 32)
                                val size64 = u64(record, 40)
                                val offset64 = u64(record, 48)
                                // ZipFile's findEND double-check,
                                // mirrored: the ZIP64 record is
                                // used only when every value in it
                                // matches its EOCD field or that
                                // field holds the sentinel; any
                                // mismatch discards the whole
                                // record for the plain EOCD
                                // geometry (anchored on the EOCD
                                // itself), never a wholesale
                                // adoption of the record's values.
                                // A forged tiny record beside a
                                // real millions-entry directory
                                // geometry then counts from the
                                // real geometry its reader will
                                // use, past the cap included.
                                val matches =
                                    (size64 == cdSize.toULong() ||
                                        cdSize == 0xFFFFFFFFL) &&
                                    (offset64 == cdOffset.toULong() ||
                                        cdOffset == 0xFFFFFFFFL) &&
                                    (zip64Total == total.toULong() ||
                                        total == 0xFFFF)
                                if (matches) {
                                    declaredTotal =
                                        if (zip64Total > Long.MAX_VALUE.toULong()) {
                                            Long.MAX_VALUE
                                        } else {
                                            zip64Total.toLong()
                                        }
                                    if (size64 <= Long.MAX_VALUE.toULong() &&
                                        offset64 <= Long.MAX_VALUE.toULong()
                                    ) {
                                        cdSize = size64.toLong()
                                        cdOffset = offset64.toLong()
                                        cdEnd = recordOffset.toLong()
                                    } else {
                                        // Directory geometry past a
                                        // long: no walk can anchor on it.
                                        cdSize = -1L
                                    }
                                }
                            }
                        }
                        if (declaredTotal == null && total != 0xFFFF) {
                            // No record adopted (missing, unreadable
                            // or discarded by the double-check
                            // above): the plain EOCD geometry and
                            // its total stand, as ZipFile reads
                            // them. A sentinel total stays null
                            // here -- the sane-geometry walk below
                            // counts the physical directory
                            // instead.
                            declaredTotal = total.toLong()
                        }
                    }
                    // The declared total holds only until the
                    // physical directory can be walked: past the
                    // cap it refuses as-is (the fast path), under
                    // it the CEN headers actually present are
                    // counted, so a directory declaring few
                    // entries cannot materialize millions in
                    // ZipFile's constructor. The walk anchors
                    // where ZipFile reads the directory: ending
                    // at the ZIP64 end record when there is one,
                    // else at the end record, with the declared
                    // offset as the fallback anchor (a prepended
                    // stub shifts the first). A directory over
                    // the byte cap refuses Damaged before the
                    // geometry branch below, sane or not: ZipFile
                    // allocates the declared directory size in its
                    // constructor before any EOF or signature
                    // failure, over-long geometry included. Under
                    // the cap, a directory that cannot fit the
                    // file leaves the declared total standing
                    // (ZipFile errors on it before allocating that
                    // bounded size), as does one reaching before
                    // the file start. But a walk that cannot run
                    // clean from sane geometry at ZipFile's own
                    // anchor refuses Damaged here: ZipFile would
                    // allocate the whole directory before its
                    // first CEN signature check threw, exactly
                    // the allocation this count refuses first.
                    if (declaredTotal != null &&
                        declaredTotal > MAX_ARCHIVE_ENTRIES
                    ) {
                        declaredTotal
                    } else if (cdSize < 0L ||
                        cdSize > MAX_ZIP_CENTRAL_DIRECTORY_BYTES
                    ) {
                        // The directory's byte size bounds the
                        // allocation ZipFile's constructor is about
                        // to make, whatever the entry count says:
                        // past the cap the archive refuses Damaged
                        // here, before ZipFile opens, on insane
                        // geometry too (a negative size is the
                        // past-a-long sentinel the ZIP64 walk
                        // above leaves, past the cap by far).
                        throw ZipScanRefusal(ArchiveRefusal.Damaged)
                    } else if (cdSize <= 0L || cdSize > length ||
                        cdEnd - cdSize < 0
                    ) {
                        declaredTotal
                    } else {
                        val starts = listOf(cdEnd - cdSize, cdOffset).distinct()
                            .filter { it >= 0 && it <= length - cdSize }
                        var physical: Long? = null
                        for (cdStart in starts) {
                            val walked = physicalCentralDirectoryCount(
                                raf, cdStart, cdSize,
                            )
                            if (walked != null) {
                                physical = walked
                                break
                            }
                        }
                        physical ?: throw ZipScanRefusal(ArchiveRefusal.Damaged)
                    }
                }
            }
        }
    } catch (e: ZipScanRefusal) {
        // The sane-geometry walk failure above (Damaged): a
        // settled refusal, never folded into the null count.
        throw e
    } catch (_: Throwable) {
        null
    }
}

// Opens a ZipFile over file, mapping a refusal the reader's own
// error text names (an encrypted central directory, an unreadable
// compression method -- both refused by the ZipFile constructor
// itself, before any entry is read) to ZipScanRefusal. Any other
// failure reads null: the caller falls back to the streaming scan,
// which refuses a corrupt entry Damaged instead of indexing the
// entries before it. This is
// the one ZipFile-open path both the staged and seekable production
// opens (and the unit tests) go through. Before the constructor
// materializes the whole central directory, the entry count the
// end record settles (declared total as the fast path, the
// physical CEN walk past it -- see
// zipCentralDirectoryEntryCount) is refused past
// MAX_ARCHIVE_ENTRIES (the scans' own cap): a crafted directory
// physically holding millions of entries, whatever its declared
// total says, would otherwise allocate it all before
// TooManyEntries could refuse.
internal fun openZipFileOrRefuse(file: File): ZipFile? {
    val entryCount = zipCentralDirectoryEntryCount(file)
    if (entryCount != null && entryCount > MAX_ARCHIVE_ENTRIES) {
        throw ZipScanRefusal(ArchiveRefusal.TooManyEntries)
    }
    return try {
        ZipFile(file)
    } catch (e: ZipException) {
        zipRefusalForMessage(e.message)?.let { throw ZipScanRefusal(it) }
        null
    } catch (_: Throwable) {
        null
    }
}

private suspend fun openSeekableZip(ctx: Context, uri: Uri): SeekableZip? {
    // The whole open -- the descriptor open, the CEN count and
    // the ZipFile constructor (and seekableZipOf's enumeration) --
    // runs on its own detached async under the cancellable-await
    // pattern (openInputStreamCancellable): every step reads
    // through /proc/self/fd/<fd> in a new open file description,
    // so closing the descriptor on cancellation (the handler this
    // replaced) breaks none of them -- the count and constructor
    // keep parking in the provider past Stop, and the checks
    // after them run only once a parked read returns. Awaiting
    // the detached open settles a cancellation at once instead;
    // the blocked open keeps its thread until the provider
    // answers, and an abandoned open closes its reader on
    // arrival, never handing it to the dead caller. A delivered
    // reader is the caller's to close; a refusal
    // (ZipScanRefusal) or an open failure propagates as the
    // blocking open's did.
    val opened = CoroutineScope(
        currentCoroutineContext() + Dispatchers.IO + NonCancellable,
    ).async {
        openSeekableZipBlocking(ctx, uri)
    }
    try {
        return opened.await()
    } catch (t: CancellationException) {
        opened.invokeOnCompletion { cause ->
            if (cause == null) {
                runCatching { runBlocking { opened.await() }?.close() }
            }
        }
        throw t
    }
}

private fun openSeekableZipBlocking(ctx: Context, uri: Uri): SeekableZip? {
    val pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
    var zip: ZipFile? = null
    try {
        val file = File("/proc/self/fd/${pfd.fd}")
        if (!file.isFile) {
            runCatching { pfd.close() }
            return null
        }
        zip = try {
            openZipFileOrRefuse(file)
        } catch (e: ZipScanRefusal) {
            runCatching { pfd.close() }
            throw e
        }
        if (zip == null) {
            runCatching { pfd.close() }
            return null
        }
        val seekable = seekableZipOf(zip, pfd)
        zip = null
        return seekable
    } catch (t: Throwable) {
        // Any failure leaving the descriptor here (a throw out of
        // the count/constructor past their own mapping, or out of
        // seekableZipOf, which already closed both) closes both
        // on the way out, never leaking either.
        zip?.let { runCatching { it.close() } }
        runCatching { pfd.close() }
        throw t
    }
}

// Runs block over entry's stream from zip with the stream closed
// on cancellation, registering the close before getInputStream is
// even called (the withStreamCloseOnCancel shape): getInputStream
// itself reads the local header through the provider and can park
// there, before any stream exists for a handler on the stream to
// close. The holder is set the moment the stream exists, so a
// cancel during the open closes it as soon as it lands (the use{}
// below still closes it on the way out), and a cancel during
// block's reads breaks them the same way. An IOException the close
// causes is re-checked against the job, so a cancel surfaces as
// CancellationException, never as a read failure.
private suspend fun <T> withEntryStream(
    zip: ZipFile,
    entry: ZipEntry,
    block: suspend (InputStream) -> T,
): T {
    val parent = currentCoroutineContext()[Job]
        ?: return zip.getInputStream(entry).use { block(it) }
    val closer = Job(parent)
    val holder = AtomicReference<InputStream?>(null)
    val handle = closer.invokeOnCompletion { runCatching { holder.get()?.close() } }
    try {
        val stream = zip.getInputStream(entry)
        holder.set(stream)
        // A cancel that landed during getInputStream fired the
        // handler above with an empty holder, so nothing closed
        // this stream: settle it here instead of entering block
        // (the probe's first read is a blocking one) behind the
        // cancellation. Inside the use so the stream still closes.
        return stream.use {
            currentCoroutineContext().ensureActive()
            block(it)
        }
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        handle.dispose()
        closer.cancel()
    }
}

// Up to keepBytes from input, checking cancellation between
// chunks and closing input on cancellation so a read blocked on a
// stalled provider breaks instead of outliving Stop.
internal suspend fun readPrefixBytes(input: InputStream, keepBytes: Int): ByteArray =
    withStreamCloseOnCancel(input) {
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
        buf.toByteArray()
    }

// Reads one entry stream to a tile window: discards the bytes before
// offset (the seekable scan's budgeted read-ahead to a banner end)
// and keeps up to length bytes from there (short at the entry's
// end). Cancellation checks between chunks and the stream closes
// on cancellation, like readPrefixBytes.
internal suspend fun readBannerWindow(
    input: InputStream,
    offset: Int,
    length: Int,
): ByteArray = withStreamCloseOnCancel(input) {
    val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
    var toSkip = offset.toLong()
    while (toSkip > 0) {
        currentCoroutineContext().ensureActive()
        val read = input.read(scratch, 0, minOf(scratch.size.toLong(), toSkip).toInt())
        if (read <= 0) return@withStreamCloseOnCancel ByteArray(0)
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
    buf.toByteArray()
}

// The streaming scan below with input closed on cancellation: a
// read blocked on a stalled provider (the head peek, an entry
// read, or a nextEntry header read) breaks then instead of
// outliving Stop while the caller joins the cancelled scan job.
internal suspend fun scanZipEntries(
    input: InputStream,
    fallbackBase: String = "archive",
    maxEntries: Int = MAX_ARCHIVE_ENTRIES,
    prefixBudgetBytes: Int = MAX_RETAINED_PREFIX_BYTES,
    maxEntryBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
    maxTotalBytes: Long = MAX_ARCHIVE_TOTAL_BYTES,
    tileBudget: TileCaptureBudget = TileCaptureBudget(proxy = false),
    onStreamingHead: ((name: String, head: ByteArray, size: Long, index: Int) -> NdsVerdict)? = null,
): List<ArchiveEntryInfo> = withStreamCloseOnCancel(input) {
    scanZipEntriesUnwrapped(
        input, fallbackBase, maxEntries, prefixBudgetBytes, maxEntryBytes,
        maxTotalBytes, tileBudget, onStreamingHead,
    )
}

// Single pass over a zip stream building the entry index. Every entry is
// read through (ZipInputStream must decompress-skip skipped entries
// anyway) so sizes are counted, not taken from local headers. Entry
// names go through sanitizeArchiveEntryName (the native reader's
// policy, fallbackBase its fallback), the index refuses past
// maxEntries entries seen (directories included, as the native core
// counts every header), past maxEntryBytes counted for one entry
// (EntryTooLarge: the drain aborts there instead of inflating a
// bomb entry to its end just to count it), and past maxTotalBytes
// decompressed across the whole scan -- directory payloads drained
// included -- the aggregate twin of the per-entry cap, so a bomb of
// many under-cap entries cannot inflate unbounded at pick time
// (EntryTooLarge likewise), and retained prefixes
// stop once the aggregate
// prefixBudgetBytes is spent (entries kept, prefix null then). A
// corrupt entry refuses the whole archive Damaged (or the refusal
// its error text names) instead of returning the entries gathered
// so far as a complete index -- entries after a corrupt one would
// vanish silently -- matching the native reader's whole-archive
// CORRUPT refusal; an encrypted
// entry or one whose compression method this reader cannot read
// likewise refuse the whole archive (ZipScanRefusal). This is the
// fallback for providers whose
// descriptor cannot seek; scanZipArchive prefers the central
// directory. Suspends so a pick-time scan of a pipe-hosted zip stays
// cancellable between chunks, and closes the stream on
// cancellation (see the wrapper above) so a read stalled on the
// provider breaks at once: abandoning the pick must not keep
// inflating the whole archive to its end. CancellationException
// propagates (never folded into a refusal). The stream must open
// with a zip signature (a local header, or the end record of an
// empty archive): ZipInputStream stops at the first non-local
// signature, so corruption at position 0 -- a text file renamed
// .zip -- would otherwise scan as a valid empty index; it
// refuses Unsupported instead, as the identical bytes get named
// .tar. onStreamingHead, when given, is asked once per entry
// whose retained prefix the budget kept none of, with the head
// bytes this read-through already inflated: a settled verdict
// stamps the entry (settleTried) so the pick-time settle reads
// it instead of re-reading the stream from its start per entry,
// and any classified head stamps headTried for the same reason
// when it settles nothing.
private suspend fun scanZipEntriesUnwrapped(
    input: InputStream,
    fallbackBase: String = "archive",
    maxEntries: Int = MAX_ARCHIVE_ENTRIES,
    prefixBudgetBytes: Int = MAX_RETAINED_PREFIX_BYTES,
    maxEntryBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
    maxTotalBytes: Long = MAX_ARCHIVE_TOTAL_BYTES,
    tileBudget: TileCaptureBudget = TileCaptureBudget(proxy = false),
    onStreamingHead: ((name: String, head: ByteArray, size: Long, index: Int) -> NdsVerdict)? = null,
): List<ArchiveEntryInfo> {
    val out = mutableListOf<ArchiveEntryInfo>()
    var retainedPrefixBytes = 0
    var headersSeen = 0
    var totalDecompressed = 0L
    try {
        // The position-0 signature peek (see the doc above): the
        // first four bytes decide empty-archive-vs-corrupt-stream
        // before ZipInputStream can report either as alone.
        val head = ByteArray(4)
        var headLen = 0
        while (headLen < head.size) {
            currentCoroutineContext().ensureActive()
            val read = input.read(head, headLen, head.size - headLen)
            if (read <= 0) break
            headLen += read
        }
        val opensZip = headLen == 4 &&
            head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            ((head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) ||
                (head[2] == 0x05.toByte() && head[3] == 0x06.toByte()))
        if (!opensZip) {
            throw ZipScanRefusal(ArchiveRefusal.Unsupported)
        }
        val pushed = PushbackInputStream(input, headLen)
        pushed.unread(head, 0, headLen)
        // Closed explicitly below rather than use{}: on every
        // early exit (a cap refusal, a corrupt entry) closing the
        // ZipInputStream would inflate the current entry's unread
        // remainder to its end on close -- past every cap and
        // cancellation check above -- so an abort closes the
        // underlying stream first (the closeEntry drain then reads
        // a closed stream and fails fast instead of inflating)
        // and still closes the zin under runCatching, so its
        // inflater ends here rather than at GC finalization; only
        // a scan that read to the end-of-central-directory closes
        // the zin itself.
        val zin = ZipInputStream(pushed)
        var completed = false
        try {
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
                    // Past the retained budget no prefix is kept,
                    // but this pass reads the entry through anyway:
                    // capture its head transiently for the
                    // classifier (see onStreamingHead), charged to
                    // nothing retained -- it drops with the entry.
                    val transient = if (prefix == null && keepBytes > 0 &&
                        onStreamingHead != null
                    ) {
                        ByteArrayOutputStream()
                    } else {
                        null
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
                    // Charge the prefix bytes just inflated to the
                    // scan total before reading the rest (the
                    // subtraction form cannot overflow: the total
                    // never passes the budget, we throw first).
                    if (size > maxTotalBytes - totalDecompressed) {
                        throw ZipScanRefusal(ArchiveRefusal.EntryTooLarge)
                    }
                    totalDecompressed += size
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
                        if (transient != null && transient.size() < keepBytes) {
                            val take = minOf(
                                read.toLong(),
                                (keepBytes - transient.size()).toLong(),
                            ).toInt()
                            transient.write(scratch, 0, take)
                        }
                        size += read
                        if (size > maxEntryBytes) {
                            throw ZipScanRefusal(ArchiveRefusal.EntryTooLarge)
                        }
                        if (read.toLong() > maxTotalBytes - totalDecompressed) {
                            throw ZipScanRefusal(ArchiveRefusal.EntryTooLarge)
                        }
                        totalDecompressed += read
                    }
                    val banner = windowBytes?.toByteArray()?.takeIf { it.isNotEmpty() }
                    if (banner != null) retainedPrefixBytes += banner.size
                    // The transient head settles this entry in
                    // this pass when the classifier can (see
                    // onStreamingHead): stamped settleTried so no
                    // later settle re-reads the stream for it,
                    // and headTried whenever a head was classified
                    // at all, settled or not, so an Unknown head
                    // is never re-read as a bounded-head extract.
                    val headVerdict = if (transient != null && onStreamingHead != null) {
                        onStreamingHead(name, transient.toByteArray(), size, out.size)
                    } else {
                        NdsVerdict.Unknown
                    }
                    out.add(
                        ArchiveEntryInfo(
                            name, size, out.size, prefix, banner,
                            verdict = headVerdict,
                            kind = ArchiveKind.Zip,
                            settleTried = headVerdict != NdsVerdict.Unknown,
                            headTried = transient != null,
                            rawName = entry.name,
                        ),
                    )
                } else {
                    // A directory's payload (a trailing-slash entry
                    // carrying data) is drained under the same
                    // per-entry cap and cancellation checks as any
                    // skipped entry, never closeEntry()'s uncapped
                    // inflate-skip: a crafted directory entry with a
                    // huge deflated payload must not burn CPU past
                    // Stop or the cap the entry cap exists to hold.
                    // The drain is also charged to the scan total,
                    // capped by what remains of it, so directory
                    // payloads cannot inflate past the aggregate
                    // budget the file entries are held to either.
                    val drained = zin.discardCancellable(
                        minOf(maxEntryBytes, maxTotalBytes - totalDecompressed),
                    )
                    totalDecompressed += drained
                }
                zin.closeEntry()
                entry = zin.nextEntry
            }
            completed = true
        } finally {
            if (completed) {
                zin.close()
            } else {
                runCatching { pushed.close() }
                runCatching { zin.close() }
            }
        }
    } catch (e: ZipCopyLimitExceeded) {
        // The directory drain past the per-entry cap: the archive
        // refuses, never a partial index read past the cap.
        throw ZipScanRefusal(e.settledRefusal ?: ArchiveRefusal.EntryTooLarge)
    } catch (e: ZipScanRefusal) {
        throw e
    } catch (e: ZipException) {
        // Corrupt entry or stream: refuse the whole archive
        // instead of returning the gathered prefix as a complete
        // index (entries past the corruption would vanish
        // silently). The refusals the error text names stay
        // themselves; every other corruption is Damaged, as the
        // native reader's CORRUPT is.
        throw ZipScanRefusal(zipRefusalForMessage(e.message) ?: ArchiveRefusal.Damaged)
    } catch (e: CancellationException) {
        throw e
    }
    // Any other failure (a provider stream dying mid-scan)
    // propagates as itself: Archives maps it to Unreadable there,
    // never to a silent partial index here.
    return out
}

// The streaming extract below with input closed on cancellation:
// a read blocked on a stalled provider (a header read or a
// skipped-entry drain) breaks then instead of outliving Stop.
internal suspend fun extractZipEntry(
    input: InputStream,
    entryIndex: Int,
    out: OutputStream,
    limitBytes: Long = Long.MAX_VALUE,
    maxBytes: Long = Long.MAX_VALUE,
    maxEntryBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
    expectedName: String? = null,
    expectedRawName: String? = null,
    fallbackBase: String = "archive",
    maxEntries: Int = MAX_ARCHIVE_ENTRIES,
    maxTotalBytes: Long = MAX_ARCHIVE_TOTAL_BYTES,
): Long = withStreamCloseOnCancel(input) {
    extractZipEntryUnwrapped(
        input, entryIndex, out, limitBytes, maxBytes, maxEntryBytes,
        expectedName, expectedRawName, fallbackBase, maxEntries, maxTotalBytes,
    )
}

// Copies the uncompressed bytes of the non-directory entry at
// entryIndex (scan order, counting the same entries scanZipEntries
// counted) to out, stopping with ZipCopyLimitExceeded past
// limitBytes (the entry's known size and the per-entry cap, see
// extractZipEntryToTemp) and copying at most maxBytes of them when
// the caller only needs a bounded head (the default copies the
// whole entry). Entries skipped on the way to the target are
// discarded under maxEntryBytes (the per-entry cap by default)
// and charged in aggregate under maxTotalBytes (the scan's total
// by default): a skipped entry past either stops the same way,
// EntryTooLarge, even
// when the archive changed since the capped scan counted it smaller.
// Every header -- directories included, as the scans count them --
// counts against maxEntries the same way, and cancellation is
// checked per entry as well as per chunk, so a target behind
// unbounded directory headers cannot spin nextEntry past Stop.
// Returns the bytes copied, or -1 when the zip has no entry there
// or (when expectedName is given) the entry at entryIndex is not
// the scanned one: identity is the index, not the name -- two
// entries under one name extract each their own bytes -- but the
// name check is what catches a scan indexed in central-directory
// order extracting through this local-header order (or the
// reverse) when the two orders disagree, which would otherwise
// copy the wrong entry out under the requested one's name (a
// bounded head would accept any entry at least maxBytes long).
// expectedRawName, when given, is that check's stronger form: the
// entry's own unsanitised name, so two entries under different
// directories sharing one leaf (a/game.nds, b/game.nds) cannot
// pass under the scanned one's sanitised name when the orders
// disagree and their sizes match.
// Fallback for providers whose descriptor cannot seek.
private suspend fun extractZipEntryUnwrapped(
    input: InputStream,
    entryIndex: Int,
    out: OutputStream,
    limitBytes: Long = Long.MAX_VALUE,
    maxBytes: Long = Long.MAX_VALUE,
    maxEntryBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
    expectedName: String? = null,
    expectedRawName: String? = null,
    fallbackBase: String = "archive",
    maxEntries: Int = MAX_ARCHIVE_ENTRIES,
    maxTotalBytes: Long = MAX_ARCHIVE_TOTAL_BYTES,
): Long {
    // Closed explicitly rather than use{} (see the scan's twin):
    // every early exit here -- the wrong-entry refusal, a bounded
    // head stopped short, a copy limit -- would otherwise drain
    // the current entry's unread remainder through the inflater
    // on close, uncapped. An abort closes the underlying stream
    // first (the closeEntry drain then reads a closed stream and
    // fails fast instead of inflating) and still closes the zin
    // under runCatching, so its inflater ends here rather than
    // at GC finalization; only a copy that read its entry to the
    // end (or the loop that reached the end entry) closes the
    // zin itself.
    val zin = ZipInputStream(input)
    var completed = false
    try {
        var index = 0
        var headersSeen = 0
        // Aggregate decompressed bytes discarded on the run up to
        // the target, charged like the scan charges them
        // (MAX_ARCHIVE_TOTAL_BYTES): the per-entry cap alone would
        // let ~10000 under-cap skipped entries inflate unbounded
        // before the target byte is reached.
        var skippedTotal = 0L
        var entry = zin.nextEntry
        while (entry != null) {
            currentCoroutineContext().ensureActive()
            headersSeen += 1
            if (headersSeen > maxEntries) {
                throw ZipCopyLimitExceeded(ArchiveRefusal.TooManyEntries)
            }
            if (!entry.isDirectory) {
                if (index == entryIndex) {
                    if (expectedRawName != null && entry.name != expectedRawName) {
                        return -1L
                    }
                    if (expectedName != null &&
                        sanitizeArchiveEntryName(entry.name, fallbackBase) != expectedName
                    ) {
                        return -1L
                    }
                    val copied = zin.copyToCancellable(out, limitBytes, maxBytes)
                    // A whole copy read the entry to its end; a
                    // bounded head stopped short of it (see above).
                    completed = maxBytes == Long.MAX_VALUE
                    return copied
                }
                index += 1
            }
            // Read through the skipped entry instead of
            // closeEntry(): closeEntry/nextEntry inflate-skip it
            // in one blocking call with no cancellation point, so
            // a target behind gigabytes of earlier entries would
            // keep inflating for minutes after a cancel. The
            // discard loop checks between chunks, like the copy
            // loop for the target entry itself. (nextEntry closes
            // the current entry itself.) Directories take the same
            // capped drain: their payload inflates on nextEntry
            // just the same, uncapped, without it. The drain is
            // bounded by what remains of the aggregate skipped
            // budget as well as the per-entry cap, and charged to
            // it, so skipped entries cannot inflate past the
            // total the scan held the archive to. At zero
            // remaining the drain still runs with limit 0: it
            // throws only on a nonzero chunk, so a zero-payload
            // skipped entry at the exact budget passes here as it
            // does in the scan (which charges after reading).
            val remainingSkipped =
                (maxTotalBytes - skippedTotal).coerceAtLeast(0L)
            skippedTotal += zin.discardCancellable(
                minOf(maxEntryBytes, remainingSkipped),
            )
            entry = zin.nextEntry
        }
        completed = true
    } finally {
        if (completed) {
            zin.close()
        } else {
            runCatching { input.close() }
            runCatching { zin.close() }
        }
    }
    return -1L
}

// A bounded zip copy stopped past its limit, before the chunk that
// crossed it was written -- the zip twin of the native reader
// stopping at its declared size / size cap. The caller picks the
// refusal (see zipCopyLimitRefusal), except where settledRefusal
// already carries it: a skipped entry discarded past the per-entry
// cap is EntryTooLarge whatever the target entry's known size is.
internal class ZipCopyLimitExceeded(
    val settledRefusal: ArchiveRefusal? = null,
) : Exception("zip entry exceeds its size limit")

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
// chunks and closing input on cancellation so a chunk read blocked
// on a stalled provider breaks instead of outliving Stop: a
// multi-gigabyte entry inflates for minutes, and a plain
// copyTo would keep it going (wake lock held, notification up) long
// after the user cancelled. Stops with ZipCopyLimitExceeded before
// writing a chunk that would take the total past limitBytes.
// At most maxBytes are copied when the caller only needs a bounded
// head (a bounded head stops there instead of inflating the
// entry's rest, and is no refusal). Returns the bytes copied.
// CancellationException propagates; the
// caller deletes the partial output.
internal suspend fun InputStream.copyToCancellable(
    out: OutputStream,
    limitBytes: Long = Long.MAX_VALUE,
    maxBytes: Long = Long.MAX_VALUE,
): Long = withStreamCloseOnCancel(this) {
    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
    var copied = 0L
    var remaining = maxBytes
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = if (remaining == Long.MAX_VALUE) {
            read(buf)
        } else {
            if (remaining <= 0L) break
            read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
        }
        if (read <= 0) break
        if (copied + read > limitBytes) throw ZipCopyLimitExceeded()
        out.write(buf, 0, read)
        copied += read
        if (remaining != Long.MAX_VALUE) remaining -= read
    }
    copied
}

// Reads the rest of this stream to its end (the current zip entry)
// without writing it, checking for cancellation between chunks and
// closing this stream on cancellation --
// the skip half of extractZipEntry, with the same bounds on cancel
// latency as copyToCancellable. Counts what it discards and stops
// with ZipCopyLimitExceeded(EntryTooLarge) before a chunk that
// would take the total past limitBytes (the per-entry cap by
// default), so a skipped entry is never inflated unbounded on the
// strength of an earlier scan's count. Returns the bytes discarded
// (the scan charges them to its aggregate budget).
internal suspend fun InputStream.discardCancellable(
    limitBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
): Long = withStreamCloseOnCancel(this) {
    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
    var discarded = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = read(buf)
        if (read <= 0) break
        if (discarded + read > limitBytes) {
            throw ZipCopyLimitExceeded(ArchiveRefusal.EntryTooLarge)
        }
        discarded += read
    }
    discarded
}

// The entry index over an open ZipFile's central directory: sizes
// come from the directory, only the retained prefixes are inflated.
// An encrypted entry refuses the whole archive from here: a
// prefix read that surfaces encryption refuses it below, and a
// no-prefix entry is probe-read one byte for the same reason (an
// entry already refused at ZipFile open -- the CEN-flagged shape
// -- never reaches this scan on current readers, but what a
// scan indexes must not depend on whether the entry's name
// happened to ask for a prefix). A prefix or probe failure that
// is not encryption keeps the entry -- its central-directory
// size stands, the prefix is dropped, and extraction fails that
// one entry later -- instead of discarding a good index for one
// bad entry's first byte. Names
// are sanitised as in the streaming scan, every entry seen
// (directories included) counts against maxEntries and past it
// refuses TooManyEntries, an entry whose declared size is past
// maxEntryBytes refuses EntryTooLarge, and retained prefixes stop
// once prefixBudgetBytes is spent. Suspends so the scan stays
// cancellable per entry; its entry reads close their stream on
// cancellation (see readPrefixBytes), so a stalled entry read
// breaks instead of outliving Stop.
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
            if (keepBytes > 0 && retainedPrefixBytes + keepBytes <= prefixBudgetBytes) {
                // The scan's first retained-prefix read on a proxy
                // fd is its latency measure: past the limit, one
                // round trip costs that much and a banner capture
                // needs dozens, so no capture in this scan is cheap
                // enough to buy.
                val started = System.nanoTime()
                withEntryStream(zip, entry) { readPrefixBytes(it, keepBytes) }
                    .also { retainedPrefixBytes += it.size }
                    .also {
                        if (tileBudget.proxy && !measuredFirstRead) {
                            measuredFirstRead = true
                            val ms = (System.nanoTime() - started) / 1_000_000L
                            if (ms > TILE_FIRST_READ_LIMIT_MS) tileBudget.refuseAll()
                        }
                    }
            } else if (entry.size > 0) {
                // No retained prefix (nothing asked for, or the
                // budget is spent): probe the first byte anyway,
                // so an encrypted entry a reader lists past open
                // refuses the scan here (the prefix branch's
                // encryption catch below decides it) instead of
                // indexing as ordinary and surfacing only at job
                // extract time. Any other probe failure keeps the
                // entry prefix-less, exactly as a failed prefix
                // read does. A zero-size entry carries nothing to
                // probe.
                withEntryStream(zip, entry) { it.read() }
                null
            } else {
                null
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
                    withEntryStream(zip, entry) { stream ->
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
        out += ArchiveEntryInfo(
            name, entry.size, index, prefix, banner, kind = ArchiveKind.Zip,
            rawName = entry.name,
        )
    }
    return out
}

// The entry index over an open ZipFile, or null when the scan could
// not be read that way (the caller falls back to the streaming
// scan, which refuses a corrupt entry Damaged). A
// refusal the reader's own error text names (encrypted, unreadable
// compression method) throws ZipScanRefusal instead, here as in the
// streaming scan, so neither path reads a refused archive as merely
// short; CancellationException propagates.
internal suspend fun scanSeekableZip(
    zip: ZipFile,
    fallbackBase: String,
    tileBudget: TileCaptureBudget = TileCaptureBudget(proxy = false),
): List<ArchiveEntryInfo>? {
    return try {
        scanSeekableZipEntries(zip, fallbackBase, tileBudget = tileBudget)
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
}

// The entry index over a SAF-readable zip uri, as the one zip scan
// Archives delegates to. Throws IOException when the uri cannot be
// opened at all -- an unreadable zip is a refused scan
// (ArchiveRefusal.Unreadable), not an empty one, and the caller
// reports it as such instead of telling the user the archive holds
// nothing. A seekable descriptor is read through its central
// directory (scanSeekableZipEntries); anything else falls back to
// the streaming scan, which refuses a corrupt entry Damaged rather
// than indexing the entries before it. Suspends so both paths stay cancellable (per entry on the
// seekable path, per chunk on the streaming fallback);
// CancellationException propagates instead of reading as an
// empty/corrupt archive. A ZipFile open that refuses by its own
// error text (encrypted central directory, unreadable compression
// method) throws ZipScanRefusal instead of falling back to
// re-streaming the whole archive to rediscover it.
//
// session, when holding a staged copy for this uri (the
// pipe-backed case, Archives' sourceFor decision), seats the scan
// on that copy -- ZipFile over the staged file, streaming from it
// when its central directory cannot be opened, as a corrupt
// seekable provider zip falls back. The provider uri is not opened.
//
// A ZipFile opened here is held by the session
// (StagedArchiveSession's seekable-zip cache) for the pick's
// extracts: one central-directory parse serves the scan and every
// entry extraction, and extracts index the very enumeration the
// scan indexed. When the seekable scan cannot be read and the
// scan falls back to streaming (local-header order), the held
// reader is evicted instead (and the uri recorded streaming-only,
// so extracts consult that record instead of re-opening it), so
// extracts stream in the scan's order rather than indexing the
// directory order.
internal suspend fun scanZipArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
): ArchiveScan {
    val fallbackBase = archiveGroupedBaseName(archiveName ?: "archive")
    // Past the retained-prefix budget the streaming scan still
    // reads every entry through: classify its transient head in
    // that one pass (see scanZipEntries onStreamingHead) instead
    // of the pick-time settle re-reading the stream from its
    // start per entry. The seekable scan reads heads by random
    // access, so its per-entry settle stays cheap and unasked.
    // A settled head's tile is built here, while the head bytes
    // are in hand, and carried on the entry below: the head is
    // transient (no prefix retained), so a tile rebuilt later
    // from entry.prefix would read Placeholder forever.
    val headTiles = mutableMapOf<Int, ArchiveEntryTile>()
    val streamingHead: (String, ByteArray, Long, Int) -> NdsVerdict =
        { name, head, size, index ->
            val verdict = classifyArchiveEntryHead(
                ctx, name, head, size, ArchiveKind.Zip, index,
            )
            if (verdict != NdsVerdict.Unknown) {
                val tileEntry = ArchiveEntryInfo(
                    name, size, index, prefix = head, kind = ArchiveKind.Zip,
                )
                headTiles[index] = buildArchiveEntryTile(ctx, tileEntry, verdict)
            }
            verdict
        }
    fun withHeadTiles(entries: List<ArchiveEntryInfo>): List<ArchiveEntryInfo> {
        if (headTiles.isEmpty()) return entries
        return entries.map { entry ->
            val tile = headTiles[entry.index] ?: entry.tile
            if (tile === entry.tile) {
                entry
            } else {
                ArchiveEntryInfo(
                    entry.name, entry.size, entry.index, entry.prefix,
                    entry.banner, tile, entry.verdict, entry.kind,
                    entry.settleTried, entry.settleRefused, entry.headTried,
                    entry.rawName,
                )
            }
        }
    }
    val stagedFile = session.stagedFileFor(uri)
    if (stagedFile != null) {
        val seekable = sessionSeekableZip(session, uri) {
            openZipFileOrRefuse(stagedFile)?.let { raw -> seekableZipOf(raw, null) }
        }
        if (seekable != null) {
            val scanned = scanSeekableZip(
                seekable.zipFile, fallbackBase,
                tileBudget = TileCaptureBudget(proxy = seekable.proxy),
            )
            if (scanned != null) {
                session.recordZipEntryRawNames(uri, scanned)
                return ArchiveScan.Entries(scanned)
            }
            session.evictSeekableZip(uri)
        }
        val entries = try {
            withHeadTiles(
                stagedFile.inputStream().use {
                    scanZipEntries(it, fallbackBase, onStreamingHead = streamingHead)
                },
            )
        } catch (e: ZipScanRefusal) {
            return ArchiveScan.Refused(e.refusal)
        }
        session.recordZipEntryRawNames(uri, entries)
        return ArchiveScan.Entries(entries)
    }
    val seekable = sessionSeekableZip(session, uri) { openSeekableZip(ctx, uri) }
    if (seekable != null) {
        val scanned = scanSeekableZip(
            seekable.zipFile, fallbackBase,
            tileBudget = TileCaptureBudget(proxy = seekable.proxy),
        )
        if (scanned != null) {
            session.recordZipEntryRawNames(uri, scanned)
            return ArchiveScan.Entries(scanned)
        }
        session.evictSeekableZip(uri)
    }
    currentCoroutineContext().ensureActive()
    // Cancellable open (openInputStreamCancellable): the
    // close-on-cancel handler scanZipEntries installs covers only
    // the reads, so a cancel during a blocked provider open would
    // otherwise land only once the open returned.
    val input = openInputStreamCancellable(ctx, uri)
        ?: throw IOException("could not open zip: $uri")
    val entries = try {
        withHeadTiles(
            input.use {
                scanZipEntries(it, fallbackBase, onStreamingHead = streamingHead)
            },
        )
    } catch (e: ZipScanRefusal) {
        return ArchiveScan.Refused(e.refusal)
    }
    session.recordZipEntryRawNames(uri, entries)
    return ArchiveScan.Entries(entries)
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
// space the scan charged. At most maxBytes are copied when the
// caller only needs a bounded head: a copy stopped at maxBytes
// short of a larger known size is the head it asked for, not
// Damaged. A missing index refuses Unreadable,
// as does any other read failure zipExtractRefusal does not
// name a refusal for (a ZipException is Damaged, a full volume
// NotEnoughSpace -- see that helper). The caller's own cancellation
// propagates; deciding what happens to any partial output is
// the caller's (extractZipEntryToTemp deletes its temp). The
// stream half of the seekable branch there, split out so the
// limit-vs-Damaged split is unit testable over a plain ZipFile.
// entries, when given (the session-held enumeration the scan
// indexed), selects the entry by index directly instead of
// re-walking the directory; expectedName, when given, is the
// scanned (sanitised) name the index was counted under, verified
// against the selected entry -- the check that refuses instead
// of copying the wrong entry when this directory order and the
// scan's local-header order disagree. expectedRawName, when
// given, is that check's stronger form (the entry's own
// unsanitised name): same-leaf entries under different
// directories cannot pass it under the scanned one's name.
internal suspend fun extractSeekableZipEntry(
    zip: ZipFile,
    entryIndex: Int,
    entrySize: Long,
    out: OutputStream,
    maxBytes: Long = Long.MAX_VALUE,
    entries: List<ZipEntry>? = null,
    expectedName: String? = null,
    fallbackBase: String = "archive",
    expectedRawName: String? = null,
): SeekableZipExtract {
    var entry: ZipEntry? = entries?.getOrNull(entryIndex)
    if (entries == null) {
        // Walk the enumeration counting non-directory entries up to
        // entryIndex instead of materializing the whole central
        // directory into a list per item.
        var seen = 0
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
    }
    if (entry == null) {
        return SeekableZipExtract.Refused(ArchiveRefusal.Unreadable)
    }
    if (expectedRawName != null && entry.name != expectedRawName) {
        return SeekableZipExtract.Refused(ArchiveRefusal.Unreadable)
    }
    if (expectedName != null &&
        sanitizeArchiveEntryName(entry.name, fallbackBase) != expectedName
    ) {
        return SeekableZipExtract.Refused(ArchiveRefusal.Unreadable)
    }
    val knownSize = if (entrySize >= 0) entrySize else entry.size
    return try {
        val copied = withEntryStream(zip, entry) {
            it.copyToCancellable(out, zipExtractLimit(knownSize), maxBytes)
        }
        // A bounded head stopped at maxBytes short of the known
        // size is the head asked for, not short data.
        val headStopped = maxBytes < knownSize && copied == maxBytes
        if (knownSize >= 0 && copied != knownSize && !headStopped) {
            SeekableZipExtract.Refused(ArchiveRefusal.Damaged)
        } else {
            SeekableZipExtract.Copied(copied)
        }
    } catch (t: ZipCopyLimitExceeded) {
        SeekableZipExtract.Refused(t.settledRefusal ?: zipCopyLimitRefusal(knownSize))
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        SeekableZipExtract.Refused(zipExtractRefusal(t))
    }
}

// Extracts the entry at entryIndex to a fresh temp file under tmpRoot
// (the shared cia3ds-archive-tmp cache dir by default), at most
// maxBytes of it when the caller only needs a bounded head (the
// default extracts the whole entry). The temp file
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
// ArchiveExtract.Refused (zipExtractRefusal's refusal for the
// failure -- Damaged for corruption, NotEnoughSpace for a full
// volume) when the entry is missing
// or the zip cannot be read; no temp file is left behind then. A
// seekable descriptor extracts just this entry (random access by
// enumeration index); a pipe-backed provider falls back to the
// streaming skip. Cancelling the caller aborts the copy between
// chunks, deletes the partial temp and propagates.
//
// session, when holding a staged copy for this uri (the
// pipe-backed case, Archives' sourceFor decision), seats the
// extract on that copy -- ZipFile over the staged file, streaming
// from it when its central directory cannot be opened, as a
// corrupt seekable provider zip falls back -- without opening the
// provider uri. The ZipFile is the session's held reader (opened
// by the scan or here, closed with the session), so a batch
// extraction parses the central directory once per pick, not
// once per entry; the entry name is verified against the scanned
// name on both paths -- the sanitised name given, and the raw
// name the scan recorded in the session at this index where it
// has one (see extractSeekableZipEntry / extractZipEntry) --
// refusing Unreadable when the order this
// extract walks is not the order the scan indexed. A ZipFile open
// that refuses by its own error text (encrypted central
// directory, unreadable compression method, declared entries
// past the cap) refuses the extract with that refusal instead of
// falling back to re-streaming the archive.
internal suspend fun extractZipEntryToTemp(
    ctx: Context,
    zipUri: Uri,
    entryIndex: Int,
    entryName: String,
    entrySize: Long = -1L,
    tmpRoot: File = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME),
    session: StagedArchiveSession,
    maxBytes: Long = Long.MAX_VALUE,
    archiveName: String? = null,
    entryRawName: String? = null,
): ArchiveExtract {
    val fallbackBase = archiveGroupedBaseName(archiveName ?: "archive")
    // The temp volume checked before a byte is written (see
    // archiveExtractSpaceRefusal): a whole-entry extract that
    // cannot fit refuses NotEnoughSpace here instead of filling
    // the cache volume mid-extract.
    archiveExtractSpaceRefusal(tmpRoot, entrySize, maxBytes)?.let { reason ->
        return ArchiveExtract.Refused(reason)
    }
    val tmp = archiveEntryTempFile(tmpRoot, entryName)
    // Registered before the copy starts, not after it lands: the
    // copy can run for minutes, and a sweep on another tab spares
    // only tracked temps -- registering on return left the whole
    // in-flight extraction deletable under its writer.
    session.trackTempFile(tmp)
    // The scanned entry's own name at this index: the raw name
    // the caller scanned the entry under (entryRawName, carried
    // on the entry through every rebuild and job hand-off),
    // else the one its scan recorded in this session (see
    // StagedArchiveSession.recordZipEntryRawNames). Both extract
    // paths verify against it, so a fresh-session extract in
    // directory order under a streaming-order scan -- a pack
    // retry's fresh session, a re-run's recreated one, neither of
    // which scanned through this session -- refuses a same-leaf
    // neighbour instead of copying its bytes. Null only when
    // neither the caller nor this session carries the identity
    // (direct callers): the sanitised-name guard alone then
    // applies.
    val expectedRawName = entryRawName ?: session.zipEntryRawName(zipUri, entryIndex)
    // null = no seekable path, fall back to streaming below.
    var found: Boolean? = null
    var refusal = ArchiveRefusal.Unreadable
    // The seekable copy over an open ZipFile (provider descriptor or
    // staged copy): true when the entry copied, false when the copy
    // refused (refusal set). The caller deletes the temp on false.
    suspend fun copyFromZip(seekable: SeekableZip): Boolean {
        tmpRoot.mkdirs()
        return tmp.outputStream().use { os ->
            when (val result = extractSeekableZipEntry(
                seekable.zipFile, entryIndex, entrySize, os, maxBytes,
                seekable.entries, entryName, fallbackBase, expectedRawName,
            )) {
                is SeekableZipExtract.Copied -> true
                is SeekableZipExtract.Refused -> {
                    refusal = result.reason
                    false
                }
            }
        }
    }
    val stagedFile = session.stagedFileFor(zipUri)
    // The seekable copy, when one can be opened: the session's held
    // reader reused as-is, else a fresh ZipFile held for the rest
    // of the pick. A successful copy leaves it held; the session
    // closes it. No reader (null) falls back to streaming below.
    val seekable = try {
        if (stagedFile != null) {
            sessionSeekableZip(session, zipUri) {
                openZipFileOrRefuse(stagedFile)?.let { raw -> seekableZipOf(raw, null) }
            }
        } else {
            sessionSeekableZip(session, zipUri) { openSeekableZip(ctx, zipUri) }
        }
    } catch (e: ZipScanRefusal) {
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(e.refusal)
    } catch (t: CancellationException) {
        session.dropTempFile(tmp)
        throw t
    } catch (t: Throwable) {
        // Opening/enumerating the seekable reader failed past
        // openZipFileOrRefuse's own mapping (seekableZipOf's
        // directory enumeration): an unclassified raw failure
        // here would escape past the temp delete and the
        // refusal mapping every other extract failure takes.
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(zipExtractRefusal(t))
    }
    if (seekable != null) {
        found = try {
            copyFromZip(seekable)
        } catch (t: CancellationException) {
            session.dropTempFile(tmp)
            throw t
        } catch (t: Throwable) {
            refusal = zipExtractRefusal(t)
            session.dropTempFile(tmp)
            false
        }
    }
    if (found == null) {
        found = try {
            tmpRoot.mkdirs()
            // Checked before the provider open, as in scanZipArchive:
            // a job cancelled while the seekable attempt above
            // settled (a streaming-only record, a closed session's
            // refused cache) must not go on to open the uri behind
            // the cancellation.
            currentCoroutineContext().ensureActive()
            // The provider open is cancellable (openInputStream-
            // Cancellable): the close-on-cancel handler
            // extractZipEntry installs covers only the reads, so a
            // cancel during a blocked provider open would otherwise
            // land only once the open returned.
            val copied = (stagedFile?.inputStream()
                ?: openInputStreamCancellable(ctx, zipUri))?.use { input ->
                tmp.outputStream().use { os ->
                    extractZipEntry(
                        input, entryIndex, os, zipExtractLimit(entrySize), maxBytes,
                        expectedName = entryName, expectedRawName = expectedRawName,
                        fallbackBase = fallbackBase,
                    )
                }
            } ?: -1L
            if (copied < 0) {
                false
            } else if (entrySize >= 0 && copied != entrySize &&
                !(maxBytes < entrySize && copied == maxBytes)
            ) {
                // A bounded head stopped at maxBytes short of the
                // known size is the head asked for, not Damaged.
                refusal = ArchiveRefusal.Damaged
                false
            } else {
                true
            }
        } catch (t: ZipCopyLimitExceeded) {
            refusal = t.settledRefusal ?: zipCopyLimitRefusal(entrySize)
            session.dropTempFile(tmp)
            false
        } catch (t: CancellationException) {
            session.dropTempFile(tmp)
            throw t
        } catch (t: Throwable) {
            refusal = zipExtractRefusal(t)
            session.dropTempFile(tmp)
            false
        }
    }
    if (found != true) {
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(refusal)
    }
    return ArchiveExtract.Extracted(tmp)
}
