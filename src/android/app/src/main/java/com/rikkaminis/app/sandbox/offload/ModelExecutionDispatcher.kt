package com.rikkaminis.app.sandbox.offload

import android.content.Context
import android.content.Intent
import android.util.Log
import com.rikkaminis.app.sandbox.NativeOffloadServer
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.ProviderInstance
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.provider.thinking.ThinkingRuleCoding
import com.rikkaminis.app.provider.thinking.ThinkingRuleResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Main-process dispatcher for [ModelExecutionService].
 *
 * Serializes a [minis-model-use run]'s provider call (instance / model /
 * messages / params / passthrough input) into a JSON request file, starts
 * [ModelExecutionService] in the `:modelservice` process, polls for the
 * result file, and returns the result JSON. The service process is killed
 * (stopSelf) after writing the result, returning all its native heap
 * (DirectByteBuffer allocations from the LLM HTTP call) to the OS — the
 * leak containment that in-process GC cannot achieve.
 *
 * Returns `null` when the service cannot be dispatched (no context yet,
 * request dir unwritable, result not ready before timeout) so the caller
 * can fall back to the in-process path — the remote execution is an
 * optimization for leak containment, never a hard dependency.
 */
object ModelExecutionDispatcher {

    private const val TAG = "ModelExecDispatcher"
    private const val REQUEST_TIMEOUT_MS = 3 * 60_000L  // matches agent tool timeout headroom
    private const val POLL_INTERVAL_MS = 200L
    /** Bounded wait for the worker's terminal marker before deleting the dir. */
    private const val TERMINAL_WAIT_MS = 5_000L
    /** Bounded wait for the worker's self-reap before deciding to keep the dir as orphan. */
    private const val REAP_WAIT_MS = 3_000L
    private const val REAP_POLL_MS = 50L

    /** Default base directory for request/result staging. */
    private const val STAGING_ROOT = StreamOwnership.STAGING_ROOT

    /**
     * Build the serialized request JSON for a model run. Pure function —
     * JVM-testable. The API key is deliberately NOT included: the service
     * reads it from EncryptedSharedPreferences directly (same uid, same
     * encrypted prefs file) so the plaintext never touches disk.
     */
    fun buildRequestJson(
        instance: ProviderInstance,
        model: LLMModel,
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        inputJson: String,
        outputExt: String?,
        tools: List<AgentToolDefinition> = emptyList(),
        thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
        streaming: Boolean = false,
        // [FIX-1 / F-191] Enhanced Cache is an instance-level request flag, not
        // a provider-construction flag: the worker builds its own provider
        // through ProviderFactory (whose enhancedCache defaults to false), so a
        // toggle stamped on the main-process provider object never reached the
        // wire. Carried as an explicit payload key instead.
        enhancedCache: Boolean = false,
        // [fix/audit3-1015 F-03] Raw passthrough request (endpoint/method/
        // headers/body) assembled by :app; the worker performs the HTTP call
        // because ProviderBoundary forbids provider calls in the app process.
        passthroughRequest: JSONObject? = null,
    ): String {
        return AnthropicReplayIpc.encodeRequest(JSONObject().apply {
            put("instance_id", instance.id)
            put("instance_label", instance.label)
            put("provider_type", instance.providerType.name)
            put("credential_type", instance.credentialType.name)
            instance.customBaseURL?.let { put("base_url", it) }
            put("append_v1", instance.appendV1Suffix)
            instance.customUserAgent?.let { put("user_agent", it) }
            put("use_responses_api", instance.useResponsesAPI)
            put("image_endpoint_mode", instance.imageEndpointMode.name)
            instance.imageEndpointResolved?.let { put("image_endpoint_resolved", it.name) }
            put("azure_mode", instance.azureMode)

            put("model_id", model.id)
            put("model_display_name", model.displayName)
            put("model_provider", model.provider)
            // [T-worker-reasoning-metadata] The two descriptors that gate the
            // REASONING ECHO must survive the process boundary. Without them the
            // worker rebuilt an LLMModel with both null, so:
            //   • `supportsReasoning == true` (always-reasoning families: the level
            //     cannot turn their reasoning off, so the echo is mandatory) never
            //     reached the gate — it degraded to "echo only when the local level
            //     is enabled";
            //   • `interleavedReasoningField != null` (Anthropic-style interleaved
            //     thinking, GH OpenMinis#70) was never satisfied in the process that
            //     actually sends chat requests → that fix was inert on every
            //     offloaded stream.
            // Same cross-process class as the custom-rule transport below.
            model.supportsReasoning?.let { put("supports_reasoning", it) }
            model.interleavedReasoningField?.let { put("interleaved_reasoning_field", it) }
            // [FIX-1 / F-198] Same cross-process class as the two descriptors
            // above, and the same omission: these two declarative effort fields
            // were produced by ModelsDevApi and consumed by OpenAIProvider
            // (declaredEffortValues feeds ThinkingResolveContext), but never
            // crossed the boundary. The worker rebuilt LLMModel with both null,
            // so the SAME model got a different reasoning_effort depending on
            // which process built the request — measured: glm-5.2 MEDIUM sent
            // {"reasoning_effort":"high"} from main and {} from the worker,
            // while grok-build-0.1 HIGH did the exact opposite. Since the
            // offloaded path is the chat path, the guard the xAI fix added
            // could never fire on a real turn.
            // Present-only semantics match supports_reasoning: absent means
            // "catalog has never said", which is what a model with no entry
            // gets.
            model.reasoningEffortValues?.takeIf { it.isNotEmpty() }
                ?.let { put("reasoning_effort_values", JSONArray(it)) }
            model.declaresNoEffortTiers?.let { put("declares_no_effort_tiers", it) }
            model.inputModalities.orEmpty().let { if (it.isNotEmpty()) put("input_modalities", JSONArray(it)) }
            model.outputModalities.orEmpty().let { if (it.isNotEmpty()) put("output_modalities", JSONArray(it)) }
            model.contextWindow?.let { put("context_window", it) }
            // [P0-worker-max-output-tokens] Same cross-process class as the
            // reasoning descriptors above, and the largest-impact instance of it
            // found so far: `maxOutputTokens` was never written here, so the
            // worker rebuilt LLMModel with it null and `effectiveMaxOutputTokens`
            // fell back to LLMProvider.defaultMaxOutputTokens (16_384 for the
            // OpenAI-family providers the user actually runs). Every offloaded
            // chat request was therefore clamped to a smaller reply budget than
            // the model the user picked allows — measured on-device: 96.3% of
            // requests (173/178) were sent at exactly 16384 while the user's
            // configured models declare up to 128_000.
            // Present-only semantics match context_window: absent means the
            // catalog/user never declared a ceiling, which is what a model with
            // no entry gets.
            model.maxOutputTokens?.let { put("max_output_tokens", it) }

            if (messages.isNotEmpty()) {
                put("messages", JSONArray().apply {
                    messages.forEach { m ->
                        put(JSONObject().apply {
                            put("role", m.role.value)
                            put("content", m.content)
                            // [T-worker-reasoning-content-roundtrip] DeepSeek V4
                            // family: once thinking is on, the API REQUIRES every
                            // tool_calls-bearing assistant message in history to
                            // carry its original `reasoning_content` back
                            // (400 "The 'reasoning_content' in the thinking mode
                            // must be passed back to the API" otherwise). The
                            // main-process OpenAIProvider echo logic reads
                            // LLMMessage.reasoningContent — but this worker IPC
                            // serializer dropped it, so EVERY offloaded path
                            // (chat streaming / titles / compaction / QuickTest)
                            // silently lost the field and the next tool-turn 400'd.
                            // Same family as knobs H1 / worker thinking-rules:
                            // cross-process field wired on the main-process side
                            // only. Serialize when non-null (null = nothing was
                            // captured; empty string is meaningful — DeepSeek V4
                            // emits `reasoning_content: ""` on non-thinking turns
                            // and the echo must round-trip exactly that).
                            m.reasoningContent?.let { put("reasoning_content", it) }
                            if (m.contentParts.isNotEmpty()) {
                                put("contentParts", JSONArray().apply {
                                    m.contentParts.forEach { part ->
                                        put(JSONObject().apply {
                                            when (part) {
                                                is AgentContentPart.Text -> {
                                                    put("kind", "text")
                                                    put("text", part.text)
                                                }
                                                is AgentContentPart.ToolUse -> {
                                                    put("kind", "tooluse")
                                                    put("toolUseId", part.id)
                                                    put("name", part.name)
                                                    put("arguments", part.input ?: JSONObject())
                                                }
                                                is AgentContentPart.ToolResult -> {
                                                    put("kind", "toolresult")
                                                    put("toolUseId", part.id)
                                                    put("name", part.name)
                                                    put("isError", part.isError)
                                                    put("content", part.content)
                                                    part.imageData?.takeIf { it.isNotEmpty() }?.let {
                                                        put("imageDataB64", java.util.Base64.getEncoder().encodeToString(it))
                                                    }
                                                    part.imageMimeType?.let { put("imageMimeType", it) }
                                                    part.imageLinuxPath?.let { put("imageLinuxPath", it) }
                                                }
                                                is AgentContentPart.ImageData -> {
                                                    put("kind", "image")
                                                    put("mimeType", part.mimeType)
                                                    if (part.data.isNotEmpty()) {
                                                        put("b64Data", java.util.Base64.getEncoder().encodeToString(part.data))
                                                    }
                                                    part.linuxPath?.let { put("linuxPath", it) }
                                                }
                                            }
                                        })
                                    }
                                })
                            }
                            if (m.audioParts.isNotEmpty()) {
                                put("audio_parts", JSONArray().apply {
                                    m.audioParts.forEach { a ->
                                        put(JSONObject().apply {
                                            put("format", a.format)
                                            put("data", a.base64Data)
                                        })
                                    }
                                })
                            }
                        })
                    }
                })
            }
            systemPrompt?.let { put("system_prompt", it) }
            put("max_tokens", maxTokens)
            temperature?.let { put("temperature", it) }

            // [fix/audit-1015 PERF-04] Double-payload guard. `imageParts` is
            // serialized twice on the chat path: once here and once inside the
            // messages' contentParts (`AgentContentPart.ImageData` →
            // "b64Data", :196), because the composer puts the same bytes into
            // both the message's `imageParts` field and its `contentParts`
            // (ChatViewModel:3695-3699 / ChatStreamToolHelpers:106-107). Base64
            // for a photo is hundreds of KB, so the request file, the IPC
            // write, and the worker's two decodes all doubled.
            //
            // The top-level `image_parts` array exists for exactly ONE
            // consumer path: every provider (OpenAIProvider:2059→:2196,
            // AnthropicProvider:815→:819, GeminiProvider:~440→:439) attaches
            // the `imageParts` parameter to the last user message ONLY in the
            // legacy branch taken when that message's `contentParts` is EMPTY.
            // When the last user message carries contentParts, the providers
            // read the images out of contentParts and ignore the parameter, so
            // emitting `image_parts` in that case is pure dead weight — the
            // bytes are still delivered, through contentParts, byte-identical
            // on the wire.
            //
            // So emit it only when it can actually be consumed. The
            // `minis-model-use run` path (ModelUseOffloadHandler:274) builds
            // messages with no contentParts and relies on this array, so its
            // behavior is unchanged; the chat path stops paying for the second
            // copy. Absent ⇒ the worker's `jsonObjList(null)` yields an empty
            // list (ModelExecutionService:1755), which is what the providers
            // would have effectively used anyway.
            val lastUserHasContentParts =
                messages.lastOrNull { it.role == LLMMessage.Role.USER }
                    ?.contentParts?.isNotEmpty() == true
            if (imageParts.isNotEmpty() && !lastUserHasContentParts) {
                put("image_parts", JSONArray().apply {
                    imageParts.forEach { img ->
                        put(JSONObject().apply {
                            if (img.data.isNotEmpty()) {
                                put("data", java.util.Base64.getEncoder().encodeToString(img.data))
                            }
                            put("mime_type", img.mimeType)
                            img.linuxPath?.let { put("linux_path", it) }
                        })
                    }
                })
            }

            if (inputJson.isNotBlank()) put("input_json", inputJson)
            if (passthroughRequest != null) put("passthrough_request", passthroughRequest)
            outputExt?.let { put("output_ext", it) }

            if (tools.isNotEmpty()) {
                put("tools", JSONArray().apply {
                    tools.forEach { t ->
                        put(JSONObject().apply {
                            put("name", t.name)
                            put("description", t.description)
                            if (t.parameters.isNotEmpty()) {
                                put("parameters", JSONObject().apply {
                                    t.parameters.forEach { (k, v) ->
                                        put(k, JSONObject().apply {
                                            put("type", v.type)
                                            put("description", v.description)
                                            v.enumValues?.takeIf { it.isNotEmpty() }?.let { put("enum", JSONArray(it)) }
                                        })
                                    }
                                })
                            }
                            if (t.required.isNotEmpty()) put("required", JSONArray(t.required))
                            t.propertyOrdering?.takeIf { it.isNotEmpty() }?.let { put("property_ordering", JSONArray(it)) }
                        })
                    }
                })
            }
            if (thinkingLevel != ThinkingLevel.OFF) put("thinking_level", thinkingLevel.name)
            if (streaming) put("streaming", true)
            // [fix/r2-fastmode-1119 / F-19] Tri-state on purpose. FastModePrefs is
            // primed once per PROCESS (MinisApp.onCreate), and the SharedPreferences
            // listener that re-primes it does not cross process boundaries — so a
            // long-lived :modelservice keeps serving its own startup snapshot while
            // the main process has already flipped the toggle. Present-only (the
            // `enhanced_cache` shape above) cannot express "the user turned it OFF":
            // an absent key is indistinguishable from an older client. Always write
            // the boolean, both values; the worker treats an ABSENT key as "old
            // caller, fall back to its own cache".
            put("fast_mode", com.rikkaminis.app.data.FastModePrefs.isEnabled())
            // [FIX-1 / F-191] Present-only: an off toggle stays absent so the
            // payload is byte-identical to pre-fix for every user who never
            // enabled it.
            if (enhancedCache) put("enhanced_cache", true)
            // [T-worker-thinking-rules-restore] The worker process never touches
            // ProviderRepository, so the resolver's custom-rule cache is empty there —
            // user-authored rules were silently ignored on EVERY offloaded path (chat
            // streaming, titles, compaction, QuickTest). Serialize this instance's
            // rules alongside the level so the worker can restore the cache before
            // building the provider. Same class of cross-process sync as the knobs
            // fields (H1, 2026-09-05): write side and read side must both carry it.
            val customRules = ThinkingRuleResolver.customRulesFor(instance.id)
            if (customRules.isNotEmpty()) {
                put("thinking_rules", JSONArray().apply {
                    customRules.forEach { put(ThinkingRuleCoding.encodeRuleJson(it)) }
                })
            }
        }, messages)
    }

    /**
     * Dispatch a serialized request to [ModelExecutionService] and wait for
     * the result file. Returns the result JSON string, or `null` on any
     * dispatch failure (timeout / IO / service unavailable) so callers can
     * fall back to the in-process path.
     */
    suspend fun dispatch(
        context: Context,
        requestJson: String,
        apiKey: String = "",
        onWorkerAcceptance: ((Boolean) -> Unit)? = null,
    ): String? {
        val offloadContext = NativeOffloadServer.currentCallContext()
        // [fix/audit-s3l2] A TIMEOUT is never retried: dispatchOnce also returns
        // null on timeout — where the worker may STILL be executing the
        // provider call (slow image/long-text generation). Re-dispatching then
        // starts a SECOND provider call → duplicate billing / duplicate
        // generation. Only a CONFIRMED worker death (beat then silence, no
        // output) is safe to re-run onto a fresh process.
        //
        // [meta1028-D2 F-01] Retrying now keys off the worker's TYPED rejection
        // as well as the death evidence, and the whole decision table lives in
        // [ModelExecutionRetryPolicy]. The old code short-circuited on
        // `first.result != null`, which made its own retry branch unreachable
        // for the case it was written for: since `feat/provider-exec-concurrency`
        // the stale-key handoff writes `{"error":"stale_key_cache"}` into
        // result.json (and the admission gate writes `worker_queue_full`)
        // instead of killing the process silently — so a dispatch that should
        // have re-run on a fresh worker returned the rejection verbatim. Both
        // codes are written BEFORE any provider call, which is why they may be
        // retried while a timeout may not (the invariant is documented on
        // ModelExecutionRetryPolicy, not re-derived here).
        val acceptBudget = ModelServiceAcceptance.snapshot()
        val isCancelled = { offloadContext?.isCancelled == true }
        val outcome = dispatchWithRetry(
            attempt = {
                val one = withContext(Dispatchers.IO) {
                    // Only the existing typed-rejection/death policy can authorize another
                    // run here. A timed-out unaccepted run never reaches this arm again.
                    acceptBudget.beginNewRun()
                    onWorkerAcceptance?.invoke(false)
                    dispatchOnce(context, requestJson, apiKey, acceptBudget, isCancelled, onWorkerAcceptance)
                }
                ModelDispatchAttempt(one.result, one.workerDied)
            },
            onRetry = { attemptsMade, errorCode, delayMs ->
                Log.w(
                    TAG,
                    "dispatch attempt #$attemptsMade returned no usable result " +
                        "(code=${errorCode ?: "workerDied"} / no result) — " +
                        "re-dispatching in ${delayMs}ms",
                )
            },
            shouldContinue = { offloadContext?.isCancelled != true },
        )
        return outcome.resultJson
    }

    private suspend fun dispatchOnce(
        context: Context,
        requestJson: String,
        apiKey: String,
        acceptBudget: ModelServiceAcceptBudget,
        isCancelled: () -> Boolean,
        onWorkerAcceptance: ((Boolean) -> Unit)?,
    ): DispatchOutcome {
        val dir = try {
            val root = File(context.cacheDir, STAGING_ROOT)
            root.mkdirs()
            val d = File(root, "run-${UUID.randomUUID()}")
            if (!d.mkdir()) return DispatchOutcome(null, false)
            d
        } catch (_: Exception) { return DispatchOutcome(null, false) }

        val requestFile = File(dir, "request.json")
        val resultFile = File(dir, ModelExecutionService.RESULT_FILE)
        try {
            requestFile.writeText(requestJson)
        } catch (e: Exception) {
            Log.w(TAG, "write request failed: ${e.message}")
            dir.deleteRecursively()
            return DispatchOutcome(null, false)
        }

        val intent = Intent(context, ModelExecutionService::class.java).apply {
            putExtra(ModelExecutionService.EXTRA_REQUEST_DIR, dir.absolutePath)
            WorkerKeyHandoff.attachKey(this, apiKey)
        }
        try {
            ModelServiceAcceptance.publish(context, dir, intent, acceptBudget, recovery = false, isCancelled = isCancelled)
        } catch (e: kotlinx.coroutines.CancellationException) {
            ModelExecutionMailbox.writeCancel(dir)
            throw e
        } catch (e: Exception) {
            // A refused/lost start is not acceptance. Keep the same run for one
            // foreground recovery, never fabricate a fresh request identity.
            Log.w(TAG, "start not accepted runId=${dir.name} type=${e.javaClass.simpleName}")
        }

        // Poll for the result file.
        // [T-stale-apikey-worker-cache] workerDied: set when the poll loop
        // short-circuits on a confirmed dead worker (stale beat, no output).
        // It skips the post-poll cleanup waits — the worker is already dead,
        // so there is nothing left to wait for — and lets the outer dispatch()
        // re-dispatch promptly instead of burning TERMINAL/REAP waits.
        var workerDied = false
        var abandonedWorker = false
        // [WAVE-1118 D3-F03] Set the moment the poll is over, before the
        // post-poll block decides anything. The poll below is a `delay`-driven
        // wait, so caller-side cancellation (user stop, session teardown, an
        // outer withTimeout) unwinds THROUGH here — and used to skip the entire
        // post-poll block, `writeCancel` included: the worker kept running (and
        // billing) a request nobody wanted, and left a run dir with neither
        // `terminal.json` nor `cancel`, which the orphan reaper cannot classify.
        // The finally below sends the cancel and runs the bounded settle under
        // NonCancellable instead.
        // Deliberately NOT set after the post-poll decisions: a cancel that
        // arrives while THAT block settles a finished run must not shove a
        // second `cancel` at a worker that already produced its result.
        var pollFinished = false
        var acceptExpired = false
        try {
            val result: String? = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                var read: String? = null
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (isCancelled()) {
                        throw kotlinx.coroutines.CancellationException("model call cancelled")
                    }
                    if (resultFile.exists()) {
                        read = try {
                            resultFile.readText()
                        } catch (e: Exception) {
                            Log.w(TAG, "read result failed: ${e.message}")
                            null
                        }
                        if (onWorkerAcceptance != null && read != null) {
                            onWorkerAcceptance(!ModelServiceAcceptance.isNotAcceptedResult(read))
                        }
                        break
                    }
                    val awaitingAcceptance = acceptBudget.needsAcceptance(dir.name)
                    val acceptAction = acceptBudget.decide(
                        dir.name,
                        finished = ModelExecutionHandoff.finished(dir),
                        accepted = awaitingAcceptance && ModelExecutionHandoff.accepted(dir),
                        hasOutput = false,
                    )
                    when (acceptAction) {
                        ModelServiceAcceptBudget.Action.EXPIRED -> {
                            // Re-read terminal/acceptance at the boundary before cancellation.
                            if (ModelExecutionHandoff.finished(dir) || ModelExecutionHandoff.accepted(dir)) continue
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            ModelExecutionMailbox.writeCancel(dir)
                            acceptExpired = true
                            val failure = ModelServiceAcceptance.failure(context, acceptBudget, dir.name)
                            read = ModelServiceAcceptance.expiredResultJson(failure.message.orEmpty())
                            Log.w(TAG, "accept expired runId=${dir.name} elapsed=${acceptBudget.elapsedMs()}ms redispatch=${acceptBudget.redispatches()}")
                            break
                        }
                        ModelServiceAcceptBudget.Action.REDISPATCH -> {
                            try {
                                val sent = ModelServiceAcceptance.publish(context, dir, intent, acceptBudget, recovery = true, isCancelled = isCancelled)
                                Log.i(TAG, "accept recovery runId=${dir.name} elapsed=${acceptBudget.elapsedMs()}ms sent=$sent redispatch=1")
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (e: Exception) { Log.w(TAG, "accept recovery refused runId=${dir.name} type=${e.javaClass.simpleName}") }
                        }
                        ModelServiceAcceptBudget.Action.ACCEPTED -> if (awaitingAcceptance) {
                            onWorkerAcceptance?.invoke(true)
                            Log.i(TAG, "accepted runId=${dir.name} elapsed=${acceptBudget.elapsedMs()}ms redispatch=${acceptBudget.redispatches()}")
                        }
                        else -> Unit
                    }
                    // [T-stale-apikey-worker-cache] Fast worker-death short-circuit:
                    // the worker beat at least once (it accepted this request) and
                    // then went silent WITHOUT ever writing a result — it died
                    // (e.g. the stale-key abort kills the process before any
                    // output). Waiting out the full 3-minute timeout would stall
                    // the caller for nothing; exit the poll immediately so the
                    // gateway-level retry can re-dispatch onto a fresh process.
                    // A heartbeat with no matching claim/identity cannot start the old death retry.
                    if (acceptAction == ModelServiceAcceptBudget.Action.ACCEPTED && workerDiedWithoutResult(dir)) {
                        Log.w(TAG, "worker died without a result (beat stale, no result.json) — ending poll early, dir=${dir.name}")
                        workerDied = true
                        break
                    }
                    delay(POLL_INTERVAL_MS)
                }
                read
            }
            pollFinished = true
            // No worker acceptance: cancel is durable, do not burn ACK/reap waits or retry.
            if (acceptExpired) return DispatchOutcome(result, false)

            if (result != null) {
                // [TF-B ack] Tell the worker we consumed the result so it can
                // self-reap immediately instead of waiting out its ack timeout.
                try {
                    ModelExecutionMailbox.writeClientAck(dir)
                } catch (_: Exception) {}
                if (ModelServiceAcceptance.isNotAcceptedResult(result)) {
                    // The worker could not publish acceptance. Acknowledge its result,
                    // but do not let terminal/reap waits extend this local failure.
                    val failure = ModelServiceAcceptance.failure(context, acceptBudget, dir.name)
                    return DispatchOutcome(ModelServiceAcceptance.expiredResultJson(failure.message.orEmpty()), false)
                }
            } else if (workerDied) {
                // [T-stale-apikey-worker-cache] Confirmed dead worker: no cancel
                // (nobody left to read it) and no cleanup waits (nothing can still
                // be writing). Leave the dir as an orphan for the reaper and let
                // the outer dispatch() re-dispatch NOW.
                Log.w(TAG, "run dir orphaned after confirmed worker death, dir=${dir.name}")
            } else {
                Log.w(TAG, "timeout waiting for model-exec result — cancelling abandoned worker")
                abandonedWorker = true
            }

            if (abandonedWorker) {
                settleExplicitlyAbandonedRun(dir)
                return DispatchOutcome(null, false)
            }

            // [TF-F P0-A] Delete the request dir ONLY after BOTH:
            //   1. the terminal marker exists (worker finished writing run-dir
            //      files: stream flushed + result committed + final state), AND
            //   2. the worker's process is confirmed gone for THIS run's pid ref
            //      (or there never was a valid ref).
            // The old code deleted on result.json/cancel.ack alone, killing the
            // worker mid-finishRequest (state.json ENOENT FATAL). Timeout with the
            // worker still alive/unknown → leave the dir as an ORPHAN (never
            // delete) and let the orphan reaper reclaim later when the pid is
            // dead + terminal.
            val terminalSeen = if (workerDied) false else awaitTerminal(dir, TERMINAL_WAIT_MS)
            val reaped = if (workerDied) false else waitForWorkerReap(dir, REAP_WAIT_MS)
            if (!workerDied && terminalSeen && reaped) {
                try { dir.deleteRecursively() } catch (_: Exception) {}
            } else if (!workerDied) {
                Log.w(
                    TAG,
                    "run dir kept as orphan (terminal=$terminalSeen reaped=$reaped dir=${dir.name}) — " +
                        "pid still alive/unknown or terminal not reached; orphan reaper may reclaim",
                )
            }
            return DispatchOutcome(result, workerDied)
        } finally {
            // [WAVE-1118 D3-F03] Abandoned poll (caller cancelled): the worker
            // is still holding this request. Tell it to stop, then give it the
            // same bounded settle the timeout path gets, so a responsive worker
            // still gets its dir reclaimed instead of waiting out the reaper.
            // `workerDied` ⇒ nobody is left to read the marker; leave the orphan
            // for the reaper exactly as the normal path does.
            if (internalShouldCancelAbandonedRun(pollFinished, workerDied)) {
                if (onWorkerAcceptance != null) {
                    // The outer wall may fall between polls. Recheck on this run before
                    // writing cancel, so it cannot turn real provider slowness into a
                    // local startup failure, or turn a local rejection into fallback.
                    val boundaryResult = runCatching { resultFile.takeIf { it.isFile }?.readText() }.getOrNull()
                    onWorkerAcceptance(
                        boundaryResult?.let { !ModelServiceAcceptance.isNotAcceptedResult(it) }
                            ?: (!acceptBudget.needsAcceptance(dir.name) || ModelExecutionHandoff.accepted(dir)),
                    )
                }
                val cleaned = settleExplicitlyAbandonedRun(dir)
                Log.w(
                    TAG,
                    "dispatch abandoned mid-poll — cancel sent, settle=${if (cleaned) "ran" else "failed"} dir=${dir.name}",
                )
            }
        }
    }

    /**
     * Explicit cancellation handshake: do not consume/reclaim on cancel.ack
     * alone. Wait for the worker's cancel result too, write client.ack only
     * after both are visible, then still require terminal + drained before delete.
     */
    private suspend fun settleExplicitlyAbandonedRun(dir: File): Boolean {
        var reclaimed = false
        val settled = internalRunCancelCleanup(
            // Frozen shape (ModelExecutionAbandonedPollTest): the cancel is step one.
            writeCancel = { ModelExecutionMailbox.writeCancel(dir) },
            cleanup = {
                // Step two, still under NonCancellable and before any wait: tell the
                // worker this result was explicitly abandoned, so its ACK barrier can
                // answer instead of burning the full 8s client-ack window.
                runCatching { File(dir, ModelExecutionService.ABANDON_FILE).createNewFile() }
                val handshake = awaitExplicitAbandonmentHandshake(
                    abandonAckPresent = { File(dir, ModelExecutionService.ABANDON_ACK_FILE).isFile },
                    resultPresent = { File(dir, ModelExecutionMailbox.FILE_RESULT).isFile },
                    writeClientAck = { ModelExecutionMailbox.writeClientAck(dir) },
                    timeoutMs = TERMINAL_WAIT_MS,
                    pollMs = POLL_INTERVAL_MS,
                )
                if (handshake && awaitTerminal(dir, TERMINAL_WAIT_MS) &&
                    waitForWorkerReap(dir, REAP_WAIT_MS)
                ) {
                    reclaimed = runCatching { dir.deleteRecursively() }.getOrDefault(false)
                }
            },
        )
        Log.w(TAG, "explicit cancel handshake settled=$settled reclaimed=$reclaimed dir=${dir.name}")
        return settled && reclaimed
    }

    /** Outcome of a single [dispatchOnce] attempt. */
    private data class DispatchOutcome(val result: String?, val workerDied: Boolean)

    /**
     * [TF-F] Wait (bounded) for the run's terminal marker. Returns true when
     * the worker finished writing all run-dir files (terminal.json present).
     * The old code treated result.json as "worker is done writing"; now only
     * terminal.json (the worker's LAST write) counts as the write-barrier.
     */
    private suspend fun awaitTerminal(dir: File, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ModelExecutionRunDir.terminalPresent(dir)) return true
            // Already committed the result → the terminal write is imminent;
            // keep polling (bounded) rather than assuming.
            delay(POLL_INTERVAL_MS)
        }
        return ModelExecutionRunDir.terminalPresent(dir)
    }

    /**
     * [TF-J2] Wait (bounded) for the :modelservice worker's run to be SAFE TO
     * DELETE. On a hidepid=invisible device the main process cannot read the
     * worker's /proc entry (it sees only itself), so the old probeLiveness
     * always returned UNKNOWN here and every run dir leaked as an orphan. The
     * run is safe to delete when any of these completes the run's life:
     *   - terminal marker present (worker's LAST durable write), or
     *   - result.json committed AND no live beat (worker finished and reaped),
     *     or
     *   - the liveness beat file has gone silent/stale (worker stopped beating
     *     → process gone or finishing).
     * A run with a still-fresh beat and no terminal is NOT safe → keep polling.
     */
    private suspend fun waitForWorkerReap(dir: File, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (reapSafe(dir)) return true
            delay(REAP_POLL_MS)
        }
        val safe = reapSafe(dir)
        if (!safe) {
            Log.w(
                TAG,
                "worker for ${dir.name} not confirmed done within ${timeoutMs}ms " +
                    "(beat still fresh / no terminal / no result) — NOT deleting dir",
            )
        }
        return safe
    }

    /** True when THIS run dir's worker is provably done writing / reaped.
     *  Delegates to the shared [ModelExecutionRunDir.workerDrained] so the
     *  streaming and non-streaming paths cannot drift apart again — the drift
     *  between these two definitions is exactly what produced the
     *  TF-G-ack-evidence bug (the streaming copy accepted client.ack and
     *  bare result.json as "worker gone"; this one never did). */
    private fun reapSafe(dir: File): Boolean = ModelExecutionRunDir.workerDrained(dir)

    /**
     * [T-stale-apikey-worker-cache] True when the worker for this run dir is
     * provably DEAD without ever producing a result: it beat at least once
     * (so it existed and accepted the request), the beat has gone stale
     * (>= ModelExecutionRunDir.LIVENESS_STALE_MS of silence), and no result /
     * cancel-ack / terminal marker was written. This is the signature of a
     * process kill — most commonly the stale-key abort, but any hard crash
     * matches too. Used by the dispatch poll loop to stop waiting the full
     * REQUEST_TIMEOUT_MS on a worker that can never answer.
     */
    private fun workerDiedWithoutResult(dir: File): Boolean {
        val beatFile = File(dir, ModelExecutionRunDir.FILE_LIVENESS_BEAT)
        // Never beat → still starting up (or beat file lost); NOT a confirmed death.
        if (!beatFile.isFile) return false
        // Still beating → alive; keep waiting.
        if (!ModelExecutionRunDir.beatStale(dir)) return false
        // Beat went stale — dead unless it left any output behind.
        val hasOutput = File(dir, ModelExecutionService.RESULT_FILE).exists() ||
            File(dir, ModelExecutionMailbox.FILE_CANCEL_ACK).exists() ||
            ModelExecutionRunDir.terminalPresent(dir)
        return !hasOutput
    }

    /** Extract the stable runId from a `run-<uuid>` dir name (shared helper). */
    internal fun runIdOf(dir: File): String? {
        val name = dir.name
        val prefix = "run-"
        return if (name.startsWith(prefix) && name.length > prefix.length) {
            name.substring(prefix.length)
        } else name
    }

    private fun logDispatchFailure(dir: File) {
        try { dir.deleteRecursively() } catch (_: Exception) {}
    }
}

/**
 * [WAVE-1118 D3-F03] True when an ABANDONED poll loop must send `cancel` and
 * run the bounded settle.
 *
 * Two independent conditions, both load-bearing:
 *  - the poll did not finish normally ⇒ the caller's coroutine was cancelled
 *    (or something threw) mid-wait, so the code after [ModelExecutionDispatcher]
 *    `dispatchOnce` would otherwise never run at all;
 *  - the worker was NOT confirmed dead ⇒ `cancel` has a reader. Writing it into
 *    a dead run dir buys nothing, and the dead-worker branch deliberately keeps
 *    the dir as an orphan for the reaper (same contract as the normal path).
 *
 * Pure so the truth table is pinned by a test instead of by a comment: the
 * defect this replaces was exactly a missing `finally`, i.e. the whole
 * post-poll block silently skipped on one path.
 */
internal fun internalShouldCancelAbandonedRun(
    completedNormally: Boolean,
    workerDied: Boolean,
): Boolean = !completedNormally && !workerDied
