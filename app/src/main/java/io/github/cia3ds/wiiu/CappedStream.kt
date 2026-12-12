package io.github.cia3ds.wiiu

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

// Thrown by readBytesCapped when a stream carries more than the
// caller's cap. bytesRead is how much had been read when the cap
// was crossed (one buffer past the cap at most), so it is a lower
// bound on the stream's real size.
internal class StreamTooLargeException(val bytesRead: Int) :
    IOException("stream is larger than the cap")

// Reads a whole stream into memory, refusing more than maxBytes.
// The three capped reads in this feature (the URL download, the
// key-file import and the console-file import) share this one
// behaviour instead of each hand-rolling its own loop: past the
// cap, StreamTooLargeException carries how far the read got.
internal fun InputStream.readBytesCapped(maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) throw StreamTooLargeException(total)
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

// Lowercase hex, the form keys are stored and compared in. The one
// spelling in this package: the key parser and the vault both
// render key bytes through it.
internal fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
    }
    return sb.toString()
}

private const val HEX_DIGITS = "0123456789abcdef"
