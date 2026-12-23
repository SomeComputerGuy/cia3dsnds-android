package io.github.cia3ds.desktop

import android.app.Notification
import java.awt.Taskbar
import java.awt.Window
import javax.swing.SwingUtilities

object DesktopNotifier {
    var window: Window? = null

    fun show(notification: Notification) = onTaskbar { taskbar, target ->
        if (notification.max > 0) {
            val percent = notification.progress * 100 / notification.max
            if (taskbar.isSupported(Taskbar.Feature.PROGRESS_VALUE_WINDOW)) {
                taskbar.setWindowProgressState(target, Taskbar.State.NORMAL)
                taskbar.setWindowProgressValue(target, percent)
            } else if (taskbar.isSupported(Taskbar.Feature.PROGRESS_VALUE)) {
                taskbar.setProgressValue(percent)
            }
        } else if (!target.isFocused) {
            if (taskbar.isSupported(Taskbar.Feature.USER_ATTENTION_WINDOW)) {
                taskbar.requestWindowUserAttention(target)
            } else if (taskbar.isSupported(Taskbar.Feature.USER_ATTENTION)) {
                taskbar.requestUserAttention(true, false)
            }
        }
    }

    fun clearProgress() = onTaskbar { taskbar, target ->
        if (taskbar.isSupported(Taskbar.Feature.PROGRESS_STATE_WINDOW)) {
            taskbar.setWindowProgressState(target, Taskbar.State.OFF)
        } else if (taskbar.isSupported(Taskbar.Feature.PROGRESS_VALUE)) {
            taskbar.setProgressValue(-1)
        }
    }

    private fun onTaskbar(action: (Taskbar, Window) -> Unit) = SwingUtilities.invokeLater {
        val target = window
        if (target != null && Taskbar.isTaskbarSupported()) {
            runCatching { action(Taskbar.getTaskbar(), target) }
        }
    }
}
