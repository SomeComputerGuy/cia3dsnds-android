package io.github.cia3ds.wiiu

// Keys, as pasted or read from a key file, are 128-bit values written
// as 32 hex characters. All keys here are stored in that normalised
// form (lowercase, no separators) so lines written in different
// styles compare equal.
data class ParsedKey(
    val key: String,
    val label: String = "",
    val titleId: String? = null,
    val productCode: String? = null,
) {
    // A parsed key holds a secret; keep its toString() from ever
    // printing the whole value into a log or a state dump.
    override fun toString(): String =
        "ParsedKey(key=${key.take(4)}…, label=$label, titleId=$titleId, productCode=$productCode)"
}

data class ParseResult(
    val keys: List<ParsedKey>,
    val ignoredLines: Int = 0,
)

object WiiuKeyParser {

    private val KEY_HEX = Regex("[0-9a-fA-F]{32}")
    private val TITLE_ID_HEX = Regex("[0-9a-fA-F]{16}")
    private val PRODUCT_CODE = Regex("[A-Z]{3}-[A-Z]-[A-Z0-9]{4}")
    private val SEPARATORS = Regex("[\\s,;=|:]+")

    // Accepts the line styles people actually have: Cemu's keys.txt,
    // "0005000010101C00 <key> Name", "WUP-P-ARPP <key>", "name = <key>",
    // CSV "titleid,key,name" and tab-separated rows. Anything after
    // '#' or ';' is a comment; the comment and any leftover words
    // become the label. Lines with no 32-hex key are counted as
    // ignored (blank and comment-only lines are not), and their text
    // is never returned, logged or shown anywhere: it may be a key.
    fun parseText(text: String): ParseResult {
        val keys = ArrayList<ParsedKey>()
        var ignored = 0
        for (rawLine in text.lineSequence()) {
            val parsed = parseLine(rawLine.removePrefix(BOM))
            when (parsed) {
                is LineResult.Key -> keys += parsed.key
                is LineResult.Ignored -> ignored++
                LineResult.Empty -> Unit
            }
        }
        return ParseResult(keys, ignored)
    }

    // The binary treatments are for payloads that are not text:
    // a 1024-byte file of key text is a key file that happens to
    // be that size, and a 16-byte text snippet is not a binary
    // key. Content decides first; only a non-text payload of
    // exactly the game.key size gets that meaning.
    fun parseFile(bytes: ByteArray, name: String): ParseResult {
        decodeTextOrNull(bytes)?.let { return parseText(it) }
        if (bytes.size == KEY_SIZE) {
            return ParseResult(listOf(ParsedKey(key = bytes.toHex(), label = name)))
        }
        return parseText(bytes.toString(Charsets.UTF_8))
    }

    // Strict UTF-8 with no control characters besides tab and
    // line endings (a leading BOM is fine): what key text looks
    // like, and what a binary key does not. Null when the bytes
    // are not that; the one strict decode, whose result the text
    // path parses directly.
    private fun decodeTextOrNull(bytes: ByteArray): String? {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            return null
        }
        return if (text.all { ch ->
                ch == '\t' || ch == '\n' || ch == '\r' ||
                    (ch.code >= 0x20 && ch.code != 0x7F) || ch == BOM_CHAR
            }
        ) {
            text
        } else {
            null
        }
    }

    private sealed interface LineResult {
        data class Key(val key: ParsedKey) : LineResult
        data object Ignored : LineResult
        data object Empty : LineResult
    }

    private fun parseLine(line: String): LineResult {
        val commentAt = line.indexOfFirst { it == '#' || it == ';' }
        val body = if (commentAt >= 0) line.substring(0, commentAt) else line
        val comment = if (commentAt >= 0) line.substring(commentAt + 1).trim() else ""
        if (body.isBlank()) return LineResult.Empty

        val tokens = body.split(SEPARATORS).filter { it.isNotEmpty() }
        var keyToken: String? = null
        var titleId: String? = null
        var productCode: String? = null
        val leftover = ArrayList<String>()
        for (token in tokens) {
            when {
                keyToken == null && KEY_HEX.matches(token) -> keyToken = token
                titleId == null && TITLE_ID_HEX.matches(token) -> titleId = token.lowercase()
                productCode == null && PRODUCT_CODE.matches(token.uppercase()) ->
                    productCode = token.uppercase()
                // Later 32-hex tokens are not the key, but they are
                // not label text either; drop them rather than
                // showing a second key as a name.
                KEY_HEX.matches(token) -> Unit
                else -> leftover += token
            }
        }

        val label = (leftover + comment).filter { it.isNotBlank() }.joinToString(" ").trim()
        if (keyToken != null) {
            return LineResult.Key(
                ParsedKey(
                    key = keyToken.lowercase(),
                    label = label,
                    titleId = titleId,
                    productCode = productCode,
                ),
            )
        }

        // Cemu's rule: with spaces, tabs, '-' and '_' removed, a
        // 32-hex pre-comment part is a key written in spaced groups.
        val compact = body.filterNot { it == ' ' || it == '\t' || it == '-' || it == '_' }
        if (compact.isHexOfLength(32)) {
            return LineResult.Key(ParsedKey(key = compact.lowercase(), label = comment))
        }
        return LineResult.Ignored
    }

    private val BOM = BOM_CHAR.toString()
    private const val BOM_CHAR = 0xFEFF.toChar()
    private const val KEY_SIZE = 16
}
