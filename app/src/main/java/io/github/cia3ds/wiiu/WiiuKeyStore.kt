package io.github.cia3ds.wiiu

import android.content.Context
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

// Which job a stored key turned out to do, once a probe matched it.
// A disc key matches by trial decryption; a title key is a ticket's
// title key already unwrapped, matched to a disc title by titleId.
enum class KeyRole(val jsonName: String) {
    Disc("disc"),
    Title("title"),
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

// Candidate keys for a probe, in database order. titleIds and
// dbKeys are parallel to keys: titleIds[i] is the title ID the key
// belongs to (0 when it has none), and dbKeys[i] is that row's hex
// key, so a probe hit at index i maps back to its database row for
// match recording. Stored keys are tried as disc keys (and, when a
// titleId matches, directly as that title's key).
class KeyCandidates(
    val keys: List<ByteArray>,
    val titleIds: LongArray,
    val dbKeys: List<String>,
) {
    fun dbKeyAt(index: Int): String? = dbKeys.getOrNull(index)
    fun titleIdAt(index: Int): Long = titleIds.getOrElse(index) { 0L }
}

// A display string parsed from a user-supplied file, normalised for
// storage: control and bidi-format characters are dropped (as
// spaces, so words do not fuse), whitespace collapses to single
// spaces, and the result is capped. The one normalisation every
// stored label, source and matched name passes through.
internal fun sanitizeStoredText(text: String): String {
    val out = StringBuilder()
    var pendingSpace = false
    for (ch in text) {
        val drop = ch.isISOControl() || ch.code in BIDI_FORMAT_CHARS
        if (drop || ch.isWhitespace()) {
            if (out.isNotEmpty()) pendingSpace = true
            continue
        }
        if (pendingSpace) {
            out.append(' ')
            pendingSpace = false
        }
        out.append(ch)
        if (out.length >= MAX_STORED_TEXT_CHARS) break
    }
    return out.toString()
}

private const val MAX_STORED_TEXT_CHARS = 200

private val BIDI_FORMAT_CHARS = intArrayOf(
    0x200E, 0x200F, 0xFEFF,
    0x202A, 0x202B, 0x202C, 0x202D, 0x202E,
    0x2066, 0x2067, 0x2068, 0x2069,
)

// The user's Wii U keys, in filesDir/wiiu/: the key database as a
// JSON array written through AtomicFile (a interrupted write leaves
// the previous file intact). One instance per process; every
// operation runs off the main thread under one mutex, and
// `revision` bumps on every change so screens can re-read. wiiu/ is
// excluded from cloud backup and device transfer (see the backup
// rules): these are console-unique secrets. Key values are never
// logged. The key database is loaded from keys.json once per
// process and then kept as an immutable snapshot in memory,
// replaced wholesale on every change, so keys()/candidates() never
// re-read the file: with several thousand stored keys, re-reading
// per probe would cost far more than the probe itself. The decoded
// candidate bytes and parsed title IDs are part of that snapshot,
// built when it is replaced, so candidates() does no per-probe
// decoding or file reading. An unreadable keys.json is never
// silently treated as an empty database: unparseable content is
// quarantined to keys.json.bad (starting fresh beside it), and a
// file that cannot be read or quarantined blocks persistence
// until it can. Either way `loadError` is true while the database
// on disk could not be loaded, so a screen can say it is
// unreadable instead of claiming it holds no keys; the failure
// itself is cached like a successful load (no file re-read per
// probe) and retried only by the next explicit store action
// (add, delete, recordMatches). Console files from earlier builds
// (otp.bin, seeprom.bin) are deleted on first use under the mutex
// (see keysLocked): the bundled common key replaced them, and the
// copies are dead weight holding console-unique secrets. Display
// strings (labels, sources, matched names) are untrusted input —
// they come from user-supplied files — so they are stored through
// sanitizeStoredText, the one place stored rows are built.
class WiiuKeyStore internal constructor(
    private val dir: File,
) {

    // Construction stays pure (get() can run on the main thread in
    // composition); the stale-file cleanup runs inside the first
    // keysLocked(), under the mutex on Dispatchers.IO.
    private var staleCleanupDone = false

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

    // A database key decoded for probing: its hex key, its 16
    // bytes and its title ID (0 when none). Built when the row
    // snapshot is replaced, never per probe.
    private class DecodedKey(
        val key: String,
        val bytes: ByteArray,
        val titleId: Long,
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
                            val fill = sanitizeStoredText(
                                candidate.label.ifEmpty { candidate.productCode.orEmpty() },
                            )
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
                            label = sanitizeStoredText(
                                candidate.label.ifEmpty { candidate.productCode.orEmpty() },
                            ),
                            source = sanitizeStoredText(item.source),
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
                    val product = match.product?.let { sanitizeStoredText(it).ifEmpty { null } }
                        ?: existing.matchedProduct
                    val name = match.name?.let { sanitizeStoredText(it).ifEmpty { null } }
                        ?: existing.matchedName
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

    // Every database key with its stored titleId (0 when none);
    // titleIds[i] and dbKeys[i] are parallel to keys[i]. The decoded
    // bytes and parsed title IDs come from the snapshot cache; the
    // arrays handed out are copies (16 bytes each), so no caller
    // can mutate the cache.
    suspend fun candidates(): KeyCandidates = withContext(Dispatchers.IO) {
        mutex.withLock {
            keysLocked()
            val decoded = cachedDecoded.orEmpty()
            val keys = ArrayList<ByteArray>(decoded.size)
            val titleIds = ArrayList<Long>(decoded.size)
            val dbKeys = ArrayList<String>(decoded.size)
            for (entry in decoded) {
                keys += entry.bytes.copyOf()
                titleIds += entry.titleId
                dbKeys += entry.key
            }
            KeyCandidates(keys, titleIds.toLongArray(), dbKeys)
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
        if (!staleCleanupDone) {
            staleCleanupDone = true
            // Earlier builds stored otp.bin/seeprom.bin here; nothing
            // reads them any more (the common key is bundled), so the
            // stale copies go away on upgrade. Here, not in the
            // constructor: this runs under the mutex on IO.
            for (name in listOf("otp.bin", "seeprom.bin")) {
                runCatching { File(dir, name).delete() }
            }
        }
        cachedKeys?.let {
            retryLoad = false
            return it
        }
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
            val bytes = row.key.hexToBytesOrNull(KEY_BYTES) ?: return@mapNotNull null
            val titleId = row.titleId?.let { stored ->
                stored.toULongOrNull(16)?.toLong()
            } ?: 0L
            DecodedKey(row.key, bytes, titleId)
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
            if (!hex.isHexOfLength(32)) continue
            val titleId = obj.optString("titleId").lowercase()
            val productCode = obj.optString("productCode").ifEmpty { null }
            rows += WiiuKey(
                key = hex,
                label = sanitizeStoredText(obj.optString("label")),
                source = sanitizeStoredText(obj.optString("source")),
                addedAt = obj.optLong("addedAt"),
                titleId = if (titleId.isHexOfLength(16)) titleId else null,
                productCode = productCode,
                role = when (obj.optString("role")) {
                    KeyRole.Disc.jsonName -> KeyRole.Disc
                    KeyRole.Title.jsonName -> KeyRole.Title
                    else -> null
                },
                matchedProduct = obj.optString("matchedProduct").ifEmpty { null },
                matchedName = sanitizeStoredText(obj.optString("matchedName")).ifEmpty { null },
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

    companion object {
        private const val DIR_NAME = "wiiu"
        private const val KEYS_FILE = "keys.json"
        private const val KEY_BYTES = 16

        @Volatile
        private var instance: WiiuKeyStore? = null

        fun get(ctx: Context): WiiuKeyStore {
            // The application context, captured once: the instance
            // lives for the process, so the directory may not retain
            // the caller's (an Activity's) context.
            val appCtx = ctx.applicationContext
            return instance ?: synchronized(this) {
                instance ?: WiiuKeyStore(
                    dir = File(appCtx.filesDir, DIR_NAME),
                ).also { instance = it }
            }
        }
    }
}
