package io.github.cia3ds.ui

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsControllerCompat

private val LightColors = lightColorScheme(
    primary = Color(0xFF1F6FEB),
    secondary = Color(0xFF2E4F86),
    background = Color(0xFFF7F7FA),
    surface = Color(0xFFFFFFFF),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7AAEFF),
    secondary = Color(0xFFB8C8E0),
    background = Color(0xFF101418),
    surface = Color(0xFF1A1F25),
)

// The one place the bundle verdict's green is defined (Material
// has no success colour in the scheme): a green that reads on
// the light surface and on the dark one alike, resolved by the
// theme above, never picked inline at a call site.
private val SuccessLight = Color(0xFF2E7D32)
private val SuccessDark = Color(0xFF81C784)

val LocalSuccessColor = staticCompositionLocalOf<Color> { Color.Unspecified }

@Composable
fun Cia3dsTheme(
    pref: ThemePref = ThemePref.System,
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val isDark = when (pref) {
        ThemePref.Light -> false
        ThemePref.Dark -> true
        ThemePref.System -> isSystemInDarkTheme()
    }
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (isDark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        isDark -> DarkColors
        else -> LightColors
    }
    // The system-bar icon appearance follows the resolved in-app
    // theme, not the system setting enableEdgeToEdge read once at
    // create: Appearance -> Light on a dark system would otherwise
    // leave white status icons on the light background.
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            WindowInsetsControllerCompat(window, view).apply {
                isAppearanceLightStatusBars = !isDark
                isAppearanceLightNavigationBars = !isDark
            }
        }
    }
    CompositionLocalProvider(
        LocalSuccessColor provides if (isDark) SuccessDark else SuccessLight,
    ) {
        MaterialTheme(colorScheme = colors, content = content)
    }
}
