package io.github.cia3ds.wiiu

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

// Thrown by readBytesCapped when a stream carries more than the
// caller's cap.
internal class StreamTooLargeException : IOException("stream is larger than the cap")

// Reads a whole stream into memory, refusing more than maxBytes.
// The two capped reads in this feature (the URL download and the
// key-file import) share this one behaviour instead of each
// hand-rolling its own loop.
internal fun InputStream.readBytesCapped(maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) throw StreamTooLargeException()
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

// Lowercase hex, the form keys are stored and compared in. The one
// spelling in this package: the key store, the key parser and the
// vault all encode, decode and validate hex through these three
// helpers instead of keeping their own digit sets.
internal fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
    }
    return sb.toString()
}

// Decodes a hex string of exactly byteCount bytes (either case),
// or null when it is not that.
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

// True when this string is exactly `length` hex characters (either
// case).
internal fun String.isHexOfLength(length: Int): Boolean =
    this.length == length && all { it in HEX_CHARS }

private const val HEX_DIGITS = "0123456789abcdef"
private const val HEX_CHARS = "0123456789abcdefABCDEF"
