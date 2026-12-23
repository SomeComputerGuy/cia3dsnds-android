package io.github.cia3ds.desktop

import java.io.File

object DesktopDirs {
    private const val NAME = "cia3dsnds"
    private val home = File(System.getProperty("user.home"))

    val data: File by lazy { ensure(dataRoot()) }
    val cache: File by lazy { ensure(cacheRoot()) }

    private fun dataRoot(): File = override("data") ?: when (DesktopOs.current) {
        DesktopOs.Windows -> windowsRoot()
        DesktopOs.Mac -> home.resolve("Library/Application Support/$NAME")
        DesktopOs.Linux -> xdg("XDG_DATA_HOME", ".local/share")
    }

    private fun cacheRoot(): File = override("cache") ?: when (DesktopOs.current) {
        DesktopOs.Windows -> windowsRoot().resolve("cache")
        DesktopOs.Mac -> home.resolve("Library/Caches/$NAME")
        DesktopOs.Linux -> xdg("XDG_CACHE_HOME", ".cache")
    }

    private fun override(name: String): File? =
        System.getProperty("cia3dsnds.$name")?.let(::File)

    private fun windowsRoot(): File =
        File(System.getenv("LOCALAPPDATA") ?: home.resolve("AppData/Local").path, NAME)

    private fun xdg(variable: String, fallback: String): File {
        val root = System.getenv(variable)?.takeIf { it.startsWith("/") }?.let(::File)
            ?: home.resolve(fallback)
        return root.resolve(NAME)
    }

    private fun ensure(dir: File): File = dir.apply {
        if (!isDirectory && mkdirs()) {
            setReadable(false, false)
            setReadable(true, true)
            setExecutable(false, false)
            setExecutable(true, true)
        }
    }
}

enum class DesktopOs {
    Linux, Windows, Mac;

    companion object {
        val current: DesktopOs = System.getProperty("os.name").lowercase().let {
            when {
                it.startsWith("windows") -> Windows
                it.startsWith("mac") -> Mac
                else -> Linux
            }
        }
    }
}
