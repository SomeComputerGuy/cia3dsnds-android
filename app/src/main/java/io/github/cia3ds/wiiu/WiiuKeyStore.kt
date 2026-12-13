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
    override fun toString(): String =
        "WiiuKey(key=${key.take(4)}…, label=$label, source=$source, addedAt=$addedAt, " +
            "titleId=$titleId, productCode=$productCode, role=$role, " +
            "matchedProduct=$matchedProduct, matchedName=$matchedName, matchedAt=$matchedAt)"
}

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

data class SourcedKey(val parsed: ParsedKey, val source: String)

class KeyCandidates(
    val keys: List<ByteArray>,
    val titleIds: LongArray,
    val dbKeys: List<String>,
) {
    fun dbKeyAt(index: Int): String? = dbKeys.getOrNull(index)
    fun titleIdAt(index: Int): Long = titleIds.getOrElse(index) { 0L }
}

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

class WiiuKeyStore internal constructor(
    private val dir: File,
) {

    private var staleCleanupDone = false

    private val keysFile = File(dir, KEYS_FILE)
    private val mutex = Mutex()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private val _loadError = MutableStateFlow(false)
    val loadError: StateFlow<Boolean> = _loadError.asStateFlow()

    private var loadFailureCached = false

    private var retryLoad = false

    @Volatile
    private var cachedKeys: List<WiiuKey>? = null

    @Volatile
    private var cachedDecoded: List<DecodedKey>? = null

    private var keysUnreadable = false

    private class DecodedKey(
        val key: String,
        val bytes: ByteArray,
        val titleId: Long,
    )

    suspend fun keys(): List<WiiuKey> = withContext(Dispatchers.IO) {
        mutex.withLock { keysLocked() }
    }

    suspend fun add(parsed: List<ParsedKey>, source: String): AddResult =
        addAll(parsed.map { SourcedKey(it, source) })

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

    private fun keysLocked(): List<WiiuKey> {
        if (!staleCleanupDone) {
            staleCleanupDone = true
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

    private fun setLoadError(value: Boolean, bumpRevision: Boolean = true) {
        if (_loadError.value != value) {
            _loadError.value = value
            if (bumpRevision) bump()
        }
    }

    private class LoadedKeys(val rows: List<WiiuKey>, val quarantined: Boolean)

    private fun persistLocked(rows: List<WiiuKey>) {
        if (keysUnreadable) {
            throw IOException("stored Wii U keys are unreadable")
        }
        writeKeysLocked(rows)
        cachedKeys = rows.toList()
        cachedDecoded = decodedOf(rows)
        setLoadError(false, bumpRevision = false)
    }

    private fun decodedOf(rows: List<WiiuKey>): List<DecodedKey> =
        rows.mapNotNull { row ->
            val bytes = row.key.hexToBytesOrNull(KEY_BYTES) ?: return@mapNotNull null
            val titleId = row.titleId?.let { stored ->
                stored.toULongOrNull(16)?.toLong()
            } ?: 0L
            DecodedKey(row.key, bytes, titleId)
        }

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

    private fun quarantineKeysFileLocked(): Boolean {
        val bad = File(dir, "$KEYS_FILE.bad")
        if (bad.exists()) bad.delete()
        return keysFile.renameTo(bad)
    }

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
            val appCtx = ctx.applicationContext
            return instance ?: synchronized(this) {
                instance ?: WiiuKeyStore(
                    dir = File(appCtx.filesDir, DIR_NAME),
                ).also { instance = it }
            }
        }
    }
}
