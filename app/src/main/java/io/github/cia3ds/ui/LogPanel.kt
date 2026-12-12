package io.github.cia3ds.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp

// The log box itself, with no heading row above it: its top edge lines
// up with the controls card beside it. Save and Copy live in the top
// bar's log menu (MainActivity LogMenu).
//
// listState and following are held by the caller (DecryptUiState),
// not remembered here: this panel leaves composition on every trip
// to Settings/About and on every side-by-side/stacked layout switch,
// and a composition-local holder would reset the reading position
// on each return. Held above the screen switch, the same list
// state and following flag survive both, so a reader who scrolled
// up stays scrolled up, and a follower lands on the new tail.
@Composable
fun LogPanel(
    lines: List<String>,
    listState: LazyListState,
    following: MutableState<Boolean>,
    modifier: Modifier = Modifier,
) {
    var follow by following

    // Only the reader moves following: drags and flings arrive
    // here, programmatic scrolls do not. Toward earlier lines
    // stops it; settling at the end resumes it. Consumes nothing.
    val followConnection = remember(listState, following) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y > 0f) following.value = false
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset, available: Offset, source: NestedScrollSource,
            ): Offset {
                following.value = !listState.canScrollForward
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                following.value = !listState.canScrollForward
                return Velocity.Zero
            }
        }
    }

    // While following, scroll instantly to the true end: an offset
    // far past the last line, so measure scrolls back to fill the
    // viewport (half of Int.MAX_VALUE cannot overflow that
    // scrollback, which adds at most the viewport height). When
    // not following, the list state keeps the reader's place.
    LaunchedEffect(lines.size, lines.lastOrNull(), follow) {
        if (follow && lines.isNotEmpty()) {
            listState.scrollToItem(lines.lastIndex, Int.MAX_VALUE / 2)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().nestedScroll(followConnection),
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        ) {
            itemsIndexed(lines) { _, line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = colorForLine(line),
                )
            }
        }
    }
}

@Composable
private fun colorForLine(line: String) = when {
    line.startsWith("ERR") -> MaterialTheme.colorScheme.error
    line.startsWith("WARN") -> MaterialTheme.colorScheme.tertiary
    line.startsWith("$") || line.startsWith("==") -> MaterialTheme.colorScheme.primary
    line.startsWith("[") -> MaterialTheme.colorScheme.secondary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
