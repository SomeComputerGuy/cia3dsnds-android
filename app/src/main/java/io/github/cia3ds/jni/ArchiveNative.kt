// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.jni

object ArchiveStatus {
    const val OK = 0
    const val NOT_ARCHIVE = 1
    const val ENCRYPTED = 2
    const val MULTI_VOLUME = 3
    const val DICT_TOO_LARGE = 4
    const val CORRUPT = 5
    const val NEEDS_SEEK = 6
    const val TOO_MANY_ENTRIES = 7
    const val ENTRY_TOO_LARGE = 8
    const val CANCELLED = 9
    const val IO_ERROR = 10
    const val UNSUPPORTED = 11
    const val NOT_ENOUGH_SPACE = 12
}

interface ArchiveCallback {
    fun prefixBytesFor(name: ByteArray): Int
    fun tileWindowFor(name: ByteArray, prefix: ByteArray): IntArray?
    fun entryHead(
        name: ByteArray, head: ByteArray, entryIndex: Int, entrySize: Long,
    ): Boolean = false
    fun keepGoing(bytesDone: Long): Boolean
}

class ArchiveScanResult {
    @JvmField var status: Int = ArchiveStatus.IO_ERROR
    @JvmField var message: String? = null
    @JvmField var neededBytes: Long = 0L
    @JvmField var limitBytes: Long = 0L
    @JvmField var names: Array<ByteArray> = emptyArray()
    @JvmField var sizes: LongArray = LongArray(0)
    @JvmField var prefixes: Array<ByteArray?> = emptyArray()
    @JvmField var windows: Array<ByteArray?> = emptyArray()
    @JvmField var droppedNames: Array<ByteArray> = emptyArray()
}

class ArchiveExtractResult {
    @JvmField var status: Int = ArchiveStatus.IO_ERROR
    @JvmField var message: String? = null
    @JvmField var neededBytes: Long = 0L
    @JvmField var limitBytes: Long = 0L
    @JvmField var entryName: ByteArray = ByteArray(0)
}

object ArchiveNative {
    init { System.loadLibrary("cia3ds") }
    @JvmStatic external fun nativeScan(
        fd: Int, callback: ArchiveCallback, maxEntries: Long, maxEntryBytes: Long,
        maxTotalBytes: Long, maxRetainedPrefixBytes: Long, maxRetainedNameBytes: Long,
    ): ArchiveScanResult?
    @JvmStatic external fun nativeExtract(
        fd: Int, entryIndex: Int, expectedSize: Long, outFd: Int, callback: ArchiveCallback,
        maxEntries: Long, maxEntryBytes: Long, maxTotalBytes: Long, maxBytes: Long,
    ): ArchiveExtractResult?
}
