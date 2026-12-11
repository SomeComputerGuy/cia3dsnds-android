package io.github.cia3ds.wiiu

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.util.AtomicFile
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

// The console files a user can drop into the app. otp.bin carries
// the Wii U common key; seeprom.bin is kept only because users have
// it from a console dump (disc images do not need it).
enum class ConsoleFile(val fileName: String, val expectedSize: Int) {
    Otp("otp.bin", 1024),
    Seeprom("seeprom.bin", 512),
}

// Which job a stored key turned out to do, once a probe matched it.
enum class KeyRole(val jsonName: String) {
    Disc("disc"),
    Common("common"),
}

data class WiiuKey(
    val key: String,
    val label: String,
    val source: String,
    val addedAt: Long,
    val role: KeyRole? = null,
    val matchedProduct: String? = null,
    val matchedName: String? = null,
    val matchedAt: Long? = null,
)

data class AddResult(val added: Int, val alreadyStored: Int)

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
    data class Db(val key: String) : KeyOrigin
}

class KeyCandidates(
    val keys: List<ByteArray>,
    val origins: List<KeyOrigin>,
) {
    fun originAt(index: Int): KeyOrigin? = origins.getOrNull(index)
}

// The user's Wii U keys and console files, in filesDir/wiiu/:
// otp.bin and seeprom.bin as raw copies, the key database as a JSON
// array written through AtomicFile (a interrupted write leaves the
// previous file intact). One instance per process; every operation
// runs off the main thread under one mutex, and `revision` bumps on
// every change so screens can re-read. wiiu/ is excluded from cloud
// backup and device transfer (see the backup rules): these are
// console-unique secrets. Key values are never logged.
class WiiuKeyStore private constructor(ctx: Context) {

    private val appContext: Context = ctx.applicationContext
    private val dir: File = File(appContext.filesDir, DIR_NAME)
    private val keysFile = File(dir, KEYS_FILE)
    private val mutex = Mutex()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    suspend fun keys(): List<WiiuKey> = withContext(Dispatchers.IO) {
        mutex.withLock { readKeysLocked() }
    }

    // Re-importing a stored key counts as already stored and keeps
    // the existing row, filling its label when it has none.
    suspend fun add(parsed: List<ParsedKey>, source: String): AddResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val rows = readKeysLocked().toMutableList()
                var added = 0
                var alreadyStored = 0
                var changed = false
                for (candidate in parsed) {
                    val hex = candidate.key.lowercase()
                    val index = rows.indexOfFirst { it.key == hex }
                    if (index >= 0) {
                        alreadyStored++
                        val existing = rows[index]
                        if (existing.label.isEmpty() && candidate.label.isNotEmpty()) {
                            rows[index] = existing.copy(label = candidate.label)
                            changed = true
                        }
                    } else {
                        rows += WiiuKey(
                            key = hex,
                            label = candidate.label,
                            source = source,
                            addedAt = System.currentTimeMillis(),
                        )
                        added++
                        changed = true
                    }
                }
                if (changed) {
                    writeKeysLocked(rows)
                    bump()
                }
                AddResult(added, alreadyStored)
            }
        }

    suspend fun delete(keys: Collection<String>) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val drop = keys.mapTo(HashSet()) { it.lowercase() }
                val rows = readKeysLocked()
                val kept = rows.filterNot { it.key in drop }
                if (kept.size != rows.size) {
                    writeKeysLocked(kept)
                    bump()
                }
            }
        }
    }

    suspend fun recordMatch(key: String, role: KeyRole, product: String?, name: String?) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val rows = readKeysLocked().toMutableList()
                val index = rows.indexOfFirst { it.key == key.lowercase() }
                if (index < 0) return@withLock
                val existing = rows[index]
                rows[index] = existing.copy(
                    role = role,
                    matchedProduct = product ?: existing.matchedProduct,
                    matchedName = name ?: existing.matchedName,
                    matchedAt = System.currentTimeMillis(),
                )
                writeKeysLocked(rows)
                bump()
            }
        }
    }

    // Copies the picked file beside the stored files under a temp
    // name, checks its size, then renames it into place; a file of
    // any other size is refused and the previous copy kept. The
    // copy is streamed, and stops one byte past the expected size
    // so an oversized pick costs no more than that.
    suspend fun importConsoleFile(kind: ConsoleFile, uri: Uri): ConsoleImportResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                dir.mkdirs()
                val tmp = File(dir, kind.fileName + ".tmp")
                var copied = 0
                val ok = runCatching {
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: error("no input stream")
                    input.use { stream ->
                        tmp.outputStream().use { out ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                val read = stream.read(buffer)
                                if (read < 0) break
                                copied += read
                                if (copied > kind.expectedSize) break
                                out.write(buffer, 0, read)
                            }
                        }
                    }
                }.isSuccess
                if (!ok) {
                    tmp.delete()
                    return@withLock ConsoleImportResult.Failed
                }
                if (copied != kind.expectedSize) {
                    tmp.delete()
                    return@withLock ConsoleImportResult.WrongSize(kind.expectedSize, copied)
                }
                if (!tmp.renameTo(File(dir, kind.fileName))) {
                    val target = File(dir, kind.fileName)
                    target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.delete()
                        return@withLock ConsoleImportResult.Failed
                    }
                }
                bump()
                ConsoleImportResult.Success(copied)
            }
        }

    suspend fun removeConsoleFile(kind: ConsoleFile) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (File(dir, kind.fileName).delete()) bump()
            }
        }
    }

    fun consoleFileInfo(kind: ConsoleFile): ConsoleFileInfo? {
        val file = File(dir, kind.fileName)
        if (!file.isFile) return null
        return ConsoleFileInfo(size = file.length().toInt(), importedAt = file.lastModified())
    }

    // otp.bin's common key first (bytes 0x0E0..0x0EF), then every
    // database key; origins[i] says where keys[i] came from.
    suspend fun candidates(): KeyCandidates = withContext(Dispatchers.IO) {
        mutex.withLock {
            val keys = ArrayList<ByteArray>()
            val origins = ArrayList<KeyOrigin>()
            val otp = File(dir, ConsoleFile.Otp.fileName)
            if (otp.isFile && otp.length() == ConsoleFile.Otp.expectedSize.toLong()) {
                val bytes = otp.readBytes()
                if (bytes.size == ConsoleFile.Otp.expectedSize) {
                    keys += bytes.copyOfRange(COMMON_KEY_OFFSET, COMMON_KEY_OFFSET + KEY_BYTES)
                    origins += KeyOrigin.Otp
                }
            }
            for (row in readKeysLocked()) {
                val bytes = row.key.toKeyBytesOrNull() ?: continue
                keys += bytes
                origins += KeyOrigin.Db(row.key)
            }
            KeyCandidates(keys, origins)
        }
    }

    // Callers hold the mutex.
    private fun readKeysLocked(): List<WiiuKey> {
        if (!keysFile.isFile) return emptyList()
        val text = runCatching { keysFile.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        val array = runCatching { JSONArray(text) }.getOrNull() ?: run {
            Log.w(TAG, "stored Wii U keys are unreadable; starting empty")
            return emptyList()
        }
        val rows = ArrayList<WiiuKey>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val hex = obj.optString("key").lowercase()
            if (hex.length != 32 || hex.any { it !in HEX }) continue
            rows += WiiuKey(
                key = hex,
                label = obj.optString("label"),
                source = obj.optString("source"),
                addedAt = obj.optLong("addedAt"),
                role = when (obj.optString("role")) {
                    KeyRole.Disc.jsonName -> KeyRole.Disc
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
        return rows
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
            runCatching { atomic.failWrite(out) }
            Log.w(TAG, "could not store Wii U keys: ${e.javaClass.simpleName}")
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
        private const val TAG = "WiiuKeyStore"
        private const val DIR_NAME = "wiiu"
        private const val KEYS_FILE = "keys.json"
        private const val KEY_BYTES = 16
        private const val COMMON_KEY_OFFSET = 0x0E0
        private const val HEX = "0123456789abcdef"

        @Volatile
        private var instance: WiiuKeyStore? = null

        fun get(ctx: Context): WiiuKeyStore =
            instance ?: synchronized(this) {
                instance ?: WiiuKeyStore(ctx.applicationContext).also { instance = it }
            }
    }
}
