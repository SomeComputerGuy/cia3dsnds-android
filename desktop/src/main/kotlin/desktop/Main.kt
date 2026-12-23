package io.github.cia3ds.desktop

import android.content.res.Configuration
import android.widget.Toast
import androidx.activity.compose.DesktopBackHandlers
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.cia3ds.R
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.ui.Cia3dsApp
import io.github.cia3ds.ui.Cia3dsTheme
import io.github.cia3ds.ui.IncomingFile
import io.github.cia3ds.ui.QueuedIncomingState
import io.github.cia3ds.ui.rememberThemePrefState
import io.github.cia3ds.util.SessionInfo
import io.github.vinceglb.filekit.FileKit
import java.awt.GraphicsEnvironment
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import javax.swing.JOptionPane
import kotlinx.coroutines.delay

private var instanceLock: FileLock? = null

private fun claimInstance(): Boolean {
    val channel = RandomAccessFile(DesktopDirs.data.resolve("instance.lock"), "rw").channel
    instanceLock = channel.tryLock()
    return instanceLock != null
}

private fun initialWindowSize(): DpSize {
    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
    return DpSize(minOf(1100, screen.width).dp, minOf(760, screen.height).dp)
}

fun main(args: Array<String>) {
    System.setProperty("apple.awt.application.name", "CIA/NDS Decryptor")
    if (!claimInstance()) {
        JOptionPane.showMessageDialog(
            null, "CIA/NDS Decryptor is already open.", "CIA/NDS Decryptor",
            JOptionPane.INFORMATION_MESSAGE,
        )
        return
    }
    SessionInfo.init(DesktopServices.application)
    FileKit.init(appId = "cia3dsnds")
    val opened = args.map(::File).firstOrNull { it.isFile }
        ?.let { IncomingFile(DesktopFiles.documentUri(it)) }
    val incoming = QueuedIncomingState(opened)
    application {
        var confirmExit by remember { mutableStateOf(false) }
        val quit = {
            DesktopServices.stopAll()
            exitApplication()
        }
        Window(
            onCloseRequest = {
                if (DecryptionService.hasActiveJob()) confirmExit = true else quit()
            },
            state = rememberWindowState(
                position = WindowPosition(Alignment.Center),
                size = initialWindowSize(),
            ),
            title = stringResource(R.string.app_name),
            icon = painterResource(R.drawable.app_logo),
            onKeyEvent = {
                it.key == Key.Escape && it.type == KeyEventType.KeyUp &&
                    DesktopBackHandlers.goBack()
            },
        ) {
            LaunchedEffect(Unit) {
                window.minimumSize = java.awt.Dimension(400, 480)
                DesktopNotifier.window = window
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val configuration = Configuration(
                    maxWidth.value.toInt(), maxHeight.value.toInt(),
                )
                CompositionLocalProvider(LocalConfiguration provides configuration) {
                    Cia3dsApp(incoming)
                    Cia3dsTheme(rememberThemePrefState().value) {
                        ToastHost(Modifier.align(Alignment.BottomCenter))
                        if (confirmExit) {
                            AlertDialog(
                                onDismissRequest = { confirmExit = false },
                                title = { Text("A job is still running") },
                                text = { Text("Closing the app stops it.") },
                                confirmButton = {
                                    TextButton(onClick = quit) { Text("Stop and close") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { confirmExit = false }) {
                                        Text("Keep running")
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun ToastHost(modifier: Modifier) {
    val toast = Toast.current ?: return
    LaunchedEffect(toast.first) {
        delay(4000)
        if (Toast.current === toast) Toast.current = null
    }
    Box(modifier.padding(24.dp)) {
        Snackbar { Text(toast.second) }
    }
}
