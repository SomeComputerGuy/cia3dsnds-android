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
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

internal class ZipScanRefusal(val refusal: ArchiveRefusal) : Exception(refusal.name)

internal fun zipRefusalForMessage(message: String?): ArchiveRefusal? {
    val text = message?.lowercase() ?: return null
    return when {
        "encrypt" in text -> ArchiveRefusal.Encrypted
        "compression" in text || "method" in text -> ArchiveRefusal.Unsupported
        else -> null
    }
}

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

internal class SeekableZip(
    val zipFile: ZipFile,
    private val pfd: ParcelFileDescriptor?,
    val entries: List<ZipEntry>,
    val proxy: Boolean,
) : Closeable {

    override fun close() {
        runCatching { zipFile.close() }
        pfd?.let { runCatching { it.close() } }
    }
}

internal fun nonDirectoryZipEntries(zip: ZipFile): List<ZipEntry> {
    val out = mutableListOf<ZipEntry>()
    val enumeration = zip.entries()
    while (enumeration.hasMoreElements()) {
        val entry = enumeration.nextElement()
        if (!entry.isDirectory) out.add(entry)
    }
    return out
}

private fun seekableZipOf(zip: ZipFile, pfd: ParcelFileDescriptor?): SeekableZip {
    val proxy = pfd != null && classifyPickFd(pfd) == PickFdKind.Proxy
    return SeekableZip(zip, pfd, nonDirectoryZipEntries(zip), proxy)
}

private suspend fun sessionSeekableZip(
    session: StagedArchiveSession,
    uri: Uri,
    opener: suspend () -> SeekableZip?,
): SeekableZip? {
    session.cachedSeekableZip(uri)?.let { return it }
    if (session.isStreamingOnly(uri)) return null
    val fresh = opener() ?: run {
        session.recordStreamingOnly(uri)
        return null
    }
    return session.cacheSeekableZip(uri, fresh)
}

internal const val MAX_ZIP_CENTRAL_DIRECTORY_BYTES = 16L * 1024 * 1024

internal fun zipCentralDirectoryEntryCount(file: File): Long? {
    fun u16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
    fun u32(bytes: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 3 downTo 0) {
            value = (value shl 8) or (bytes[at + i].toInt() and 0xFF).toLong()
        }
        return value
    }
    fun u64(bytes: ByteArray, at: Int): ULong {
        var value = 0uL
        for (i in 7 downTo 0) {
            value = (value shl 8) or (bytes[at + i].toInt().toUByte().toULong())
        }
        return value
    }
    fun saturated(value: ULong): Long =
        if (value > Long.MAX_VALUE.toULong()) Long.MAX_VALUE else value.toLong()
    fun signatureAt(bytes: ByteArray, at: Int, third: Int, fourth: Int): Boolean =
        at + 3 < bytes.size &&
            bytes[at] == 0x50.toByte() && bytes[at + 1] == 0x4B.toByte() &&
            bytes[at + 2] == third.toByte() && bytes[at + 3] == fourth.toByte()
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
                var eocd = -1
                var at = tail.size - 22
                while (at >= 0) {
                    if (signatureAt(tail, at, 0x05, 0x06) &&
                        at + 22 + u16(tail, at + 20) <= tail.size
                    ) {
                        eocd = at
                        break
                    }
                    at -= 1
                }
                if (eocd < 0) {
                    null
                } else {
                    var total: Long? = u16(tail, eocd + 10).toLong()
                    var cdSize = u32(tail, eocd + 12)
                    if (total == 0xFFFFL || cdSize == 0xFFFFFFFFL) {
                        val record = try {
                            raf.seek(start + eocd - 20)
                            val locator = ByteArray(20)
                            raf.readFully(locator)
                            if (!signatureAt(locator, 0, 0x06, 0x07)) {
                                null
                            } else {
                                val recordOffset = u64(locator, 8)
                                if (recordOffset > Long.MAX_VALUE.toULong()) {
                                    null
                                } else {
                                    raf.seek(recordOffset.toLong())
                                    ByteArray(56).also { raf.readFully(it) }
                                }
                            }
                        } catch (_: Throwable) {
                            null
                        }
                        if (record != null && signatureAt(record, 0, 0x06, 0x06)) {
                            if (total == 0xFFFFL) total = saturated(u64(record, 32))
                            if (cdSize == 0xFFFFFFFFL) cdSize = saturated(u64(record, 40))
                        } else if (total == 0xFFFFL) {
                            total = null
                        }
                    }
                    if (total != null && total > MAX_ARCHIVE_ENTRIES) {
                        total
                    } else if (cdSize > MAX_ZIP_CENTRAL_DIRECTORY_BYTES) {
                        throw ZipScanRefusal(ArchiveRefusal.Damaged)
                    } else {
                        total
                    }
                }
            }
        }
    } catch (e: ZipScanRefusal) {
        throw e
    } catch (_: Throwable) {
        null
    }
}

internal data class ZipStoredEntry(val offset: Long?, val size: Long, val crc: Long)

internal fun zipStoredDataOffsets(
    zip: File,
    fallbackBase: String = "archive",
): Map<String, ZipStoredEntry>? {
    fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    fun u32(b: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 3 downTo 0) {
            value = (value shl 8) or (b[at + i].toInt() and 0xFF).toLong()
        }
        return value
    }
    fun u64(b: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (b[at + i].toInt() and 0xFF).toLong()
        }
        return value
    }
    fun signatureAt(bytes: ByteArray, at: Int, third: Int, fourth: Int): Boolean =
        at + 3 < bytes.size &&
            bytes[at] == 0x50.toByte() && bytes[at + 1] == 0x4B.toByte() &&
            bytes[at + 2] == third.toByte() && bytes[at + 3] == fourth.toByte()
    fun zip64Values(
        extra: ByteArray,
        uncomp32: Long,
        comp32: Long,
        offset32: Long,
    ): LongArray? {
        var pos = 0
        while (pos + 4 <= extra.size) {
            val id = u16(extra, pos)
            val size = u16(extra, pos + 2)
            pos += 4
            if (pos + size > extra.size) return null
            if (id == 0x0001) {
                var at = pos
                fun next(): Long? {
                    if (at + 8 > pos + size) return null
                    val value = u64(extra, at)
                    at += 8
                    return value
                }
                val uncomp = if (uncomp32 == 0xFFFFFFFFL) {
                    next() ?: return null
                } else {
                    uncomp32
                }
                val comp = if (comp32 == 0xFFFFFFFFL) {
                    next() ?: return null
                } else {
                    comp32
                }
                val offset = if (offset32 == 0xFFFFFFFFL) {
                    next() ?: return null
                } else {
                    offset32
                }
                return longArrayOf(uncomp, comp, offset)
            }
            pos += size
        }
        return null
    }
    return try {
        RandomAccessFile(zip, "r").use { raf ->
            val length = raf.length()
            if (length < 22) return null
            val window = minOf(length, 22L + 65535L)
            val start = length - window
            val tail = ByteArray(window.toInt())
            raf.seek(start)
            raf.readFully(tail)
            var eocd = -1
            var at = tail.size - 22
            while (at >= 0) {
                if (signatureAt(tail, at, 0x05, 0x06) &&
                    at + 22 + u16(tail, at + 20) <= tail.size
                ) {
                    eocd = at
                    break
                }
                at -= 1
            }
            if (eocd < 0) return null
            var total = u16(tail, eocd + 10).toLong()
            var cdSize = u32(tail, eocd + 12)
            var cdOffset = u32(tail, eocd + 16)
            if (total == 0xFFFFL || cdSize == 0xFFFFFFFFL ||
                cdOffset == 0xFFFFFFFFL
            ) {
                if (start + eocd < 20) return null
                raf.seek(start + eocd - 20)
                val locator = ByteArray(20)
                raf.readFully(locator)
                if (!signatureAt(locator, 0, 0x06, 0x07)) return null
                val recordOffset = u64(locator, 8)
                if (recordOffset < 0) return null
                raf.seek(recordOffset)
                val record = ByteArray(56)
                raf.readFully(record)
                if (!signatureAt(record, 0, 0x06, 0x06)) return null
                if (total == 0xFFFFL) total = u64(record, 32)
                if (cdSize == 0xFFFFFFFFL) cdSize = u64(record, 40)
                if (cdOffset == 0xFFFFFFFFL) cdOffset = u64(record, 48)
            }
            if (total < 0 || total > MAX_ARCHIVE_ENTRIES) return null
            if (cdOffset < 0 || cdSize < 0 || cdOffset + cdSize > length) {
                return null
            }
            val out = mutableMapOf<String, ZipStoredEntry>()
            val central = ByteArray(46)
            val local = ByteArray(30)
            raf.seek(cdOffset)
            var i = 0L
            while (i < total) {
                raf.readFully(central)
                if (!signatureAt(central, 0, 0x01, 0x02)) return null
                val method = u16(central, 10)
                val nameLen = u16(central, 28)
                val extraLen = u16(central, 30)
                val commentLen = u16(central, 32)
                val nameBytes = ByteArray(nameLen)
                raf.readFully(nameBytes)
                val extra = ByteArray(extraLen)
                if (extraLen > 0) raf.readFully(extra)
                if (commentLen > 0) raf.seek(raf.filePointer + commentLen)
                val nextCentral = raf.filePointer
                val isDirectory = nameLen > 0 &&
                    nameBytes[nameLen - 1] == '/'.code.toByte()
                if (!isDirectory) {
                    val name = sanitizeArchiveEntryPath(
                        String(nameBytes, Charsets.UTF_8), fallbackBase,
                    )
                    if (out.containsKey(name)) return null
                    val uncomp32 = u32(central, 24)
                    val comp32 = u32(central, 20)
                    val offset32 = u32(central, 42)
                    var entrySize = uncomp32
                    var localOffset = offset32
                    if (uncomp32 == 0xFFFFFFFFL || comp32 == 0xFFFFFFFFL ||
                        offset32 == 0xFFFFFFFFL
                    ) {
                        val resolved = zip64Values(
                            extra, uncomp32, comp32, offset32,
                        ) ?: return null
                        entrySize = resolved[0]
                        localOffset = resolved[2]
                    }
                    if (localOffset < 0 || localOffset + 30 > length) {
                        return null
                    }
                    raf.seek(localOffset)
                    raf.readFully(local)
                    if (!signatureAt(local, 0, 0x03, 0x04)) return null
                    if (u16(local, 8) != method) return null
                    val localNameLen = u16(local, 26)
                    val dataOffset = localOffset + 30L + localNameLen +
                        u16(local, 28)
                    if (dataOffset > length) return null
                    raf.seek(localOffset + 30L)
                    val localName = ByteArray(localNameLen)
                    raf.readFully(localName)
                    if (!localName.contentEquals(nameBytes)) return null
                    val sizesKnown = uncomp32 != 0xFFFFFFFFL &&
                        comp32 != 0xFFFFFFFFL &&
                        (u16(central, 8) and 0x08) == 0 &&
                        (u16(local, 6) and 0x08) == 0
                    if (sizesKnown &&
                        (u32(local, 18) != comp32 || u32(local, 22) != uncomp32)
                    ) {
                        return null
                    }
                    val storedOffset = if (method == ZipEntry.STORED) {
                        dataOffset
                    } else {
                        null
                    }
                    out[name] = ZipStoredEntry(storedOffset, entrySize, u32(central, 16))
                }
                raf.seek(nextCentral)
                i++
            }
            out
        }
    } catch (_: Throwable) {
        null
    }
}

internal suspend fun zipStoredEntriesCrcMatch(
    zip: File,
    entries: Map<String, ZipStoredEntry>,
): Boolean {
    return try {
        RandomAccessFile(zip, "r").use { raf ->
            val buffer = ByteArray(64 * 1024)
            entries.values.all { entry ->
                currentCoroutineContext().ensureActive()
                val offset = entry.offset ?: return@all true
                if (offset < 0 || entry.size < 0) return@all false
                raf.seek(offset)
                val crc = CRC32()
                var remaining = entry.size
                while (remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    val read = raf.read(
                        buffer, 0, minOf(buffer.size.toLong(), remaining).toInt(),
                    )
                    if (read <= 0) return@all false
                    crc.update(buffer, 0, read)
                    remaining -= read
                }
                crc.value == entry.crc
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
}

internal fun openZipFileOrRefuse(file: File): ZipFile? {
    return try {
        ZipFile(file)
    } catch (e: ZipException) {
        zipRefusalForMessage(e.message)?.let { throw ZipScanRefusal(it) }
        null
    } catch (_: Throwable) {
        null
    }
}

private suspend fun openSeekableZip(ctx: Context, uri: Uri): SeekableZip? =
    openSeekableZipBlocking(ctx, uri)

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
        zip?.let { runCatching { it.close() } }
        runCatching { pfd.close() }
        throw t
    }
}

private suspend fun <T> withEntryStream(
    zip: ZipFile,
    entry: ZipEntry,
    block: suspend (InputStream) -> T,
): T = zip.getInputStream(entry).use { block(it) }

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
        val out = mutableListOf<ArchiveEntryInfo>()
        var retainedPrefixBytes = 0
        var headersSeen = 0
        var totalDecompressed = 0L
        try {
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
            val zin = ZipInputStream(pushed)
            var completed = false
            try {
                val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
                var entry = zin.nextEntry
                while (entry != null) {
                    currentCoroutineContext().ensureActive()
                    headersSeen += 1
                    if (headersSeen > maxEntries) {
                        throw ZipScanRefusal(ArchiveRefusal.TooManyEntries)
                    }
                    if (!entry.isDirectory) {
                        if (entry.method != ZipEntry.STORED && entry.method != ZipEntry.DEFLATED) {
                            throw ZipScanRefusal(ArchiveRefusal.Unsupported)
                        }
                        val name = sanitizeArchiveEntryPath(entry.name, fallbackBase)
                        var size = 0L
                        var prefix: ByteArray? = null
                        val keepBytes = keepBytesFor(name)
                        if (keepBytes > 0 && retainedPrefixBytes + keepBytes <= prefixBudgetBytes) {
                            prefix = readPrefixBytes(zin, keepBytes)
                            size += prefix.size
                            retainedPrefixBytes += prefix.size
                        }
                        val transient = if (prefix == null && keepBytes > 0 &&
                            onStreamingHead != null
                        ) {
                            ByteArrayOutputStream()
                        } else {
                            null
                        }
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
                                stored = entry.method == ZipEntry.STORED,
                            ),
                        )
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
        } catch (e: ZipException) {
            throw ZipScanRefusal(zipRefusalForMessage(e.message) ?: ArchiveRefusal.Damaged)
        }
        out
}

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
        val zin = ZipInputStream(input)
        var completed = false
        try {
            var index = 0
            var headersSeen = 0
            var entry = zin.nextEntry
            while (entry != null) {
                currentCoroutineContext().ensureActive()
                headersSeen += 1
                if (headersSeen > maxEntries) {
                    throw ZipCopyLimitExceeded(ArchiveRefusal.TooManyEntries)
                }
                if (!entry.isDirectory) {
                    if (index == entryIndex) {
                        val copied = zin.copyToCancellable(out, limitBytes, maxBytes)
                        completed = maxBytes == Long.MAX_VALUE
                        return@withStreamCloseOnCancel copied
                    }
                    index += 1
                }
                zin.discardCancellable(maxEntryBytes)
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
        -1L
}

internal class ZipCopyLimitExceeded(
    val settledRefusal: ArchiveRefusal? = null,
) : Exception("zip entry exceeds its size limit")

private fun zipCopyLimitRefusal(entrySize: Long): ArchiveRefusal =
    if (entrySize in 0..MAX_ARCHIVE_ENTRY_BYTES) {
        ArchiveRefusal.Damaged
    } else {
        ArchiveRefusal.EntryTooLarge
    }

private fun zipExtractLimit(entrySize: Long): Long =
    if (entrySize >= 0) minOf(entrySize, MAX_ARCHIVE_ENTRY_BYTES) else MAX_ARCHIVE_ENTRY_BYTES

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
        if (remaining <= 0L) break
        val read = read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
        if (read <= 0) break
        if (copied + read > limitBytes) throw ZipCopyLimitExceeded()
        out.write(buf, 0, read)
        copied += read
        remaining -= read
    }
    copied
}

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
    val entries = zip.entries()
    while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        currentCoroutineContext().ensureActive()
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
        val name = sanitizeArchiveEntryPath(entry.name, fallbackBase)
        val index = out.size
        val keepBytes = keepBytesFor(name)
        val prefix = try {
            if (keepBytes > 0 && retainedPrefixBytes + keepBytes <= prefixBudgetBytes) {
                withEntryStream(zip, entry) { readPrefixBytes(it, keepBytes) }
                    .also { retainedPrefixBytes += it.size }
            } else if (entry.size > 0) {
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
            stored = entry.method == ZipEntry.STORED,
        )
    }
    return out
}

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

internal suspend fun scanZipArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
): ArchiveScan {
    val fallbackBase = archiveGroupedBaseName(archiveName ?: "archive")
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
        return ArchiveScan.Entries(entries)
    }
    val seekable = sessionSeekableZip(session, uri) { openSeekableZip(ctx, uri) }
    if (seekable != null) {
        val scanned = scanSeekableZip(
            seekable.zipFile, fallbackBase,
            tileBudget = TileCaptureBudget(proxy = seekable.proxy),
        )
        if (scanned != null) {
            return ArchiveScan.Entries(scanned)
        }
        session.evictSeekableZip(uri)
    }
    currentCoroutineContext().ensureActive()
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
    return ArchiveScan.Entries(entries)
}

internal sealed interface SeekableZipExtract {
    data class Copied(val bytes: Long) : SeekableZipExtract

    data class Refused(val reason: ArchiveRefusal) : SeekableZipExtract
}

internal suspend fun extractSeekableZipEntry(
    zip: ZipFile,
    entryIndex: Int,
    entrySize: Long,
    out: OutputStream,
    maxBytes: Long = Long.MAX_VALUE,
    entries: List<ZipEntry>,
    expectedName: String? = null,
    fallbackBase: String = "archive",
): SeekableZipExtract {
    val entry = entries.getOrNull(entryIndex)
    if (entry == null) {
        return SeekableZipExtract.Refused(ArchiveRefusal.Unreadable)
    }
    if (expectedName != null &&
        sanitizeArchiveEntryPath(entry.name, fallbackBase) != expectedName
    ) {
        return SeekableZipExtract.Refused(ArchiveRefusal.Unreadable)
    }
    val knownSize = if (entrySize >= 0) entrySize else entry.size
    return try {
        val copied = withEntryStream(zip, entry) {
            it.copyToCancellable(out, zipExtractLimit(knownSize), maxBytes)
        }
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
): ArchiveExtract {
    val fallbackBase = archiveGroupedBaseName(archiveName ?: "archive")
    archiveExtractSpaceRefusal(tmpRoot, entrySize, maxBytes)?.let { reason ->
        return ArchiveExtract.Refused(reason)
    }
    val tmp = archiveEntryTempFile(tmpRoot, entryName)
    session.trackTempFile(tmp)
    var refusal = ArchiveRefusal.Unreadable
    val stagedFile = session.stagedFileFor(zipUri)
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
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(zipExtractRefusal(t))
    }
    var found: Boolean? = null
    if (seekable != null) {
        found = try {
            tmpRoot.mkdirs()
            tmp.outputStream().use { os ->
                when (val result = extractSeekableZipEntry(
                    seekable.zipFile, entryIndex, entrySize, os, maxBytes,
                    seekable.entries, entryName, fallbackBase,
                )) {
                    is SeekableZipExtract.Copied -> true
                    is SeekableZipExtract.Refused -> {
                        refusal = result.reason
                        false
                    }
                }
            }
        } catch (t: CancellationException) {
            session.dropTempFile(tmp)
            throw t
        } catch (t: Throwable) {
            refusal = zipExtractRefusal(t)
            false
        }
    }
    if (found == null) {
        found = try {
            tmpRoot.mkdirs()
            currentCoroutineContext().ensureActive()
            val copied = (stagedFile?.inputStream()
                ?: openInputStreamCancellable(ctx, zipUri))?.use { input ->
                tmp.outputStream().use { os ->
                    extractZipEntry(
                        input, entryIndex, os, zipExtractLimit(entrySize), maxBytes,
                        expectedName = entryName,
                        fallbackBase = fallbackBase,
                    )
                }
            } ?: -1L
            if (copied < 0) {
                false
            } else if (entrySize >= 0 && copied != entrySize &&
                !(maxBytes < entrySize && copied == maxBytes)
            ) {
                refusal = ArchiveRefusal.Damaged
                false
            } else {
                true
            }
        } catch (t: ZipCopyLimitExceeded) {
            refusal = t.settledRefusal ?: zipCopyLimitRefusal(entrySize)
            false
        } catch (t: CancellationException) {
            session.dropTempFile(tmp)
            throw t
        } catch (t: Throwable) {
            refusal = zipExtractRefusal(t)
            false
        }
    }
    if (found != true) {
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(refusal)
    }
    return ArchiveExtract.Extracted(tmp)
}
