package android.app

import android.content.Context
import android.content.Intent
import android.os.IBinder

open class Application : Context()

class Window

class Activity : Context() {
    val window: Window = Window()
}

class Notification(
    internal val id: Int,
    internal val title: String,
    internal val text: String,
    internal val max: Int,
    internal val progress: Int,
)

class PendingIntent private constructor() {
    companion object {
        const val FLAG_IMMUTABLE = 0
        fun getActivity(ctx: Context, code: Int, intent: Intent, flags: Int) = PendingIntent()
        fun getService(ctx: Context, code: Int, intent: Intent, flags: Int) = PendingIntent()
    }
}

abstract class Service : Context() {
    abstract fun onBind(intent: Intent?): IBinder

    open fun onCreate() = Unit

    open fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    open fun onTimeout(startId: Int, type: Int) = Unit

    open fun onDestroy() = Unit

    fun startForeground(id: Int, notification: Notification) =
        androidx.core.app.NotificationManagerCompat.notify(id, notification)

    fun startForeground(id: Int, notification: Notification, type: Int) =
        startForeground(id, notification)

    fun stopForeground(flags: Int) = androidx.core.app.NotificationManagerCompat.clearProgress()

    fun stopSelf() = Unit

    fun stopSelf(startId: Int) = Unit

    companion object {
        const val START_NOT_STICKY = 2
        const val STOP_FOREGROUND_REMOVE = 1
    }
}
