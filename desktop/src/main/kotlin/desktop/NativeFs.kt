package io.github.cia3ds.desktop

object NativeFs {
    init {
        System.loadLibrary("cia3ds")
    }

    external fun open(path: String, writable: Boolean, create: Boolean, truncate: Boolean): Int
    external fun close(fd: Int): Int
    external fun dup(fd: Int): Int
    external fun seek(fd: Int, offset: Long, whence: Int): Long
    external fun size(fd: Int): Long
    external fun read(fd: Int, buffer: ByteArray, offset: Int, length: Int): Int
    external fun write(fd: Int, buffer: ByteArray, offset: Int, length: Int): Int
    external fun path(fd: Int): String?
    external fun errorText(error: Int): String
}
