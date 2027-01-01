package com.rikkaminis.app.ui.chat

import android.net.Uri
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.db.DurableQueuedInputEntity
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.provider.LLMProvider
import com.rikkaminis.app.service.DispatchTasks
import com.rikkaminis.app.service.SessionActivityTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Deterministic across deserialization, including image bytes and tool argument objects. */
internal fun contextProjectionFingerprint(
    history: List<LLMMessage>,
    model: String,
    window: Int?,
    policy: List<Boolean>,
    summary: String?,
    systemPrompt: String?,
    toolSchemas: List<String>,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun value(text: String?) {
        val bytes = text.orEmpty().toByteArray(Charsets.UTF_8)
        digest.update(bytes.size.toString().toByteArray())
        digest.update(0)
        digest.update(bytes)
    }
    value(model); value(window.toString()); value(policy.joinToString()); value(summary); value(systemPrompt)
    toolSchemas.forEach(::value)
    history.forEach { message ->
        value(message.role.value); value(message.dbMessageId); value(message.content); value(message.reasoningContent)
        message.imageParts.forEach { image -> value(image.mimeType); digest.update(image.data) }
        message.audioParts.forEach { audio -> value(audio.format); value(audio.base64Data) }
        message.contentParts.forEach { part ->
            when (part) {
                is AgentContentPart.Text -> { value("text"); value(part.text) }
                is AgentContentPart.ToolUse -> { value("tool_use"); value(part.id); value(part.name); value(canonicalContextJson(part.input)) }
                is AgentContentPart.ToolResult -> {
                    value("tool_result"); value(part.id); value(part.name); value(part.content); value(part.isError.toString())
                    value(part.imageMimeType); part.imageData?.let(digest::update)
                }
                is AgentContentPart.ImageData -> { value("image"); value(part.mimeType); digest.update(part.data) }
            }
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun canonicalContextJson(value: Any?): String = when (value) {
    is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(prefix = "{", postfix = "}") {
        JSONObject.quote(it) + ":" + canonicalContextJson(value.opt(it))
    }
    is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonicalContextJson(value.opt(it)) }
    is String -> JSONObject.quote(value)
    null, JSONObject.NULL -> "null"
    else -> value.toString()
}

/** Same model id can have different capacities on different accounts or gateways.
 * Keep the route digest separate so changing a user budget preserves a known
 * provider ceiling. Neither the URL nor its query parameters enter Room. */
internal fun LLMProvider.contextWindowScope(): String {
    val instance = instanceContext
    val route = listOf(
        instance?.id, instance?.providerType?.name ?: name, instance?.customBaseURL?.trimEnd('/'),
        instance?.appendV1Suffix, instance?.useResponsesAPI, instance?.azureMode, requestScope, model.id,
    )
    return contextDigest(route.joinToString("\u0000").toByteArray(Charsets.UTF_8))
}

/** Old unscoped fingerprints and missing projections require a fresh check. */
internal fun ContextPauseEntity.scopedProviderWindow(): Pair<String, Int>? {
    val limit = providerWindowTokens ?: return null
    val scope = conditionFingerprint.substringBefore(':', missingDelimiterValue = "")
    return if (scope.isEmpty()) null else scope to limit
}

internal fun ChatViewModel.contextConditionFingerprint(
    providerScope: String = currentProvider?.contextWindowScope().orEmpty(),
): String = providerScope + ":" + contextProjectionFingerprint(
    history = redactToolHistoryForModel(effectiveAgentHistory()),
    model = "${liveEffectiveModel()}:${_activeEntryId.value}",
    window = effectiveContextWindowTokens(),
    policy = listOf(AgentRuntimeLimitsPrefs.autoContextOffloadEnabled(), AgentRuntimeLimitsPrefs.autoCompactEnabled(), AgentRuntimeLimitsPrefs.autoContextTrimEnabled(), _isCompacting.value || compactJob?.isActive == true),
    summary = _compactSummary.value,
    systemPrompt = systemPromptForSession(),
    toolSchemas = agentTools.map { canonicalContextJson(it.toOpenAIJson()) } + listOf(
        com.rikkaminis.app.provider.ImageBudget.requestMaxBytes().toString(),
        AgentRuntimeLimitsPrefs.autoCompactMinTailTokens().toString(),
        AgentRuntimeLimitsPrefs.autoCompactMinIntervalMin().toString(),
        effectiveThinkingLevel.name,
        currentProvider?.let { dynamicMaxTokens(it) }.toString(),
        // A cooldown changes eligibility only at this boundary, not on every
        // clock tick. Repeated Resume while it remains closed stays read-only.
        (lastAutoCompactAtMs <= 0 ||
            System.currentTimeMillis() - lastAutoCompactAtMs >= AgentRuntimeLimitsPrefs.autoCompactMinIntervalMin() * 60_000L).toString(),
    ),
)

/** Called only after the engine's complete tool batch and transcript barriers. */
internal suspend fun ChatViewModel.pauseForContext(descriptor: ContextPauseDescriptor) {
    val sid = activeSessionId
    val ownerToken = streamingClaimToken
    val ownerEpoch = streamingClaimEpoch
    // Scheduled ceilings expire on settlement. An unattended wake would
    // otherwise start a new run outside that one-shot authorization.
    val manualOnly = ownerToken === rateResumeClaimToken ||
        com.rikkaminis.app.agent.runtime.AgentRunBudgetCeilings.lookup(sid) != null
    val previousPause = _contextPause.value ?: pendingContextSend
    val execution = requireNotNull(chatRepository.execution) { "Context pause storage is unavailable" }
    var pause = ContextPauseEntity(
        sessionId = sid,
        reason = if (manualOnly) descriptor.reason.afterRateResume() else descriptor.reason,
        runId = descriptor.runId,
        logicalRoundId = descriptor.logicalRoundId,
        historyAnchor = agentHistory.lastOrNull { !it.dbMessageId.isNullOrBlank() }?.dbMessageId.orEmpty(),
        conditionFingerprint = contextConditionFingerprint(descriptor.providerScope),
        modelId = descriptor.modelId,
        inputTokens = descriptor.inputTokens.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
        windowTokens = descriptor.windowTokens,
        outputFloor = descriptor.outputFloor,
        continuationTail = descriptor.continuationTail,
        providerWindowTokens = descriptor.providerWindowTokens,
    )
    // Cover inputs accepted after the first queue snapshot but before the
    // saved pause is published. They must schedule their own durable save,
    // just as inputs arriving during first-send preparation already do.
    // Preserve any existing preparing record so Stop still owns its cleanup.
    val savingPause = pause
    var installedSavingPause = false
    try {
        withContext(Dispatchers.Main.immediate) {
            synchronized(_isStreaming) {
                if (streamingClaimToken !== ownerToken || streamingClaimEpoch != ownerEpoch || !_isStreaming.value) {
                    throw CancellationException("Context pause belongs to a stopped run")
                }
                if (pendingContextSend == null) {
                    pendingContextSend = savingPause
                    installedSavingPause = true
                }
            }
        }
        persistContextQueuedInputs()
        // Do not advertise saved progress until Room commits. A thrown save
        // error follows the run's real persistence-failure path.
        saveContextWorkingHistory(pause)
        pause = pause.copy(conditionFingerprint = contextConditionFingerprint(descriptor.providerScope))
        currentCoroutineContext().ensureActive()
        execution.savePause(pause)
        withContext(Dispatchers.Main.immediate) {
            synchronized(_isStreaming) {
                if (streamingClaimToken !== ownerToken || streamingClaimEpoch != ownerEpoch || !_isStreaming.value) {
                    throw CancellationException("Context pause belongs to a stopped run")
                }
                flushAllStreamingDeltas()
                resetAwaitingResponseSince()
                resetQueueWaitingAhead()
                _contextPause.value = pause
                if (pendingContextSend === savingPause ||
                    (previousPause != null && pendingContextSend === previousPause)
                ) {
                    pendingContextSend = null
                }
                _canResume.value = true
                _error.value = null
                _fallbackContinue.value = _fallbackContinue.value.clear()
                SessionActivityTracker.markContextPaused(sid)
            }
        }
        if (previousPause != null && (previousPause.runId != pause.runId || previousPause.logicalRoundId != pause.logicalRoundId)) {
            contextWorkingOperationDirectory(previousPause).deleteRecursively()
        }
    } catch (failure: Exception) {
        // Cancellation or a failed write may arrive after Room's commit.
        withContext(NonCancellable) {
            val cleared = clearStoppedContexts(listOf(pause),
                clearOwned = { execution.clearPauseIfOwned(sid, it.runId, it.logicalRoundId) || execution.pause(sid) == null },
                discardHistory = { contextWorkingOperationDirectory(it).deleteRecursively(); Unit },
            )
            if (!cleared) (ownerToken as? BackgroundDispatch)?.failStopAcknowledgement()
        }
        throw failure
    } finally {
        if (installedSavingPause) withContext(NonCancellable + Dispatchers.Main.immediate) {
            // Save failure, Stop, or a newer run must not leave this temporary
            // flag behind or let its cleanup erase someone else's pending send.
            if (pendingContextSend === savingPause) pendingContextSend = null
        }
    }
}

internal suspend fun ChatViewModel.onContextRequestReady() {
    val pause = _contextPause.value ?: pendingContextSend ?: return
    requireNotNull(chatRepository.execution).clearPauseIfOwned(pause.sessionId, pause.runId, pause.logicalRoundId)
    // Another run may already have staged a newer snapshot in this session.
    contextWorkingOperationDirectory(pause).deleteRecursively()
    withContext(Dispatchers.Main.immediate) {
        if (_contextPause.value == pause) {
            _contextPause.value = null
            _canResume.value = false
        }
        if (pendingContextSend === pause) pendingContextSend = null
    }
}

/** Copy temporary picker grants before a capacity pause can outlive the process. */
internal suspend fun ChatViewModel.persistContextQueuedInputs() = contextQueuePersistenceMutex.withLock {
    val sid = activeSessionId
    val execution = requireNotNull(chatRepository.execution) { "Queued input storage is unavailable" }
    val existing = execution.queued(sid).associateByTo(mutableMapOf()) { it.id }
    val files = PendingQueueAttachments(context.filesDir, sid)
    var sequence = existing.values.maxOfOrNull { it.createdAt } ?: 0L
    val snapshot = _promptQueue.value
    val durable = try {
        snapshot.map { prompt ->
            if (prompt.id in existing) return@map prompt
            val attachments = prompt.attachments.map { attachment ->
                val destination = files.stage(prompt.id, attachment.id, attachment.fileName) { output ->
                    context.contentResolver.openInputStream(attachment.uri)?.use { input ->
                        input.copyTo(output, bufferSize = 8 * 1024)
                    } ?: error("Cannot read attachment ${attachment.fileName}")
                }
                attachment.copy(uri = Uri.fromFile(destination))
            }
            val saved = prompt.copy(attachments = attachments)
            sequence = maxOf(System.currentTimeMillis(), sequence + 1)
            val row = DurableQueuedInputEntity(sid, saved.id, encodeContextQueuedInput(saved), sequence)
            execution.saveQueued(row)
            existing[saved.id] = row
            saved
        }
    } catch (failure: Throwable) {
        withContext(NonCancellable + Dispatchers.IO) {
            files.rollback({ execution.queued(sid) }, ::liveQueuedAttachmentPaths)
        }
        throw failure
    }
    withContext(Dispatchers.Main.immediate) {
        val byId = durable.associateBy { it.id }
        _promptQueue.value = _promptQueue.value.map { byId[it.id] ?: it }
    }
    // Withdrawal/consumption can occur while attachment copies suspend. Do not
    // resurrect those entries through a late durable write.
    val liveIds = _promptQueue.value.mapTo(hashSetOf()) { it.id }
    val removed = durable.map { it.id }.filterNot { it in liveIds }
    if (removed.isNotEmpty()) files.remove(removed, { existing.values },
        { execution.deleteQueued(sid, removed) }, ::liveQueuedAttachmentPaths)
}

private fun ChatViewModel.liveQueuedAttachmentPaths(): Sequence<String> =
    (_promptQueue.value.asSequence().flatMap { it.attachments.asSequence() } +
        _attachments.value.asSequence() + _preEditAttachments.value.orEmpty().asSequence())
        .mapNotNull { it.uri.takeIf { uri -> uri.scheme == "file" }?.path }

internal suspend fun ChatViewModel.deleteContextQueuedInputs(sessionId: String, prompts: List<QueuedPrompt>) =
    contextQueuePersistenceMutex.withLock {
        val ids = prompts.map { it.id }
        // Consumers remove the queue head here; withdrawal already removed it synchronously.
        // Keeping this inside the lock prevents restore from republishing the old row.
        withContext(Dispatchers.Main.immediate) {
            _promptQueue.value = _promptQueue.value.filterNot { it.id in ids }
        }
        val execution = chatRepository.execution ?: return@withLock
        if (prompts.all { it.attachments.isEmpty() }) execution.deleteQueued(sessionId, ids)
        else PendingQueueAttachments(context.filesDir, sessionId).remove(ids, { execution.queued(sessionId) },
            { execution.deleteQueued(sessionId, ids) }, ::liveQueuedAttachmentPaths)
    }

/** A withdrawal and /clear must wait until the consumer has closed its input streams. */
internal suspend fun ChatViewModel.readQueuedAttachments(prompt: QueuedPrompt, read: (List<InputAttachment>) -> PreparedAttachments) =
    contextQueuePersistenceMutex.withLock {
        val current = _promptQueue.value.firstOrNull()
        if (current?.id != prompt.id || _contextPause.value != null) null else read(current.attachments)
    }

private fun encodeContextQueuedInput(prompt: QueuedPrompt): String = JSONObject().apply {
    put("text", prompt.text)
    put("attachments", JSONArray().apply {
        prompt.attachments.forEach { attachment -> put(JSONObject().apply {
            put("id", attachment.id); put("fileName", attachment.fileName); put("uri", attachment.uri.toString())
            put("mimeType", attachment.mimeType); put("kind", attachment.kind.name)
        }) }
    })
}.toString()

internal suspend fun ChatViewModel.restoreContextQueuedInputs() = contextQueuePersistenceMutex.withLock {
    val execution = chatRepository.execution ?: return@withLock
    val sid = activeSessionId
    val present = _promptQueue.value.mapTo(mutableSetOf()) { it.id }
    val rows = execution.queued(sid)
    val consumed = mutableListOf<String>()
    val restored = rows.mapNotNull { row ->
        if (chatRepository.dao.sessionIdOf("queued-user:${sid}:${row.id}") == sid) {
            consumed += row.id
            return@mapNotNull null
        }
        val json = JSONObject(row.payloadJson)
        val array = json.optJSONArray("attachments") ?: JSONArray()
        val attachments = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            InputAttachment(item.getString("id"), item.getString("fileName"), Uri.parse(item.getString("uri")), item.getString("mimeType"),
                if (item.optString("kind") == "IMAGE") InputAttachment.Kind.IMAGE else InputAttachment.Kind.DOCUMENT)
        }
        QueuedPrompt(row.id, json.optString("text"), attachments)
    }
    // An input already present when restore began may have been withdrawn during a Room read.
    _promptQueue.value.mapTo(present) { it.id }
    _promptQueue.value = _promptQueue.value + restored.filterNot { it.id in present }
    if (consumed.isNotEmpty()) withContext(Dispatchers.IO) {
        PendingQueueAttachments(context.filesDir, sid).remove(consumed, { rows },
            { execution.deleteQueued(sid, consumed) }, ::liveQueuedAttachmentPaths)
    }
}

/** Explicit transcript rewrites terminate the old suspended logical interaction. */
internal suspend fun ChatViewModel.clearContextPauseForHistoryRewrite() {
    val pause = _contextPause.value ?: return
    val removed = requireNotNull(chatRepository.execution).clearPauseIfOwned(pause.sessionId, pause.runId, pause.logicalRoundId)
    finishContextPauseRewrite(pause, removed)
}

/** File and UI cleanup must never precede the commit of a transcript replacement. */
internal suspend fun ChatViewModel.finishContextPauseRewrite(pause: ContextPauseEntity, removed: Boolean) {
    if (removed) DispatchTasks.cancelPaused(context, pause.sessionId, pause.runId)
    contextWorkingOperationDirectory(pause).deleteRecursively()
    withContext(Dispatchers.Main.immediate) {
        if (_contextPause.value == pause) {
            _contextPause.value = null
            _canResume.value = false
        }
        if (pendingContextSend === pause) pendingContextSend = null
    }
}

private fun contextDigest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

private const val TRANSCRIPT_PAGE_SIZE = 64

/** Version 1 hashes a single ordered stream of UTF-8 fields, without page boundaries. */
private fun MessageDigest.updateTranscript(rows: List<MessageEntity>) {
    fun field(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        update(bytes.size.toString().toByteArray()); update(0); update(bytes)
    }
    for (row in rows) {
        // A manual summary may append a notice/divider after a pause without changing the model input.
        if (row.role == "system") continue
        field(row.id); field(row.sortOrder.toString()); field(row.role)
        field(row.partsJson); field(row.reasoningContent.orEmpty())
    }
}

private fun MessageDigest.finishTranscript(): String = digest().joinToString("") { "%02x".format(it) }

internal fun contextTranscriptFingerprint(rows: List<MessageEntity>): String =
    MessageDigest.getInstance("SHA-256").apply { updateTranscript(rows) }.finishTranscript()

internal suspend fun ChatRepository.contextTranscriptFingerprint(sessionId: String): String {
    // Preserve loadMessages' crash-loop guard; the raw pager intentionally doesn't provide one.
    if (com.rikkaminis.app.crash.CrashFrequencyDetector.isSafeMode()) return contextTranscriptFingerprint(emptyList())
    val digest = MessageDigest.getInstance("SHA-256")
    // The tolerant pager also handles oversized rows. Only the page walk belongs in the
    // transaction: image hashing, snapshot serialization and AtomicFile sync must not block writers.
    return dao.withTranscriptSnapshot {
        val total = messageCount(sessionId)
        var offset = 0
        while (offset < total) {
            currentCoroutineContext().ensureActive()
            val limit = minOf(TRANSCRIPT_PAGE_SIZE, total - offset)
            val page = loadMessagePageRaw(sessionId, offset, limit)
            check(page.size == limit) { "Incomplete saved transcript page" }
            digest.updateTranscript(page)
            offset += limit // Includes system rows; sortOrder can have gaps.
        }
        digest.finishTranscript()
    }
}

/** Rebuild request-only continuation intent from the current durable transcript,
 * never from a missing/corrupt snapshot or a possibly edited old tail. An empty
 * assistant tail is meaningful for thinking-only output. */
internal fun contextContinuationTailAfterProjectionLoss(history: List<LLMMessage>): String? =
    history.lastOrNull()?.takeIf { it.role == LLMMessage.Role.ASSISTANT }?.let { last ->
        last.content.ifEmpty {
            last.contentParts.filterIsInstance<AgentContentPart.Text>().joinToString("") { it.text }
        }.takeLast(80)
    }

internal fun ChatViewModel.contextWorkingDirectory(sessionId: String = activeSessionId): File =
    File(context.filesDir, "minis-sessions/$sessionId/context-pauses")

private fun ChatViewModel.contextWorkingOperationDirectory(pause: ContextPauseEntity): File =
    File(contextWorkingDirectory(pause.sessionId), contextDigest((pause.runId + ":" + pause.logicalRoundId).toByteArray()))

private fun ChatViewModel.contextWorkingFile(pause: ContextPauseEntity): File =
    File(contextWorkingOperationDirectory(pause), "history")

internal fun ChatViewModel.discardContextWorkingHistory(pause: ContextPauseEntity) {
    contextWorkingOperationDirectory(pause).deleteRecursively()
}

internal suspend fun ChatViewModel.saveContextWorkingHistory(pause: ContextPauseEntity) {
    val directory = contextWorkingOperationDirectory(pause).apply { check(mkdirs() || isDirectory) }
    val snapshot = ContextWorkingHistory(pause.runId, pause.logicalRoundId,
        chatRepository.contextTranscriptFingerprint(pause.sessionId), agentHistory.toList())
    val imageKeys = java.util.IdentityHashMap<ByteArray, String>()
    val imageReference: (ByteArray) -> String = { bytes ->
        imageKeys[bytes] ?: contextDigest(bytes).also { key ->
            val file = File(directory, "image-$key")
            if (!file.isFile) {
                val atomic = android.util.AtomicFile(file)
                val stream = atomic.startWrite()
                try { stream.write(bytes); atomic.finishWrite(stream) }
                catch (failure: Throwable) { atomic.failWrite(stream); throw failure }
            }
            imageKeys[bytes] = key
        }
    }
    val atomic = android.util.AtomicFile(contextWorkingFile(pause))
    val stream = atomic.startWrite()
    try {
        ContextWorkingHistoryCodec.write(stream, snapshot, imageReference)
        atomic.finishWrite(stream)
    } catch (failure: Throwable) {
        atomic.failWrite(stream)
        throw failure
    }
}

/** Apply only to the exact saved transcript. Edits/imports trigger a fresh check. */
internal suspend fun ChatViewModel.restoreContextWorkingHistory(
    pause: ContextPauseEntity,
    rows: List<MessageEntity>,
) {
    suspend fun requireManualRecheck() {
        // A missing or modified projection cannot authorize an automatic wake.
        val recheck = pause.copy(
            reason = pause.reason.afterRateResume(),
            conditionFingerprint = "",
            continuationTail = contextContinuationTailAfterProjectionLoss(agentHistory),
        )
        if (recheck == pause) return
        val saved = chatRepository.execution?.replacePauseIfCurrent(pause, recheck) == true
        if (_contextPause.value === pause) _contextPause.value = if (saved) recheck else null
    }
    val file = contextWorkingFile(pause)
    if (!file.isFile) {
        requireManualRecheck()
        return
    }
    try {
        val originals = agentHistory.toList()
        val images = HashMap<String, ByteArray>()
        originals.forEach { message ->
            message.imageParts.forEach { images[contextDigest(it.data)] = it.data }
            message.contentParts.forEach { part ->
                val bytes = when (part) {
                    is AgentContentPart.ImageData -> part.data
                    is AgentContentPart.ToolResult -> part.imageData
                    else -> null
                }
                if (bytes != null) images[contextDigest(bytes)] = bytes
            }
        }
        val restored = android.util.AtomicFile(file).openRead().use { input ->
            ContextWorkingHistoryCodec.read(input, originals) { key ->
                require(key.matches(Regex("[0-9a-f]{64}")))
                images[key] ?: File(contextWorkingOperationDirectory(pause), "image-$key").readBytes().also { bytes ->
                    require(contextDigest(bytes) == key) { "Saved context image failed integrity check" }
                    images[key] = bytes
                }
            }
        }
        require(restored.runId == pause.runId && restored.logicalRoundId == pause.logicalRoundId)
        require(restored.transcriptFingerprint == contextTranscriptFingerprint(rows)) { "Saved transcript changed" }
        val knownIds = rows.mapTo(hashSetOf()) { it.id }
        require(restored.history.all { it.dbMessageId == null || it.dbMessageId in knownIds })
        agentHistory.clear()
        agentHistory.addAll(restored.history)
    } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        com.rikkaminis.app.logging.AppLogger.warning(ChatViewModel.TAG, "Saved context requires a fresh projection: ${failure.javaClass.simpleName}")
        requireManualRecheck()
    }
}

/** Durable pending intent covers process death while the first send awaits a shared summary. */
internal suspend fun ChatViewModel.stageContextPendingSend(): ContextPauseEntity {
    val ownerToken = streamingClaimToken
    val ownerEpoch = streamingClaimEpoch
    val pause = ContextPauseEntity(
        sessionId = activeSessionId, reason = "preparing_request",
        runId = java.util.UUID.randomUUID().toString(), logicalRoundId = java.util.UUID.randomUUID().toString(),
        historyAnchor = agentHistory.lastOrNull { it.dbMessageId != null }?.dbMessageId.orEmpty(),
        conditionFingerprint = "", modelId = currentProvider?.model?.id.orEmpty(), inputTokens = 0,
        windowTokens = effectiveContextWindowTokens() ?: 0, outputFloor = 0,
    )
    val execution = requireNotNull(chatRepository.execution)
    var staged = false
    try {
        // Publish ownership before any durable write. Stop must see and wait
        // for this writer even while savePause is still committing.
        withContext(Dispatchers.Main.immediate) {
            synchronized(_isStreaming) {
                if (streamingClaimToken !== ownerToken || streamingClaimEpoch != ownerEpoch || !_isStreaming.value) {
                    throw CancellationException("Pending send belongs to a stopped run")
                }
                if (activeSessionId != pause.sessionId) {
                    throw CancellationException("Pending send session changed")
                }
                pendingContextSend = pause
                // Stop cannot settle Unknown between publication and binding.
                // This is a recovery key, not an engine run or a new prompt.
                (ownerToken as? BackgroundDispatch)?.let { background ->
                    val userId = background.userMessageId
                    if (!background.owns(streamingClaimToken, _isStreaming.value) ||
                        userId.isNullOrBlank() || userId != pause.historyAnchor || background.runId != null
                    ) throw CancellationException("Pending dispatch no longer owns saved input")
                    DispatchTasks.bindPendingSend(context, background.id, pause.sessionId, userId, pause.runId)
                }
            }
        }
        currentCoroutineContext().ensureActive()
        synchronized(_isStreaming) {
            if (streamingClaimToken !== ownerToken || streamingClaimEpoch != ownerEpoch || !_isStreaming.value ||
                pendingContextSend !== pause || activeSessionId != pause.sessionId
            ) throw CancellationException("Pending send belongs to a stopped run")
        }
        saveContextWorkingHistory(pause)
        execution.savePause(pause)
        currentCoroutineContext().ensureActive()
        // Includes inputs accepted during the user-row/attachment save above.
        // Later enqueue operations see pendingContextSend and persist themselves.
        persistContextQueuedInputs()
        staged = true
        return pause
    } catch (failure: Exception) {
        withContext(NonCancellable) {
            val cleared = clearStoppedContexts(listOf(pause),
                clearOwned = { execution.clearPauseIfOwned(it.sessionId, it.runId, it.logicalRoundId) || execution.pause(it.sessionId) == null },
                discardHistory = { discardContextWorkingHistory(it) },
            )
            if (!cleared) (ownerToken as? BackgroundDispatch)?.failStopAcknowledgement()
        }
        throw failure
    } finally {
        if (!staged) withContext(NonCancellable + Dispatchers.Main.immediate) {
            if (pendingContextSend === pause) pendingContextSend = null
        }
    }
}
