package androidx.core.view

import android.app.Window
import androidx.compose.ui.platform.DesktopView

class WindowInsetsControllerCompat(window: Window, view: DesktopView) {
    var isAppearanceLightStatusBars = false
    var isAppearanceLightNavigationBars = false
}
