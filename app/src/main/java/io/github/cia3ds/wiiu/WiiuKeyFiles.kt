package io.github.cia3ds.wiiu

import io.github.cia3ds.util.StreamTooLargeException
import io.github.cia3ds.util.readBytesCapped
import io.github.cia3ds.util.withStreamCloseOnCancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream

sealed interface KeyFilesRead {
    data class Success(
        val items: List<SourcedKey>,
        val ignoredLines: Int,
        val ignoredEntries: Int,
        val skippedPersonalized: Int,
    ) : KeyFilesRead

    data object TextTooLarge : KeyFilesRead
    data object TooLarge : KeyFilesRead
    data object Corrupt : KeyFilesRead
    data object ReadFailed : KeyFilesRead
}

private const val MAX_KEY_FILE_BYTES = 1024 * 1024

private const val PEEK_BYTES = 512

suspend fun readKeyFiles(
    sources: List<Pair<String, () -> InputStream?>>,
    unwrapTitleKey: (encryptedKey: ByteArray, titleId: ByteArray) -> ByteArray?,
): KeyFilesRead {
    val items = ArrayList<SourcedKey>()
    var ignoredLines = 0
    var ignoredEntries = 0
    var skippedPersonalized = 0

    fun merge(result: VaultParseResult, source: String) {
        result.keys.mapTo(items) { SourcedKey(it, source) }
        ignoredEntries += result.ignoredEntries
        skippedPersonalized += result.skippedPersonalized
    }

    fun textKeys(bytes: ByteArray, source: String): KeyFilesRead? {
        val parsed = WiiuKeyParser.parseFile(bytes, source)
        ignoredLines += parsed.ignoredLines
        parsed.keys.mapTo(items) { SourcedKey(it, source) }
        return null
    }

    suspend fun peek512(
        stream: InputStream,
        buffer: ByteArray,
    ): Pair<PushbackInputStream, Int> {
        val pushed = PushbackInputStream(stream, buffer.size)
        var read = 0
        while (read < buffer.size) {
            currentCoroutineContext().ensureActive()
            val n = pushed.read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        pushed.unread(buffer, 0, read)
        return pushed to read
    }

    suspend fun readGzipped(
        raw: InputStream,
        source: String,
    ): KeyFilesRead? {
        val gunzipped = try {
            GZIPInputStream(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw VaultImportException(VaultImportError.Corrupt)
        }
        return gunzipped.use {
            val head = ByteArray(PEEK_BYTES)
            val (pushed, headRead) = try {
                peek512(gunzipped, head)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw VaultImportException(VaultImportError.Corrupt)
            }
            val isPackage = headRead == head.size &&
                (WiiuVaultParser.isTarHeader(head) ||
                    head.all { it == 0.toByte() })
            if (isPackage) {
                merge(WiiuVaultParser.parseArchive(pushed, unwrapTitleKey), source)
                return@use null
            }
            when (WiiuVaultParser.sniff(head, headRead)) {
                VaultKind.Json -> {
                    val bytes = try {
                        pushed.readBytesCapped(WiiuVaultParser.MAX_JSON_BYTES)
                    } catch (e: StreamTooLargeException) {
                        currentCoroutineContext().ensureActive()
                        return@use KeyFilesRead.TooLarge
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        throw VaultImportException(VaultImportError.Corrupt)
                    }
                    try {
                        merge(
                            WiiuVaultParser.parseJson(bytes.toString(Charsets.UTF_8)),
                            source,
                        )
                    } catch (e: VaultImportException) {
                        if (e.error != VaultImportError.Corrupt ||
                            bytes.size > MAX_KEY_FILE_BYTES
                        ) {
                            throw e
                        }
                        val failure = textKeys(bytes, source)
                        if (failure != null) return@use failure
                    }
                }
                VaultKind.Ticket -> {
                    val bytes = try {
                        pushed.readBytesCapped(WiiuVaultParser.MAX_TICKET_BYTES)
                    } catch (e: StreamTooLargeException) {
                        currentCoroutineContext().ensureActive()
                        return@use KeyFilesRead.TooLarge
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        throw VaultImportException(VaultImportError.Corrupt)
                    }
                    merge(WiiuVaultParser.parseTicket(bytes, unwrapTitleKey), source)
                }
                else -> {
                    val bytes = try {
                        pushed.readBytesCapped(MAX_KEY_FILE_BYTES)
                    } catch (e: StreamTooLargeException) {
                        currentCoroutineContext().ensureActive()
                        return@use KeyFilesRead.TextTooLarge
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        throw VaultImportException(VaultImportError.Corrupt)
                    }
                    val failure = textKeys(bytes, source)
                    if (failure != null) return@use failure
                }
            }
            null
        }
    }

    for ((name, open) in sources) {
        currentCoroutineContext().ensureActive()
        val raw = try {
            open()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return KeyFilesRead.ReadFailed
        } ?: return KeyFilesRead.ReadFailed
        val failure = withStreamCloseOnCancel(raw) {
            raw.use { stream ->
                val header = ByteArray(PEEK_BYTES)
                val (peek, read) = try {
                    peek512(stream, header)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    return@use KeyFilesRead.ReadFailed
                }
                try {
                    when (WiiuVaultParser.sniff(header, read)) {
                        VaultKind.GzipTar -> {
                            val failure = readGzipped(peek, name)
                            if (failure != null) return@use failure
                        }
                        VaultKind.Tar ->
                            merge(WiiuVaultParser.parseArchive(peek, unwrapTitleKey), name)
                        VaultKind.Json -> {
                            val bytes = try {
                                peek.readBytesCapped(WiiuVaultParser.MAX_JSON_BYTES)
                            } catch (e: StreamTooLargeException) {
                                currentCoroutineContext().ensureActive()
                                return@use KeyFilesRead.TooLarge
                            }
                            try {
                                merge(
                                    WiiuVaultParser.parseJson(bytes.toString(Charsets.UTF_8)),
                                    name,
                                )
                            } catch (e: VaultImportException) {
                                if (e.error != VaultImportError.Corrupt ||
                                    bytes.size > MAX_KEY_FILE_BYTES
                                ) {
                                    throw e
                                }
                                val failure = textKeys(bytes, name)
                                if (failure != null) return@use failure
                            }
                        }
                        VaultKind.Ticket -> {
                            val bytes = try {
                                peek.readBytesCapped(WiiuVaultParser.MAX_TICKET_BYTES)
                            } catch (e: StreamTooLargeException) {
                                currentCoroutineContext().ensureActive()
                                return@use KeyFilesRead.TooLarge
                            }
                            merge(WiiuVaultParser.parseTicket(bytes, unwrapTitleKey), name)
                        }
                        null -> {
                            val bytes = try {
                                peek.readBytesCapped(MAX_KEY_FILE_BYTES)
                            } catch (e: StreamTooLargeException) {
                                currentCoroutineContext().ensureActive()
                                return@use KeyFilesRead.TextTooLarge
                            }
                            val failure = textKeys(bytes, name)
                            if (failure != null) return@use failure
                        }
                    }
                } catch (e: VaultImportException) {
                    currentCoroutineContext().ensureActive()
                    return@use when (e.error) {
                        VaultImportError.TooLarge -> KeyFilesRead.TooLarge
                        VaultImportError.Corrupt -> KeyFilesRead.Corrupt
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    return@use KeyFilesRead.ReadFailed
                }
                null
            }
        }
        if (failure != null) return failure
    }
    return KeyFilesRead.Success(
        items = items,
        ignoredLines = ignoredLines,
        ignoredEntries = ignoredEntries,
        skippedPersonalized = skippedPersonalized,
    )
}
