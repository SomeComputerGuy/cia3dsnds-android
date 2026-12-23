package io.github.cia3ds.util

import android.content.Context
import com.sun.management.OperatingSystemMXBean
import io.github.cia3ds.BuildConfig
import io.github.cia3ds.desktop.DesktopDirs
import java.lang.management.ManagementFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SessionInfo {
    private var ready = false

    fun init(ctx: Context) {
        ready = true
    }

    fun header(): List<String> {
        if (!ready) return emptyList()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss zzz", Locale.US).format(Date())
        val memory = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean::class.java)
        val cache = DesktopDirs.cache
        return listOf(
            "== CIA/NDS Decryptor ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ==",
            "Started: $now",
            "System: ${property("os.name")} ${property("os.version")} (${property("os.arch")})",
            "RAM: ${formatBytes(memory.totalMemorySize)} total, " +
                "${formatBytes(memory.freeMemorySize)} free",
            "App storage: ${formatBytes(cache.usableSpace)} free of " +
                formatBytes(cache.totalSpace),
        )
    }

    private fun property(name: String): String = System.getProperty(name).orEmpty()
}
