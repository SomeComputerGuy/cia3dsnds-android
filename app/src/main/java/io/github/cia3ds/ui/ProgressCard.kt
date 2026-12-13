package io.github.cia3ds.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

// What the bottom bar shows: how full it is and in which colour,
// its one line of text, and what a tap does (null: not tappable).
// isButton draws it as a filled start button instead of a track.
// trailingHint is a short fixed tail (the running pill's "Tap to
// stop"): it keeps its own width while the label gives way to
// ellipsis, instead of the hint being cut off the label's end.
class ProgressPillState(
    val fill: Float,
    val fillColor: Color,
    val label: String,
    val onClick: (() -> Unit)? = null,
    val onClickLabel: String? = null,
    val isButton: Boolean = false,
    val trailingHint: String? = null,
)

@Composable
fun ProgressPill(state: ProgressPillState, modifier: Modifier = Modifier) {
    val animated by animateFloatAsState(
        targetValue = state.fill.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 300),
        label = "progressFill",
    )
    val scheme = MaterialTheme.colorScheme
    val enabledButton = state.isButton && state.onClick != null
    val track = when {
        enabledButton -> scheme.primary
        state.isButton -> scheme.onSurface.copy(alpha = 0.12f)
        else -> scheme.surfaceVariant
    }
    val textColor = when {
        enabledButton -> scheme.onPrimary
        state.isButton -> scheme.onSurface.copy(alpha = 0.38f)
        else -> scheme.onSurface
    }
    // clickable outside minimumInteractiveComponentSize: that
    // modifier only raises the layout to 48dp and centres its
    // child in it (the child is measured with the original
    // constraints), so a clickable inside it keeps a 40dp hit
    // area and 40dp accessibility bounds. With the clickable
    // wrapping it, its own bounds are the raised 48dp while the
    // 40dp visual (the height below) stays centred -- the pill
    // being the bottom bar's only start/stop affordance. The
    // clip shape is PillBandShape, the centred 40dp band of the
    // 48dp layout where the visual actually is, so the ripple
    // drawn over the clickable's 48dp bounds stays clipped to
    // the visible pill instead of spilling past its top and
    // bottom edges. semantics(mergeDescendants) ahead of the
    // clickable folds the label/hint texts into the button's own
    // node: unmerged, TalkBack stops on the label as plain text
    // and then on a nameless (idle arms) or detached (running
    // arms) button -- the Trim toggle row merges the same way.
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(PillBandShape)
            .semantics(mergeDescendants = true) {}
            .then(
                if (state.onClick != null) {
                    Modifier.clickable(
                        role = Role.Button,
                        onClickLabel = state.onClickLabel,
                        onClick = state.onClick,
                    )
                } else {
                    Modifier
                }
            )
            .minimumInteractiveComponentSize()
            .height(40.dp)
            .background(track),
    ) {
        if (!state.isButton) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(animated)
                    .background(state.fillColor.copy(alpha = 0.35f)),
            )
        }
        val hint = state.trailingHint
        if (hint != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = state.label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor,
                    maxLines = 1,
                )
            }
        } else {
            Text(
                text = state.label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 16.dp),
            )
        }
    }
}

// The pill clip shape: the centred 40dp-tall band of whatever
// layout it clips (the 48dp raised bounds), fully rounded. The
// visible pill is that band -- minimumInteractiveComponentSize
// centres the 40dp-high child in the 48dp layout -- so clipping
// to the band, not the whole layout, keeps the ripple on the
// visible pill while the clickable's bounds stay 48dp. A layout
// shorter than 40dp clips to its own full height.
private object PillBandShape : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val bandHeight = minOf(size.height, with(density) { 40.dp.toPx() })
        val top = (size.height - bandHeight) / 2f
        return Outline.Rounded(
            RoundRect(
                left = 0f,
                top = top,
                right = size.width,
                bottom = top + bandHeight,
                cornerRadius = CornerRadius(bandHeight / 2f),
            ),
        )
    }
}
