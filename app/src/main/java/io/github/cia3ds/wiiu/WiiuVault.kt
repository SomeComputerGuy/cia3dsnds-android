package io.github.cia3ds.wiiu

import io.github.cia3ds.util.withStreamCloseOnCancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.io.InputStream

enum class VaultKind { GzipTar, Tar, Json, Ticket }

enum class VaultImportError { TooLarge, Corrupt }

class VaultImportException(val error: VaultImportError) : IOException(
    when (error) {
        VaultImportError.TooLarge -> "vault import is too large"
        VaultImportError.Corrupt -> "vault import is corrupt"
    },
)

data class VaultParseResult(
    val keys: List<ParsedKey> = emptyList(),
    val ignoredEntries: Int = 0,
    val skippedPersonalized: Int = 0,
) {
    override fun toString(): String =
        "VaultParseResult(keys=${keys.size}, ignoredEntries=$ignoredEntries, " +
            "skippedPersonalized=$skippedPersonalized)"
}

object WiiuVaultParser {

    internal const val MAX_DECOMPRESSED_BYTES = 64 * 1024 * 1024
    internal const val MAX_JSON_BYTES = 16 * 1024 * 1024
    internal const val MAX_TICKET_BYTES = 64 * 1024

    private const val MAX_ENTRIES = 20000
    private const val MAX_LINK_BYTES = 64 * 1024
    private const val HEADER_BYTES = 512
    private const val MIN_GZIP_BYTES = 20

    private const val TICKET_MIN_BYTES = 0x220
    private const val TICKET_KEY_OFFSET = 0x1BF
    private const val TICKET_DEVICE_OFFSET = 0x1D8
    private const val TICKET_TITLE_ID_OFFSET = 0x1DC
    private const val KEY_BYTES = 16

    fun sniff(firstBytes: ByteArray, count: Int = firstBytes.size): VaultKind? {
        val n = count.coerceIn(0, firstBytes.size)
        if (n >= MIN_GZIP_BYTES && firstBytes[0] == 0x1f.toByte() && firstBytes[1] == 0x8b.toByte()) {
            return VaultKind.GzipTar
        }
        if (n >= HEADER_BYTES && isTicketSignature(firstBytes)) {
            return VaultKind.Ticket
        }
        if (n >= HEADER_BYTES && isTarHeader(firstBytes)) {
            return VaultKind.Tar
        }
        var i = 0
        if (n >= 3 && firstBytes[0] == 0xEF.toByte() &&
            firstBytes[1] == 0xBB.toByte() && firstBytes[2] == 0xBF.toByte()
        ) {
            i = 3
        }
        while (i < n && isSpace(firstBytes[i])) i++
        if (i < n && firstBytes[i] == '['.code.toByte()) {
            var j = i + 1
            while (j < n && isSpace(firstBytes[j])) j++
            if (j < n && (firstBytes[j] == '{'.code.toByte() ||
                    firstBytes[j] == ']'.code.toByte())
            ) {
                return VaultKind.Json
            }
        }
        return null
    }

    private fun isSpace(b: Byte): Boolean =
        b == ' '.code.toByte() || b == '\t'.code.toByte() ||
            b == '\n'.code.toByte() || b == '\r'.code.toByte()

    private fun isTicketSignature(bytes: ByteArray): Boolean =
        bytes[0] == 0x00.toByte() && bytes[1] == 0x01.toByte() &&
            bytes[2] == 0x00.toByte() && bytes[3] == 0x04.toByte()

    fun isTicket(bytes: ByteArray): Boolean =
        bytes.size in TICKET_MIN_BYTES..MAX_TICKET_BYTES &&
            bytes.size >= 4 && isTicketSignature(bytes)

    suspend fun parseArchive(
        input: InputStream,
        unwrapTitleKey: (encryptedKey: ByteArray, titleId: ByteArray) -> ByteArray?,
    ): VaultParseResult {
        return withStreamCloseOnCancel(input) {
            val counted = CountingInputStream(input, MAX_DECOMPRESSED_BYTES.toLong())
            val keys = ArrayList<ParsedKey>()
            var ignored = 0
            var skippedPersonalized = 0
            val header = ByteArray(HEADER_BYTES)
            var entries = 0
            var pendingName: String? = null
            var sawEndOfArchive = false
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = counted.readUpTo(header)
                if (read == 0) break
                if (read < HEADER_BYTES) throw VaultImportException(VaultImportError.Corrupt)
                if (header.all { it == 0.toByte() }) {
                    sawEndOfArchive = true
                    break
                }
                entries++
                if (entries > MAX_ENTRIES) {
                    throw VaultImportException(VaultImportError.TooLarge)
                }
                if (!isTarHeader(header)) {
                    throw VaultImportException(VaultImportError.Corrupt)
                }
                val name = header.fieldString(0, 100)
                val prefix = header.fieldString(345, 155)
                val path = if (prefix.isNotEmpty()) "$prefix/$name" else name
                val size = header.parseOctalOrBase256(124, 12)
                if (size < 0 || size > MAX_DECOMPRESSED_BYTES) {
                    throw VaultImportException(VaultImportError.TooLarge)
                }
                val type = header[156].toInt().toChar()
                val padding = (HEADER_BYTES - (size % HEADER_BYTES)) % HEADER_BYTES
                when {
                    type == 'L' -> {
                        val longName = counted.readLongName(size.toInt())
                        if (longName.isNotEmpty()) pendingName = longName
                        counted.skipExactly(padding)
                    }
                    type == 'x' -> {
                        counted.readPaxPath(size.toInt())?.let { pendingName = it }
                        counted.skipExactly(padding)
                    }
                    type == 'g' -> counted.skipExactly(size + padding)
                    type == '5' || unsafePath(pendingName ?: path) -> {
                        pendingName = null
                        ignored++
                        counted.skipExactly(size + padding)
                    }
                    type == '0' || type == '\u0000' -> {
                        val last = (pendingName ?: path).trimEnd('/').substringAfterLast('/')
                        pendingName = null
                        when {
                            last == "json" -> {
                                if (size > MAX_JSON_BYTES) {
                                    throw VaultImportException(VaultImportError.TooLarge)
                                }
                                val bytes = counted.readEntryBytes(size.toInt())
                                val parsed = parseJson(bytes.toString(Charsets.UTF_8))
                                keys += parsed.keys
                                ignored += parsed.ignoredEntries
                                skippedPersonalized += parsed.skippedPersonalized
                                counted.skipExactly(padding)
                            }
                            last.lowercase().endsWith(".tik") -> {
                                if (size > MAX_TICKET_BYTES) {
                                    throw VaultImportException(VaultImportError.TooLarge)
                                }
                                val bytes = counted.readEntryBytes(size.toInt())
                                val parsed = parseTicket(bytes, unwrapTitleKey)
                                keys += parsed.keys
                                ignored += parsed.ignoredEntries
                                skippedPersonalized += parsed.skippedPersonalized
                                counted.skipExactly(padding)
                            }
                            else -> {
                                ignored++
                                counted.skipExactly(size + padding)
                            }
                        }
                    }
                    else -> {
                        pendingName = null
                        ignored++
                        counted.skipExactly(size + padding)
                    }
                }
            }
            if (!sawEndOfArchive) throw VaultImportException(VaultImportError.Corrupt)
            VaultParseResult(keys, ignored, skippedPersonalized)
        }
    }

    fun parseJson(text: String): VaultParseResult {
        val array = try {
            JSONArray(text.removePrefix("\uFEFF"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: JSONException) {
            throw VaultImportException(VaultImportError.Corrupt)
        }
        val keys = ArrayList<ParsedKey>()
        var ignored = 0
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i)
            val titleId = obj?.optString("titleID")?.trim().orEmpty()
            if (obj == null || !titleId.isHexOfLength(16)) {
                ignored++
                continue
            }
            val titleKey = if (obj.isNull("titleKey")) {
                null
            } else {
                obj.optString("titleKey").trim()
            }
            if (titleKey == null || !titleKey.isHexOfLength(32)) {
                ignored++
                continue
            }
            val name = obj.optString("name").trim()
            val region = obj.optString("region").trim()
            val label = when {
                name.isEmpty() -> region
                region.isEmpty() -> name
                else -> "$name ($region)"
            }
            keys += ParsedKey(
                key = titleKey.lowercase(),
                label = label,
                titleId = titleId.lowercase(),
            )
        }
        return VaultParseResult(keys, ignoredEntries = ignored)
    }

    fun parseTicket(
        bytes: ByteArray,
        unwrapTitleKey: (encryptedKey: ByteArray, titleId: ByteArray) -> ByteArray?,
    ): VaultParseResult {
        if (!isTicket(bytes)) {
            return VaultParseResult(ignoredEntries = 1)
        }
        val deviceId = bytes.u32be(TICKET_DEVICE_OFFSET)
        if (deviceId != 0L) {
            return VaultParseResult(skippedPersonalized = 1)
        }
        val titleId = bytes.copyOfRange(
            TICKET_TITLE_ID_OFFSET,
            TICKET_TITLE_ID_OFFSET + 8,
        )
        val encrypted = bytes.copyOfRange(
            TICKET_KEY_OFFSET,
            TICKET_KEY_OFFSET + KEY_BYTES,
        )
        val plain = try {
            unwrapTitleKey(encrypted, titleId)
                ?: throw VaultImportException(VaultImportError.Corrupt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: VaultImportException) {
            throw e
        } catch (e: Exception) {
            throw VaultImportException(VaultImportError.Corrupt)
        }
        if (plain.size != KEY_BYTES) {
            plain.fill(0)
            throw VaultImportException(VaultImportError.Corrupt)
        }
        try {
            return VaultParseResult(
                keys = listOf(
                    ParsedKey(key = plain.toHex(), titleId = titleId.toHex()),
                ),
            )
        } finally {
            plain.fill(0)
        }
    }

    private fun unsafePath(path: String): Boolean =
        path.startsWith("/") || path.split('/').any { it == ".." }

    internal fun isTarHeader(header: ByteArray): Boolean {
        if (header.size < HEADER_BYTES) return false
        val magic = "ustar"
        for (i in magic.indices) {
            if (header[257 + i] != magic[i].code.toByte()) return false
        }
        val stored = header.parseOctalOrNull(148, 8) ?: return false
        var sum = 0L
        for (i in 0 until HEADER_BYTES) {
            val b = if (i in 148 until 156) ' '.code else header[i].toInt() and 0xFF
            sum += b
        }
        return sum == stored
    }

    private fun ByteArray.fieldString(offset: Int, length: Int): String {
        var end = offset
        val limit = minOf(offset + length, size)
        while (end < limit && this[end] != 0.toByte()) end++
        return String(this, offset, end - offset, Charsets.UTF_8)
    }

    private fun ByteArray.parseOctalOrBase256(offset: Int, length: Int): Long {
        if (this[offset].toInt() and 0x80 != 0) {
            var value = (this[offset].toInt() and 0x7F).toLong()
            for (i in offset + 1 until offset + length) {
                value = (value shl 8) or (this[i].toLong() and 0xFF)
                if (value > MAX_DECOMPRESSED_BYTES.toLong()) {
                    return value.coerceAtMost(Long.MAX_VALUE / 2)
                }
            }
            return value
        }
        return parseOctalOrNull(offset, length)
            ?: throw VaultImportException(VaultImportError.Corrupt)
    }

    private fun ByteArray.parseOctalOrNull(offset: Int, length: Int): Long? {
        var text = ""
        for (i in offset until offset + length) {
            val b = this[i]
            if (b == 0.toByte()) break
            text += b.toInt().toChar()
        }
        text = text.trim()
        if (text.isEmpty()) return 0L
        return text.toLongOrNull(8)
    }

    private fun ByteArray.u32be(offset: Int): Long {
        var value = 0L
        for (i in 0 until 4) {
            value = (value shl 8) or (this[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private class CountingInputStream(
        private val inner: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {

        private var total = 0L
        private val scratch = ByteArray(8192)

        override fun read(): Int {
            val b = inner.read()
            if (b >= 0) counted(1)
            return b
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = try {
                inner.read(buffer, offset, length)
            } catch (e: VaultImportException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw VaultImportException(VaultImportError.Corrupt)
            }
            if (read > 0) counted(read)
            return read
        }

        private fun counted(read: Int) {
            total += read
            if (total > maxBytes) {
                throw VaultImportException(VaultImportError.TooLarge)
            }
        }

        suspend fun readUpTo(buffer: ByteArray): Int {
            var read = 0
            while (read < buffer.size) {
                currentCoroutineContext().ensureActive()
                val n = read(buffer, read, buffer.size - read)
                if (n < 0) break
                read += n
            }
            return read
        }

        suspend fun readEntryBytes(size: Int): ByteArray {
            val out = ByteArray(size)
            var read = 0
            while (read < size) {
                currentCoroutineContext().ensureActive()
                val n = read(out, read, size - read)
                if (n < 0) throw VaultImportException(VaultImportError.Corrupt)
                read += n
            }
            return out
        }

        suspend fun readLongName(size: Int): String {
            if (size > MAX_LINK_BYTES) {
                throw VaultImportException(VaultImportError.TooLarge)
            }
            val bytes = readEntryBytes(size)
            return bytes.toString(Charsets.UTF_8).substringBefore('\u0000')
        }

        suspend fun readPaxPath(size: Int): String? {
            if (size > MAX_LINK_BYTES) {
                throw VaultImportException(VaultImportError.TooLarge)
            }
            val bytes = readEntryBytes(size)
            val text = bytes.toString(Charsets.UTF_8)
            var found: String? = null
            var pos = 0
            while (pos < text.length) {
                val space = text.indexOf(' ', pos)
                if (space < 0) break
                val length = text.substring(pos, space).toIntOrNull() ?: break
                if (length <= 0 || pos + length > text.length) break
                val record = text.substring(space + 1, pos + length).trimEnd('\n')
                if (record.startsWith("path=")) {
                    found = record.substring(5)
                }
                pos += length
            }
            return found
        }

        suspend fun skipExactly(count: Long) {
            var remaining = count
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val want = minOf(remaining, scratch.size.toLong()).toInt()
                val n = read(scratch, 0, want)
                if (n < 0) throw VaultImportException(VaultImportError.Corrupt)
                remaining -= n
            }
        }
    }
}
