package io.github.cia3ds.wiiu

import android.content.Context
import android.net.Uri
import androidx.core.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream

// The console files a user can drop into the app. otp.bin carries
// the Wii U common key; seeprom.bin is kept only because users have
// it from a console dump (disc images do not need it).
enum class ConsoleFile(val fileName: String, val expectedSize: Int) {
    Otp("otp.bin", 1024),
    Seeprom("seeprom.bin", 512),
}

// Which job a stored key turned out to do, once a probe matched it.
// A title key is a ticket's title key already unwrapped, matched to
// a disc title by titleId; a disc key matches by trial decryption;
// a common key unwraps tickets.
enum class KeyRole(val jsonName: String) {
    Disc("disc"),
    Title("title"),
    Common("common"),
}

data class WiiuKey(
    val key: String,
    val label: String,
    val source: String,
    val addedAt: Long,
    val titleId: String? = null,
    val productCode: String? = null,
    val role: KeyRole? = null,
    val matchedProduct: String? = null,
    val matchedName: String? = null,
    val matchedAt: Long? = null,
) {
    // A stored key holds a secret; keep its toString() from ever
    // printing the whole value into a log or a state dump.
    override fun toString(): String =
        "WiiuKey(key=${key.take(4)}…, label=$label, source=$source, addedAt=$addedAt, " +
            "titleId=$titleId, productCode=$productCode, role=$role, " +
            "matchedProduct=$matchedProduct, matchedName=$matchedName, matchedAt=$matchedAt)"
}

// One key a probe matched, as handed to recordMatches. product
// and name may be null when the probe learned nothing new then.
data class KeyMatch(
    val key: String,
    val role: KeyRole,
    val product: String? = null,
    val name: String? = null,
) {
    override fun toString(): String =
        "KeyMatch(key=${key.take(4)}…, role=$role, product=$product, name=$name)"
}

data class AddResult(val added: Int, val alreadyStored: Int)

// One parsed key with the source it was imported from, for batches
// spanning several picked files. The parsed key holds a secret; its
// toString() already prints only a prefix of it.
data class SourcedKey(val parsed: ParsedKey, val source: String)

data class ConsoleFileInfo(val size: Int, val importedAt: Long)

sealed interface ConsoleImportResult {
    data class Success(val size: Int) : ConsoleImportResult
    // actual is the exact size when the file was too small; for a
    // too-large file the copy stops early, so actual is only a
    // lower bound greater than expected.
    data class WrongSize(val expected: Int, val actual: Int) : ConsoleImportResult
    data object Failed : ConsoleImportResult
}

// Where a candidate key came from, parallel to the key bytes in
// KeyCandidates: a probe hit at index i is either the otp.bin common
// key or the database key with that hex value.
sealed interface KeyOrigin {
    data object Otp : KeyOrigin

    data class Db(val key: String) : KeyOrigin {
        override fun toString(): String = "Db(key=${key.take(4)}…)"
    }
}

// Candidate keys for a probe, in trial order: the otp.bin common
// key first when stored, then every database key. titleIds is
// parallel to keys: the title ID a key belongs to, or 0 when it has
// none (the otp.bin common key's entry is 0). origins[i] says where
// keys[i] came from, so a probe hit at index i maps back.
class KeyCandidates(
    val keys: List<ByteArray>,
    val titleIds: LongArray,
    val origins: List<KeyOrigin>,
) {
    fun originAt(index: Int): KeyOrigin? = origins.getOrNull(index)
    fun titleIdAt(index: Int): Long = titleIds.getOrElse(index) { 0L }
}

// The user's Wii U keys and console files, in filesDir/wiiu/:
// otp.bin and seeprom.bin as raw copies, the key database as a JSON
// array written through AtomicFile (a interrupted write leaves the
// previous file intact). One instance per process; every operation
// runs off the main thread under one mutex, and `revision` bumps on
// every change so screens can re-read. wiiu/ is excluded from cloud
// backup and device transfer (see the backup rules): these are
// console-unique secrets. Key values are never logged. The key
// database is loaded from keys.json once per process and then kept
// as an immutable snapshot in memory, replaced wholesale on every
// change, so keys()/candidates() never re-read the file: with
// several thousand stored keys, re-reading per probe would cost far
// more than the probe itself. The decoded candidate bytes and
// parsed title IDs are part of that snapshot, built when it is
// replaced, and the otp.bin common key is cached alongside it
// (invalidated by import/remove), so candidates() does no per-probe
// decoding or file reading. An unreadable keys.json is never
// silently treated as an empty database: unparseable content is
// quarantined to keys.json.bad (starting fresh beside it), and a
// file that cannot be read or quarantined blocks persistence
// until it can. Either way `loadError` is true while the database
// on disk could not be loaded, so a screen can say it is
// unreadable instead of claiming it holds no keys; the failure
// itself is cached like a successful load (no file re-read per
// probe) and retried only by the next explicit store action
// (add, delete, recordMatches).
class WiiuKeyStore internal constructor(
    private val dir: File,
    private val openStream: (Uri) -> InputStream?,
) {

    private val keysFile = File(dir, KEYS_FILE)
    private val mutex = Mutex()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    // True while the keys.json on disk could not be loaded: either
    // it did not parse and was quarantined (the in-memory database
    // then starts fresh beside the kept-aside copy), or it could
    // not be read or quarantined at all (nothing may be persisted
    // over it). keys() then returns empty without claiming the
    // database is empty; the failure is cached and retried only
    // on an explicit store action (see keysLocked). Entering or
    // leaving this state bumps `revision`, the flow screens
    // already collect, so they re-read and can show the state.
    private val _loadError = MutableStateFlow(false)
    val loadError: StateFlow<Boolean> = _loadError.asStateFlow()

    // A failed load, cached: while set, keysLocked returns empty
    // without touching the file again. Cleared when a load (or a
    // retry forced by retryLoad) succeeds.
    private var loadFailureCached = false

    // Set by explicit store actions (addAll, delete,
    // recordMatches) so their keysLocked call retries a cached
    // failure instead of serving the empty placeholder.
    private var retryLoad = false

    // The in-memory snapshot of keys.json: loaded on first use under
    // the mutex, then replaced (never mutated) on every change, so
    // the list handed out by keys() stays valid afterwards.
    // cachedDecoded is built alongside it (see the class comment).
    @Volatile
    private var cachedKeys: List<WiiuKey>? = null

    @Volatile
    private var cachedDecoded: List<DecodedKey>? = null

    // True while keys.json exists but could not be read or
    // quarantined: nothing may be persisted over it. Cleared by the
    // next successful load. Callers hold the mutex.
    private var keysUnreadable = false

    // otp.bin's common key, read once and cached until an otp.bin
    // import or removal invalidates it. otpCommonLoaded separates
    // "not read yet" from "read, and there is none".
    private var otpCommonLoaded = false
    private var otpCommonKey: ByteArray? = null

    // A database key decoded for probing: its hex key, its 16
    // bytes and its title ID (0 when none). Built when the row
    // snapshot is replaced, never per probe.
    private class DecodedKey(
        val key: String,
        val bytes: ByteArray,
        val titleId: Long,
        val role: KeyRole?,
    )

    suspend fun keys(): List<WiiuKey> = withContext(Dispatchers.IO) {
        mutex.withLock { keysLocked() }
    }

    // Re-importing a stored key counts as already stored and keeps
    // the existing row, filling its label, titleId and productCode
    // when they are empty (a product code with no label seeds the
    // label, so the row is identifiable in the key browser). The
    // whole batch is one file write and one revision bump.
    suspend fun add(parsed: List<ParsedKey>, source: String): AddResult =
        addAll(parsed.map { SourcedKey(it, source) })

    // add() for a batch spanning several picked files, each key
    // keeping its own file as its source: still one file write and
    // one revision bump for the whole import.
    suspend fun addAll(items: List<SourcedKey>): AddResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                retryLoad = true
                val rows = keysLocked().toMutableList()
                val indexByKey = HashMap<String, Int>(rows.size * 2)
                rows.forEachIndexed { index, row ->
                    if (row.key !in indexByKey) indexByKey[row.key] = index
                }
                var added = 0
                var alreadyStored = 0
                var changed = false
                for (item in items) {
                    val candidate = item.parsed
                    val hex = candidate.key.lowercase()
                    val index = indexByKey[hex]
                    if (index != null) {
                        alreadyStored++
                        val existing = rows[index]
                        var updated = existing
                        if (updated.label.isEmpty()) {
                            val fill = candidate.label.ifEmpty { candidate.productCode.orEmpty() }
                            if (fill.isNotEmpty()) {
                                updated = updated.copy(label = fill)
                            }
                        }
                        if (updated.titleId == null && candidate.titleId != null) {
                            updated = updated.copy(titleId = candidate.titleId.lowercase())
                        }
                        if (updated.productCode == null && candidate.productCode != null) {
                            updated = updated.copy(productCode = candidate.productCode)
                        }
                        if (updated !== existing) {
                            rows[index] = updated
                            changed = true
                        }
                    } else {
                        indexByKey[hex] = rows.size
                        rows += WiiuKey(
                            key = hex,
                            label = candidate.label.ifEmpty { candidate.productCode.orEmpty() },
                            source = item.source,
                            addedAt = System.currentTimeMillis(),
                            titleId = candidate.titleId?.lowercase(),
                            productCode = candidate.productCode,
                        )
                        added++
                        changed = true
                    }
                }
                if (changed) {
                    persistLocked(rows)
                    bump()
                }
                AddResult(added, alreadyStored)
            }
        }

    suspend fun delete(keys: Collection<String>) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                retryLoad = true
                val drop = keys.mapTo(HashSet()) { it.lowercase() }
                val rows = keysLocked()
                val kept = rows.filterNot { it.key in drop }
                if (kept.size != rows.size) {
                    persistLocked(kept)
                    bump()
                }
            }
        }
    }

    // Records every match one probe made, in one write and at most
    // one revision bump. A match that changes nothing on its row
    // (same role, product and name, already timestamped) is a
    // no-op, here in the store rather than in every caller, so
    // re-probing a settled disc neither rewrites keys.json nor
    // bumps the revision into another probe.
    suspend fun recordMatches(matches: List<KeyMatch>) {
        if (matches.isEmpty()) return
        withContext(Dispatchers.IO) {
            mutex.withLock {
                retryLoad = true
                val rows = keysLocked().toMutableList()
                val indexByKey = HashMap<String, Int>(rows.size * 2)
                rows.forEachIndexed { index, row ->
                    if (row.key !in indexByKey) indexByKey[row.key] = index
                }
                var changed = false
                for (match in matches) {
                    val index = indexByKey[match.key.lowercase()] ?: continue
                    val existing = rows[index]
                    val product = match.product ?: existing.matchedProduct
                    val name = match.name ?: existing.matchedName
                    val unchanged = existing.role == match.role &&
                        existing.matchedProduct == product &&
                        existing.matchedName == name &&
                        existing.matchedAt != null
                    if (!unchanged) {
                        rows[index] = existing.copy(
                            role = match.role,
                            matchedProduct = product,
                            matchedName = name,
                            matchedAt = System.currentTimeMillis(),
                        )
                        changed = true
                    }
                }
                if (changed) {
                    persistLocked(rows)
                    bump()
                }
            }
        }
    }

    // Copies the picked file in through AtomicFile, checks its
    // size, and commits it atomically; a file of any other size is
    // refused and the previous copy kept, as is a copy that fails
    // for any reason. The picked file is read before the mutex is
    // taken: a slow or hung provider must not block probes behind
    // a database lock, and only the commit (and the otp cache
    // invalidation) needs it.
    suspend fun importConsoleFile(kind: ConsoleFile, uri: Uri): ConsoleImportResult =
        importConsoleFile(kind) { openStream(uri) }

    internal suspend fun importConsoleFile(
        kind: ConsoleFile,
        open: () -> InputStream?,
    ): ConsoleImportResult =
        withContext(Dispatchers.IO) {
            val bytes = try {
                val input = open() ?: return@withContext ConsoleImportResult.Failed
                input.use { it.readBytesCapped(kind.expectedSize) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StreamTooLargeException) {
                return@withContext ConsoleImportResult.WrongSize(
                    kind.expectedSize,
                    e.bytesRead,
                )
            } catch (e: Exception) {
                return@withContext ConsoleImportResult.Failed
            }
            if (bytes.size != kind.expectedSize) {
                return@withContext ConsoleImportResult.WrongSize(kind.expectedSize, bytes.size)
            }
            mutex.withLock {
                dir.mkdirs()
                val atomic = AtomicFile(File(dir, kind.fileName))
                val out = atomic.startWrite()
                try {
                    out.write(bytes)
                    out.flush()
                    atomic.finishWrite(out)
                } catch (e: CancellationException) {
                    try {
                        atomic.failWrite(out)
                    } catch (ignored: Exception) {
                        // The original cancellation still wins.
                    }
                    throw e
                } catch (e: Exception) {
                    try {
                        atomic.failWrite(out)
                    } catch (ignored: Exception) {
                        // The previous console file is untouched either way.
                    }
                    return@withLock ConsoleImportResult.Failed
                }
                if (kind == ConsoleFile.Otp) {
                    otpCommonLoaded = false
                    otpCommonKey = null
                }
                bump()
                ConsoleImportResult.Success(bytes.size)
            }
        }

    // True when the console file is gone afterwards (deleted now,
    // or never stored); false when it is still there because the
    // delete failed, so the caller can say so instead of leaving a
    // Remove button that appears to work but never clears the row.
    suspend fun removeConsoleFile(kind: ConsoleFile): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val file = File(dir, kind.fileName)
                val existed = file.isFile
                val removed = !existed || file.delete()
                if (removed && kind == ConsoleFile.Otp) {
                    otpCommonLoaded = false
                    otpCommonKey = null
                }
                if (removed && existed) bump()
                removed
            }
        }

    suspend fun consoleFileInfo(kind: ConsoleFile): ConsoleFileInfo? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val file = File(dir, kind.fileName)
                if (!file.isFile) {
                    null
                } else {
                    // Both stats under the same lock acquisition, so
                    // the pair cannot straddle an import replacing
                    // the file.
                    ConsoleFileInfo(
                        size = file.length().toInt(),
                        importedAt = file.lastModified(),
                    )
                }
            }
        }

    // otp.bin's common key first (bytes 0x0E0..0x0EF, titleId 0),
    // then every database key with its stored titleId (0 when none);
    // titleIds[i] and origins[i] are parallel to keys[i]. The
    // decoded bytes, parsed title IDs and otp common key all come
    // from the snapshot cache; the arrays handed out are copies
    // (16 bytes each), so no caller can mutate the cache.
    suspend fun candidates(): KeyCandidates = withContext(Dispatchers.IO) {
        mutex.withLock {
            keysLocked()
            val decoded = cachedDecoded.orEmpty()
            val keys = ArrayList<ByteArray>(decoded.size + 1)
            val titleIds = ArrayList<Long>(decoded.size + 1)
            val origins = ArrayList<KeyOrigin>(decoded.size + 1)
            otpCommonKeyLocked()?.let { common ->
                keys += common.copyOf()
                titleIds += 0L
                origins += KeyOrigin.Otp
            }
            for (entry in decoded) {
                keys += entry.bytes.copyOf()
                titleIds += entry.titleId
                origins += KeyOrigin.Db(entry.key)
            }
            KeyCandidates(keys, titleIds.toLongArray(), origins)
        }
    }

    // The Wii U common key for unwrapping tickets: otp.bin's when
    // stored, else the first database row a probe recorded as the
    // common key. Handed out as a copy (the cached bytes stay the
    // store's); the caller wipes it after use. Null when neither
    // source has one.
    suspend fun commonKey(): ByteArray? = withContext(Dispatchers.IO) {
        mutex.withLock {
            keysLocked()
            otpCommonKeyLocked()?.let { return@withLock it.copyOf() }
            // The decoded snapshot is built in row order alongside
            // the rows and carries each row's role, so the first
            // Common decode is a plain scan: no per-call map of
            // every decoded key just to look one row up.
            cachedDecoded.orEmpty().firstOrNull { it.role == KeyRole.Common }
                ?.bytes?.copyOf()
        }
    }

    // Callers hold the mutex. The snapshot is loaded from keys.json
    // on first use only; after that it is replaced by persistLocked.
    // A load that fails (unreadable, or unquarantinable) is cached
    // as a failure: keys() hands back the empty list and sets
    // loadError, but the file is not re-read (and no quarantine
    // re-attempted) on the next call — a probe must not pay a
    // failed parse per call. Only an explicit store action
    // (retryLoad, set by addAll/delete/recordMatches) retries, and
    // keysUnreadable blocks persistence over the file meanwhile
    // (persistLocked). Content quarantined as unparseable loads
    // as a cached empty snapshot with loadError still set, until
    // the next successful persist replaces it.
    private fun keysLocked(): List<WiiuKey> {
        cachedKeys?.let { return it }
        if (loadFailureCached && !retryLoad) return emptyList()
        retryLoad = false
        val loaded = readKeysLocked()
        if (loaded == null) {
            loadFailureCached = true
            setLoadError(true)
            return emptyList()
        }
        loadFailureCached = false
        cachedKeys = loaded.rows
        cachedDecoded = decodedOf(loaded.rows)
        setLoadError(loaded.quarantined)
        return loaded.rows
    }

    // Callers hold the mutex. Flips the load-error state screens
    // observe; a change bumps the revision (the flow they already
    // collect) so they re-read and show the state. persistLocked
    // passes bumpRevision = false: its callers bump for the write
    // itself.
    private fun setLoadError(value: Boolean, bumpRevision: Boolean = true) {
        if (_loadError.value != value) {
            _loadError.value = value
            if (bumpRevision) bump()
        }
    }

    // What one load of keys.json found: the rows, and whether they
    // are empty because unparseable content was quarantined aside
    // (loadError stays set) rather than because the file is a
    // valid empty database.
    private class LoadedKeys(val rows: List<WiiuKey>, val quarantined: Boolean)

    // Callers hold the mutex. Writes the whole database in one
    // AtomicFile write, then swaps the in-memory snapshot; a failed
    // write throws before the swap, so memory and file agree.
    private fun persistLocked(rows: List<WiiuKey>) {
        if (keysUnreadable) {
            throw IOException("stored Wii U keys are unreadable")
        }
        writeKeysLocked(rows)
        cachedKeys = rows.toList()
        cachedDecoded = decodedOf(rows)
        // The file on disk is a valid database again, whatever it
        // held before (a quarantined load's fresh start included).
        setLoadError(false, bumpRevision = false)
    }

    // Callers hold the mutex (or are building a snapshot for it).
    private fun decodedOf(rows: List<WiiuKey>): List<DecodedKey> =
        rows.mapNotNull { row ->
            val bytes = row.key.toKeyBytesOrNull() ?: return@mapNotNull null
            val titleId = row.titleId?.let { stored ->
                stored.toULongOrNull(16)?.toLong()
            } ?: 0L
            DecodedKey(row.key, bytes, titleId, row.role)
        }

    // Callers hold the mutex. Null means the file could not be
    // loaded and must not be cached or overwritten (see
    // keysLocked). Content that does not parse is quarantined to
    // keys.json.bad and loads as an empty database, the original
    // preserved beside it (LoadedKeys.quarantined keeps loadError
    // set); a read failure is left in place, its failure cached
    // by the caller and retried only on an explicit store action.
    private fun readKeysLocked(): LoadedKeys? {
        if (!keysFile.isFile) {
            keysUnreadable = false
            return LoadedKeys(emptyList(), quarantined = false)
        }
        val text = try {
            keysFile.readText(Charsets.UTF_8)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            keysUnreadable = true
            return null
        }
        val array = try {
            JSONArray(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!quarantineKeysFileLocked()) {
                keysUnreadable = true
                return null
            }
            keysUnreadable = false
            return LoadedKeys(emptyList(), quarantined = true)
        }
        val rows = ArrayList<WiiuKey>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val hex = obj.optString("key").lowercase()
            if (hex.length != 32 || hex.any { it !in HEX }) continue
            val titleId = obj.optString("titleId").lowercase()
            val productCode = obj.optString("productCode").ifEmpty { null }
            rows += WiiuKey(
                key = hex,
                label = obj.optString("label"),
                source = obj.optString("source"),
                addedAt = obj.optLong("addedAt"),
                titleId = if (titleId.length == 16 && titleId.all { it in HEX }) titleId else null,
                productCode = productCode,
                role = when (obj.optString("role")) {
                    KeyRole.Disc.jsonName -> KeyRole.Disc
                    KeyRole.Title.jsonName -> KeyRole.Title
                    KeyRole.Common.jsonName -> KeyRole.Common
                    else -> null
                },
                matchedProduct = obj.optString("matchedProduct").ifEmpty { null },
                matchedName = obj.optString("matchedName").ifEmpty { null },
                matchedAt = if (obj.has("matchedAt") && !obj.isNull("matchedAt")) {
                    obj.optLong("matchedAt")
                } else {
                    null
                },
            )
        }
        keysUnreadable = false
        return LoadedKeys(rows, quarantined = false)
    }

    // Callers hold the mutex. Moves an unparseable keys.json aside
    // (replacing any older quarantine), so the next persist starts
    // a fresh database without destroying the old one.
    private fun quarantineKeysFileLocked(): Boolean {
        val bad = File(dir, "$KEYS_FILE.bad")
        if (bad.exists()) bad.delete()
        return keysFile.renameTo(bad)
    }

    // Callers hold the mutex. otp.bin's common key bytes, read
    // from the stored file on first use after an import/remove and
    // cached after that; null (cached as such) when no usable
    // otp.bin is stored.
    private fun otpCommonKeyLocked(): ByteArray? {
        if (!otpCommonLoaded) {
            otpCommonLoaded = true
            val otp = File(dir, ConsoleFile.Otp.fileName)
            otpCommonKey = if (otp.isFile && otp.length() == ConsoleFile.Otp.expectedSize.toLong()) {
                val bytes = try {
                    otp.readBytes()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (bytes != null && bytes.size == ConsoleFile.Otp.expectedSize) {
                    bytes.copyOfRange(COMMON_KEY_OFFSET, COMMON_KEY_OFFSET + KEY_BYTES)
                } else {
                    null
                }
            } else {
                null
            }
        }
        return otpCommonKey
    }

    // Callers hold the mutex.
    private fun writeKeysLocked(rows: List<WiiuKey>) {
        dir.mkdirs()
        val array = JSONArray()
        for (row in rows) {
            val obj = JSONObject()
            obj.put("key", row.key)
            obj.put("label", row.label)
            obj.put("source", row.source)
            obj.put("addedAt", row.addedAt)
            if (row.titleId != null) obj.put("titleId", row.titleId)
            if (row.productCode != null) obj.put("productCode", row.productCode)
            if (row.role != null) obj.put("role", row.role.jsonName)
            if (row.matchedProduct != null) obj.put("matchedProduct", row.matchedProduct)
            if (row.matchedName != null) obj.put("matchedName", row.matchedName)
            if (row.matchedAt != null) obj.put("matchedAt", row.matchedAt)
            array.put(obj)
        }
        val atomic = AtomicFile(keysFile)
        val out = atomic.startWrite()
        try {
            out.write(array.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            atomic.finishWrite(out)
        } catch (e: Exception) {
            try {
                atomic.failWrite(out)
            } catch (ignored: Exception) {
                // The original failure is the one that propagates.
            }
            throw e
        }
    }

    private fun bump() {
        _revision.value += 1
    }

    private fun String.toKeyBytesOrNull(): ByteArray? {
        if (length != 32) return null
        val out = ByteArray(KEY_BYTES)
        for (i in 0 until KEY_BYTES) {
            val hi = HEX.indexOf(this[2 * i].lowercaseChar())
            val lo = HEX.indexOf(this[2 * i + 1].lowercaseChar())
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    companion object {
        private const val DIR_NAME = "wiiu"
        private const val KEYS_FILE = "keys.json"
        private const val KEY_BYTES = 16
        private const val COMMON_KEY_OFFSET = 0x0E0
        private const val HEX = "0123456789abcdef"

        @Volatile
        private var instance: WiiuKeyStore? = null

        fun get(ctx: Context): WiiuKeyStore {
            // The application context, captured once: the instance
            // lives for the process, so neither the directory nor
            // the stream lambda may retain the caller's (an
            // Activity's) context.
            val appCtx = ctx.applicationContext
            return instance ?: synchronized(this) {
                instance ?: WiiuKeyStore(
                    dir = File(appCtx.filesDir, DIR_NAME),
                    openStream = { uri -> appCtx.contentResolver.openInputStream(uri) },
                ).also { instance = it }
            }
        }
    }
}
