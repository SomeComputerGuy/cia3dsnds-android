package androidx.compose.ui.res

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import io.github.cia3ds.desktop.DesktopResources
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.jetbrains.compose.resources.decodeToImageVector

@Composable
fun stringResource(id: Int): String = DesktopResources.string(id)

@Composable
fun stringResource(id: Int, vararg args: Any): String = DesktopResources.string(id, *args)

@Composable
fun pluralStringResource(id: Int, count: Int, vararg args: Any): String =
    DesktopResources.plural(id, count, *args)

@Composable
fun painterResource(id: Int): Painter {
    val density = LocalDensity.current
    val name = DesktopResources.drawableFile(id)
    val bytes = remember(name) { DesktopResources.drawableBytes(name) }
    return if (name.endsWith(".xml")) {
        rememberVectorPainter(remember(name, density) { bytes.decodeToImageVector(density) })
    } else {
        remember(name) { BitmapPainter(bytes.decodeToImageBitmap()) }
    }
}
