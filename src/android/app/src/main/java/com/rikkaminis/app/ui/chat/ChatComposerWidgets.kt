package com.rikkaminis.app.ui.chat

// [T-android-split-chat] Composer/input widgets + tool preview/status bar
// extracted verbatim from ChatScreen.kt: AttachmentChip, InputCircleButton,
// MicButton, ToolPreviewThumbnail, FloatingToolStatusBar, ThinkingLevelPicker.
// Imports pruned to used symbols (2026-10-27); externally-called ones internal.

import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.material.icons.filled.KeyboardArrowUp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import com.rikkaminis.app.R
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.ui.DisplayBitmapLimits
import com.rikkaminis.app.ui.theme.ChatColors

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AttachmentChip(
    attachment: InputAttachment,
    onRemove: () -> Unit,
    onClick: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
) {
    // iOS UserAttachmentList parity: 64dp chip + xmark.circle.fill remove
    // badge at the top-right that sits HALF on the chip and HALF outside
    // (a 20dp circle offset by -6dp / -6dp). The outer Box is sized 72dp
    // so the badge isn't clipped; the chip itself stays exactly 64dp,
    // padded into the Box at TopStart.
    val chipShape = RoundedCornerShape(8.dp)
    // Outer Box gives the badge room to "spill out" past the chip's
    // top-right corner without being clipped: chip is 64dp at TopStart,
    // badge is 20dp at TopEnd, so the outer needs 64 + half(badge) ≈ 72dp
    // wide and ≈ 70dp tall.
    Box(modifier = Modifier.size(width = 72.dp, height = 70.dp)) {
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .size(64.dp)
                // Tap the chip body (NOT the remove badge — that lives in
                // the outer Box) to preview the attachment, mirroring iOS
                // InputAttachmentTile.onTapGesture in AIChatView.swift:3699.
                .clip(chipShape)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
        ) {
            if (attachment.isImage) {
                AsyncImage(
                    model = attachment.uri,
                    contentDescription = attachment.fileName,
                    modifier = Modifier
                        .matchParentSize()
                        .clip(chipShape)
                        .border(1.dp, ChatColors.thumbnailBorder, chipShape),
                    contentScale = ContentScale.Crop,
                )
            } else {
                // File chip (iOS: icon + filename inside a tinted square)
                Column(
                    modifier = Modifier
                        .matchParentSize()
                        .background(MaterialTheme.colorScheme.surfaceVariant, chipShape)
                        .border(1.dp, ChatColors.thumbnailBorder, chipShape),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.InsertDriveFile,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = attachment.fileName,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
        // Remove badge (iOS: xmark.circle.fill at the chip's top-right
        // corner, sitting half on / half off the thumbnail). Hairline
        // border keeps the badge readable against image content.
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(20.dp)
                .background(MaterialTheme.colorScheme.surface, CircleShape)
                .border(0.5.dp, ChatColors.thumbnailBorder, CircleShape)
                .clip(CircleShape)
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Close,
                contentDescription = stringResource(R.string.common_remove),
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

/** A 40 dp visual button in Material's 48 dp interactive slot. */
@Composable
internal fun InputCircleButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    background: Color = ChatColors.inputIconBg,
    contentColor: Color = ChatColors.secondaryText,
    content: @Composable () -> Unit,
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = background,
            contentColor = contentColor,
            disabledContainerColor = ChatColors.sendButtonDisabled,
            disabledContentColor = ChatColors.tertiaryText,
        ),
        content = content,
    )
}

// ─── Tool Preview Thumbnail (iOS: ToolPreviewThumbnail — tool-specific preview) ──

@Composable
private fun ToolPreviewThumbnail(
    block: AssistantBlock,
    toolAccent: Color,
    onClick: () -> Unit,
    // [T-android-browser-preview-thumb] For browser_use blocks whose action
    // does not produce a screenshot (get_readable, get_text, fetch, etc.),
    // fall back to the most-recent prior browser_use screenshot — same
    // semantics the expanded detail sheet uses. Resolved at the call site
    // because toolBlocks isn't in scope here.
    fallbackImagePath: String? = null,
) {
    val args = remember(block.toolArgs) {
        try { org.json.JSONObject(block.toolArgs) } catch (_: Exception) { org.json.JSONObject() }
    }

    // T141: shell_execute live HUD — CPU% + MEM ribbon at the thumbnail
    // bottom while the tool is RUNNING/STREAMING/PENDING. Mirrors iOS
    // ToolLiveSheet.swift:1926 small overlay (5pt monospace, white .8 on
    // black .6).
    val isShellTool = block.toolName == "shell_execute"
    val isLive = block.toolStatus == ToolBlockStatus.RUNNING ||
        block.toolStatus == ToolBlockStatus.STREAMING ||
        block.toolStatus == ToolBlockStatus.PENDING
    val resourceMonitor = rememberSystemResourceMonitor(active = isShellTool && isLive)

    val thumbnailShape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .size(width = 100.dp, height = 65.dp)
            .shadow(elevation = 10.dp, shape = thumbnailShape, ambientColor = Color.Black.copy(alpha = 0.15f), spotColor = Color.Black.copy(alpha = 0.25f))
            .clip(thumbnailShape)
            .background(
                when (block.toolName) {
                    "file_read", "file_write" -> ChatColors.secondaryBg
                    "file_edit" -> ChatColors.terminalThumbBg
                    else -> ChatColors.terminalThumbBg
                }
            )
            .border(0.5.dp, ChatColors.thumbnailBorder, thumbnailShape)
            .clickable(onClick = onClick),
    ) {
        when (block.toolName) {
            "shell_execute" -> {
                // iOS: command title + last 12 lines of output in green mono
                val command = extractShellCommand(args, block)
                Column(modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)) {
                    Text(
                        text = boundedDisplayLabel("$ $command"),
                        fontSize = 7.sp,
                        lineHeight = 8.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = Color.White.copy(alpha = 0.6f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (block.content.isNotEmpty()) {
                        Text(
                            text = boundedDisplayTail(block.content, 12),
                            fontSize = 5.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = toolAccent.copy(alpha = 0.85f),
                            maxLines = 12,
                            lineHeight = 6.5.sp,
                        )
                    }
                }
            }

            "file_edit" -> {
                // iOS: diff preview — old lines in red, new lines in green
                val oldStr = args.optString("old_string", "")
                    .ifEmpty { extractPartialJsonString("old_string", block.toolArgs) ?: "" }
                val newStr = args.optString("new_string", "")
                    .ifEmpty { extractPartialJsonString("new_string", block.toolArgs) ?: "" }
                Column(modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp)) {
                    if (oldStr.isNotEmpty()) {
                        boundedDisplayTail(oldStr, 5).lines().forEach { line ->
                            Text(
                                text = boundedDisplayLabel("- $line"),
                                fontSize = 5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFFF6B6B),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                lineHeight = 6.sp,
                            )
                        }
                    }
                    if (newStr.isNotEmpty()) {
                        boundedDisplayTail(newStr, 5).lines().forEach { line ->
                            Text(
                                text = boundedDisplayLabel("+ $line"),
                                fontSize = 5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF4ADE80),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                lineHeight = 6.sp,
                            )
                        }
                    }
                    if (oldStr.isEmpty() && newStr.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Icon(toolIconFor("file_edit"), contentDescription = null, tint = toolAccent.copy(alpha = 0.5f), modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }

            "file_read", "file_write" -> {
                // iOS ToolPreviewThumbnail.textPreview: filename header + last N lines of
                // content. For file_write during streaming, prefer partial `content` from
                // toolArgs JSON (mirrors iOS block.streamingFileContent).
                val path = args.optString("path", "")
                    .ifEmpty { extractPartialJsonString("path", block.toolArgs) ?: "" }
                val rawName = if (path.contains("/")) path.substringAfterLast("/") else path
                val header = when {
                    rawName.isNotEmpty() -> rawName
                    block.toolName == "file_write" -> "Write file"
                    else -> "Read file"
                }
                val displayText = if (block.toolName == "file_write") {
                    args.optString("content", "")
                        .ifEmpty { extractPartialJsonString("content", block.toolArgs) ?: "" }
                        .ifEmpty { block.content }
                } else {
                    block.content
                }
                Column(modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) {
                    Text(
                        text = boundedDisplayLabel(header),
                        fontSize = 7.sp,
                        lineHeight = 8.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = ChatColors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (displayText.isNotEmpty()) {
                        Text(
                            text = boundedDisplayTail(displayText, 12),
                            fontSize = 5.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = toolAccent.copy(alpha = 0.85f),
                            maxLines = 12,
                            lineHeight = 6.5.sp,
                        )
                    }
                }
            }

            "memory_write", "memory_get" -> {
                // iOS ToolPreviewThumbnail: header = action name, body = last
                // lines of memory content. memory_write takes content from
                // toolArgs (the text being saved); memory_get takes it from
                // block.content (the search result), prefixed with the
                // queried keywords. Mirrors ToolDetailSheet's resolution
                // (ChatScreen.kt:4581) so the thumbnail isn't an empty pink
                // icon while the rest of the UI shows real text.
                val memContent = if (block.toolName == "memory_write") {
                    args.optString("content", "")
                        .ifEmpty { extractPartialJsonString("content", block.toolArgs) ?: "" }
                        .ifEmpty { block.content }
                } else {
                    block.content
                }
                val keywords = args.optString("keywords", "")
                    .ifEmpty { extractPartialJsonString("keywords", block.toolArgs) ?: "" }
                val displayText = if (block.toolName == "memory_get" && keywords.isNotEmpty()) {
                    "Keywords: $keywords\n$memContent"
                } else memContent
                Column(modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) {
                    Text(
                        text = boundedDisplayLabel(block.toolName),
                        fontSize = 7.sp,
                        lineHeight = 8.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = ToolMemoryAccent.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (displayText.isNotEmpty()) {
                        Text(
                            text = boundedDisplayTail(displayText, 12),
                            fontSize = 5.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = toolAccent.copy(alpha = 0.85f),
                            maxLines = 12,
                            lineHeight = 6.5.sp,
                        )
                    }
                }
            }

            "read_image" -> {
                // [T-android-read-image-preview] Show the read image as a
                // thumbnail (parity with iOS ToolCapsuleView .readImageTool and
                // with the browser_use case below). Pre-fix read_image fell into
                // the generic `else` branch and rendered only its metadata text
                // line ("[/var/.../x.png | WxH | N bytes]") with no thumbnail.
                // Decode off the main thread (T285 rationale).
                val bitmap by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(
                    initialValue = null,
                    block.imageFilePath,
                ) {
                    val path = block.imageFilePath
                    value = if (path == null) null else withContext(Dispatchers.IO) {
                        // [T-android-tool-thumb-fullres-decode] thumbnail-bounded decode.
                        DisplayBitmapLimits.decodeFileBounded(path, DisplayBitmapLimits.MAX_THUMBNAIL_EDGE_PX)
                    }
                }
                val bmp = bitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = stringResource(R.string.chat_read_image),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            toolIconFor(block.toolName),
                            contentDescription = null,
                            tint = toolAccent.copy(alpha = 0.6f),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }

            "browser_use" -> {
                // Prefer live WebView snapshot while the tool is running; fall back to
                // any saved imageFilePath, then globe icon.
                // T285: decode the saved screenshot off the main thread —
                // BitmapFactory.decodeFile inside `remember {}` was running
                // synchronously on the composition thread, blocking the
                // chat-tap → preview navigation transition for ~150-350ms
                // on multi-MB browser screenshots.
                val liveBitmap = rememberBrowserLiveSnapshot(block)
                val savedBitmap by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(
                    initialValue = null,
                    block.imageFilePath,
                    fallbackImagePath,
                ) {
                    // Prefer this block's own screenshot; if absent (read-only
                    // browser actions like get_readable/get_text/fetch/etc.),
                    // borrow the most recent prior browser_use screenshot so
                    // the thumb doesn't degrade to the globe placeholder.
                    val path = block.imageFilePath ?: fallbackImagePath
                    value = if (path == null) null else withContext(Dispatchers.IO) {
                        // [T-android-tool-thumb-fullres-decode] thumbnail-bounded decode.
                        DisplayBitmapLimits.decodeFileBounded(path, DisplayBitmapLimits.MAX_THUMBNAIL_EDGE_PX)
                    }
                }
                val bitmap = liveBitmap ?: savedBitmap
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = stringResource(R.string.chat_browser_screenshot),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.Language,
                            contentDescription = null,
                            tint = toolAccent.copy(alpha = 0.6f),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }

            else -> {
                // Generic: icon or content preview
                if (block.content.isNotEmpty()) {
                    Column(modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp)) {
                        Text(
                            text = boundedDisplayTail(block.content, 12),
                            fontSize = 5.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = toolAccent.copy(alpha = 0.85f),
                            maxLines = 12,
                            lineHeight = 6.5.sp,
                        )
                    }
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(toolIconFor(block.toolName), contentDescription = null, tint = toolAccent.copy(alpha = 0.5f), modifier = Modifier.size(20.dp))
                    }
                }
            }
        }

        // T141: live CPU/MEM HUD ribbon. Sits at the thumbnail's bottom edge,
        // matching the iOS small-overlay parity (ToolLiveSheet.swift:1926):
        // 5sp monospace, white at 80% alpha, on a black-60% background with
        // bottom-rounded corners that line up with the parent thumbnailShape.
        if (isShellTool && isLive) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .heightIn(max = 10.dp)
                    .clip(RoundedCornerShape(bottomStart = 8.dp, bottomEnd = 8.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(vertical = 1.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "${resourceMonitor.formattedCpu()}  ${resourceMonitor.formattedMem(compact = true)}",
                    fontSize = 5.sp,
                    lineHeight = 8.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    color = Color.White.copy(alpha = 0.8f),
                )
            }
        }
    }
}

// ─── Floating Tool Status Bar (iOS: thumbnail + status capsule + pagination) ─

/**
 * [FIX-C8/F-07] Where the floating bar's page cursor lands after [toolBlocks]
 * changed.
 *
 * Three cases, in priority order:
 *  - the newest block is live → follow it (unchanged behaviour, T261 note);
 *  - the cursor points past the end (edit-and-resend / retry / session switch
 *    shorten the list) → clamp to the newest surviving block, i.e. keep the bar
 *    on screen instead of early-returning an empty composable;
 *  - everything else → keep the user's paged position (paging is deliberate).
 *
 * Pure so the shrink transition can be pinned by a JVM test: the bar itself is
 * a @Composable and cannot be driven from a unit test.
 */
internal fun floatingToolIndexAfterUpdate(
    currentIndex: Int,
    lastIndex: Int,
    newestActive: Boolean,
): Int {
    val clamped = lastIndex.coerceAtLeast(0)
    if (newestActive) return clamped
    if (currentIndex > lastIndex) return clamped
    return currentIndex.coerceAtLeast(0)
}

/**
 * [FIX-C8/F-07] The index the bar may *read* — [currentIndex] clamped into
 * `0..lastIndex`. Composed separately from [floatingToolIndexAfterUpdate]
 * because the state write happens in a [LaunchedEffect] (one frame late) while
 * the read happens on the frame that shrank the list.
 */
internal fun floatingToolSafeIndex(currentIndex: Int, lastIndex: Int): Int =
    currentIndex.coerceIn(0, lastIndex.coerceAtLeast(0))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FloatingToolStatusBar(
    toolBlocks: List<AssistantBlock>,
    onStop: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onOpenTerminalWithCommand: (String) -> Unit = {},
    // T261: detail open routes through ChatViewModel state so this bar
    // shares one always-mounted sheet with the in-list pills (no more
    // dueling local-remember sheets, no LaunchedEffect(lastIndex) page
    // jumps when a new tool starts mid-view).
    onOpenDetail: (String) -> Unit = {},
) {
    var currentIndex by remember { mutableStateOf(toolBlocks.lastIndex.coerceAtLeast(0)) }
    val lastIndex = toolBlocks.lastIndex
    LaunchedEffect(lastIndex) {
        // [fix/audit0917-b8] Follow the newest block ONLY while it is actually
        // running. The old check was on the *currently shown* block, so a user
        // who paged back to a finished tool got yanked forward again on every
        // new tool call — contradicting the T261 note right below ("the user
        // may have paged via the chevrons"). Paging is now respected once the
        // newest block settles, and a genuinely live tool still auto-follows.
        val newest = toolBlocks.getOrNull(lastIndex)
        val newestActive = newest?.toolStatus == ToolBlockStatus.RUNNING ||
            newest?.toolStatus == ToolBlockStatus.STREAMING ||
            newest?.toolStatus == ToolBlockStatus.PENDING
        // [FIX-C8/F-07] Also shrink when the list itself shrank. currentIndex is
        // raw `remember` state (no key on toolBlocks), so an edit-and-resend, a
        // retry or a session switch can leave it past the new lastIndex. The
        // old code only moved it forward, so `getOrNull` returned null and this
        // whole composable early-returned: the bar vanished (no thumbnail, no
        // stop button, no chevrons) while ChatScreen's bottomReserve — driven by
        // `hasFloatingTools`, not by this composable — kept reserving 83 dp of
        // empty space above the composer.
        currentIndex = floatingToolIndexAfterUpdate(currentIndex, lastIndex, newestActive)
    }
    // Clamp at the read site too: the effect above runs one frame after the
    // shrink, and that frame must still render a block rather than vanish.
    val shownIndex = floatingToolSafeIndex(currentIndex, lastIndex)
    val block = toolBlocks.getOrNull(shownIndex) ?: return
    // T261: sheet is hoisted to ChatScreen top-level; this bar only emits
    // open events. The current-displayed block id is what we want shown
    // when the user opens the sheet from this surface (not necessarily
    // the latest tool — the user may have paged via the chevrons).
    val onOpenCurrentDetail: () -> Unit = { onOpenDetail(block.id) }

    val isDone = block.toolStatus == ToolBlockStatus.SUCCESS
    val isFailed = block.toolStatus == ToolBlockStatus.FAILED ||
        block.toolStatus == ToolBlockStatus.TIMEOUT
    // [T-dedup-neutral-status] DEDUPLICATED shares cancelled's neutral styling.
    val isCancelled = block.toolStatus == ToolBlockStatus.CANCELLED ||
        block.toolStatus == ToolBlockStatus.DEDUPLICATED
    val isRunning = block.toolStatus == ToolBlockStatus.RUNNING ||
        block.toolStatus == ToolBlockStatus.STREAMING ||
        block.toolStatus == ToolBlockStatus.PENDING
    val toolAccent = toolAccentColor(block.toolName)
    val previewEnabled = LocalToolPreviewEnabled.current

    // iOS layout: ZStack(alignment: .bottomLeading)
    // Thumbnail (100×65dp) floats ABOVE the status bar (38dp tall)
    val thumbnailWidth = 100.dp
    val thumbnailHeight = 65.dp
    val barHeight = 38.dp
    val thumbnailOverhang = thumbnailHeight - barHeight  // 14dp above bar
    val thumbnailInset = 10.dp
    val barStartPadding = if (previewEnabled) thumbnailWidth + thumbnailInset + 8.dp else 12.dp

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = if (previewEnabled) thumbnailOverhang else 0.dp),  // reserve space for overhang
    ) {
        // Layer 1: Status bar (bottom layer, fills from bottom)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(barHeight)
                .align(Alignment.BottomCenter)
                .shadow(elevation = 8.dp, shape = RoundedCornerShape(10.dp), ambientColor = Color.Black.copy(alpha = 0.06f), spotColor = Color.Black.copy(alpha = 0.12f))
                .background(ChatColors.inputBg, RoundedCornerShape(10.dp))
                .border(0.5.dp, ChatColors.toolBorder, RoundedCornerShape(10.dp))
                .padding(start = barStartPadding, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Status icon
            if (isRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    color = toolAccent,
                    strokeWidth = 1.5.dp,
                )
            } else {
                val (icon, tint) = when {
                    isDone -> Icons.Default.CheckCircle to ToolCheckColor
                    isFailed -> Icons.Default.Error to ToolErrorColor
                    isCancelled -> Icons.Default.Close to ToolCancelColor
                    else -> Icons.Default.Build to MaterialTheme.colorScheme.onSurfaceVariant
                }
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
            }

            Spacer(modifier = Modifier.width(6.dp))

            // [T-step-timestamp v2 aa8b1128] Inline HH:mm:ss prefix
            // removed — see ToolDetailSheet header for the new
            // "HH:mm:ss · 3s" display, surfaced only inside the
            // tapped-open detail sheet so the always-visible status bar
            // stays clean.

            // Tool title
            Text(
                text = boundedDisplayLabel(block.toolTitle.ifEmpty { block.toolName }),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = ChatColors.primaryText,
                maxLines = 1,
                modifier = Modifier
                    .weight(1f)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) { onOpenCurrentDetail() },
                overflow = TextOverflow.Ellipsis,
            )

            // Pagination
            if (toolBlocks.size > 1) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    Icon(
                        Icons.Default.ChevronLeft,
                        contentDescription = stringResource(R.string.chat_nav_previous),
                        tint = if (shownIndex > 0) MaterialTheme.colorScheme.onSurface
                               else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
                        modifier = Modifier
                            .size(18.dp)
                            .clickable(
                                enabled = shownIndex > 0,
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                            ) { if (shownIndex > 0) currentIndex = shownIndex - 1 },
                    )
                    Text(
                        "${shownIndex + 1}/${toolBlocks.size}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        Icons.Default.ChevronRight,
                        contentDescription = stringResource(R.string.chat_nav_next),
                        tint = if (shownIndex < lastIndex) MaterialTheme.colorScheme.onSurface
                               else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
                        modifier = Modifier
                            .size(18.dp)
                            .clickable(
                                enabled = shownIndex < lastIndex,
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                            ) { if (shownIndex < lastIndex) currentIndex = shownIndex + 1 },
                    )
                }
            }
            // T170: stop button removed from the floating bar — only the
            // in-list ToolCallPill keeps the red square. Two stop affordances
            // on the same active tool felt redundant on tight screens.
        }

        // Layer 2: Thumbnail floating above the bar (iOS: ZStack overlay)
        if (previewEnabled) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = thumbnailInset),
            ) {
                // [T-android-browser-preview-thumb] Resolve the previous
                // browser_use screenshot fallback here (toolBlocks is in
                // scope); ToolPreviewThumbnail uses it for browser_use blocks
                // whose action did not produce a screenshot.
                val fallbackImagePath = remember(block.id, toolBlocks) {
                    if (block.toolName != "browser_use" || block.imageFilePath != null) null
                    else {
                        val blockIdx = toolBlocks.indexOfFirst { it.id == block.id }
                        if (blockIdx <= 0) null
                        else (blockIdx - 1 downTo 0).firstNotNullOfOrNull { i ->
                            val prev = toolBlocks[i]
                            if (prev.toolName == "browser_use") prev.imageFilePath else null
                        }
                    }
                }
                ToolPreviewThumbnail(
                    block = block,
                    toolAccent = toolAccent,
                    onClick = { onOpenCurrentDetail() },
                    fallbackImagePath = fallbackImagePath,
                )
            }
        }
    }
}

/**
 * Inline 5-segment picker rendered on the right side of the `/thinking` row.
 * Mirrors iOS `thinkingLevelPicker`: the active level shows a filled pill;
 * the OFF pill uses a muted background, the others use the accent color.
 */
@Composable
internal fun ThinkingLevelPicker(
    /**
     * [T-thinking-effective-level] The level actually in force for this turn
     * (supportsReasoning + ceiling already folded in) — this is what gets a
     * capsule highlight. Passing the RAW stored choice here was the bug: after
     * a group rotation onto a model with a lower ceiling, the raw choice wasn't
     * in `availableLevels` at all, so the row rendered with nothing selected.
     */
    current: ThinkingLevel,
    /**
     * [T-thinking-effective-level] The RAW stored choice, used to decide BOTH
     * whether to draw the orange up-arrow ("your setting is higher, this model
     * caps here") AND what a tap on a capsule means.
     *
     * It cannot be derived from [current]: in this composable's domain
     * `current == min(requested, ceiling)`, so it is never above the ceiling
     * and the cue would never appear. That is not hypothetical — wiring this
     * parameter to the effective flow left the cue reachable in 0 of the 64
     * (ceiling, choice) combinations (it is 15 on the pre-fix code), with no
     * error, log or failed test anywhere.
     */
    requested: ThinkingLevel,
    // [T-android-thinking-level-arch] Levels the CURRENT model actually supports
    // (OFF + everything up to its effectiveMaxThinkingLevel). Passed in so the
    // picker only ever offers reachable tiers; the row scrolls horizontally so
    // the extra GPT-5.6 tiers (MAX/ULTRA) don't overflow a narrow composer.
    availableLevels: List<ThinkingLevel>,
    onSelect: (ThinkingLevel) -> Unit,
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    // [T-android-thinking-level-arch] Clamped state: the user's stored level is
    // higher than what the current model can reach (e.g. ULTRA persisted, then
    // the user switched to DeepSeek which caps at XHIGH). Mirror iOS
    // (fb349342): highlight the highest available capsule in orange with an
    // up-arrow, signalling "your setting is higher, this model caps here".
    //
    // [T-thinking-effective-level] The predicate lives in the provider layer so
    // the JVM tests can cover the whole (requested × ceiling) space. It excludes
    // AUTO — AUTO expresses "let the vendor decide" and is never an intensity,
    // so its appended rank (8) must not be read as "above the ceiling".
    val maxAvailable = availableLevels.lastOrNull { it != ThinkingLevel.OFF && it != ThinkingLevel.AUTO }
    val isClamped = maxAvailable != null &&
        com.rikkaminis.app.provider.isCappedBy(requested, maxAvailable)
    val clampOrange = Color(0xFFFF9500)
    Row(
        modifier = Modifier
            .background(
                ChatColors.secondaryText.copy(alpha = 0.12f),
                RoundedCornerShape(6.dp),
            )
            .clip(RoundedCornerShape(6.dp))
            .horizontalScroll(scrollState),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        availableLevels.forEach { level ->
            val isExactMatch = level == current
            val isClampedHighlight = isClamped && level == maxAvailable
            val isHighlighted = isExactMatch || isClampedHighlight
            // [T-thinking-effective-level] Tap semantics are keyed off the RAW
            // choice, NOT the highlight. When the user's stored level is capped,
            // the orange up-arrow capsule is the model's ceiling — it is NOT the
            // user's setting, so tapping it must SELECT that tier ("use this
            // model's maximum"), which is what the arrow invites. Keying the tap
            // off `isHighlighted` instead sent that tap to OFF: the user asked
            // for the highest available tier and got thinking turned off — the
            // exact reported symptom ("调到最高，但会出现关了的情况").
            // With `requested`, the "tap your current level to switch it off"
            // convention is preserved whenever nothing is clamped (there
            // `current == requested`), and OFF stays reachable by tapping the
            // just-selected capsule a second time (plus the OFF row in
            // ThinkingLevelSheet). The rule itself lives in thinkingTapTarget
            // (provider layer) so it is JVM-testable.
            val bg = when {
                // [T-android-thinking-picker-ui] Clamped tier → orange; normal
                // selection → blue (ChatColors.thinking, the theme-adaptive
                // system blue 007AFF/0A84FF), matching iOS's Color.blue. The
                // old ChatColors.sendButton was black in light / white in dark,
                // so the selected capsule read as unselected. (OFF no longer
                // appears in availableLevels, so its former branch is gone.)
                isClampedHighlight -> clampOrange.copy(alpha = 0.75f)
                isHighlighted -> ChatColors.thinking
                else -> Color.Transparent
            }
            // White text on both the blue and orange fills (readable in both
            // themes); grey when unselected.
            val fg = if (isHighlighted) Color.White else ChatColors.secondaryText
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .background(bg)
                    // [T-android-thinking-level-arch] Tapping the capsule that
                    // IS the stored choice toggles thinking OFF; any other
                    // capsule selects it. The rule is a pure function in the
                    // provider layer so the whole (level × requested) space is
                    // JVM-testable — see thinkingTapTarget.
                    .clickable {
                        onSelect(
                            com.rikkaminis.app.provider.thinkingTapTarget(level, requested),
                        )
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            ) {
                Text(
                    text = level.localizedName(context),
                    fontSize = 11.sp,
                    fontWeight = if (isHighlighted) FontWeight.Bold else FontWeight.Normal,
                    color = fg,
                )
                if (isClampedHighlight) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowUp,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}
