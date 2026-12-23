package androidx.lifecycle.viewmodel.compose

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.AndroidViewModel
import io.github.cia3ds.desktop.DesktopServices

object DesktopViewModels {
    private val models = mutableMapOf<Class<*>, AndroidViewModel>()

    @Suppress("UNCHECKED_CAST")
    fun <T : AndroidViewModel> get(type: Class<T>): T = models.getOrPut(type) {
        type.getDeclaredConstructor(Application::class.java)
            .newInstance(DesktopServices.application)
    } as T
}

@Composable
inline fun <reified T : AndroidViewModel> viewModel(): T =
    remember { DesktopViewModels.get(T::class.java) }
