package androidx.activity.compose

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch

class ActivityResultLauncher<I>(private val start: (I) -> Unit) {
    fun launch(input: I) = start(input)
}

@Composable
fun <I, O> rememberLauncherForActivityResult(
    contract: ActivityResultContracts.Contract<I, O>,
    onResult: (O) -> Unit,
): ActivityResultLauncher<I> {
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(onResult)
    return remember {
        ActivityResultLauncher { input ->
            scope.launch { latest(contract.ask(input)) }
        }
    }
}

object DesktopBackHandlers {
    private val handlers = mutableListOf<() -> Unit>()

    fun add(handler: () -> Unit) {
        handlers += handler
    }

    fun remove(handler: () -> Unit) {
        handlers -= handler
    }

    fun goBack(): Boolean {
        val handler = handlers.lastOrNull() ?: return false
        handler()
        return true
    }
}

@Composable
fun BackHandler(enabled: Boolean, onBack: () -> Unit) {
    val latest by rememberUpdatedState(onBack)
    DisposableEffect(enabled) {
        val handler = { latest() }
        if (enabled) DesktopBackHandlers.add(handler)
        onDispose { DesktopBackHandlers.remove(handler) }
    }
}
