package androidx.core.content

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.cia3ds.desktop.DesktopServices

object ContextCompat {
    fun startForegroundService(ctx: Context, intent: Intent) = DesktopServices.start(intent)

    fun checkSelfPermission(ctx: Context, permission: String): Int =
        PackageManager.PERMISSION_GRANTED
}
