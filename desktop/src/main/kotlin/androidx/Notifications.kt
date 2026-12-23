package androidx.core.app

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import io.github.cia3ds.desktop.DesktopNotifier

object NotificationManagerCompat {
    fun from(ctx: Context): NotificationManagerCompat = this

    fun areNotificationsEnabled(): Boolean = true

    fun notify(id: Int, notification: Notification) = DesktopNotifier.show(notification)

    internal fun clearProgress() = DesktopNotifier.clearProgress()
}

object NotificationCompat {
    class Builder(ctx: Context, channel: String) {
        private var title = ""
        private var text = ""
        private var max = 0
        private var progress = 0

        fun setSmallIcon(id: Int) = this
        fun setContentTitle(value: String) = apply { title = value }
        fun setContentText(value: String) = apply { text = value }
        fun setProgress(max: Int, progress: Int, indeterminate: Boolean) = apply {
            this.max = max
            this.progress = progress
        }
        fun setOngoing(value: Boolean) = this
        fun setAutoCancel(value: Boolean) = this
        fun setContentIntent(intent: PendingIntent) = this
        fun addAction(icon: Int, title: String, intent: PendingIntent) = this
        fun build() = Notification(0, title, text, max, progress)
    }
}
