package io.github.cia3ds.util

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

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

    private val uiLineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val uiLinesLaunched = AtomicInteger(0)
    private val uiLinesCompleted = AtomicInteger(0)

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

    fun start(ctx: Context, header: List<String>) {
        drainUiLines()
        synchronized(this) {
            runCatching { writer?.flush(); writer?.close() }
            writer = null
            rotateOnceLocked(ctx)
            val f = file(ctx)
            runCatching { f.parentFile?.mkdirs() }
            writer = runCatching { PrintWriter(FileWriter(f, false), false) }.getOrNull()
            header.forEach { line -> append(line) }
        }
    }

    @Synchronized
    fun append(line: String) {
        val w = writer ?: return
        runCatching {
            w.println(panelLine(line))
            w.flush()
        }
    }

    fun appendUiLine(ctx: Context, line: String) {
        uiLinesLaunched.incrementAndGet()
        uiLineScope.launch {
            try {
                writeUiLine(ctx, line)
            } finally {
                uiLinesCompleted.incrementAndGet()
            }
        }
    }

    private fun drainUiLines() {
        while (true) {
            val barrier = uiLineScope.async { }
            runBlocking { barrier.await() }
            if (uiLinesLaunched.get() == uiLinesCompleted.get()) return
        }
    }

    @Synchronized
    private fun writeUiLine(ctx: Context, line: String) {
        val w = writer
        if (w != null) {
            runCatching {
                w.println(panelLine(line))
                w.flush()
            }
            return
        }
        runCatching {
            val f = readableFile(ctx) ?: file(ctx)
            f.parentFile?.mkdirs()
            PrintWriter(FileWriter(f, true)).use {
                it.println(panelLine(line))
                it.flush()
            }
        }
    }

    fun stop() {
        drainUiLines()
        synchronized(this) {
            runCatching { writer?.flush(); writer?.close() }
            writer = null
        }
    }
}
