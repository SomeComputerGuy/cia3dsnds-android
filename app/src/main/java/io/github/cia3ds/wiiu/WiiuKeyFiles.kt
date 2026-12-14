package io.github.cia3ds.wiiu

import io.github.cia3ds.util.StreamTooLargeException
import io.github.cia3ds.util.readBytesCapped
import io.github.cia3ds.util.readPrefixBytes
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

private class CappedTooLarge(val result: KeyFilesRead) : Exception()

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

    fun textKeys(bytes: ByteArray, source: String) {
        val parsed = WiiuKeyParser.parseFile(bytes, source)
        ignoredLines += parsed.ignoredLines
        parsed.keys.mapTo(items) { SourcedKey(it, source) }
    }

    suspend fun peek512(stream: InputStream): Pair<PushbackInputStream, ByteArray> {
        val pushed = PushbackInputStream(stream, PEEK_BYTES)
        val bytes = readPrefixBytes(pushed, PEEK_BYTES)
        pushed.unread(bytes)
        return pushed to bytes
    }

    suspend fun readKind(
        stream: InputStream,
        source: String,
        kind: VaultKind?,
        corruptOnReadError: Boolean,
    ): KeyFilesRead? {
        suspend fun readCapped(cap: Int, tooLarge: KeyFilesRead): ByteArray {
            return try {
                stream.readBytesCapped(cap)
            } catch (e: StreamTooLargeException) {
                currentCoroutineContext().ensureActive()
                throw CappedTooLarge(tooLarge)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!corruptOnReadError) throw e
                currentCoroutineContext().ensureActive()
                throw VaultImportException(VaultImportError.Corrupt)
            }
        }
        return try {
            when (kind) {
                VaultKind.Json -> {
                    val bytes = readCapped(WiiuVaultParser.MAX_JSON_BYTES, KeyFilesRead.TooLarge)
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
                        textKeys(bytes, source)
                    }
                    null
                }
                VaultKind.Ticket -> {
                    val bytes = readCapped(
                        WiiuVaultParser.MAX_TICKET_BYTES, KeyFilesRead.TooLarge,
                    )
                    merge(WiiuVaultParser.parseTicket(bytes, unwrapTitleKey), source)
                    null
                }
                else -> {
                    val bytes = readCapped(MAX_KEY_FILE_BYTES, KeyFilesRead.TextTooLarge)
                    textKeys(bytes, source)
                    null
                }
            }
        } catch (e: CappedTooLarge) {
            e.result
        }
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
            val (pushed, head) = try {
                peek512(gunzipped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw VaultImportException(VaultImportError.Corrupt)
            }
            val isPackage = head.size == PEEK_BYTES &&
                (WiiuVaultParser.isTarHeader(head) ||
                    head.all { it == 0.toByte() })
            if (isPackage) {
                merge(WiiuVaultParser.parseArchive(pushed, unwrapTitleKey), source)
                return@use null
            }
            readKind(pushed, source, WiiuVaultParser.sniff(head), corruptOnReadError = true)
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
                val (peek, header) = try {
                    peek512(stream)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    return@use KeyFilesRead.ReadFailed
                }
                try {
                    when (val kind = WiiuVaultParser.sniff(header)) {
                        VaultKind.GzipTar -> {
                            val failure = readGzipped(peek, name)
                            if (failure != null) return@use failure
                        }
                        VaultKind.Tar ->
                            merge(WiiuVaultParser.parseArchive(peek, unwrapTitleKey), name)
                        else -> {
                            val failure = readKind(
                                peek, name, kind, corruptOnReadError = false,
                            )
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
