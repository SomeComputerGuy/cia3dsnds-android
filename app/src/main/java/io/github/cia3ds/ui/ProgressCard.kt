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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

class ProgressPillState(
    val fill: Float,
    val fillColor: Color,
    val label: String,
    val onClick: (() -> Unit)? = null,
    val onClickLabel: String? = null,
    val isButton: Boolean = false,
    val trailingHint: String? = null,
    val dimmed: Boolean = false,
)

@Composable
fun ProgressPill(state: ProgressPillState, modifier: Modifier = Modifier) {
    val animated by animateFloatAsState(
        targetValue = state.fill.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 300),
        label = "progressFill",
    )
    val scheme = MaterialTheme.colorScheme
    val enabledButton = state.isButton && state.onClick != null && !state.dimmed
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
    Box(
        modifier = modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .height(40.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(track)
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
            ),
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
