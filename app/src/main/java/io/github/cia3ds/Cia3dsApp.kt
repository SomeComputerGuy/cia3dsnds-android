package io.github.cia3ds

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import io.github.cia3ds.util.SessionInfo

class Cia3dsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            Log.e("cia3ds-crash", "uncaught on thread=${t.name}", e)
            previous?.uncaughtException(t, e)
        }
        SessionInfo.init(this)
        // No log rotation here: LogStream rotates lazily once, on
        // IO, at the first job start or log read (see
        // LogStream.rotateOnceLocked) -- onCreate is the main
        // thread, and rotation is filesystem work.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                getString(R.string.notif_channel_id),
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
            nm.createNotificationChannel(channel)
        }
    }
}
