package io.github.cia3ds.util

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter

internal fun panelLine(line: String): String {
    if (line.none { it == '\r' || it == '\n' }) return line
    return buildString(line.length) {
        for (c in line) {
            when (c) {
                '\r' -> append("\\r")
                '\n' -> append("\\n")
                else -> append(c)
            }
        }
    }
}

object LogStream {
    @Volatile private var writer: PrintWriter? = null

    private var rotated = false

    fun file(ctx: Context): File {
        val dir = ctx.cacheDir.resolve("decrypt-logs").apply { mkdirs() }
        return dir.resolve("current.log")
    }

    fun previousFile(ctx: Context): File {
        val dir = ctx.cacheDir.resolve("decrypt-logs").apply { mkdirs() }
        return dir.resolve("previous.log")
    }

    private fun rotateOnceLocked(ctx: Context) {
        if (rotated || writer != null) return
        val cur = file(ctx)
        if (!cur.exists() || cur.length() == 0L) {
            rotated = true
            return
        }
        val prev = previousFile(ctx)
        val done = runCatching {
            if (!cur.renameTo(prev)) {
                cur.copyTo(prev, overwrite = true)
                cur.delete()
            }
            !cur.exists()
        }.getOrDefault(false)
        if (done) rotated = true
    }

    @Synchronized
    fun readableFile(ctx: Context): File? {
        rotateOnceLocked(ctx)
        val cur = file(ctx)
        if (cur.exists() && cur.length() > 0) return cur
        val prev = previousFile(ctx)
        if (prev.exists() && prev.length() > 0) return prev
        return null
    }

    @Synchronized
    fun start(ctx: Context, header: List<String>) {
        runCatching { writer?.flush(); writer?.close() }
        writer = null
        rotateOnceLocked(ctx)
        val f = file(ctx)
        writer = runCatching { PrintWriter(FileWriter(f, false), false) }.getOrNull()
        header.forEach { line -> append(line) }
    }

    @Synchronized
    fun append(line: String) {
        val w = writer ?: return
        runCatching {
            w.println(panelLine(line))
            w.flush()
        }
    }

    @Synchronized
    fun appendUiLine(ctx: Context, line: String) {
        if (writer != null) {
            append(line)
            return
        }
        runCatching {
            val f = readableFile(ctx) ?: file(ctx)
            PrintWriter(FileWriter(f, true)).use { it.println(panelLine(line)) }
        }
    }

    @Synchronized
    fun stop() {
        runCatching { writer?.flush(); writer?.close() }
        writer = null
    }
}
