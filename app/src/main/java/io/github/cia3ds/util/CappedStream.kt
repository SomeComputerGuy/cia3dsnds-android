package io.github.cia3ds.util

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

internal class StreamTooLargeException : IOException("stream is larger than the cap")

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
