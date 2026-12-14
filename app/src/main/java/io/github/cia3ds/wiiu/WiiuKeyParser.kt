package io.github.cia3ds.wiiu

data class ParsedKey(
    val key: String,
    val label: String = "",
    val titleId: String? = null,
    val productCode: String? = null,
) {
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

    fun parseFile(bytes: ByteArray, name: String): ParseResult {
        decodeTextOrNull(bytes)?.let { return parseText(it) }
        if (bytes.size == KEY_SIZE) {
            return ParseResult(listOf(ParsedKey(key = bytes.toHex(), label = name)))
        }
        return parseText(bytes.toString(Charsets.UTF_8))
    }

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

        val meaningful = leftover.filter { token -> token.any { it != '-' && it != '_' } }
        val fragments = meaningful.map { token -> token.filterNot { it == '-' || it == '_' } }
        val usable = fragments.map { fragment ->
            fragment.length != 16 &&
                fragment.isNotEmpty() &&
                fragment.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        }
        var start = 0
        while (start < fragments.size) {
            if (!usable[start]) {
                start++
                continue
            }
            var end = start
            var length = 0
            while (end < fragments.size && usable[end]) {
                length += fragments[end].length
                end++
            }
            if (length == 32) {
                val remainder = meaningful.filterIndexed { index, _ -> index < start || index >= end }
                val remainderLabel =
                    (remainder + comment).filter { it.isNotBlank() }.joinToString(" ").trim()
                return LineResult.Key(
                    ParsedKey(
                        key = fragments.subList(start, end).joinToString("").lowercase(),
                        label = remainderLabel,
                        titleId = titleId,
                        productCode = productCode,
                    ),
                )
            }
            start = end
        }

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
