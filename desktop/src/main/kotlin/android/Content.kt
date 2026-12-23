package android.content

import android.database.Cursor
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.github.cia3ds.desktop.DesktopDirs
import io.github.cia3ds.desktop.DesktopFiles
import io.github.cia3ds.desktop.DesktopResources
import io.github.cia3ds.desktop.DesktopServices
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties

open class Context {
    open val applicationContext: Context get() = DesktopServices.application
    val contentResolver: ContentResolver get() = ContentResolver
    val resources: android.content.res.Resources get() = android.content.res.Resources
    val assets: android.content.res.AssetManager get() = android.content.res.AssetManager
    val cacheDir: File get() = DesktopDirs.cache
    val filesDir: File get() = DesktopDirs.data
    val noBackupFilesDir: File get() = DesktopDirs.data

    fun getString(id: Int): String = DesktopResources.string(id)

    fun getString(id: Int, vararg args: Any?): String = DesktopResources.string(id, *args)

    fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        SharedPreferences.named(name)

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getSystemService(type: Class<T>): T =
        type.getDeclaredConstructor().newInstance()

    fun getSystemService(name: String): Any? =
        if (name == CONNECTIVITY_SERVICE) android.net.ConnectivityManager() else null

    fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean =
        DesktopServices.bind(intent, connection)

    fun unbindService(connection: ServiceConnection) = DesktopServices.unbind(connection)

    companion object {
        const val MODE_PRIVATE = 0
        const val BIND_AUTO_CREATE = 1
        const val CONNECTIVITY_SERVICE = "connectivity"
    }
}

class ComponentName

interface ServiceConnection {
    fun onServiceConnected(name: ComponentName?, binder: IBinder?)
    fun onServiceDisconnected(name: ComponentName?)
}

class Intent(ctx: Context, internal val target: Class<*>) {
    var action: String? = null
        private set

    fun setAction(value: String): Intent = apply { action = value }
}

class ClipData private constructor(internal val text: CharSequence) {
    companion object {
        fun newPlainText(label: CharSequence, text: CharSequence) = ClipData(text)
    }
}

class ClipboardManager {
    fun setPrimaryClip(clip: ClipData) {
        Toolkit.getDefaultToolkit().systemClipboard
            .setContents(StringSelection(clip.text.toString()), null)
    }
}

object ContentResolver {
    fun openInputStream(uri: Uri): InputStream? =
        FileInputStream(DesktopFiles.fileOf(uri))

    fun openOutputStream(uri: Uri, mode: String): OutputStream? {
        val file = DesktopFiles.fileOf(uri)
        DesktopFiles.markWritten(file)
        return FileOutputStream(file, mode == "wa")
    }

    fun openFileDescriptor(uri: Uri, mode: String): ParcelFileDescriptor? {
        val file = DesktopFiles.fileOf(uri)
        if (file.isDirectory) throw FileNotFoundException("${file.path} is a directory")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? = DesktopFiles.query(uri, projection)
}

class SharedPreferences private constructor(private val file: File) {
    private val values = Properties().apply {
        if (file.isFile) runCatching { file.inputStream().use { load(it) } }
    }

    @Synchronized
    fun getString(key: String, default: String?): String? =
        values.getProperty(key) ?: default

    @Synchronized
    fun getBoolean(key: String, default: Boolean): Boolean =
        values.getProperty(key)?.toBoolean() ?: default

    @Synchronized
    fun getInt(key: String, default: Int): Int =
        values.getProperty(key)?.toIntOrNull() ?: default

    @Synchronized
    fun contains(key: String): Boolean = values.containsKey(key)

    fun edit(): Editor = Editor()

    inner class Editor {
        private val changes = mutableMapOf<String, String?>()

        fun putString(key: String, value: String?) = apply { changes[key] = value }
        fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value.toString() }
        fun putInt(key: String, value: Int) = apply { changes[key] = value.toString() }
        fun remove(key: String) = apply { changes[key] = null }

        fun apply() {
            commit()
        }

        fun commit(): Boolean = synchronized(this@SharedPreferences) {
            changes.forEach { (key, value) ->
                if (value == null) values.remove(key) else values.setProperty(key, value)
            }
            runCatching {
                file.parentFile.mkdirs()
                file.outputStream().use { values.store(it, null) }
            }.isSuccess
        }
    }

    companion object {
        private val open = mutableMapOf<String, SharedPreferences>()

        internal fun named(name: String): SharedPreferences = synchronized(open) {
            open.getOrPut(name) {
                SharedPreferences(DesktopDirs.data.resolve("$name.properties"))
            }
        }
    }
}
