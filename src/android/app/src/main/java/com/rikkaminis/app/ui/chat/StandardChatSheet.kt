package com.rikkaminis.app.ui.chat

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rikkaminis.app.R

/**
 * A null [title] leaves navigation to the content. A null [heightFraction] fits
 * short panels to their content, capped at 90% so tall panels can scroll.
 * [onBackPress] handles navigation inside the dialog before native dismissal.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StandardChatSheet(
    title: String?,
    onDismiss: () -> Unit,
    leadingAction: (@Composable () -> Unit)? = null,
    heightFraction: Float? = 0.9f,
    showClose: Boolean = true,
    onBackPress: (() -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val configuration = LocalConfiguration.current
    // Fit-content (null) caps at the default 0.9 ceiling too — never flush
    // against the screen top: the chat title bar stays visible above the
    // sheet when it fully expands.
    val sheetHeight = (configuration.screenHeightDp * (heightFraction ?: 0.9f).coerceIn(0.1f, 1f)).dp

    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        contentColor = colors.onSurface,
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = containerColor,
        dragHandle = { CompactDragHandle() },
        // Material3 1.3.2 installs a window-level predictive-back callback before
        // it reaches onDismissRequest. Disable ONLY that path for custom back;
        // otherwise an inner navigation pop would hide the entire sheet first.
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = onBackPress == null),
    ) {
        if (onBackPress != null) {
            // Resolve inside the Dialog content, not from the Activity composition
            // inherited by ModalBottomSheet. ComponentDialog owns this view tree.
            val dialogOwner = checkNotNull(LocalView.current.findViewTreeOnBackPressedDispatcherOwner())
            CompositionLocalProvider(
                LocalOnBackPressedDispatcherOwner provides dialogOwner,
                LocalLifecycleOwner provides dialogOwner,
            ) {
                BackHandler(onBack = onBackPress)
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // Fixed detents pin the height; fit-content (null) only
                // caps it, letting the sheet shrink-wrap shorter content
                // while still scrolling anything taller than the cap.
                .then(
                    if (heightFraction == null) {
                        Modifier.heightIn(max = sheetHeight)
                    } else {
                        Modifier.height(sheetHeight)
                    }
                ),
        ) {
            if (title != null) {
                StandardChatSheetHeader(
                    title = title,
                    onDismiss = onDismiss,
                    leadingAction = leadingAction,
                    showClose = showClose,
                )
                HorizontalDivider(color = colors.outlineVariant)
            }
            Box(modifier = if (heightFraction == null) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) {
                content()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompactDragHandle() {
    val shape = BottomSheetDefaults.ExpandedShape
    val edge = MaterialTheme.colorScheme.outline
    Box(
        modifier = Modifier
            .fillMaxWidth()
            // ModalBottomSheet offsets the surface *inside* its modifier. Draw
            // the rim on the moving handle so it stays attached during drags.
            .drawWithCache {
                val depth = 32.dp.toPx()
                val outline = shape.createOutline(Size(size.width, depth * 2), layoutDirection, this)
                val rim = Brush.verticalGradient(listOf(edge, Color.Transparent), endY = depth)
                val stroke = Stroke(width = 2.dp.toPx()) // outer half clipped by the sheet
                onDrawBehind { drawOutline(outline, rim, style = stroke) }
            }
            .padding(top = 10.dp, bottom = 2.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            modifier = Modifier
                .width(36.dp)
                .height(4.dp)
                .background(
                    color = MaterialTheme.colorScheme.outline,
                    shape = RoundedCornerShape(2.dp),
                ),
        )
    }
}

@Composable
fun StandardChatSheetHeader(
    title: String,
    onDismiss: () -> Unit,
    leadingAction: (@Composable () -> Unit)? = null,
    showClose: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .padding(start = if (leadingAction == null) 20.dp else 8.dp, end = 8.dp)
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leadingAction?.invoke()
        val type = MaterialTheme.typography
        val titleStyle = if (LocalConfiguration.current.screenWidthDp < 360) type.titleMedium else type.titleLarge
        Text(
            text = title,
            modifier = Modifier.weight(1f).padding(end = 8.dp, top = 8.dp, bottom = 8.dp),
            style = titleStyle.copy(lineBreak = LineBreak.Heading),
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (showClose) {
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.standard_sheet_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
