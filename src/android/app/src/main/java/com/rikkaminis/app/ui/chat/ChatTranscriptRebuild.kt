package com.rikkaminis.app.ui.chat

import android.net.Uri
import java.io.File

/**
 * Pure DB-rows → UI transcript rebuild extracted from ChatViewModel
 * (FE-5 route A). The original [ChatViewModel.buildChatMessages] had
 * exactly two impure dependencies — [mediaStore.mediaBaseDir] (a File) and
 * [Uri.fromFile] — both parameterizable, so the whole transform is now a
 * top-level function taking the media base dir.
 */

/** A tool id is local to one request. Match each result once, in order,
 * to an outstanding call in the preceding assistant row. Identity keys keep
 * two structurally identical calls separate without copying their inputs. */
private fun matchedToolResults(rows: List<ParsedRow>): Map<ParsedPart.ToolUse, ParsedPart.ToolResult> {
    val pairs = java.util.IdentityHashMap<ParsedPart.ToolUse, ParsedPart.ToolResult>()
    val pending = mutableMapOf<String, ArrayDeque<ParsedPart.ToolUse>>()
    for (row in rows) {
        when (row.entity.role) {
            "assistant" -> {
                pending.clear()
                for (part in row.parts) if (part is ParsedPart.ToolUse && part.id.isNotBlank()) {
                    pending.getOrPut(part.id) { ArrayDeque() }.addLast(part)
                }
            }
            "user" -> {
                for (part in row.parts) if (part is ParsedPart.ToolResult) {
                    val calls = pending[part.toolUseId] ?: continue
                    val use = calls.firstOrNull() ?: continue
                    if (part.name.isNotBlank() && use.name.isNotBlank() && part.name != use.name) continue
                    pairs[use] = part
                    calls.removeFirst()
                }
                // A user can interject while tools are still running. Only the
                // next assistant request starts a new id namespace.
                if (row.malformed) pending.clear()
            }
        }
    }
    return pairs
}

internal fun restoredToolStatus(result: ParsedPart.ToolResult?, timedOut: Boolean = false): ToolBlockStatus? = when {
    result == null -> null
    result.success && result.output.startsWith("Deduplicated: identical tool call already executed as ") ->
        ToolBlockStatus.DEDUPLICATED
    result.success -> ToolBlockStatus.SUCCESS
    timedOut -> ToolBlockStatus.TIMEOUT
    result.output.startsWith(CANCELLED_MARKER) || result.output.startsWith(LEGACY_CANCELLED_MARKER) ->
        ToolBlockStatus.CANCELLED
    else -> ToolBlockStatus.FAILED
}

/**
 * [B-05 deep-audit-1037] Single source of truth for "does this user row show
 * anything?" — any of the three visible surfaces (caption text, restored
 * images, restored non-image attachments) counts. Before this predicate the
 * five entry points that ask the question each carried their own copy: the
 * transcript rebuild only checked images, the retry guards only checked
 * `content.isBlank()`, and the two DB truncation-count walks only counted
 * non-blank text parts — so a pure-attachment (no caption) user message
 * disappeared on session reload, could not be retried, and shifted the
 * retry/edit cutoff onto the wrong row.
 *
 * The collections are typed [Collection] so the UI-side call sites can pass
 * `List<Uri>` and the test harness can pass plain lists — the decision is
 * "any surface non-empty", never about the element type.
 */
internal fun userRowHasVisibleContent(
    content: String,
    imageUris: Collection<*>,
    attachmentUris: Collection<*>,
): Boolean =
    content.isNotBlank() || imageUris.isNotEmpty() || attachmentUris.isNotEmpty()

/**
 * parts_json variant of [userRowHasVisibleContent] for the two DB
 * truncation-count walks (the edit/retry cutoff search). A persisted user
 * row is a "visible user turn" iff it carries a `mediaRef` part (an
 * attachment survived — [T-android-retry-attachment-loss] and
 * [B-05 deep-audit-1037]) or a text part that is non-blank AFTER the
 * `<user-attached-files>` XML inventory is stripped and is not the resume()
 * synthetic `<system-reminder>` row (which has no UI bubble — counting it
 * shifts the cutoff one user message too early, the
 * [T-ios-retry-anchor-synthetic-user] contract). toolResult-only rows carry
 * neither surface and keep not counting.
 *
 * Malformed parts keep the pre-fix fail-open semantic of both walks (an
 * unparsable row still counts as a visible user turn).
 */
internal fun userPartsJsonHasVisibleContent(partsJson: String): Boolean {
    return try {
        val arr = org.json.JSONArray(partsJson)
        (0 until arr.length()).any { i ->
            val o = arr.getJSONObject(i)
            when (o.optString("type")) {
                "mediaRef" -> true
                "text" -> {
                    val v = o.optString("value", "")
                    v.isNotBlank() &&
                        stripAttachedFilesXml(v).isNotBlank() &&
                        !v.trimStart().startsWith("<system-reminder>")
                }
                else -> false
            }
        }
    } catch (_: Exception) {
        true
    }
}

/**
 * Rebuild the ordered UI [ChatMessage] list from parsed DB rows.
 *
 * Pass 1: match toolResult outputs to individual calls.
 * Pass 2: convert rows, merging tool results into the preceding tool_use
 * block and skipping user rows with no visible content. Then coalesce
 * consecutive assistant messages into one (historical per-row writes from
 * the legacy persist path rendered as separate bubbles otherwise).
 *
 * @param mediaBaseDir base dir for restoring persisted mediaRef files.
 * @param log optional log sink (production wires Log.w; JVM tests no-op).
 */
internal fun buildChatMessagesTranscript(
    parsed: List<ParsedRow>,
    mediaBaseDir: File,
    log: (String) -> Unit = {},
): List<ChatMessage> {
    val results = matchedToolResults(parsed)

    // Second pass: convert messages, merging tool results into blocks.
    // Filter out user messages that only contain toolResult parts (no visible text).
    return parsed.mapNotNull { row ->
        val entity = row.entity
        val body = RestoredText()
        val blocks = mutableListOf<AssistantBlock>()
        val restoredImageUris = mutableListOf<Uri>()
        val restoredAttachmentNames = mutableListOf<String>()
        val restoredAttachmentUris = mutableListOf<Uri>()
        // [fix/fold-paste-split-1114] Where the pasted block starts inside the
        // display `text` accumulated below; null ⇒ fold the whole body.
        var restoredPasteStart: Int? = null

        if (entity.role == "assistant" && !entity.reasoningContent.isNullOrEmpty()) {
            blocks.add(AssistantBlock(
                id = "thinking_restored_${entity.id}",
                kind = "thinking",
                content = entity.reasoningContent,
                toolTitle = "Thinking",
                toolStatus = ToolBlockStatus.SUCCESS,
            ))
        }

        if (row.malformed) {
            // T-PARTS-FALLBACK: short placeholder so the row still appears
            // (so the user can delete or scroll past it) but no longer
            // pulls megabytes through the layout pass.
            log(
                "buildChatMessages: failed to parse partsJson for id=${entity.id} " +
                    "len=${row.sourceChars} role=${entity.role}",
            )
            body.append("(message could not be parsed: ${row.sourceChars} bytes)")
        } else {
            var textBlockCounter = 0
            for ((partIndex, part) in row.parts.withIndex()) {
                when (part) {
                    is ParsedPart.Text -> {
                        val raw = part.value
                        // Strip <system-reminder> and <user-attached-files>
                        // from UI display only. The DB row + agentHistory
                        // keep the raw text so the LLM still sees it.
                        val t = stripDisplayOnlyArtifacts(raw)
                        if (t.isEmpty()) continue
                        // [fix/fold-paste-split-1114] Remember where the pasted
                        // block starts in the ACCUMULATED display text. Checked
                        // by content (`t` still starts with the raw prefix),
                        // because `stripDisplayOnlyArtifacts` can delete text and
                        // would otherwise shift the offset into the wrong place —
                        // a shifted offset renders the user's own words as
                        // "pasted material", which is the defect this field
                        // exists to fix. On any doubt: null ⇒ fold the whole body
                        // (pre-fix behaviour, nothing hidden that was not hidden
                        // before).
                        val pasteStart = part.pasteStart
                        if (pasteStart != null && pasteStart in 1 until t.length &&
                            t.regionMatches(0, raw, 0, pasteStart)
                        ) {
                            restoredPasteStart = body.length + pasteStart
                        }
                        body.append(t)
                        if (entity.role == "assistant") {
                            blocks.add(AssistantBlock(
                                id = "text_restored_${entity.id}_${textBlockCounter++}",
                                kind = "text",
                                content = t,
                            ))
                        }
                    }
                    is ParsedPart.ToolUse -> {
                        val toolId = part.id
                        if (toolId.startsWith("thinking_")) continue
                        val result = results[part]
                        blocks.add(AssistantBlock(
                            id = toolId,
                            toolUiKey = "db:${entity.id}:$partIndex",
                            kind = "tool_use",
                            toolName = part.name,
                            toolTitle = part.description,
                            toolArgs = part.input,
                            content = result?.let { toolOutputTail(it.output) }.orEmpty(),
                            toolStatus = restoredToolStatus(result, part.timedOut),
                            browserURL = part.pageURL,
                            imageFilePath = part.imageFilePath,
                        ))
                    }
                    is ParsedPart.MediaRef -> {
                        // T128: restore persisted media file:// URIs so images and
                        // attachments survive a session reload.
                        // T150: non-image attachments are streamed separately;
                        // only image files are inlined below.
                        if (entity.role != "user") continue
                        val rel = part.relativePath
                        if (rel.isEmpty()) continue
                        val file = File(mediaBaseDir, rel)
                        if (!file.exists()) continue
                        val name = part.originalFileName.ifEmpty { file.name }
                        if (part.mimeType.startsWith("image/")) {
                            restoredImageUris.add(Uri.fromFile(file))
                        } else {
                            restoredAttachmentUris.add(Uri.fromFile(file))
                        }
                        restoredAttachmentNames.add(name)
                    }
                    is ParsedPart.ToolResult -> {
                        // matched in the first pass
                    }
                }
            }
        }

        val text = body.toString()
        // Skip user messages with no visible content.
        // [B-05 deep-audit-1037] The old guard only checked images — a pure
        // non-image attachment user message (restoredAttachmentUris filled,
        // :151) vanished on session reload. The verdict now goes through the
        // ONE shared predicate every visible-content entry point uses.
        if (entity.role == "user" && !userRowHasVisibleContent(text, restoredImageUris, restoredAttachmentUris)) return@mapNotNull null
        // [FIX-D01-COLD] A persisted terminal error is visible content even
        // when the provider emitted no text. Keep ordinary empty rows hidden.
        if (entity.role == "assistant" && text.isBlank() && blocks.isEmpty() && entity.errorInfo.isNullOrBlank()) return@mapNotNull null
        ChatMessage(
            id = entity.id,
            role = entity.role,
            content = text,
            imageUris = restoredImageUris,
            attachmentNames = restoredAttachmentNames,
            attachmentUris = restoredAttachmentUris,
            toolBlocks = blocks,
            sourceDbIds = listOf(entity.id),
            error = entity.errorInfo?.takeIf { it.isNotBlank() },
            // [fix/fold-paste-split-1114] Null for assistant rows, for legacy
            // user rows (no `pasteStart` key) and whenever the display text was
            // rewritten enough that the offset cannot be trusted.
            pasteStartIndex = restoredPasteStart.takeIf { entity.role == "user" },
        )
    }.let(::mergeTranscriptRows)
}
