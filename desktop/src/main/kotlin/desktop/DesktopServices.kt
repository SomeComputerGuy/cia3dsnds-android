package io.github.cia3ds.desktop

import android.app.Application
import android.app.Service
import android.content.Intent
import android.content.ServiceConnection
import javax.swing.SwingUtilities

object DesktopServices {
    val application = Application()

    private val running = mutableMapOf<Class<*>, Service>()

    fun bind(intent: Intent, connection: ServiceConnection): Boolean {
        val binder = serviceFor(intent).onBind(intent)
        SwingUtilities.invokeLater { connection.onServiceConnected(null, binder) }
        return true
    }

    fun unbind(connection: ServiceConnection) = Unit

    fun start(intent: Intent) {
        val service = serviceFor(intent)
        SwingUtilities.invokeLater { service.onStartCommand(intent, 0, 1) }
    }

    fun stopAll() = synchronized(running) {
        running.values.forEach { it.onDestroy() }
        running.clear()
    }

    private fun serviceFor(intent: Intent): Service = synchronized(running) {
        running.getOrPut(intent.target) {
            (intent.target.getDeclaredConstructor().newInstance() as Service)
                .also { it.onCreate() }
        }
    }
}
