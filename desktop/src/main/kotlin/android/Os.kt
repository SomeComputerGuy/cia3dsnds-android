package android.system

import android.os.ParcelFileDescriptor
import io.github.cia3ds.desktop.NativeFs
import java.nio.file.Files
import java.nio.file.Path

class ErrnoException(functionName: String, @JvmField val errno: Int) :
    Exception("$functionName failed: ${NativeFs.errorText(errno)}")

object OsConstants {
    const val ENOSPC = 28
    const val O_RDONLY = 0
    const val SEEK_SET = 0
    const val SEEK_CUR = 1
    const val SEEK_END = 2
    private const val S_IFREG = 0x8000

    fun S_ISREG(mode: Int): Boolean = mode and 0xF000 == S_IFREG

    internal fun modeOf(regular: Boolean): Int = if (regular) S_IFREG else 0
}

class StructStat(@JvmField val st_mode: Int, @JvmField val st_size: Long)

class StructStatVfs(@JvmField val f_fsid: Long)

object Os {
    fun fstat(pfd: ParcelFileDescriptor): StructStat {
        val size = NativeFs.size(pfd.fd)
        return StructStat(OsConstants.modeOf(size >= 0), size.coerceAtLeast(0))
    }

    fun lseek(pfd: ParcelFileDescriptor, offset: Long, whence: Int): Long =
        checked("lseek", NativeFs.seek(pfd.fd, offset, whence))

    fun open(path: String, flags: Int, mode: Int): Int =
        checked("open", NativeFs.open(path, false, false, false).toLong()).toInt()

    fun close(fd: Int) {
        checked("close", NativeFs.close(fd).toLong())
    }

    fun statvfs(path: String): StructStatVfs {
        val target = Path.of(path).toRealPath()
        val device = runCatching { Files.getAttribute(target, "unix:dev") as Long }
            .getOrElse { target.root.toString().uppercase().hashCode().toLong() }
        return StructStatVfs(device)
    }

    private fun checked(name: String, result: Long): Long {
        if (result < 0) throw ErrnoException(name, (-result).toInt())
        return result
    }
}
