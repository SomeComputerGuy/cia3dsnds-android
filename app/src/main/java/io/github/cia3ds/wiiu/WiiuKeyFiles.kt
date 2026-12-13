package io.github.cia3ds.wiiu

import io.github.cia3ds.util.StreamTooLargeException
import io.github.cia3ds.util.readBytesCapped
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

    // A text key file past the 1 MiB cap (its own long-standing
    // message), and a vault source past one of its caps.
    data object TextTooLarge : KeyFilesRead
    data object TooLarge : KeyFilesRead
    data object Corrupt : KeyFilesRead
    data object ReadFailed : KeyFilesRead
}

private const val MAX_KEY_FILE_BYTES = 1024 * 1024

// The peek size: one tar header, which is also the Pushback buffer
// size and the vault sniff's peek (WiiuVaultParser.HEADER_BYTES).
private const val PEEK_BYTES = 512

// Reads every picked file by content: the first 512 bytes of each
// are peeked and pushed back, then the file is treated as a vault
// package (gzip or plain tar), a loose json, one ticket, or -
// anything else - exactly as before (text keys under the 1 MiB cap,
// a 16-byte binary key). Vault results merge
// into the same batch; the first failure ends the read and the
// caller stores nothing. A gzip file whose decompressed stream is
// not a tar, and a '[' file that does not parse as JSON, fall back
// to that text treatment instead of failing the batch: the sniff
// claims formats by their first bytes, and text can share them.
// `unwrapTitleKey` is called only when a ticket actually needs it.
// Each source is a display name with the opener for its stream, so
// the dispatch runs on plain streams (and unit tests) with no
// content resolver in sight; the caller owns opening and closing
// (the opener's stream is closed here once read).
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

    // The text treatment, for the unclaimed branch and for the two
    // fallbacks above: parses the bytes, merges any keys, and
    // returns the failure to stop the batch with, or null.
    fun textKeys(bytes: ByteArray, source: String): KeyFilesRead? {
        val parsed = WiiuKeyParser.parseFile(bytes, source)
        ignoredLines += parsed.ignoredLines
        parsed.keys.mapTo(items) { SourcedKey(it, source) }
        return null
    }

    // Peeks up to PEEK_BYTES from `stream` into `buffer` and pushes
    // them back, so the caller reads the stream from its start. The
    // one copy of the peek loop: each caller maps a failure here to
    // its own error kind. Returns the pushback stream and how many
    // bytes were peeked (the buffer holds them).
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

    // A gzip file: a package when its decompressed stream starts
    // with a tar header (or an empty tar's zero block), parsed as
    // one; anything else is a gzipped text key file and takes the
    // text treatment on the decompressed bytes. A stream that is
    // not gzip at all behind the magic is Corrupt, as a package
    // claimed by content failing to decompress always was.
    suspend fun readGzipped(
        raw: InputStream,
        source: String,
    ): KeyFilesRead? {
        val gunzipped = try {
            GZIPInputStream(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw VaultImportException(VaultImportError.Corrupt)
        }
        // use{}: closing the gzip stream ends its Inflater; closing
        // only the raw stream underneath would leave that to GC.
        return gunzipped.use {
            val head = ByteArray(PEEK_BYTES)
            val (pushed, headRead) = try {
                peek512(gunzipped, head)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw VaultImportException(VaultImportError.Corrupt)
            }
            val isPackage = headRead == head.size &&
                (WiiuVaultParser.isTarHeader(head) ||
                    head.all { it == 0.toByte() })
            if (isPackage) {
                merge(WiiuVaultParser.parseArchive(pushed, unwrapTitleKey), source)
                return@use null
            }
            val bytes = try {
                pushed.readBytesCapped(MAX_KEY_FILE_BYTES)
            } catch (e: StreamTooLargeException) {
                return@use KeyFilesRead.TextTooLarge
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw VaultImportException(VaultImportError.Corrupt)
            }
            textKeys(bytes, source)
        }
    }

    for ((name, open) in sources) {
        currentCoroutineContext().ensureActive()
        val raw = try {
            open()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return KeyFilesRead.ReadFailed
        } ?: return KeyFilesRead.ReadFailed
        val failure = raw.use { stream ->
            val header = ByteArray(PEEK_BYTES)
            val (peek, read) = try {
                peek512(stream, header)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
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
                            return@use KeyFilesRead.TooLarge
                        }
                        try {
                            merge(
                                WiiuVaultParser.parseJson(bytes.toString(Charsets.UTF_8)),
                                name,
                            )
                        } catch (e: VaultImportException) {
                            // Claimed as JSON by its first bytes but
                            // does not parse as one: fall back to the
                            // text parser on the same bytes (within
                            // the text cap), never a hard failure.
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
                            return@use KeyFilesRead.TooLarge
                        }
                        merge(WiiuVaultParser.parseTicket(bytes, unwrapTitleKey), name)
                    }
                    null -> {
                        val bytes = try {
                            peek.readBytesCapped(MAX_KEY_FILE_BYTES)
                        } catch (e: StreamTooLargeException) {
                            return@use KeyFilesRead.TextTooLarge
                        }
                        val failure = textKeys(bytes, name)
                        if (failure != null) return@use failure
                    }
                }
            } catch (e: VaultImportException) {
                return@use when (e.error) {
                    VaultImportError.TooLarge -> KeyFilesRead.TooLarge
                    VaultImportError.Corrupt -> KeyFilesRead.Corrupt
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@use KeyFilesRead.ReadFailed
            }
            null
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
