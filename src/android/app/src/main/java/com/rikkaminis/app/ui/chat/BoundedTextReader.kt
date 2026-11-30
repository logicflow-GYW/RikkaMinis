package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val EmbeddedReaderMaxHeight = 420.dp

/** Lossless ranges, not shell's lossy clipping. Nested hosts supply a finite
 * viewport; a full-page caller may use its own finite vertical constraint.
 * Selection belongs to the host (in particular, user bubbles disable it to
 * keep their Copy/Retry long-press menu). Chunk Texts are registered with the
 * host's own SelectionRegistrar; a host that spans chunk boundaries with a
 * native SelectionContainer must keep its whole-copy action (see
 * CompactSummarySheet) because Compose joins selectables with a newline. */
@Composable
internal fun BoundedTextReader(
    content: String,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    maxHeight: Dp? = EmbeddedReaderMaxHeight,
    softWrap: Boolean = true,
    renderChunk: (@Composable (String, IntRange) -> Unit)? = null,
) {
    val ranges = remember(content) { ThinkingReadPlanner.chunks(content) }
    val viewport = if (maxHeight == null) modifier else modifier.heightIn(max = maxHeight)
    LazyColumn(
        state = rememberLazyListState(),
        modifier = viewport.fillMaxWidth(),
    ) {
        items(count = ranges.size, key = { ranges[it].first }) { index ->
            val range = ranges[index]
            val chunk = remember(content, range, index, ranges.size) {
                readerDisplayChunk(content, range, index == ranges.lastIndex)
            }
            if (renderChunk == null) Text(text = chunk, style = textStyle, softWrap = softWrap)
            else renderChunk(chunk, range)
        }
    }
}
