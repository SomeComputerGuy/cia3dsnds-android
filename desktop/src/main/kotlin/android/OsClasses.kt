package android.os

import io.github.cia3ds.desktop.DesktopFiles
import io.github.cia3ds.desktop.NativeFs
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities

object Build {
    const val MANUFACTURER = ""
    const val MODEL = ""

    object VERSION {
        const val SDK_INT = 24
    }

    object VERSION_CODES {
        const val O = 26
        const val Q = 29
        const val S = 31
        const val TIRAMISU = 33
    }
}

interface IBinder

open class Binder : IBinder

class Bundle

class Looper private constructor() {
    companion object {
        private val main = Looper()
        fun getMainLooper(): Looper = main
    }
}

class Handler(@Suppress("UNUSED_PARAMETER") looper: Looper) {
    fun post(action: () -> Unit): Boolean {
        SwingUtilities.invokeLater(action)
        return true
    }
}

class PowerManager {
    fun newWakeLock(level: Int, tag: String): WakeLock = WakeLock()

    class WakeLock {
        var isHeld = false
            private set

        fun setReferenceCounted(value: Boolean) = Unit

        fun acquire(timeout: Long) {
            isHeld = true
        }

        fun release() {
            isHeld = false
        }
    }

    companion object {
        const val PARTIAL_WAKE_LOCK = 1
    }
}

class StatFs(path: String) {
    private val store = Files.getFileStore(Path.of(path))
    val availableBytes: Long = store.usableSpace
    val totalBytes: Long = store.totalSpace
}

class ParcelFileDescriptor internal constructor(private var number: Int) : Closeable {
    val fd: Int
        get() {
            check(number >= 0) { "Already closed" }
            return number
        }

    val fileDescriptor: ParcelFileDescriptor get() = this

    val statSize: Long get() = NativeFs.size(fd).coerceAtLeast(-1)

    fun dup(): ParcelFileDescriptor {
        val copy = NativeFs.dup(fd)
        if (copy < 0) throw IOException(NativeFs.errorText(-copy))
        return ParcelFileDescriptor(copy)
    }

    fun detachFd(): Int = fd.also { number = -1 }

    override fun close() {
        if (number < 0) return
        val result = NativeFs.close(number)
        number = -1
        if (result < 0) throw IOException(NativeFs.errorText(-result))
    }

    class AutoCloseInputStream(private val pfd: ParcelFileDescriptor) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = NativeFs.read(pfd.fd, b, off, len)
            if (n < 0) throw IOException(NativeFs.errorText(-n))
            return if (n == 0) -1 else n
        }

        override fun close() = pfd.close()
    }

    class AutoCloseOutputStream(private val pfd: ParcelFileDescriptor) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            val n = NativeFs.write(pfd.fd, b, off, len)
            if (n < 0) {
                throw IOException(
                    NativeFs.errorText(-n),
                    android.system.ErrnoException("write", -n),
                )
            }
        }

        override fun close() = pfd.close()
    }

    companion object {
        const val MODE_READ_ONLY = 0x10000000
        const val MODE_WRITE_ONLY = 0x20000000
        const val MODE_READ_WRITE = 0x30000000
        const val MODE_CREATE = 0x08000000
        const val MODE_TRUNCATE = 0x04000000

        fun open(file: File, mode: Int): ParcelFileDescriptor {
            val writable = mode and MODE_WRITE_ONLY != 0
            if (writable) DesktopFiles.markWritten(file)
            val fd = NativeFs.open(
                file.absolutePath,
                writable,
                mode and MODE_CREATE != 0,
                mode and MODE_TRUNCATE != 0,
            )
            if (fd < 0) {
                throw FileNotFoundException("${file.path}: ${NativeFs.errorText(-fd)}")
            }
            return ParcelFileDescriptor(fd)
        }

        internal fun parseMode(mode: String): Int = when (mode) {
            "r" -> MODE_READ_ONLY
            "w", "wt" -> MODE_WRITE_ONLY or MODE_CREATE or MODE_TRUNCATE
            "wa" -> MODE_WRITE_ONLY or MODE_CREATE
            "rw" -> MODE_READ_WRITE or MODE_CREATE
            "rwt" -> MODE_READ_WRITE or MODE_CREATE or MODE_TRUNCATE
            else -> throw IllegalArgumentException("Invalid mode: $mode")
        }
    }
}
