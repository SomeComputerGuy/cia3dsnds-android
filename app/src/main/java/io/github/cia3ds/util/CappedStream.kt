package io.github.cia3ds.util

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

// Thrown by readBytesCapped when a stream carries more than the
// caller's cap.
internal class StreamTooLargeException : IOException("stream is larger than the cap")

// Reads a whole stream into memory, refusing more than maxBytes.
// The capped reads that need one shared behaviour (the key-file
// importer's per-format caps) use this instead of each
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
