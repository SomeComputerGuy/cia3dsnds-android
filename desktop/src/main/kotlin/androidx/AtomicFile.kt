package androidx.core.util

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class AtomicFile(private val base: File) {
    private val pending = File(base.path + ".new")

    fun startWrite(): FileOutputStream = FileOutputStream(pending)

    fun finishWrite(out: FileOutputStream) {
        out.fd.sync()
        out.close()
        Files.move(
            pending.toPath(), base.toPath(),
            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
        )
    }

    fun failWrite(out: FileOutputStream) {
        out.close()
        pending.delete()
    }
}
