package io.github.cia3ds.wiiu

internal fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
    }
    return sb.toString()
}

internal fun String.hexToBytesOrNull(byteCount: Int): ByteArray? {
    if (length != byteCount * 2) return null
    val out = ByteArray(byteCount)
    for (i in 0 until byteCount) {
        val hi = HEX_DIGITS.indexOf(this[2 * i].lowercaseChar())
        val lo = HEX_DIGITS.indexOf(this[2 * i + 1].lowercaseChar())
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

internal fun String.isHexOfLength(length: Int): Boolean =
    this.length == length && all { it in HEX_CHARS }

private const val HEX_DIGITS = "0123456789abcdef"
private const val HEX_CHARS = "0123456789abcdefABCDEF"
