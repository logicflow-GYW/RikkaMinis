package com.rikkaminis.app.provider.anthropic

import com.rikkaminis.app.provider.ToolNumberProjection

import android.util.Base64
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AnthropicReplay
import com.rikkaminis.app.data.model.sanitizeToolId
import com.rikkaminis.app.data.model.LLMError
import com.rikkaminis.app.data.model.parseRetryAfterMs
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.acceptsImageInput
import com.rikkaminis.app.data.model.ImageInputDecision
import com.rikkaminis.app.data.model.imageInputDecision
import com.rikkaminis.app.provider.LegacyMediaPlan
import com.rikkaminis.app.provider.clampOutboundMaxTokens
import com.rikkaminis.app.provider.clampOutboundTemperature
import com.rikkaminis.app.provider.sanitizeToolPairing
import com.rikkaminis.app.provider.hasWirePayload
import com.rikkaminis.app.provider.sseDataPayload
import com.rikkaminis.app.provider.anthropicUsageAccounting
import com.rikkaminis.app.data.model.LLMResponse
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.LLMUsage
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.provider.ImageBudget
import com.rikkaminis.app.provider.LLMProvider
import com.rikkaminis.app.provider.TOOL_LOG_INPUT_STEP_CHARS
import com.rikkaminis.app.provider.applyUserAgentOverride
import com.rikkaminis.app.provider.executeOrCancel
import com.rikkaminis.app.provider.llmErrorOf
import com.rikkaminis.app.provider.safeOptString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.IOException
import com.rikkaminis.app.sandbox.offload.FirstChunkTimeoutPolicy
import java.util.concurrent.TimeUnit
import com.rikkaminis.app.provider.failOnSilentEmptyCompletion
import com.rikkaminis.app.provider.nonStreamCeilingCutLogLine
import com.rikkaminis.app.provider.nonStreamOutputCeilingCut
import com.rikkaminis.app.provider.asConsumerSideCancellation
import com.rikkaminis.app.provider.StreamTimeouts
import com.rikkaminis.app.provider.StreamCancelBridge
import com.rikkaminis.app.provider.VISION_UNSUPPORTED_PLACEHOLDER
import com.rikkaminis.app.provider.visionPlaceholder

class AnthropicProvider(
    private val apiKey: String,
    override var model: LLMModel = LLMModel.claudeHaiku45,
    private val basePath: String = "https://api.anthropic.com",
    /**
     * [T-provider-custom-user-agent] Per-provider User-Agent override.
     * null/blank → default UA; non-blank → replaces User-Agent on the chat
     * request. Only set for custom-base Anthropic-compat instances.
     */
    private val customUserAgent: String? = null,
) : LLMProvider {
    override val name = "Anthropic"
    override var instanceContext: com.rikkaminis.app.data.model.ProviderInstance? = null
    override val defaultMaxOutputTokens: Int get() = 64_000
    // There is no unconditional prefill capability: generation AND this
    // request's actual thinking emission determine whether assistant-final is legal.
    override val supportsPrefill: Boolean get() = false

    override fun supportsPrefillForRequest(maxTokens: Int, thinkingLevel: ThinkingLevel): Boolean {
        val plan = buildRequestPlan(maxTokens, null, clampThinkingLevel(thinkingLevel))
        val thinkingType = plan.optJSONObject("thinking")?.optString("type")
        return modelAllowsLegacyPrefill(model.id) &&
            (thinkingType == null || thinkingType == "disabled")
    }

    /**
     * [T-android-enhanced-cache] Enhanced Cache toggle — when true, every
     * `cache_control: ephemeral` breakpoint carries `ttl:"1h"` (1-hour cache
     * TTL) instead of the default 5-minute TTL, and the
     * `extended-cache-ttl-2025-04-11` beta flag is attached to API-key requests
     * (OAuth already carries it). Set per chat turn from
     * `ChatViewModel.enhancedCacheEnabled`; defaults off so existing behaviour
     * is unchanged. Mirrors iOS `RequestBodyPatcher.setExtendedCacheTTL`.
     */
    var enhancedCache: Boolean = false

    /**
     * Build a `cache_control` object honoring [enhancedCache]. Default 5-minute
     * TTL is `{"type":"ephemeral"}`; enhanced is `{"type":"ephemeral","ttl":"1h"}`.
     * Every ephemeral breakpoint in the request body routes through here.
     */
    private fun ephemeralCacheControl(): JSONObject =
        JSONObject().put("type", "ephemeral").apply {
            if (enhancedCache) put("ttl", "1h")
        }

    /**
     * Use Bearer auth for custom (non-Anthropic) base URLs or OAuth.
     *
     * [R5-E F-07] Host-based, not string-equality: `effectiveBaseURL` appends
     * `/v1`, so a user who pastes the public endpoint into the custom-base
     * field arrives here as `https://api.anthropic.com/v1` — the old
     * `basePath != "https://api.anthropic.com"` test called that a relay and
     * sent `Authorization: Bearer`, which the official endpoint rejects
     * (401) in favour of `x-api-key`.
     */
    private val isCustomEndpoint: Boolean = !isOfficialAnthropicHost(basePath)

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(FirstChunkTimeoutPolicy.decideGenerationTimeoutSec(null).toLong(), TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        // [T-android-stale-conn-retry-hang] Shared pool — see NetworkMonitor.
        // Network-transition eviction must reach provider connections.
        .connectionPool(com.rikkaminis.app.network.NetworkMonitor.sharedLLMConnectionPool)
        // [absorb-network-pack] Cross-provider network-leg trace + per-model
        // TTFB/health feed — previously only OpenAIProvider attached a
        // listener, so Anthropic failures were invisible per-leg.
        .eventListenerFactory { com.rikkaminis.app.network.ProviderHealthTraceListener(model.id, model.displayName) }
        .build()

    override suspend fun sendMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): LLMResponse = withContext(Dispatchers.IO) {
        val prepared = prepareRequest(messages, systemPrompt, maxTokens, false, temperature, imageParts, tools, thinkingLevel)
        val request = prepared.request
        val client = clientForMessages(prepared)
        // The consume overload keeps cancellation armed through headers AND the
        // blocking body read, and owns/closes the Response on every exit.
        client.newCall(request).executeOrCancel { response ->
            if (!response.isSuccessful) {
                throw mapHttpError(
                    response.code,
                    publicAnthropicError(response.peekBody(ANTHROPIC_ERROR_BYTES + 1).string(), prepared.hasNative),
                    parseRetryAfterMs(response.headers["Retry-After"], System.currentTimeMillis()),
                )
            }

            val responseBody = response.body?.string() ?: ""
            val json = try { JSONObject(responseBody) } catch (_: JSONException) {
                // Android's JSONException includes the input, not just a parse position.
                throw JSONException("Invalid Anthropic message JSON")
            }
            // [FIX-FW-NONSTREAM C1] A 2xx is not the same thing as a successful
            // Messages call: relays and edge hops answer `200 {"type":"error",
            // "error":{…}}`, and a body with neither `content` nor a
            // `stop_reason` (truncated relay payload, empty object) carries no
            // answer at all. Both used to fall through parseResponse — which
            // only ever reads `content[].text` — into `LLMResponse("", null)`,
            // i.e. an EMPTY ANSWER REPORTED AS A CLEAN SUCCESS: the caller
            // persisted a fabricated empty turn and never retried. Verdict is
            // pure and unit-tested (AnthropicNonStreamVerdictTest +
            // AnthropicNonStreamingWireTest); see anthropicNonStreamVerdict for
            // why "no message" throws instead of returning a stop reason the
            // app cannot interpret.
            when (val verdict = anthropicNonStreamVerdict(json)) {
                AnthropicNonStreamVerdict.Ok -> Unit
                is AnthropicNonStreamVerdict.HttpError ->
                    // Same mapping the streaming arm uses for a mid-stream
                    // error frame (anthropicStreamErrorStatus + mapHttpError),
                    // so a rate limit is RateLimited and a revoked key is
                    // InvalidApiKey on both paths.
                    throw mapHttpError(verdict.status, publicAnthropicError(responseBody, prepared.hasNative))
                is AnthropicNonStreamVerdict.EmptyMessage -> throw LLMError.ProviderError(
                    "Anthropic returned no message content: ${publicAnthropicError(responseBody, prepared.hasNative)}",
                )
            }
            val parsed = try { parseResponse(json) } catch (_: JSONException) {
                throw LLMError.ProviderError("Invalid Anthropic message content")
            }
            // [FIX-FW-NONSTREAM C2] The turn was cut at the output ceiling.
            // Deliberately NOT an exception: retrying with the same max_tokens
            // hits the same ceiling, so a throw would only produce a pointless
            // retry loop. The signal is a structured log line (no body text, no
            // credentials) so a "why is the answer half a sentence" report is
            // answerable from the log.
            if (nonStreamOutputCeilingCut(parsed.stopReason)) {
                android.util.Log.w(
                    name,
                    nonStreamCeilingCutLogLine(name, parsed.stopReason, parsed.text.length),
                )
            }
            val source = prepared.responseSource(response)
            parsed.copy(anthropicReplay = when {
                source != null -> captureNativeResponse(responseBody, source)
                prepared.source != null -> unavailableReplay("response_source")
                else -> null
            })
        }
    }

    override fun streamMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): Flow<LLMStreamChunk> = rawStreamMessage(
        messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel,
    ).failOnSilentEmptyCompletion(name)

    private fun rawStreamMessage(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): Flow<LLMStreamChunk> = callbackFlow {
        val prepared = prepareRequest(messages, systemPrompt, maxTokens, true, temperature, imageParts, tools, thinkingLevel)
        val request = prepared.request

        val startTime = System.currentTimeMillis()

        // Capture request headers as map
        val headerMap = mutableMapOf<String, String>()
        for (name in request.headers.names()) {
            headerMap[name] = request.headers[name] ?: ""
        }

        val call = clientForMessages(prepared).newCall(request)
        val ttfbTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val headersArrived = java.util.concurrent.atomic.AtomicBoolean(false)
        val ttfbWatchdog = launch {
            delay(StreamTimeouts.TTFB_TIMEOUT_MS)
            if (!headersArrived.get()) {
                ttfbTimedOut.set(true)
                // [§24b] Log parity with OpenAIProvider: without this line a
                // TTFB kill leaves no trace, so the watchdog is unobservable
                // in production logs (which is how the 30s/90s divergence
                // between providers stayed invisible).
                com.rikkaminis.app.logging.AppLogger.warning(
                    "AnthropicProvider",
                    "[T-android-stale-conn-retry-hang] no response headers after ${StreamTimeouts.TTFB_TIMEOUT_MS / 1000}s — cancelling call (stale pooled connection?)",
                )
                call.cancel()
            }
        }
        // [fix/audit2-cancelbridge-1015, placement corrected by audit3 F-05]
        // Cancellation bridge, registered BEFORE the first blocking call —
        // which is `call.execute()` immediately below, then `reader.readLine()`
        // in the loop. The position is load-bearing, not stylistic: `execute()`
        // itself blocks while the connection is established and the response
        // headers are awaited, and a blocking socket read is NOT interruptible
        // by coroutine cancellation. With the bridge registered AFTER
        // `execute()` (where audit2 first put it) a user cancel landing in that
        // connect/header window had no handler to reach, so the coroutine ran
        // on until the headers arrived or the TTFB watchdog
        // (StreamTimeouts.TTFB_TIMEOUT_MS) fired. Measured: with the bridge
        // after execute a cancel during a silent connect window is still parked
        // in the socket read past the 10s probe bound; with it before, the call
        // is torn down in milliseconds (see the connect-window arm of
        // ProviderCancelBridgeAnthropicGeminiTest).
        //
        // Without any bridge at all, a cancel during the body read leaves this
        // coroutine parked until the upstream speaks or the generation
        // readTimeout (30 min, FirstChunkTimeoutPolicy) fires — measured against
        // a silently wedged server: the outer job, the inner job, a wrapping
        // coroutineScope and a withTimeoutOrNull each still ran the full budget,
        // socket still open. OpenAIProvider registers it in exactly this spot.
        // See [com.rikkaminis.app.provider.StreamCancelBridge] for the three
        // semantics and the OpenAI arm's numbers.
        val cancelBridge = StreamCancelBridge(scope = this) { call.cancel() }
        val response = try {
            call.execute()
        } catch (e: IOException) {
            if (ttfbTimedOut.get()) {
                throw LLMError.TransientError(
                    "no response from Anthropic after ${StreamTimeouts.TTFB_TIMEOUT_MS / 1000}s — check network/proxy"
                )
            }
            throw e
        } finally {
            headersArrived.set(true)
            ttfbWatchdog.cancel()
        }
        val durationMs = System.currentTimeMillis() - startTime

        if (!response.isSuccessful) {
            val errorDetail = response.use {
                publicAnthropicError(it.peekBody(ANTHROPIC_ERROR_BYTES + 1).string(), prepared.hasNative)
            }
            // T302: skip the LLMRequestLog write entirely on release builds —
            // see OpenAIProvider for the full rationale (release users never
            // reach debug.llmRequests, so retaining multi-MB request bodies
            // there is pure OOM risk for zero benefit).
            if (com.rikkaminis.app.BuildConfig.DEBUG) {
                com.rikkaminis.app.debug.LLMRequestLog.add(
                    com.rikkaminis.app.debug.LLMRequestLog.Entry(
                        provider = "anthropic",
                        requestURL = request.url.toString(),
                        requestHeaders = headerMap,
                        requestBody = prepared.publicBody,
                        durationMs = durationMs,
                        responseStatusCode = response.code,
                        responseBody = errorDetail,
                    )
                )
            }
            android.util.Log.e("AnthropicProvider", "Stream failed: ${response.code} $errorDetail")
            throw mapHttpError(
                response.code,
                errorDetail,
                parseRetryAfterMs(response.headers["Retry-After"], System.currentTimeMillis()),
            )
        }

        // Log successful request (debug builds only — see above)
        if (com.rikkaminis.app.BuildConfig.DEBUG) {
            com.rikkaminis.app.debug.LLMRequestLog.add(
                com.rikkaminis.app.debug.LLMRequestLog.Entry(
                    provider = "anthropic",
                    requestURL = request.url.toString(),
                    requestHeaders = headerMap,
                    requestBody = prepared.publicBody,
                    durationMs = durationMs,
                    responseStatusCode = response.code,
                )
            )
        }

        // [audit-0917] No explicit charset: Android's platform default is
        // always UTF-8 (Chrome/ART both fix file.encoding=UTF-8; verified), and
        // SSE payloads are UTF-8 by spec. Left as-is deliberately — switching
        // to body.charStream() would change byte handling for the raw stream
        // paths without fixing anything observable.
        val reader = BufferedReader(InputStreamReader(response.body!!.byteStream()))
        val source = prepared.responseSource(response)
        val nativeStream = source?.let { AnthropicNativeStream() }
        var privateErrorContext = prepared.hasNative
        var terminal: LLMStreamChunk.Finished? = null
        // Track current tool_use block being streamed.
        // [Rhub-1105 F-03] The block state lives in AnthropicToolBlock so the
        // argument-resolution rule (delta buffer wins; the announcement's own
        // `input` is the fallback) is one implementation shared by the
        // provider and its unit tests, and so the block-scoped reset that
        // keeps a previous block's arguments from leaking into the next one
        // cannot be forgotten at one of the call sites.
        val toolBlock = AnthropicToolBlock()
        // [T-toolinput-sample-1012] -1 = "no delta logged yet" for the current
        // tool call; reset alongside toolBlock in content_block_start.
        var lastLoggedInputChars = -1
        // [RC2-truncated-detection] Accumulated assistant text/thinking chars
        // and whether the stream reached a clean terminal (message_delta with
        // stop_reason). If the loop exits by EOF / [DONE] before a clear
        // finish, emit a truncated Finished below so the partial reply is
        // retried instead of silently saved as complete.
        var contentChars = 0
        var sawClearFinish = false
        // [B11] Accumulated tool-call activity, tracked separately from
        // [contentChars] so a pure-tool turn (no text/thinking at all) still
        // signals truncation. [dv29 A-01] Fed from ALL THREE protocol
        // lifecycle points via AnthropicStreamSignals — the block
        // announcement, the argument deltas and the block completion. Feeding
        // it from the deltas alone left a cut between the announcement and the
        // first non-empty delta looking like an empty stream, so the orphan
        // flush below emitted a complete-with-{} call that the executor ran.
        var toolChars = 0
        // [FIX-1 / F-190] The Messages protocol splits usage across two events:
        // `message_start` carries the FULL accounting (input_tokens,
        // cache_read_input_tokens, cache_creation_input_tokens) and
        // `message_delta` carries only the output-side counters. Emitting both
        // as standalone Usage chunks let the engine's `lastUsage = chunk.usage`
        // overwrite the complete one with the partial one, so every turn landed
        // in the DB with inputTokens = 0 and latestContextTokens = 0 — which in
        // turn made `contextNearFull` permanently false. Remember the start
        // usage and merge field-wise on the terminal event so the last chunk
        // the engine sees is always the complete picture.
        var startUsage: LLMUsage? = null

        // A response may send headers and then never send the first SSE event
        // when a proxy tunnel is wedged. Bound that body stall like OpenAI.
        val firstDataArrived = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstDataWatchdog = launch {
            val budgetMs = FirstChunkTimeoutPolicy.decideGenerationTimeoutSec(null) * 1000L
            delay(budgetMs)
            if (!firstDataArrived.get()) call.cancel()
        }

        try {
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line ?: continue
                // [r3-b08 F-13] Same tolerance as OpenAI/Gemini: the space after
                // `data:` is optional per the SSE spec, and a relay that omits it
                // lost every frame → silent empty stream / watchdog timeout.
                val payload = sseDataPayload(l)?.trim() ?: continue
                firstDataArrived.set(true)
                firstDataWatchdog.cancel()
                if (payload == "[DONE]") {
                    nativeStream?.reject("unexpected_done_marker")
                    break
                }

                nativeStream?.accept(payload)
                val event = try { JSONObject(payload) } catch (_: JSONException) { continue }
                val eventType = event.safeOptString("type", "")
                if (eventType in setOf("content_block_start", "content_block_delta", "content_block_stop")) {
                    android.util.Log.d("ToolChain[Provider]", "SSE event=$eventType index=${event.optInt("index", -1)}")
                } else if (eventType in setOf("message_start", "message_delta", "message_stop", "error")) {
                    android.util.Log.d("ToolChain[Provider]", "SSE event=$eventType")
                }

                when (eventType) {
                    "message_start" -> {
                        send(LLMStreamChunk.Started)
                        event.optJSONObject("message")?.optJSONObject("usage")?.let { usage ->
                            val parsed = parseUsage(usage)
                            startUsage = parsed
                            send(LLMStreamChunk.Usage(parsed))
                        }
                    }
                    "content_block_start" -> {
                        val contentBlock = event.optJSONObject("content_block")
                        if (contentBlock?.safeOptString("type") in setOf("thinking", "redacted_thinking")) privateErrorContext = true
                        // [Rhub-1105 F-03] Every block header resets the
                        // block-scoped state: the previous block's initial
                        // input must never reach the next one. Called for
                        // non-tool blocks too (it then only resets).
                        if (contentBlock?.optString("type") == "tool_use") {
                            contentBlock.optJSONObject("input")?.let { initial ->
                                val safe = ToolNumberProjection.preserveNested(
                                    contentBlock.optString("name"), initial, tools,
                                ) { ToolNumberProjection.anthropicInput(payload) }
                                if (safe !== initial) contentBlock.put("input", safe)
                            }
                        }
                        toolBlock.onBlockStart(contentBlock)
                        // [Rhub-1105 F-03] The tool_use guard stays HERE (not
                        // inside AnthropicToolBlock) so the truncated-call gate
                        // can still see that only a tool block announcement
                        // feeds toolChars. The block state itself lives in
                        // AnthropicToolBlock: it keeps the announcement's own
                        // `input` aside as the fallback for a block that
                        // streams no `input_json_delta`.
                        if (contentBlock?.safeOptString("type", "") == "tool_use") {
                            val currentToolId = toolBlock.toolId!!
                            val currentToolName = toolBlock.toolName!!
                            lastLoggedInputChars = -1 // [T-toolinput-sample-1012] reset sampling state
                            android.util.Log.d("ToolChain[Provider]", "→ ToolUseStart id=$currentToolId name=$currentToolName")
                            // [dv29 A-01] The announcement is already tool-call
                            // progress: a stream that dies before the first
                            // argument delta must still be read as truncated,
                            // otherwise a pure-tool turn (contentChars == 0)
                            // looks like a fully empty stream here and the
                            // orphan flush hands an argument-less call to the
                            // executor.
                            toolChars += toolUseStartActivityChars(currentToolId, currentToolName)
                            send(LLMStreamChunk.ToolUseStart(currentToolId, currentToolName))
                        }
                        // [Rhub-1105 F-03] A non-tool block header resets only
                        // the initial input (the arguments of an abandoned
                        // block must not reach the next one); the block's
                        // identity survives, exactly as before this fix — the
                        // EOF orphan flush still needs it.
                    }
                    "content_block_delta" -> {
                        val delta = event.optJSONObject("delta") ?: continue
                        when (delta.safeOptString("type", "")) {
                            "text_delta" -> {
                                val text = delta.safeOptString("text", "")
                                if (text.isNotEmpty()) {
                                    contentChars += text.length
                                    android.util.Log.d("ToolChain[Provider]", "SSE text=${JSONObject.quote(text.take(240))}")
                                    send(LLMStreamChunk.Text(text))
                                }
                            }
                            "signature_delta" -> privateErrorContext = true
                            "thinking_delta" -> {
                                privateErrorContext = true
                                val thinking = delta.safeOptString("thinking", "")
                                if (thinking.isNotEmpty()) {
                                    contentChars += thinking.length
                                    send(LLMStreamChunk.ThinkingDelta(thinking))
                                }
                            }
                            "input_json_delta" -> {
                                val partial = delta.safeOptString("partial_json", "")
                                if (partial.isNotEmpty() && toolBlock.isOpen) {
                                    toolBlock.appendDelta(partial)
                                    // [B11] Tool input bytes count as stream activity: a
                                    // pure-tool turn that is cut mid input_json_delta must
                                    // still trip the truncated-Finished below instead of
                                    // looking like a clean, empty reply.
                                    toolChars += toolInputDeltaActivityChars(partial)
                                    // [T-toolinput-sample-1012] Sampled like the OpenAI paths:
                                    // first delta + one per TOOL_LOG_INPUT_STEP_CHARS of growth
                                    // (per-fragment lines measured 74% of the worker's daily file).
                                    val n = toolBlock.inputBuffer.length
                                    if (lastLoggedInputChars < 0 || n - lastLoggedInputChars >= TOOL_LOG_INPUT_STEP_CHARS) {
                                        lastLoggedInputChars = n
                                        android.util.Log.d("ToolChain[Provider]", "→ ToolInputDelta id=${toolBlock.toolId} accumulated=${n}chars")
                                    }
                                    send(LLMStreamChunk.ToolInputDelta(toolBlock.toolId!!, toolBlock.inputBuffer.toString()))
                                }
                            }
                        }
                    }
                    "content_block_stop" -> {
                        if (toolBlock.isOpen) {
                            val currentToolId = toolBlock.toolId!!
                            val currentToolName = toolBlock.toolName!!
                            // [Rhub-1105 F-03] Delta buffer wins; the block's own
                            // initial input is the fallback for relays that
                            // never stream `input_json_delta`.
                            val args = ToolNumberProjection.preserveDelta(
                                currentToolName, toolBlock.inputBuffer.toString(), toolBlock.resolveArgs(), tools,
                            )
                            android.util.Log.d("ToolChain[Provider]", "→ ToolCallComplete id=$currentToolId name=$currentToolName fields=${args.length()}")
                            send(LLMStreamChunk.ToolCallComplete(currentToolId, currentToolName, args))
                            // [dv29 A-01] Defence in depth for a completed tool
                            // block that never streamed a delta (zero-argument
                            // call): a stream cut between this block and the
                            // terminal message_delta must still read as
                            // truncated rather than as a clean no-finish EOF.
                            toolChars += toolUseStopActivityChars(currentToolId, currentToolName)
                            toolBlock.clear()
                        }
                    }
                    "message_delta" -> {
                        event.optJSONObject("usage")?.let { usage ->
                            val delta = parseUsage(usage)
                            // Output-only deltas may contain zero placeholders.
                            // Anthropic meters fresh, read and created tokens
                            // separately, so a partial update needs a new sum.
                            val merged = startUsage?.let merge@{ start ->
                                if (delta.latestContextTokens == 0) {
                                    return@merge start.copy(outputTokens = delta.outputTokens)
                                }
                                val fresh = if (usage.isNull("input_tokens")) start.inputTokens else delta.inputTokens
                                val read = delta.cacheReadInputTokens ?: start.cacheReadInputTokens
                                val created = delta.cacheCreationInputTokens ?: start.cacheCreationInputTokens
                                delta.copy(
                                    inputTokens = fresh,
                                    cacheReadInputTokens = read,
                                    cacheCreationInputTokens = created,
                                    latestContextTokens = anthropicUsageAccounting(fresh, read, created).second,
                                )
                            } ?: delta
                            startUsage = merged
                            send(LLMStreamChunk.Usage(merged))
                        }
                        val stopReason = event.optJSONObject("delta")
                            ?.safeOptString("stop_reason", "")?.ifEmpty { null }
                        // A message_delta can precede content_block_stop on a
                        // cut/invalid stream. Preserve the open block for the
                        // orphan flush and mark its arguments incomplete even
                        // if the declared reason looks normal.
                        // model_context_window_exceeded stays a DECLARED reason:
                        // shared admission refuses it before JSON repair, but
                        // it is not an EOF/output wall that should resend the
                        // same full context. Already streamed text is retained.
                        if (stopReason != null) {
                            sawClearFinish = true
                            terminal = LLMStreamChunk.Finished(stopReason, truncated = toolBlock.isOpen || terminal?.truncated == true)
                        }
                    }
                    // [FIX-1 / F-195] The Messages streaming protocol carries a
                    // mid-stream `error` event (rate limit, overloaded, invalid
                    // request discovered after 200 OK). This `when` had no
                    // branch for it, so the event was silently dropped: the
                    // stream then hit EOF, `!sawClearFinish && contentChars > 0`
                    // below reclassified it as a TRUNCATION, and the engine
                    // started an EOF-continuation retry of a request the server
                    // had already refused. The user saw "the model kept writing"
                    // while the real cause (with its request_id) was never read.
                    // Mirrors OpenAIProvider's inline-error branch (:1070-1076),
                    // which does exactly this throw.
                    "error" -> {
                        val errType = event.optJSONObject("error")
                            ?.safeOptString("type", "")
                            ?.takeIf { it.isNotBlank() }
                        val detail = publicAnthropicError(payload, privateErrorContext)
                        android.util.Log.e("AnthropicProvider", "Stream error event: $detail")
                        throw mapHttpError(anthropicStreamErrorStatus(errType), detail)
                    }
                }
            }
            // [B11] Flush a tool_use block that never got its content_block_stop
            // before the stream ended (server closes mid input_json_delta). Without
            // this the tool call silently vanished: failOnSilentEmptyCompletion only
            // fires on a fully empty stream, so the agent loop saw a non-empty
            // stream with no ToolCallComplete and exited as a clean no-tool turn.
            // Mirrors OpenAIProvider's responses-API drain (:1384-1401, T248) —
            // the incomplete JSON is handed to ToolJsonRepair/preflight downstream
            // instead of dropped. The tool block is already closed here on the
            // normal path (content_block_stop completed it), so this only fires
            // on the orphan case.
            if (toolBlock.isOpen) {
                val currentToolId = toolBlock.toolId!!
                val currentToolName = toolBlock.toolName!!
                // [Rhub-1105 F-03] Same fallback as content_block_stop: an
                // orphan block announced with a complete `input` and cut before
                // its stop event still carries its arguments.
                val args = ToolNumberProjection.preserveDelta(
                    currentToolName, toolBlock.inputBuffer.toString(), toolBlock.resolveArgs(), tools,
                )
                com.rikkaminis.app.logging.AppLogger.warning(
                    "AnthropicProvider",
                    "Stream ended mid-tool-call id=$currentToolId name=$currentToolName argsLen=${toolBlock.inputBuffer.length} — flushing as ToolCallComplete (B11)",
                )
                send(LLMStreamChunk.ToolCallComplete(currentToolId, currentToolName, args))
                toolBlock.clear()
                terminal = terminal?.copy(truncated = true)
            }
            // [RC2-truncated-detection] Loop exited by EOF / [DONE] before any
            // message_delta (server cut mid-stream after text/thinking deltas but
            // before the terminal event). Without this, ChatViewModel would see no
            // Finished, treat it as a clean finish, and silently save a partial
            // answer. Signal truncated so the turnTruncated retry owns it. Gated on
            // accumulated content (text/thinking [contentChars] or tool-call
            // activity [toolChars], the latter fed from the block announcement,
            // the argument deltas AND the block completion) — a fully empty EOF is
            // handled by failOnSilentEmptyCompletion and must not be flagged.
            if (!sawClearFinish && (contentChars > 0 || toolChars > 0)) {
                send(LLMStreamChunk.Finished(
                    null, truncated = true,
                    anthropicReplay = prepared.source?.let { unavailableReplay("incomplete_stream") },
                ))
            }
        } catch (e: Exception) {
            // [F-177] same defect as OpenAIProvider: a cause-less
            // CancellationException here means the consumer asked us to stop
            // (user tapped stop), not that the stream broke. Classifying it as
            // a stream error made a cancel look like a provider failure.
            val consumerCancel = e.asConsumerSideCancellation()
                // [fix/audit2-cancelbridge-1015] The bridge closes the socket, so
                // this catch sees `SocketException: Socket closed` — which says
                // the socket closed, not *why*. Re-ask the bridge for the reason
                // (the same second door OpenAIProvider uses), so a user cancel
                // keeps landing in the INFO branch below instead of being logged
                // as a stream error.
                ?: cancelBridge.consumerCancellationCause?.asConsumerSideCancellation()
            if (consumerCancel != null) {
                com.rikkaminis.app.logging.AppLogger.info(
                    "AnthropicProvider",
                    "[F-177] stream cancelled by consumer (${e.javaClass.simpleName})",
                )
                cancel(consumerCancel)
            } else {
                cancel("Stream error", llmErrorOf(e))
            }
        } finally {
            firstDataWatchdog.cancel()
            reader.close()
            response.close()
            // The body left the read loop under its own power: a later scope
            // cancellation is teardown, not "this stream was cancelled".
            cancelBridge.markStreamCompleted()
        }
        cancelBridge.dispose()
        // A declared reason is public metadata, not proof of a complete Messages response.
        // Only publish it after the body drains and closes normally; a late error or cancel
        // must not publish an apparently successful terminal frame.
        if (isActive && !call.isCanceled()) {
            ensureActive()
            terminal?.let { finished ->
                send(finished.copy(anthropicReplay = when {
                    source != null -> nativeStream?.finish(source, finished.truncated)
                    prepared.source != null -> unavailableReplay("response_source")
                    else -> null
                }))
            }
        }
        channel.close()
        awaitClose()
        // [fix/provider-stream-flowon] Same starvation as OpenAIProvider: the
        // body blocks in call.execute() + reader.readLine(), and the only
        // collector (ModelExecutionService, :modelservice) runs it under
        // `runBlocking` — so the producer owned the worker thread and both
        // in-flow watchdogs (TTFB 30s / first-data) could never fire. flowOn
        // relocates only the producer + awaitClose to the IO pool; awaitClose
        // here is empty, so nothing thread-sensitive moves.
    }.flowOn(Dispatchers.IO)

    /**
     * Build the `system` field as a JSON array of content blocks.
     * Mirrors iOS AnthropicProvider.resolveSystemPrompt — API-key path:
     * single user-prompt block with `cache_control: ephemeral`.
     * Returns null when the prompt is null/empty (iOS parity — no empty `system` field).
     */
    internal fun resolveSystemPrompt(userPrompt: String?): JSONArray? {
        // API key path: single cached block, or null when prompt is missing/empty.
        if (userPrompt.isNullOrEmpty()) return null
        return JSONArray().put(JSONObject().apply {
            put("type", "text")
            put("text", userPrompt)
            put("cache_control", ephemeralCacheControl())
        })
    }

    /** One emitter for wire parameters and request-aware capability queries.
     * Keep max_tokens and legacy budget derivation together: both must read
     * the same clamped value, including out-of-band calls above the model cap.
     * The public entry already clamps thinking; the query performs that same clamp.
     */
    private fun buildRequestPlan(
        maxTokens: Int,
        temperature: Double?,
        thinkingLevel: ThinkingLevel,
    ): JSONObject {
        val body = JSONObject()
        // Defense-in-depth clamp: upstream dynamicMaxTokens() is already in
        // range; this guards out-of-band callers (sub-agent budgets, synthesized
        // requests) from a deterministic 400 on over-range max_tokens.
        //
        // [deep-audit-1046 S-03] ONE value, TWO readers. `budget_tokens` is
        // defined *relative to* `max_tokens` (Anthropic 400s with
        // "thinking.budget_tokens must be less than max_tokens"), so the budget
        // must be derived from the number actually put on the wire. It used to
        // read the RAW request value while this field wrote the clamped one —
        // any out-of-band caller above the model ceiling (sub-agent budget,
        // synthesized request) emitted e.g. max_tokens=8192 with
        // budget_tokens=65536 and got a deterministic 400.
        val cappedMaxTokens = clampOutboundMaxTokens(maxTokens, effectiveMaxOutputTokens(model))
        body.put("max_tokens", cappedMaxTokens)

        if (temperature != null && !thinkingLevel.isEnabled && !modelRejectsTemperature(model.id)) {
            // Anthropic's documented temperature range is 0..1.
            body.put("temperature", clampOutboundTemperature(temperature, max = 1.0))
        }

        // Thinking / extended thinking. Two protocol shapes:
        //   - Claude 4.6+ (adaptive): thinking.type="adaptive" + output_config.effort.
        //     The legacy budget_tokens form is silently ignored on the wire, which is
        //     the exact "thinking enabled but no thoughts" symptom seen on 4.7.
        //   - Claude <=4.5 (legacy): thinking.type="enabled" + budget_tokens. For these
        //     Anthropic also requires temperature=1 on the request.
        // Claude 4.6+ rejects temperature outright (handled by the temperature guard
        // above; we don't re-inject it here).
        // [T-thinking-auto-level] AUTO expresses no effort opinion. RikkaHub
        // parity: adaptive-generation models get the explicit adaptive switch
        // with summarized display but NO output_config (vendor decides the
        // intensity); legacy (<=4.5) models get nothing — their default is no
        // thinking, which is exactly AUTO's "let the vendor decide".
        if (thinkingLevel == ThinkingLevel.AUTO) {
            if (modelUsesAdaptiveThinking(model.id)) {
                body.put("thinking", JSONObject().apply {
                    put("type", "adaptive")
                    put("display", "summarized")
                })
            }
        } else if (thinkingLevel.isEnabled) {
            if (modelUsesAdaptiveThinking(model.id)) {
                // [T-anthropic-thinking-display] Explicitly request summarized
                // thinking. This is the SECOND half of the "thinking on but no
                // thoughts shown" fix (first half: dropping the redact-thinking
                // beta, f24e3f07). adaptive thinking has a separate `display`
                // field: "summarized" returns readable thinking text; "omitted"
                // leaves the thinking block empty (only a signature) — identical
                // to being redacted. Newer models default `display` to "omitted"
                // (Opus 4.7+ / Fable-tier), so without setting it Claude Sonnet 5
                // etc. still show no thinking text even after the beta was
                // removed. Pin it to "summarized" regardless of the model default.
                body.put("thinking", JSONObject().apply {
                    put("type", "adaptive")
                    put("display", "summarized")
                })
                body.put("output_config", JSONObject().apply {
                    put("effort", thinkingEffort(thinkingLevel))
                })
            } else {
                // [deep-audit-1046 S-03] Budget off the WIRE value, and only
                // emit the field when the pair is actually legal: a budget that
                // is 0 or >= max_tokens is a deterministic 400 (maxTokens==1
                // leaves no room for any budget at all), and a thinking block
                // with no usable budget is worse than no thinking block — the
                // legacy path's default is "no thinking", so omitting it is the
                // honest degradation.
                //
                // [FULLSCAN-1119 F-10] "Actually legal" also includes the
                // documented 1024 floor: `legalLegacyBudgetTokens` answers 0
                // when the request cannot host a legal window (max_tokens <=
                // 1024), which the same guard below reads as "no thinking"
                // instead of shipping budget_tokens=511 and the 400 that
                // follows.
                val budgetTokens = legalLegacyBudgetTokens(thinkingBudget(cappedMaxTokens, thinkingLevel), cappedMaxTokens)
                if (budgetTokens > 0 && budgetTokens < cappedMaxTokens) {
                    body.put("thinking", JSONObject().apply {
                        put("type", "enabled")
                        put("budget_tokens", budgetTokens)
                    })
                    if (!modelRejectsTemperature(model.id)) {
                        body.put("temperature", 1)
                    }
                }
            }
        } else if (modelUsesAdaptiveThinking(model.id)) {
            // Adaptive-generation models (4.6+/5) think by DEFAULT when the
            // request carries no thinking field at all — "off" must be sent
            // explicitly, or small-maxTokens calls burn the whole budget on
            // thinking_tokens and return zero text (iOS ea86dd8a observed:
            // max_tokens=256 → stop_reason=max_tokens, thinking_tokens=256/256,
            // empty body). Legacy (<=4.5) models default to no thinking, so
            // absence is fine there.
            body.put("thinking", JSONObject().put("type", "disabled"))
        }

        return body
    }

    private class PreparedRequest(
        val request: Request,
        val source: AnthropicReplay.Source?,
        val publicBody: String,
        val hasNative: Boolean,
    ) {
        fun responseSource(response: Response): AnthropicReplay.Source? {
            val initial = source ?: return null
            if (response.request.method != "POST") return null
            var hop: Response? = response
            while (hop != null) {
                val actual = AnthropicReplay.Source.fromActualRequest(hop.request.url.toString(), initial.model, initial.instanceId)
                if (actual != initial) return null
                hop = hop.priorResponse
            }
            return initial
        }
    }

    // Replay is already bound to the initial official Messages URL. An automatic
    // follow-up could send its POST body to another origin before we see the response.
    private fun clientForMessages(prepared: PreparedRequest): OkHttpClient =
        if (prepared.hasNative) client.newBuilder().followRedirects(false).build() else client

    private fun prepareRequest(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        stream: Boolean,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): PreparedRequest {
        val rawUrl = messagesUrl()
        val url = rawUrl.toHttpUrl()
        val modelId = model.id
        val instanceId = instanceContext?.id
        val source = AnthropicReplay.Source.fromActualRequest(url.toString(), modelId, instanceId)
            ?.takeIf { it == AnthropicReplay.Source.fromActualRequest(rawUrl, modelId, instanceId) }
        val native = mutableMapOf<JSONObject, JsonArray>()
        val body = buildRequestBody(messages, systemPrompt, maxTokens, stream, temperature, imageParts, tools,
            thinkingLevel, modelId, source, native)
        // T302: the legacy/debug body is serialized once, with no private fields.
        // Only a qualified request gets the final exact-tree substitution. Only that
        // tree, not the rounded public projection, is ever used for native content.
        val publicBody = body.toString()
        val wireBody = if (native.isEmpty()) publicBody else {
            val root = Json.parseToJsonElement(publicBody) as JsonObject
            val publicMessages = root.getValue("messages") as JsonArray
            val merged = body.getJSONArray("messages")
            val exactMessages = publicMessages.mapIndexed { i, message ->
                val blocks = native[merged.getJSONObject(i)]
                if (blocks == null) message else JsonObject((message as JsonObject) + ("content" to blocks))
            }
            // JsonObject's native tree renderer preserves numeric literals. The generic
            // JsonElement encoder routes non-integral literals through Double and rounds
            // signed tool inputs, even though the captured tree is still exact.
            JsonObject(root + ("messages" to JsonArray(exactMessages))).toString()
        }
        return PreparedRequest(buildRequest(wireBody, body, url), source, publicBody, native.isNotEmpty())
    }

    private fun buildRequestBody(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        stream: Boolean,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        // Already clamped by LLMProvider before reaching here.
        thinkingLevel: ThinkingLevel,
        modelId: String,
        source: AnthropicReplay.Source?,
        native: MutableMap<JSONObject, JsonArray>,
    ): JSONObject {
        val body = buildRequestPlan(maxTokens, temperature, thinkingLevel)
        body.put("model", modelId)
        body.put("stream", stream)

        // System prompt blocks — mirrors iOS AnthropicProvider.resolveSystemPrompt.
        val systemArray = resolveSystemPrompt(systemPrompt)
        if (systemArray != null) {
            body.put("system", systemArray)
        }

        // Tools: enable eager_input_streaming on every tool (GA feature, no beta
        // header required) so the SDK streams partial tool input JSON as it's
        // generated — mirrors iOS `RequestBodyPatcher.injectEagerInputStreaming`.
        // cache_control: ephemeral goes on the *last* tool, matching the first of
        // the four prompt-cache breakpoints Anthropic honors.
        if (tools.isNotEmpty()) {
            val toolsArray = JSONArray()
            for ((i, tool) in tools.withIndex()) {
                val toolJson = tool.toAnthropicJson()
                toolJson.put("eager_input_streaming", true)
                if (i == tools.lastIndex) {
                    toolJson.put("cache_control", ephemeralCacheControl())
                }
                toolsArray.put(toolJson)
            }
            body.put("tools", toolsArray)
            body.put("tool_choice", JSONObject().put("type", "auto"))
        }

        // Build and merge messages
        val rawMessages = buildMessages(messages, imageParts, source, body.optJSONObject("thinking")?.optString("type"), native)
        val merged = mergeConsecutiveSameRole(rawMessages, native)

        // Inject cache_control on last 2 user messages
        injectMessageCacheControl(merged)

        body.put("messages", merged)

        return body
    }

    /**
     * [T-android-anthropic-thinking-echo] (issue #70) Whether to echo prior
     * assistant `thinking` content blocks back into the history.
     *
     * Anthropic-compat proxies that speak the Anthropic protocol but reason
     * with interleaved (unsigned) thinking — DeepSeek V4 / GLM-4.5+ / Kimi
     * K2.5+ / Nemotron etc. — reject a multi-turn tool-use history where a
     * previous assistant turn produced thinking but that block isn't passed
     * back: 400 `content[].thinking in the thinking mode must be passed back
     * to the API`. The captured reasoning already lives on
     * `LLMMessage.reasoningContent`; we replay it as a synthesized
     * `{"type":"thinking","thinking":…}` block. This legacy path is for messages
     * without private replay metadata and must not synthesize a stripped signature.
     *
     * Mirrors iOS AnthropicAgentProvider's `echoReasoning` gate exactly:
     *   echo = supportsReasoning != false        (model may reason)
     *          AND interleavedReasoningField != null  (needs + tolerates
     *              UNSIGNED interleaved echo)
     *          AND !official Anthropic endpoint.
     * The `interleavedReasoningField` gate is load-bearing: the real
     * api.anthropic.com and strict Claude-class proxies verify the
     * `signature` field and reject an unsigned thinking block with
     * `thinking.signature: invalid_request_error`, so we must NOT echo there
     * even when supportsReasoning=true. Independent of the user's thinking
     * toggle — DeepSeek V4 emits thinking even when we don't request it.
     */
    private fun shouldEchoInterleavedThinking(): Boolean {
        val modelMayReason = model.supportsReasoning != false
        val modelRequiresInterleave = model.interleavedReasoningField != null
        return modelMayReason && modelRequiresInterleave && isCustomEndpoint
    }

    /** Build the messages JSONArray from LLMMessage list. */
    private fun buildMessages(
        rawMessages: List<LLMMessage>,
        imageParts: List<LLMMessage.ImagePart>,
        source: AnthropicReplay.Source?,
        thinkingType: String?,
        native: MutableMap<JSONObject, JsonArray>,
    ): JSONArray {
        // Sanitize orphan tool_use/tool_result pairing before serialization
        // (defense-in-depth; upstream history construction is the first line).
        // Operates on a copy — caller's stored history is untouched. Extends
        // the previous stripOrphanToolResults (which only dropped orphan
        // tool_results) to also drop orphan tool_use — an assistant tool_use
        // with no matching tool_result in the immediately following user
        // message is an equally deterministic 400.
        val sanitizedRaw = sanitizeToolPairing(rawMessages) { detail ->
            android.util.Log.i("AnthropicProvider", detail)
        }
        // [deep-audit-1045 A-03] Same pre-filter index as the two OpenAI
        // builders: the request-level `imageParts` attach to the LAST user turn
        // (the `isLastUser` arm below), so a media-only turning point must not
        // be filtered out before that arm can see it.
        val rawLastUserIndex = sanitizedRaw.indexOfLast { it.role == LLMMessage.Role.USER }
        val retained = sanitizedRaw.indices
            // Drop messages that became empty (orphan-only removed). An empty
            // content array is itself a 400 on Anthropic. Pristine empty
            // messages (e.g. empty USER text) are handled by the serializer
            // below — they reach here only if a call site sent them, and this
            // filter is the last defense against empty content arrays.
            //
            // [deep-audit-1045 A-03] "Empty" must mean no TEXT, not no
            // payload — see OpenAIProvider's twin filter. Without the media
            // arms a `minis-model-use` turn carrying only an image or audio
            // block was deleted here and the model never saw the bytes.
            .filter { index ->
                val message = sanitizedRaw[index]
                message.hasWirePayload(
                    isLastUserTurn = index == rawLastUserIndex,
                    turnImageCount = imageParts.size,
                )
            }
        val messages = retained.map(sanitizedRaw::get)
        val replay = if (rawMessages.any { it.anthropicReplay != null && it.anthropicReplay.state != AnthropicReplay.State.ABSENT }) {
            nativeToolReplay(rawMessages, sanitizedRaw, retained, source, thinkingType)
        } else emptyMap()
        // [T-android-anthropic-thinking-echo] (issue #70) Compute once — the
        // gate depends only on the model + endpoint, not the message.
        val echoThinking = shouldEchoInterleavedThinking()
        // [§27a] Compute once — same predicate as OpenAIProvider.buildRequestBody
        // (verbatim): a model that does not declare "image" in inputModalities
        // cannot be sent an image block, so image parts are downgraded to a
        // text placeholder below instead of letting the upstream answer 400
        // `unknown variant image`.
        // [model-defaults-1112] Shared tri-state (declared-vision / known vision
        // family / declared text-only / unknown) — see LLMModel.imageInputDecision.
        val supportsImages = model.acceptsImageInput
        if (!supportsImages && model.imageInputDecision == ImageInputDecision.UNKNOWN) {
            android.util.Log.i(
                "AnthropicProvider",
                "[model-defaults] image→placeholder reason=undeclared-input-modalities model=${model.id}",
            )
        }
        val messagesArray = JSONArray()
        for ((index, msg) in messages.withIndex()) {
            val obj = JSONObject()
            obj.put("role", msg.role.value)
            val echoUnsigned = echoThinking && msg.role == LLMMessage.Role.ASSISTANT &&
                (msg.anthropicReplay == null || msg.anthropicReplay.state == AnthropicReplay.State.ABSENT)

            if (msg.contentParts.isNotEmpty()) {
                val contentArray = JSONArray()
                // [R5-E F-06] Did this turn already put an image on the wire (as an
                // image block, or as the [§27a] text placeholder for a non-vision
                // model)? Both carriers — the request-level [imageParts] list and the
                // message's own [msg.imageParts] — hold the SAME bytes the
                // contentParts ImageData part holds, so the answer gates whether the
                // leftover carriers may be appended below: appending them when the
                // contentParts branch already emitted the image would send every
                // attached screenshot twice.
                var emittedImage = false
                // [T-android-anthropic-thinking-echo] (issue #70) Prepend the
                // synthesized thinking block FIRST so it precedes text/tool_use
                // (Anthropic requires the thinking block to lead the assistant
                // turn). Replay captured reasoning verbatim; fall back to an
                // empty string as a field-presence placeholder for turns whose
                // reasoning was never captured (interrupted stream, history from
                // before thinking was on, cross-provider session) — without it
                // the compat proxy still 400s. Mirrors iOS
                // injectThinkingBlocksForCompatProxy (unsigned block, no
                // signature). User turns never carry thinking.
                if (echoUnsigned) {
                    contentArray.put(JSONObject().apply {
                        put("type", "thinking")
                        put("thinking", msg.reasoningContent ?: "")
                    })
                }
                for (part in msg.contentParts) {
                    when (part) {
                        is AgentContentPart.Text -> {
                            // [r3-b08 F-09] An empty text block is a hard 400 on
                            // the Messages API ("text content blocks must be
                            // non-empty"). hasWirePayload now drops a message
                            // whose ONLY part is Text(""), but one that survives
                            // next to a tool_use block still reaches here.
                            if (part.text.isNotEmpty()) {
                                contentArray.put(JSONObject().apply {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }
                        }
                        is AgentContentPart.ToolUse -> {
                            // Anthropic requires tool ids to match ^[a-zA-Z0-9_-]+$.
                            // OpenAI Responses can emit ids like `call_abc|fc_def`
                            // (pipe), so echo every id through sanitizeToolId.
                            contentArray.put(JSONObject().apply {
                                put("type", "tool_use")
                                put("id", sanitizeToolId(part.id))
                                put("name", part.name)
                                put("input", part.input)
                            })
                        }
                        is AgentContentPart.ToolResult -> {
                            val resultContent = JSONArray()
                            // [R5-E C-07①] An empty text block is a hard 400 inside
                            // tool_result too ("text content blocks must be non-empty"
                            // — same block type the [r3-b08 F-09] guard below already
                            // refuses for plain text). Reachable producers: restored /
                            // imported history rows whose persisted tool output is ""
                            // (ChatStreamToolHelpers hands parts_json straight through)
                            // and `minis-model-use` wire tool_result parts with no
                            // `content` key (ModelExecutionService parses absent as "").
                            // The live executor path is guarded by per-tool "never
                            // empty" conventions (shell emits "(no output)", file_read
                            // emits a header, …) — conventions, not invariants.
                            if (part.content.isNotEmpty()) {
                                resultContent.put(JSONObject().apply {
                                    put("type", "text")
                                    put("text", part.content)
                                })
                            }
                            if (part.imageData != null && part.imageMimeType != null) {
                                val visionText = visionPlaceholder(supportsImages, VISION_UNSUPPORTED_PLACEHOLDER)
                                if (visionText != null) {
                                    // [§27a] Non-vision model — a tool-result image
                                    // block would be rejected upstream. Downgrade to
                                    // text, same literal as OpenAIProvider.
                                    resultContent.put(JSONObject().apply {
                                        put("type", "text")
                                        put("text", visionText)
                                    })
                                } else {
                                    // T-imgsize: belt-and-braces — history tool-result
                                    // screenshots can be raw 12-megapixel PNGs that
                                    // never went through the composer's budget pass.
                                    // Re-encode in-place if a single part already blows
                                    // the per-image cap so we don't 413 on replay.
                                    val safeBytes = ImageBudget.compressUnderBudget(part.imageData)
                                    val safeMime = if (safeBytes === part.imageData) part.imageMimeType else "image/jpeg"
                                    resultContent.put(JSONObject().apply {
                                        put("type", "image")
                                        put("source", JSONObject().apply {
                                            put("type", "base64")
                                            put("media_type", safeMime)
                                            put("data", Base64.encodeToString(safeBytes, Base64.NO_WRAP))
                                        })
                                    })
                                }
                            }
                            // [R5-E C-07①] A tool_result whose content array ends up
                            // EMPTY (no text, no image) is the same 400 one level out.
                            // Single-space carrier, matching GeminiProvider's
                            // `part.content.ifEmpty { " " }`: it is the minimal
                            // non-empty text block, keeps `content` PRESENT on every
                            // tool_result (uniform wire shape — omitting the key is
                            // legal but some relays reject it), and makes a
                            // cross-provider replay of one history byte-comparable.
                            if (resultContent.length() == 0) {
                                resultContent.put(JSONObject().apply {
                                    put("type", "text")
                                    put("text", " ")
                                })
                            }
                            contentArray.put(JSONObject().apply {
                                put("type", "tool_result")
                                put("tool_use_id", sanitizeToolId(part.id))
                                put("content", resultContent)
                                if (part.isError) put("is_error", true)
                            })
                        }
                        is AgentContentPart.ImageData -> {
                            // [R5-E F-06] Both sub-arms represent the image (block,
                            // or placeholder for a non-vision model) — either way the
                            // message's own carriers are already on the wire.
                            emittedImage = true
                            val visionText = visionPlaceholder(supportsImages, VISION_UNSUPPORTED_PLACEHOLDER)
                            if (visionText != null) {
                                // [§27a] Non-vision model — placeholder instead of
                                // an image block the upstream would 400 on.
                                contentArray.put(JSONObject().apply {
                                    put("type", "text")
                                    put("text", visionText)
                                })
                            } else {
                                // T-imgsize: provider-boundary backstop for history
                                // image bytes that bypassed the composer budget
                                // (restored sessions, retry-after-edit, agent-emitted
                                // ImageData). Composer already capped fresh sends.
                                val safeBytes = ImageBudget.compressUnderBudget(part.data)
                                val safeMime = if (safeBytes === part.data) part.mimeType else "image/jpeg"
                                contentArray.put(JSONObject().apply {
                                    put("type", "image")
                                    put("source", JSONObject().apply {
                                        put("type", "base64")
                                        put("media_type", safeMime)
                                        put("data", Base64.encodeToString(safeBytes, Base64.NO_WRAP))
                                    })
                                })
                            }
                        }
                    }
                }
                // [R5-E F-06 / C-07③] The two image carriers that live OUTSIDE
                // contentParts were read only in the `else` branch, so any turn whose
                // contentParts was non-empty dropped them. Two shapes that mattered:
                //  · `minis-model-use` turns, where the wire carries the bytes in
                //    `image_parts` and the messages as plain text parts — the model
                //    answered a question about a screenshot it never received;
                //  · a turn whose contentParts held nothing serializable (every part
                //    Text("") — the terminal-error bubble shape), which produced
                //    `content: []` — a hard 400 — while `msg.imageParts` passed
                //    `hasWirePayload` on the brand-new turn.
                // Same carrier set and same assembly as the else branch below, gated
                // on "this turn emitted no image of its own" (see [emittedImage]).
                if (!emittedImage) {
                    val isLastUser = msg.role == LLMMessage.Role.USER &&
                        index == messages.indexOfLast { it.role == LLMMessage.Role.USER }
                    // ONE carrier, not the concatenation. Every producer populates
                    // both lists from the same `prepared.imageParts` (ChatViewModel
                    // passes the request-level list and stores the same parts on the
                    // message), so adding them the way the else branch does would put
                    // every attached screenshot on the wire twice — the very cost this
                    // gate exists to avoid. The request-level list is authoritative
                    // for the turn it belongs to (last user turn); otherwise the
                    // message's own carrier wins.
                    val legacyImages = if (isLastUser && imageParts.isNotEmpty()) {
                        imageParts
                    } else {
                        msg.imageParts
                    }
                    for (part in legacyImages) {
                        val visionText = visionPlaceholder(supportsImages, VISION_UNSUPPORTED_PLACEHOLDER)
                        if (visionText != null) {
                            contentArray.put(JSONObject().apply {
                                put("type", "text")
                                put("text", visionText)
                            })
                        } else {
                            val safeBytes = ImageBudget.compressUnderBudget(part.data)
                            val safeMime = if (safeBytes === part.data) part.mimeType else "image/jpeg"
                            contentArray.put(JSONObject().apply {
                                put("type", "image")
                                put("source", JSONObject().apply {
                                    put("type", "base64")
                                    put("media_type", safeMime)
                                    put("data", Base64.encodeToString(safeBytes, Base64.NO_WRAP))
                                })
                            })
                        }
                    }
                }
                // [R5-E C-07③] Last line of defence: whatever combination of parts
                // and carriers arrived, an EMPTY content array is a hard 400 ("at
                // least one content block required") — the same failure as an empty
                // text block, one level out. Placed after every arm so it observes
                // all of them; a single space is the minimal legal block (same
                // literal as the tool_result carrier above and GeminiProvider's).
                if (contentArray.length() == 0) {
                    contentArray.put(JSONObject().apply {
                        put("type", "text")
                        put("text", " ")
                    })
                }
                obj.put("content", contentArray)
            } else {
                val isLastUser = msg.role == LLMMessage.Role.USER &&
                    index == messages.indexOfLast { it.role == LLMMessage.Role.USER }
                // [deep-audit-1047 A-03] `msg.imageParts` is a per-message carrier the
                // payload predicate already weighs (`hasWirePayload`), so it needs a
                // serializer here too. The request-level list keeps its contract
                // (last user turn only); the message's own parts stay on its own turn.
                // No producer feeds this in production today, so every live path is
                // byte-identical to before.
                val legacyImages = (if (isLastUser) imageParts else emptyList()) + msg.imageParts
                val legacyImageCount = LegacyMediaPlan.imageCount(
                    attachRequestImages = isLastUser,
                    requestImageCount = imageParts.size,
                    messageImageCount = msg.imageParts.size,
                )
                if (legacyImageCount > 0) {
                    val contentArray = JSONArray()
                    for (part in legacyImages) {
                        val visionText = visionPlaceholder(supportsImages, VISION_UNSUPPORTED_PLACEHOLDER)
                        if (visionText != null) {
                            // [§27a] Non-vision model — placeholder, mirrors the
                            // contentParts branch above.
                            contentArray.put(JSONObject().apply {
                                put("type", "text")
                                put("text", visionText)
                            })
                        } else {
                            // T-imgsize: backstop for the legacy ImagePart path used
                            // when contentParts is empty (older user-message shape
                            // pre-T132). Composer already runs ImageBudget but this
                            // arm is also reached on session restore where
                            // contentParts may not be populated.
                            val safeBytes = ImageBudget.compressUnderBudget(part.data)
                            val safeMime = if (safeBytes === part.data) part.mimeType else "image/jpeg"
                            contentArray.put(JSONObject().apply {
                                put("type", "image")
                                put("source", JSONObject().apply {
                                    put("type", "base64")
                                    put("media_type", safeMime)
                                    put("data", Base64.encodeToString(safeBytes, Base64.NO_WRAP))
                                })
                            })
                        }
                    }
                    // [deep-audit-1045 A-03] A media-only last user turn now
                    // survives the empty filter, so the text part must be
                    // skipped when the turn carries no text — Anthropic
                    // rejects an empty text block.
                    if (msg.content.isNotEmpty()) {
                        contentArray.put(JSONObject().apply {
                            put("type", "text")
                            put("text", msg.content)
                        })
                    }
                    obj.put("content", contentArray)
                } else if (echoUnsigned) {
                    // [T-android-anthropic-thinking-echo] (issue #70) Assistant
                    // turn with no structured parts (plain-text reply, or history
                    // rehydrated without contentParts). Still must carry its
                    // thinking block, so materialize the string content into an
                    // array with the thinking block first.
                    val contentArray = JSONArray()
                    contentArray.put(JSONObject().apply {
                        put("type", "thinking")
                        put("thinking", msg.reasoningContent ?: "")
                    })
                    if (msg.content.isNotEmpty()) {
                        contentArray.put(JSONObject().apply {
                            put("type", "text")
                            put("text", msg.content)
                        })
                    }
                    obj.put("content", contentArray)
                } else {
                    // [R5-E C-07③] `content: ""` is the STRING form of the same
                    // "text must be non-empty" rule the array arms guard: the turn
                    // survived the payload filter (last-user + request images, or a
                    // restored row) so it must reach the wire with something legal.
                    obj.put("content", msg.content.ifEmpty { " " })
                }
            }

            replay[retained[index]]?.let { native[obj] = it }
            messagesArray.put(obj)
        }
        return messagesArray
    }

    /**
     * Merge consecutive messages with the same role.
     * Anthropic API requires alternating user/assistant messages.
     * For assistant messages, reorder: text/image first, then tool_use (Anthropic
     * rejects text appearing after tool_use in the same message).
     */
    private fun mergeConsecutiveSameRole(messages: JSONArray, native: Map<JSONObject, JsonArray>): JSONArray {
        if (messages.length() <= 1) return messages
        val result = JSONArray()
        var i = 0
        while (i < messages.length()) {
            val current = messages.getJSONObject(i)
            if (current in native) {
                // Admission already proved neither adjacent wire role is assistant.
                // Keep the JSON object identity for exact substitution after caching.
                result.put(current)
                i++
                continue
            }
            val role = current.getString("role")
            // Collect all consecutive messages with same role
            val contentBlocks = mutableListOf<JSONObject>()
            collectContentBlocks(current, contentBlocks)
            var j = i + 1
            while (j < messages.length() && messages.getJSONObject(j).getString("role") == role) {
                collectContentBlocks(messages.getJSONObject(j), contentBlocks)
                j++
            }
            if (j > i + 1 || contentBlocks.isNotEmpty()) {
                // Reorder assistant content: thinking first, then text/image,
                // then tool_use last. Anthropic rejects text before thinking and
                // text after tool_use in the same turn; when several assistant
                // messages merge (T-android-anthropic-thinking-echo, issue #70)
                // this hoists every synthesized thinking block ahead of the text
                // so the merged turn still leads with thinking.
                if (role == "assistant") {
                    val thinking = contentBlocks.filter { it.optString("type") == "thinking" }
                    val other = contentBlocks.filter {
                        val t = it.optString("type")
                        t != "thinking" && t != "tool_use"
                    }
                    val toolUse = contentBlocks.filter { it.optString("type") == "tool_use" }
                    contentBlocks.clear()
                    contentBlocks.addAll(thinking)
                    contentBlocks.addAll(other)
                    contentBlocks.addAll(toolUse)
                }
                // [R5-E C-07②] Two same-role messages that each carried nothing
                // serializable used to merge into `content: []` (a hard 400) — the
                // merge itself is mandatory (Anthropic alternates roles), so keep the
                // turn and give it the minimal legal block instead. Same literal as
                // the empty-text carriers in buildMessages.
                if (contentBlocks.isEmpty()) {
                    contentBlocks.add(JSONObject().apply {
                        put("type", "text")
                        put("text", " ")
                    })
                }
                val merged = JSONObject().apply {
                    put("role", role)
                    put("content", JSONArray(contentBlocks.map { it }))
                }
                result.put(merged)
            } else {
                result.put(current)
            }
            i = j
        }
        return result
    }

    /** Extract content blocks from a message into a flat list. */
    private fun collectContentBlocks(msg: JSONObject, out: MutableList<JSONObject>) {
        val content = msg.opt("content")
        when (content) {
            is JSONArray -> {
                for (k in 0 until content.length()) {
                    out.add(content.getJSONObject(k))
                }
            }
            is String -> {
                // [R5-E C-07②] A merged turn re-materialises the string form into a
                // text block, so an empty string became {"type":"text","text":""} —
                // the same hard 400 the array arms already guard against. Dropped
                // here (the caller refills an all-empty merge, see below).
                if (content.isNotEmpty()) {
                    out.add(JSONObject().apply {
                        put("type", "text")
                        put("text", content)
                    })
                }
            }
        }
    }

    /** Inject cache_control on the last 2 user messages' last content block. */
    private fun injectMessageCacheControl(messages: JSONArray) {
        var userCount = 0
        for (i in messages.length() - 1 downTo 0) {
            val msg = messages.getJSONObject(i)
            if (msg.getString("role") != "user") continue
            userCount++
            if (userCount > 2) break
            val content = msg.opt("content")
            if (content is JSONArray && content.length() > 0) {
                val lastBlock = content.getJSONObject(content.length() - 1)
                lastBlock.put("cache_control", ephemeralCacheControl())
            }
        }
    }

    companion object {
        /**
         * [T-toolinput-sample-1012] Granularity of the "→ ToolInputDelta"
         * debug line — one per this-many chars of accumulated tool-args
         * growth (plus the first delta). Value lives in ToolInputLogStep.kt
         * (shared with OpenAIProvider — D-2 review note: duplicated consts
         * drift); the per-fragment line measured 251K lines / 33.5 MB per day
         * (74% of the worker's daily file) while carrying only a length.
         */
        /**
         * Parse the `-<major>-<minor>` (or `/<major>.<minor>`) version out of a Claude id.
         * [T-anthropic-temp-claude5-android] The minor segment is OPTIONAL and
         * defaults to 0: single-segment ids (claude-fable-5, claude-opus-5,
         * future claude-*-6) parse as (major, 0). Previously they returned
         * null, so modelRejectsTemperature said false and the API answered
         * 400 "temperature is deprecated for this model"; the same null also
         * blinded modelUsesAdaptiveThinking and supportsThinking for the
         * whole 5-series. The optional group is greedy, so a real pair like
         * claude-3-5-sonnet still wins as (3,5) — never (3,0).
         * Returns null for non-Claude ids or ids without any version digits.
         */
        private fun parseClaudeVersion(modelId: String): Pair<Int, Int>? {
            val lower = modelId.lowercase()
            if (!lower.contains("claude")) return null
            val regex = Regex("""[-/]?(\d+)(?:[-.](\d+))?(?:$|[^0-9])""")
            val match = regex.find(lower) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            return major to minor
        }

        /** Only identified legacy generations get the optimisation. Unknown
         * ids/versions stay on the reminder path, even if a relay's label
         * happens to contain Claude plus some old-looking version digits.
         */
        private fun modelAllowsLegacyPrefill(modelId: String): Boolean {
            val legacyVersion = parseClaudeVersion(modelId) in setOf(
                2 to 0, 2 to 1, 3 to 0, 3 to 5, 3 to 7,
                4 to 0, 4 to 1, 4 to 5,
            )
            val identifiedClaude = Regex(
                """(?:anthropic[/.])?claude-(?:(?:haiku|sonnet|opus)-\d+(?:[-.]\d+)?(?:-\d{8})?|\d+(?:[-.]\d+)?-(?:haiku|sonnet|opus)(?:-\d{8})?|2(?:[.-]1)?)""",
            ).matches(modelId.lowercase())
            return legacyVersion && identifiedClaude
        }

        /** Claude models from 4.6 onward reject `temperature`. */
        fun modelRejectsTemperature(modelId: String): Boolean {
            val (major, minor) = parseClaudeVersion(modelId) ?: return false
            return major > 4 || (major == 4 && minor >= 6)
        }

        /**
         * Claude 4.6 and later use *adaptive* thinking (`thinking.type="adaptive"` plus
         * `output_config.effort = low|medium|high|xhigh|max`) and silently ignore the
         * older `thinking.type="enabled" + budget_tokens` form. Older Claude models still
         * need the legacy budget-based form.
         */
        fun modelUsesAdaptiveThinking(modelId: String): Boolean {
            val (major, minor) = parseClaudeVersion(modelId) ?: return false
            return major > 4 || (major == 4 && minor >= 6)
        }

        /**
         * [T-android-claude-opus48-thinking-toggle] (Sow Sow 38845/38850) True
         * when this Claude model supports extended thinking — i.e. the Deep
         * Thinking toggle should appear for it. Anthropic added extended thinking
         * with Claude 3.7; every 4.x model (opus / sonnet / haiku) supports it.
         * Used to stamp `supportsReasoning = true` on models fetched from
         * `/v1/models` (which returns no capability metadata), so the toggle shows
         * on a direct-Anthropic instance even when models.dev hasn't catalogued
         * the model yet (e.g. brand-new Opus 4.8). The provider already builds the
         * correct `thinking` request for any such model (see
         * modelUsesAdaptiveThinking / the legacy budget path), so this is purely
         * the UI-capability flag those request paths assumed.
         */
        fun supportsThinking(modelId: String): Boolean {
            val (major, minor) = parseClaudeVersion(modelId) ?: return false
            return major > 4 || major == 4 || (major == 3 && minor >= 7)
        }

        /**
         * Calculate thinking budget tokens based on level (legacy <=4.5 protocol).
         *
         * [deep-audit-1046 S-03] `maxTokens` MUST be the value actually written
         * to the request's `max_tokens` (the clamped one), never the raw
         * caller-supplied figure: budget_tokens is defined relative to
         * max_tokens on the wire, so deriving it from a different number
         * produces the illegal pair the API rejects outright.
         */
        fun thinkingBudget(maxTokens: Int, level: ThinkingLevel): Int {
            val cap = when (level) {
                ThinkingLevel.OFF -> 0
                ThinkingLevel.LOW -> 8192
                ThinkingLevel.MEDIUM -> 32768
                ThinkingLevel.HIGH -> minOf(maxTokens, 65536)
                // [T-android-thinking-level-arch] XHIGH and above all take the
                // full token budget (already capped to maxTokens below).
                ThinkingLevel.XHIGH,
                ThinkingLevel.MAX,
                ThinkingLevel.ULTRA -> maxTokens
                ThinkingLevel.AUTO -> 0 // unreachable; AUTO handled at emission
            }
            // Anthropic requires budget_tokens STRICTLY LESS THAN max_tokens; an
            // equal value is a 400 ("thinking.budget_tokens must be less than
            // max_tokens"). HIGH's min(maxTokens, 65536) and the top tiers both
            // clamp to exactly maxTokens, so pull back to maxTokens-1 when they
            // hit the ceiling. Affects the legacy budget_tokens path (pre-4.6
            // Claude + Anthropic-compatible relays without adaptive thinking).
            val clamped = minOf(cap, maxTokens)
            return if (clamped >= maxTokens && maxTokens > 1) maxTokens - 1 else clamped
        }

        /**
         * [FULLSCAN-1119 F-10] Wire-legal legacy budget, 0 when no legal pair
         * exists (see [AnthropicLegacyThinkingBudget]).
         *
         * 0 is the value `thinkingBudget` already uses for "no thinking", so
         * the caller keeps ONE predicate for "emit the field or not".
         */
        fun legalLegacyBudgetTokens(requested: Int, maxTokens: Int): Int =
            AnthropicLegacyThinkingBudget.legalBudgetTokens(requested, maxTokens) ?: 0

        /**
         * Map ThinkingLevel onto Anthropic adaptive thinking effort strings (Claude 4.6+).
         * `xhigh` maps to "max" — both 4.6 and 4.7 advertise "max" universally; 4.7 also
         * lists "xhigh" but we standardize on "max" for cross-version compatibility.
         */
        fun thinkingEffort(level: ThinkingLevel): String = when (level) {
            ThinkingLevel.OFF -> "low"  // unreached: caller checks isEnabled
            ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM -> "medium"
            ThinkingLevel.HIGH -> "high"
            // [T-android-thinking-level-arch] Anthropic tops out at "max"; XHIGH
            // and the new MAX/ULTRA tiers all collapse onto it.
            ThinkingLevel.XHIGH,
            ThinkingLevel.MAX,
            ThinkingLevel.ULTRA -> "max"
            ThinkingLevel.AUTO -> "low" // unreachable; AUTO handled at emission
        }
    }

    private fun messagesUrl(): String {
        // T192: `basePath` may already end in `/v1` because
        // `ProviderInstance.effectiveBaseURL` appends `/v1` when
        // `appendV1Suffix=true` and the user-entered base doesn't end in `/v1`.
        // Without stripping here we'd produce `…/v1/v1/messages` for Anthropic-
        // compatible endpoints (DeepSeek, Bailian, etc.). Mirrors
        // `AnthropicProvider.swift::stripV1Suffix` (iOS) so the same custom
        // base URL works on both platforms.
        val cleanBase = basePath.trimEnd('/').let {
            if (it.endsWith("/v1")) it.dropLast(3).trimEnd('/') else it
        }
        return "$cleanBase/v1/messages"
    }

    /** The pre-serialized body is the wire; the public plan is only for headers. */
    private fun buildRequest(bodyStr: String, body: JSONObject, url: HttpUrl): Request {
        val builder = Request.Builder()
            .url(url)
            .post(bodyStr.toRequestBody("application/json".toMediaType()))
            .header("anthropic-version", "2023-06-01")
            .header("content-type", "application/json")

        // OkHttp forbids multiple values for the same header slot via `.header(...)`,
        // so build a combined anthropic-beta string and set it once.
        //
        // For API-key / custom endpoints we only carry the betas actually needed
        // by the request body; we must NOT include oauth-2025-04-20 or
        // claude-code-20250219 there because those signal Claude-Code-only
        // surface and get rejected on plain API-key auth.
        val betaFlags = mutableListOf<String>()
        // [deep-audit-1046 S-03] Three-way, not two-way. The body carries three
        // distinct thinking types and each has its own beta story:
        //   adaptive → effort-2025-11-24 (4.6+ effort knob)
        //   enabled  → interleaved-thinking-2025-05-14 (legacy budget_tokens)
        //   disabled → NONE. `disabled` is the explicit "do not think" switch we
        //              send on adaptive models (their default is to think); the
        //              beta header advertises the very capability the body just
        //              asked to switch off. Harmless noise at api.anthropic.com,
        //              a 400 on relays that validate the pairing.
        if (body.has("thinking")) {
            when (body.optJSONObject("thinking")?.optString("type")) {
                "adaptive" -> betaFlags.add("effort-2025-11-24")
                "enabled" -> betaFlags.add("interleaved-thinking-2025-05-14")
                // Explicit off-switch — and, by the same fail-closed shape, any
                // type this gate does not know yet: announce nothing.
                "disabled" -> Unit
            }
        }
        // [T-android-enhanced-cache] The 1-hour cache TTL requires this flag.
        if (enhancedCache) {
            betaFlags.add("extended-cache-ttl-2025-04-11")
        }
        if (betaFlags.isNotEmpty()) {
            builder.header("anthropic-beta", betaFlags.joinToString(","))
        }

        if (isCustomEndpoint) {
            builder.header("Authorization", "Bearer $apiKey")
        } else {
            builder.header("x-api-key", apiKey)
        }

        // [T-provider-custom-user-agent] Applied last so a non-blank override
        // wins. null/blank → fall back to the branded Minis UA.
        builder.applyUserAgentOverride(
            customUserAgent,
            defaultUserAgent = com.rikkaminis.app.provider.MinisUserAgent.DEFAULT,
        )
        return builder.build()
    }

    private fun parseResponse(json: JSONObject): LLMResponse {
        val content = json.optJSONArray("content")
        val text = buildString {
            if (content != null) {
                for (i in 0 until content.length()) {
                    val block = content.getJSONObject(i)
                    if (block.safeOptString("type", "") == "text") {
                        append(block.safeOptString("text", ""))
                    }
                }
            }
        }
        val stopReason = json.safeOptString("stop_reason", "").ifEmpty { null }
        val usage = json.optJSONObject("usage")?.let { parseUsage(it) }
        return LLMResponse(text, stopReason, usage)
    }

    private fun parseUsage(json: JSONObject): LLMUsage {
        // [FIX-1 / F-197a] `.takeIf { it > 0 }` collapsed two different facts
        // into one: "the server said 0" and "the server did not send the
        // field". Both became null, and buildUsageJson (ChatTurnPartsJson:92)
        // coalesces null to 0 — so after a round trip through the DB, "this
        // turn read nothing from cache" was indistinguishable from "this
        // provider does not report cache reads". That matters for the cache
        // panel: an unreported field should be shown as unknown, not as a real
        // zero.
        //
        // Missing, null and malformed fields are not reports.
        val cacheRead = json.optInt("cache_read_input_tokens", -1).takeIf { it >= 0 }
        val cacheCreate = json.optInt("cache_creation_input_tokens", -1).takeIf { it >= 0 }
        // Anthropic input_tokens is fresh-only (cache metered separately), so
        // fresh input = input_tokens as-is and context = input + cache. See
        // anthropicUsageAccounting for the verified semantics.
        val (freshInput, contextTokens) = anthropicUsageAccounting(
            inputTokens = json.optInt("input_tokens", 0),
            cacheReadInputTokens = cacheRead,
            cacheCreationInputTokens = cacheCreate,
        )
        return LLMUsage(
            inputTokens = freshInput,
            outputTokens = json.optInt("output_tokens", 0),
            cacheCreationInputTokens = cacheCreate,
            cacheReadInputTokens = cacheRead,
            latestContextTokens = contextTokens,
        )
    }

    private fun mapHttpError(statusCode: Int, publicDetail: String, retryAfterMs: Long? = null): LLMError {
        if (statusCode == 401 || statusCode == 403) return LLMError.InvalidApiKey()
        if (statusCode == 429) return LLMError.RateLimited(retryAfterMs = retryAfterMs)

        val transientCodes = setOf(500, 502, 503, 504, 529)
        if (statusCode in transientCodes) {
            return LLMError.TransientError(publicDetail)
        }
        return LLMError.ProviderError(publicDetail)
    }
}

/**
 * [FULLSCAN-1119 F-10] The legacy (`thinking.type="enabled"`) budget contract,
 * in one place so both the provider and the JVM test read the SAME window.
 *
 * Anthropic's documented window is `1024 <= budget_tokens < max_tokens`: the
 * floor is stated as "budget_tokens must be at least 1024", the ceiling is
 * strict ("must be less than max_tokens"). `thinkingBudget` answers the
 * per-LEVEL question and only enforces the ceiling, so a request whose
 * `max_tokens` sits below the floor (a small sub-agent budget, a synthesized
 * follow-up) used to emit `budget_tokens=511` / `1023` and take a
 * deterministic 400.
 *
 * Both boundaries live here: below the floor is raised to [MIN_BUDGET_TOKENS],
 * at or above `max_tokens` is pressed down to `max_tokens - 1`. When the two
 * cannot both hold (`max_tokens <= 1024`) no budget is legal and the answer is
 * null — the caller omits the thinking field, which for the legacy protocol is
 * exactly its default ("no thinking"), so that is an honest degradation rather
 * than a silent feature loss.
 */
internal object AnthropicLegacyThinkingBudget {

    /** Documented floor for `thinking.budget_tokens`. */
    const val MIN_BUDGET_TOKENS = 1024

    /** The wire-legal budget for [requested] under [maxTokens], or null when none exists. */
    fun legalBudgetTokens(requested: Int, maxTokens: Int): Int? {
        val bounded = minOf(maxOf(requested, MIN_BUDGET_TOKENS), maxTokens - 1)
        return if (bounded >= MIN_BUDGET_TOKENS) bounded else null
    }
}

/**
 * [deep-audit-1045 A-04] HTTP status for an Anthropic mid-stream `error` event,
 * derived from the event's `error.type`.
 *
 * Why this exists: the stream branch used to send everything except
 * `overloaded_error` as 400. Anthropic's Messages protocol reports a rate limit
 * as `type: "rate_limit_error"`, and 400 lands in `mapHttpError`'s fallthrough
 * (ProviderError — NOT retryable), while the same condition reported over HTTP
 * as 429 lands in RateLimited (retryable with backoff). The mid-stream form
 * therefore turned a retryable upstream condition into a hard failure.
 *
 * The table mirrors Anthropic's documented error types:
 *  - `overloaded_error`  → 529 (kept verbatim: 529 is in `mapHttpError`'s
 *    transient set, so it stays a retryable TransientError);
 *  - `api_error`         → 500 (also transient);
 *  - `rate_limit_error`  → 429 (RateLimited);
 *  - `authentication_error` → 401, `permission_error` → 403 (both
 *    InvalidApiKey in `mapHttpError`);
 *  - `not_found_error`   → 404, `request_too_large` → 413;
 *  - `invalid_request_error` → 400;
 *  - anything else (including a blank type) → 400, i.e. the previous
 *    behaviour for unknown types.
 *
 * Pure + top-level so the mapping is directly unit-testable
 * (AnthropicStreamErrorStatusTest) instead of being buried in the SSE loop.
 */
internal fun anthropicStreamErrorStatus(errType: String?): Int = when (errType) {
    "overloaded_error" -> 529
    "api_error" -> 500
    "rate_limit_error" -> 429
    "authentication_error" -> 401
    "permission_error" -> 403
    "not_found_error" -> 404
    "request_too_large" -> 413
    "invalid_request_error" -> 400
    else -> 400
}

/**
 * [FIX-FW-NONSTREAM C1] Verdict for a NON-STREAMING Messages body that arrived
 * with a 2xx status.
 *
 * ## The defect it closes
 * [parseResponse] reads `content[].text` and nothing else, so two shapes reached
 * the callers as `LLMResponse("", null)` — an empty answer reported as a clean
 * success, persisted as an assistant turn and never retried:
 *  • `200 {"type":"error","error":{"type":"overloaded_error",…}}` — the error
 *    object arrives in-band (relays do this, and the streaming arm already maps
 *    it: see the `"error" ->` SSE branch + [anthropicStreamErrorStatus]);
 *  • a body with no `content` array and no `stop_reason` — relay truncation,
 *    `{}`, or a proxy page that still happened to parse as JSON.
 *
 * ## Why "no message" THROWS instead of returning `stopReason = "error"`
 * Mirrors [geminiGenerateContentVerdict]: nothing in the app gives an "error"
 * stop reason any meaning (the one literal anyone compares against is the
 * output-ceiling family — see TruncatedToolCallPolicy), and the text stays
 * empty, so an "error" response would still be persisted as an assistant answer
 * that says nothing. Throwing is the one classification path the callers already
 * handle (typed [LLMError] → error card + retry), and it is where the streaming
 * arm lands too (`mapHttpError` on an inline error frame,
 * `failOnSilentEmptyCompletion` on a fully empty stream).
 *
 * A body that DOES carry content is left alone even when every block is
 * non-text: a pure `tool_use` turn, and a thinking-only turn, are legitimately
 * empty-text — what they mean downstream is the caller's business.
 */
internal sealed class AnthropicNonStreamVerdict {
    /** A message body is present: parse it exactly as this arm always has. */
    data object Ok : AnthropicNonStreamVerdict()

    /** The body carries an error object; [status] is its HTTP class. */
    data class HttpError(val status: Int) : AnthropicNonStreamVerdict()

    /** No message at all — no `content`, no `stop_reason`. */
    data class EmptyMessage(val errorType: String?, val detail: String?) : AnthropicNonStreamVerdict() {
        fun describe(): String = buildString {
            append("Anthropic returned no message content")
            if (!errorType.isNullOrEmpty()) append(" (type: $errorType)")
            if (!detail.isNullOrEmpty()) append(": ${detail.take(500)}")
            append(" — refusing to report an empty answer as a completed turn")
        }
    }
}

internal fun anthropicNonStreamVerdict(json: JSONObject): AnthropicNonStreamVerdict {
    // `error` may be an object (the protocol shape) or a bare string (relay
    // shorthand). A JSON null means the same thing as an absent key.
    when (val raw = json.opt("error")) {
        null, JSONObject.NULL -> Unit
        is JSONObject -> return AnthropicNonStreamVerdict.HttpError(anthropicNonStreamErrorStatus(raw))
        else -> return AnthropicNonStreamVerdict.EmptyMessage(errorType = null, detail = raw.toString())
    }
    val content = json.optJSONArray("content")
    if (content == null || content.length() == 0) {
        // A declared stop_reason means the server did finish a message — an
        // empty content array there is unusual but not this verdict's call.
        if (json.safeOptString("stop_reason", "").isNotBlank()) return AnthropicNonStreamVerdict.Ok
        return AnthropicNonStreamVerdict.EmptyMessage(
            errorType = json.safeOptString("type", "").ifEmpty { null },
            detail = json.safeOptString("message", "").ifEmpty { null },
        )
    }
    return AnthropicNonStreamVerdict.Ok
}

/**
 * [FIX-FW-NONSTREAM C1] HTTP class of a non-streaming Anthropic `error` object:
 * a numeric `code` when a relay supplies one, otherwise the documented `type`
 * table the streaming arm already uses — one classification for both paths.
 */
internal fun anthropicNonStreamErrorStatus(err: JSONObject): Int {
    val code = err.optInt("code", 0)
    if (code in 400..599) return code
    return anthropicStreamErrorStatus(err.safeOptString("type", "").ifEmpty { null })
}
