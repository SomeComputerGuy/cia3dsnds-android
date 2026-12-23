package androidx.compose.ui.platform

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.cia3ds.desktop.DesktopServices

class DesktopView {
    val isInEditMode: Boolean = true
    val context: Context = Activity()
}

val LocalContext: ProvidableCompositionLocal<Context> =
    staticCompositionLocalOf { DesktopServices.application }

val LocalResources: ProvidableCompositionLocal<Resources> =
    staticCompositionLocalOf { Resources }

val LocalView: ProvidableCompositionLocal<DesktopView> =
    staticCompositionLocalOf { DesktopView() }

val LocalConfiguration: ProvidableCompositionLocal<Configuration> =
    staticCompositionLocalOf { Configuration(0, 0) }
