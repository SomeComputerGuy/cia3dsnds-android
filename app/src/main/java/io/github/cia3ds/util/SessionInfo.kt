// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import io.github.cia3ds.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The lines every log starts with: which build is running and on
// what device, settled once at process start (Cia3dsApp.onCreate).
// When the log starts and how much RAM and App storage were free
// then are volatile, so header() recomputes them on every call
// instead of stamping the launch-time numbers into every job log.
object SessionInfo {
    @Volatile private var appCtx: Context? = null
    @Volatile private var versionLine = ""
    @Volatile private var deviceLine = ""
    @Volatile private var androidLine = ""
    @Volatile private var abisLine = ""

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        versionLine = "== CIA/NDS Decryptor ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) =="
        // Many models already start with the maker ("AYN Thor"):
        // don't print it twice.
        deviceLine = "Device: " + (
            if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) {
                Build.MODEL
            } else {
                "${Build.MANUFACTURER} ${Build.MODEL}"
            }
        ) + " (${Build.DEVICE})"
        androidLine = "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), build ${Build.DISPLAY}"
        abisLine = "ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}"
    }

    fun header(): List<String> {
        val ctx = appCtx ?: return emptyList()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss zzz", Locale.US).format(Date())
        val mem = runCatching {
            val info = ActivityManager.MemoryInfo()
            ctx.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
            "${formatBytes(info.totalMem)} total, ${formatBytes(info.availMem)} free"
        }.getOrDefault("unknown")
        val storage = runCatching {
            val st = StatFs(ctx.cacheDir.path)
            "${formatBytes(st.availableBytes)} free of ${formatBytes(st.totalBytes)}"
        }.getOrDefault("unknown")
        return listOf(
            versionLine,
            "Started: $now",
            deviceLine,
            androidLine,
            abisLine,
            "RAM: $mem",
            "App storage: $storage",
        )
    }
}
