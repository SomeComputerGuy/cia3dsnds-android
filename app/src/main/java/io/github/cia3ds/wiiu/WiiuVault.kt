package io.github.cia3ds.wiiu

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// What a picked key file turned out to be, decided from its first
// bytes alone, never from its name: a gzip archive, a plain tar
// archive, the backup tool's loose `json` file, or a Wii U ticket.
enum class VaultKind { GzipTar, Tar, Json, Ticket }

enum class VaultImportError { TooLarge, Corrupt }

// A vault import that cannot be stored at all: past a size cap, or
// an archive that is truncated or does not parse. The message is a
// fixed string (which cap, in words) and never carries entry names,
// file contents or key material, so a caller may show it as-is.
class VaultImportException(val error: VaultImportError) : IOException(
    when (error) {
        VaultImportError.TooLarge -> "vault import is too large"
        VaultImportError.Corrupt -> "vault import is corrupt"
    },
)

// What one vault source (a package, a loose json file, one ticket)
// yielded: the title-key rows it held, in the same shape a keys.txt
// title-ID line parses to, plus the counts the result line reports.
// toString() prints counts only: the rows hold secrets.
data class VaultParseResult(
    val keys: List<ParsedKey> = emptyList(),
    val ignoredEntries: Int = 0,
    val skippedPersonalized: Int = 0,
    val skippedNeedsCommonKey: Int = 0,
) {
    override fun toString(): String =
        "VaultParseResult(keys=${keys.size}, ignoredEntries=$ignoredEntries, " +
            "skippedPersonalized=$skippedPersonalized, " +
            "skippedNeedsCommonKey=$skippedNeedsCommonKey)"
}

// The backup-tool package format: a gzipped (or plain) tar holding
// one `json` file (a JSON array of {titleID, titleKey, name, region}
// rows whose titleKeys are already decrypted) and a `ticket/` folder
// of .tik files, beside junk (html, rss, css, js). Everything is
// read here by streaming; entry paths are only matched (last path
// component `json`, or a `*.tik` name under any directory) and are
// never used to create a file, so there is no extraction surface:
// an entry whose path is absolute or contains a `..` component is
// ignored and counted, like every other non-matching entry. Caps
// bound the whole import (64 MiB of decompressed data read, 16 MiB
// for the json entry, 64 KiB for a .tik entry, 20000 tar headers);
// past a cap the import stops with VaultImportException(TooLarge)
// and the caller stores nothing from it.
object WiiuVaultParser {

    internal const val MAX_DECOMPRESSED_BYTES = 64 * 1024 * 1024
    internal const val MAX_JSON_BYTES = 16 * 1024 * 1024
    internal const val MAX_TICKET_BYTES = 64 * 1024

    private const val MAX_ENTRIES = 20000
    // A long-name / pax record past this is not a path anyone
    // wrote on purpose; the import stops as too large.
    private const val MAX_LINK_BYTES = 64 * 1024
    private const val HEADER_BYTES = 512

    // Ticket layout (RESEARCH.md 1.2; Cemu ncrypto.cpp ETicket): the
    // header through accountId is 0x220 bytes, with the encrypted
    // title key at 0x1BF, the device id at 0x1D8 (non-zero means the
    // ticket is personalized to one console) and the title ID at
    // 0x1DC. Files may carry a cert chain appended after the ticket.
    private const val TICKET_MIN_BYTES = 0x220
    private const val TICKET_KEY_OFFSET = 0x1BF
    private const val TICKET_DEVICE_OFFSET = 0x1D8
    private const val TICKET_TITLE_ID_OFFSET = 0x1DC
    private const val KEY_BYTES = 16

    // Decides from the first bytes of a file alone whether it is a
    // vault source. `firstBytes` is a peek of up to 512 bytes (one
    // tar header); `count` says how many of them are real. Anything
    // else returns null and belongs to the text key parser.
    fun sniff(firstBytes: ByteArray, count: Int = firstBytes.size): VaultKind? {
        val n = count.coerceIn(0, firstBytes.size)
        if (n >= 2 && firstBytes[0] == 0x1f.toByte() && firstBytes[1] == 0x8b.toByte()) {
            return VaultKind.GzipTar
        }
        // A ticket needs a full peek too: its header is at least
        // 0x220 bytes, and a 16-byte binary key file that happens
        // to start with the signature bytes must stay one key.
        if (n >= HEADER_BYTES && isTicketSignature(firstBytes)) {
            return VaultKind.Ticket
        }
        if (n >= HEADER_BYTES && isTarHeader(firstBytes)) {
            return VaultKind.Tar
        }
        // A JSON object array (the loose `json` backup file): a BOM
        // and whitespace may precede '[', and the next non-whitespace
        // byte must be '{' (an object row) or ']' (an empty array).
        // A '[' that opens neither — a keys.txt "[section]" header —
        // is not claimed as JSON here and goes to the text parser.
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

    // A ticket by content: signature type 0x00010004 and a plausible
    // size (at least the fixed header, at most the archive cap for
    // one .tik entry, cert chain included).
    fun isTicket(bytes: ByteArray): Boolean =
        bytes.size in TICKET_MIN_BYTES..MAX_TICKET_BYTES &&
            bytes.size >= 4 && isTicketSignature(bytes)

    // Streams one package: gzip-wrapped when `gzipped`, plain tar
    // otherwise. The caller owns `input`; `commonKey` supplies the
    // Wii U common key (a copy the caller wipes when done) and is
    // only called when a ticket entry actually needs it, so an
    // import holding no tickets never fetches one. Decrypted title
    // keys are wiped here as soon as their hex form exists. An
    // archive that ends before its zero-block terminator is
    // truncated, however cleanly: Corrupt, nothing usable in it.
    suspend fun parseArchive(
        input: InputStream,
        gzipped: Boolean,
        commonKey: suspend () -> ByteArray?,
    ): VaultParseResult {
        val decompressed: InputStream = if (gzipped) {
            try {
                GZIPInputStream(input)
            } catch (e: VaultImportException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw VaultImportException(VaultImportError.Corrupt)
            }
        } else {
            input
        }
        val counted = CountingInputStream(decompressed, MAX_DECOMPRESSED_BYTES.toLong())
        val keys = ArrayList<ParsedKey>()
        var ignored = 0
        var skippedPersonalized = 0
        var skippedNeedsCommonKey = 0
        val header = ByteArray(HEADER_BYTES)
        var entries = 0
        // A GNU long-name ('L') or pax ('x') record carries the next
        // entry's real path (its header field holds only a truncated
        // name); held here until that entry consumes it.
        var pendingName: String? = null
        var sawEndOfArchive = false
        while (true) {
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
                // GNU long-name and pax records belong to the next
                // entry and are not entries of their own: hold the
                // path they carry for that entry. A global pax record
                // ('g') carries headers for every entry and no path
                // of its own; its data is simply consumed.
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
                            try {
                                val parsed = parseJson(bytes.toString(Charsets.UTF_8))
                                keys += parsed.keys
                                ignored += parsed.ignoredEntries
                                skippedPersonalized += parsed.skippedPersonalized
                                skippedNeedsCommonKey += parsed.skippedNeedsCommonKey
                            } finally {
                                bytes.fill(0)
                            }
                            counted.skipExactly(padding)
                        }
                        last.lowercase().endsWith(".tik") -> {
                            if (size > MAX_TICKET_BYTES) {
                                throw VaultImportException(VaultImportError.TooLarge)
                            }
                            val bytes = counted.readEntryBytes(size.toInt())
                            try {
                                val parsed = parseTicket(bytes, commonKey())
                                keys += parsed.keys
                                ignored += parsed.ignoredEntries
                                skippedPersonalized += parsed.skippedPersonalized
                                skippedNeedsCommonKey += parsed.skippedNeedsCommonKey
                            } finally {
                                bytes.fill(0)
                            }
                            counted.skipExactly(padding)
                        }
                        else -> {
                            ignored++
                            counted.skipExactly(size + padding)
                        }
                    }
                }
                else -> {
                    // Links and every other type: data consumed,
                    // entry ignored.
                    pendingName = null
                    ignored++
                    counted.skipExactly(size + padding)
                }
            }
        }
        // EOF before the zero-block terminator is a truncated
        // archive, even at a clean entry boundary: its later
        // entries are missing, so nothing in it may be stored.
        if (!sawEndOfArchive) throw VaultImportException(VaultImportError.Corrupt)
        return VaultParseResult(keys, ignored, skippedPersonalized, skippedNeedsCommonKey)
    }

    // The loose `json` file (and the package's json entry): a JSON
    // array whose rows carry a 16-hex titleID and a 32-hex titleKey.
    // A valid row is a title-key row exactly like a keys.txt
    // `<TID> <key>` line, labelled with the name plus the region when
    // present. Null or invalid titleKeys (and any other unusable
    // row) are ignored and counted, never echoed anywhere.
    fun parseJson(text: String): VaultParseResult {
        val array = try {
            JSONArray(text)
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
            if (obj == null || !isHex(titleId, 16)) {
                ignored++
                continue
            }
            val titleKey = if (obj.isNull("titleKey")) {
                null
            } else {
                obj.optString("titleKey").trim()
            }
            if (titleKey == null || !isHex(titleKey, 32)) {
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

    // One ticket: personalized tickets are skipped (their title key
    // is wrapped for one console), and so is a ticket when no Wii U
    // common key is available; the encrypted title key is never
    // stored. Otherwise the title key is unwrapped with AES-128-CBC
    // (IV = title ID as eight big-endian bytes plus eight zero
    // bytes) and handed back as a title-key row for its title ID.
    // A ticket that is not a ticket by content counts as ignored.
    fun parseTicket(bytes: ByteArray, commonKey: ByteArray?): VaultParseResult {
        if (!isTicket(bytes)) {
            return VaultParseResult(ignoredEntries = 1)
        }
        val deviceId = bytes.u32be(TICKET_DEVICE_OFFSET)
        if (deviceId != 0L) {
            return VaultParseResult(skippedPersonalized = 1)
        }
        if (commonKey == null || commonKey.size != KEY_BYTES) {
            return VaultParseResult(skippedNeedsCommonKey = 1)
        }
        val titleId = bytes.copyOfRange(
            TICKET_TITLE_ID_OFFSET,
            TICKET_TITLE_ID_OFFSET + 8,
        )
        val encrypted = bytes.copyOfRange(
            TICKET_KEY_OFFSET,
            TICKET_KEY_OFFSET + KEY_BYTES,
        )
        val iv = ByteArray(KEY_BYTES)
        try {
            titleId.copyInto(iv)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(commonKey, "AES"),
                IvParameterSpec(iv),
            )
            val plain = cipher.doFinal(encrypted)
            try {
                return VaultParseResult(
                    keys = listOf(
                        ParsedKey(key = plain.toHex(), titleId = titleId.toHex()),
                    ),
                )
            } finally {
                plain.fill(0)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw VaultImportException(VaultImportError.Corrupt)
        } finally {
            encrypted.fill(0)
            iv.fill(0)
            titleId.fill(0)
        }
    }

    // Absolute paths and `..` components are ignored entries: the
    // import never writes entry paths anywhere, but a hostile or
    // damaged archive gets no matching either.
    private fun unsafePath(path: String): Boolean =
        path.startsWith("/") || path.split('/').any { it == ".." }

    // Internal: the key-file importer peeks a gzip stream's
    // first block to tell a package from a gzipped text file.
    internal fun isTarHeader(header: ByteArray): Boolean {
        if (header.size < HEADER_BYTES) return false
        // ustar magic at 257 ("ustar\0" POSIX, "ustar " GNU).
        val magic = "ustar"
        for (i in magic.indices) {
            if (header[257 + i] != magic[i].code.toByte()) return false
        }
        // Checksum at 148: the unsigned sum of all 512 header bytes
        // with the checksum field itself counted as spaces.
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

    // Tar numbers are octal ASCII (NUL/space terminated); a size
    // whose first byte has the 0x80 bit set is GNU base-256 instead.
    // Sizes past every cap saturate to a value over the total cap,
    // which the caller refuses as too large.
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

    private fun isHex(text: String, length: Int): Boolean =
        text.length == length && text.all { it in HEX }

    private const val HEX = "0123456789abcdefABCDEF"

    // Counts every decompressed byte the tar reader pulls (headers,
    // entry data and padding) against the import cap, so a gzip
    // bomb or a header claiming a huge entry stops the import
    // instead of being read to its end.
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

        // Reads until `buffer` is full or the stream ends; returns
        // how many bytes arrived. A short read is the caller's
        // truncated-archive signal at header and entry boundaries.
        fun readUpTo(buffer: ByteArray): Int {
            var read = 0
            while (read < buffer.size) {
                val n = read(buffer, read, buffer.size - read)
                if (n < 0) break
                read += n
            }
            return read
        }

        fun readEntryBytes(size: Int): ByteArray {
            val out = ByteArray(size)
            var read = 0
            while (read < size) {
                val n = read(out, read, size - read)
                if (n < 0) throw VaultImportException(VaultImportError.Corrupt)
                read += n
            }
            return out
        }

        // A GNU long-name record: the next entry's path, NUL
        // terminated, past every cap a header name fits in.
        fun readLongName(size: Int): String {
            if (size > MAX_LINK_BYTES) {
                throw VaultImportException(VaultImportError.TooLarge)
            }
            val bytes = readEntryBytes(size)
            try {
                return bytes.toString(Charsets.UTF_8).substringBefore('\u0000')
            } finally {
                bytes.fill(0)
            }
        }

        // A pax extended header: records of the form
        // "<length> <key>=<value>\n". Only the path record matters
        // here; null when the header carries none.
        fun readPaxPath(size: Int): String? {
            if (size > MAX_LINK_BYTES) {
                throw VaultImportException(VaultImportError.TooLarge)
            }
            val bytes = readEntryBytes(size)
            try {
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
            } finally {
                bytes.fill(0)
            }
        }

        fun skipExactly(count: Long) {
            var remaining = count
            while (remaining > 0) {
                val want = minOf(remaining, scratch.size.toLong()).toInt()
                val n = read(scratch, 0, want)
                if (n < 0) throw VaultImportException(VaultImportError.Corrupt)
                remaining -= n
            }
        }
    }
}
