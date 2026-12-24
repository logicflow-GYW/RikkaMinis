package com.rikkaminis.app.ui.chat

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.compose.foundation.lazy.LazyListState
import com.rikkaminis.app.agent.runtime.AgentRunEvent
import com.rikkaminis.app.agent.runtime.AgentRunPhase
import com.rikkaminis.app.agent.ToolLoopDetector
import com.rikkaminis.app.browser.BrowserTabPool
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.conversation.ContextCompactor
import com.rikkaminis.app.conversation.ContextGrowthTracker
import com.rikkaminis.app.conversation.compactAll
import com.rikkaminis.app.diagnostics.SessionIdAliases
import com.rikkaminis.app.guard.ToolLoopScope
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.data.FileMentionIndex
import com.rikkaminis.app.data.db.CompactMarkerEntity
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.normalizeModalities
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.LLMUsage
import com.rikkaminis.app.data.model.ModelEntry
import com.rikkaminis.app.data.model.ModelGroup
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.R
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.repository.MemoryRepository
import com.rikkaminis.app.data.repository.ProviderRepository
import com.rikkaminis.app.provider.ImageBudget
import com.rikkaminis.app.provider.LLMProvider
import com.rikkaminis.app.provider.ModelsDevApi
import com.rikkaminis.app.provider.ProviderFactory
import com.rikkaminis.app.provider.catalogMaxThinkingLevel
import com.rikkaminis.app.provider.effectiveMaxThinkingLevel
import com.rikkaminis.app.provider.thinking.EffortTierLearner
import com.rikkaminis.app.provider.thinking.ThinkingEffortLadder
import com.rikkaminis.app.sandbox.ExecutionCoordinator
import com.rikkaminis.app.sandbox.PRootKernel
import com.rikkaminis.app.tools.AgentTraceRecorder
import com.rikkaminis.app.tools.AgentTools
import com.rikkaminis.app.tools.ToolExecutionResult
import com.rikkaminis.app.tools.ToolFailureHook
import com.rikkaminis.app.offload.OffloadPermissionManager
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.service.SessionConcurrencyManager
import com.rikkaminis.app.util.Utf16Sanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// [T-android-split-chat] StreamingDelta / ChatMessage / QueuedPrompt /
// ToolBlockStatus / SlashCommand / AssistantBlock moved verbatim to ChatModels.kt.

/**
 * [fix/fold-paste-split-1114] Result of expanding a composer's folded pastes:
 * the full text for the model, plus where the pasted block starts in it.
 *
 * [pasteStart] uses the SAME coordinates as [text] (UTF-16 code units) and is
 * null whenever the boundary is not well defined — no paste, paste only, or a
 * legacy inline marker. Null means "fold the whole body", i.e. the pre-fix
 * rendering, so a missing offset degrades instead of hiding content.
 */
internal data class ExpandedPaste(
    val text: String,
    val pasteStart: Int?,
)

/** Synchronous admission result for a user prompt. */
internal enum class SendAdmission {
    REJECTED,
    STARTED,
    QUEUED,
}

class ChatViewModel(
    internal val sessionId: String,
    internal val chatRepository: ChatRepository,
    internal val providerRepository: ProviderRepository,
    internal val context: Context,
    val memoryRepository: MemoryRepository? = null,
    val skillRepository: com.rikkaminis.app.data.repository.SkillRepository? = null,
    val mcpRepository: com.rikkaminis.app.data.repository.MCPRepository? = null,
) : ViewModel() {

    companion object {
        internal const val TAG = "ChatViewModel"
        // [T-preflight-tool-title-nonblocking] Fields kept in each tool's
        // `required` list (so the schema keeps nudging the model to emit them —
        // tool_title drives the live pill header) but which must NOT block the
        // call when absent: they carry no execution semantics, so rejecting the
        // whole call over a missing one is pure downside. Preflight skips these
        // when checking for missing required fields. Mirrors iOS
        // AIChatViewModel.preflightNonBlockingFields.
        private val PREFLIGHT_NON_BLOCKING_FIELDS = setOf("tool_title")
        // [T-preflight-enum-and-type] Types published to the model as JSON
        // scalars. Every AgentToolParam in the codebase currently declares one of
        // these (string/integer/boolean). A future container parameter
        // (array/object) needs the structural check in
        // preflightValidateToolCallImpl extended — widening this set would let a
        // container slip through unexamined.
        private val PREFLIGHT_SCALAR_TYPES = setOf("string", "integer", "number", "boolean")

        /**
         * (tool name → field names) where an EMPTY STRING is a semantically
         * valid value and must not be treated as "missing".
         *
         * Distinct from [PREFLIGHT_NON_BLOCKING_FIELDS], which skips the
         * missing-field check entirely: these fields must still be PRESENT in
         * args — they are just allowed to hold "" as their content.
         *
         * The canonical case is `file_edit.new_string`, whose schema documents
         * "Use empty string to delete old_string". Blocking it broke a promised
         * deletion workflow and pushed the model into shell_execute + python
         * file-rewrite workarounds. Mirrors iOS
         * AIChatViewModel.preflightEmptyStringAllowedFields.
         * [T-preflight-empty-string-allowed]
         */
        /** T9: trace retention cap per session (oldest pruned first).
         *  Moved to ChatAgentTraceObserver.Companion — kept here as an alias
         *  because runAgentLoop's inline docs reference it. */
        const val MAX_TRACE_FILES_PER_SESSION =
            com.rikkaminis.app.ui.chat.ChatAgentTraceObserver.MAX_TRACE_FILES_PER_SESSION


        

        private val PREFLIGHT_EMPTY_STRING_ALLOWED_FIELDS: Map<String, Set<String>> = mapOf(
            "file_edit" to setOf("new_string"),
        )

        /** True when "" is a legal value for this exact (tool, field) pair. */
        internal fun preflightEmptyStringAllowed(tool: String, field: String): Boolean =
            PREFLIGHT_EMPTY_STRING_ALLOWED_FIELDS[tool]?.contains(field) == true

        /**
         * Reject tool calls that have empty args or are missing required fields
         * BEFORE [executeTool] runs. Returns null when the call is well-formed,
         * or a human-readable reason string when it should be blocked.
         *
         * Driven off the canonical [AgentToolDefinition.required] list so the
         * validator never drifts from the schema published to the model. For
         * string fields we additionally require non-blank content — the model
         * occasionally emits `{"path": ""}` which passes the "key exists" check
         * but is just as broken as a missing key.
         *
         * Also consumes the two schema facts that need no tool-specific context
         * and were previously published but never read: `enum` membership and
         * scalar-vs-container shape — see the [T-preflight-enum-and-type] block
         * below. Constraints that DO need tool context (integer range, regex,
         * cross-field rules) stay in each tool's own helper, as before.
         *
         * Mirror of iOS preflightValidateToolCall in AIChatViewModel.swift.
         *
         * Lives in the companion (and is `internal`) because it is PURE — it reads
         * only its parameters and companion constants — so unit tests can exercise
         * it without constructing a ChatViewModel and its dependency graph. Mirrors
         * the same `nonisolated static` move on iOS.
         */
        internal fun preflightValidateToolCallImpl(
            name: String,
            args: JSONObject,
            tools: List<AgentToolDefinition>,
        ): String? {
            // Unknown tool names go through to the existing `else` branch in
            // executeTool() which returns "Unknown tool: …". Preflight stays
            // silent so we don't double-fail.
            val toolDef = tools.firstOrNull { it.name == name } ?: return null
            // Required fields that actually gate execution (everything except the
            // non-blocking ones like tool_title — see PREFLIGHT_NON_BLOCKING_FIELDS).
            val enforced = toolDef.required.filter { it !in PREFLIGHT_NON_BLOCKING_FIELDS }
            // Empty args on a tool that requires anything → block. Gate on
            // `enforced` so a tool whose only required field is non-blocking isn't
            // rejected for empty args, and the message lists only real blockers.
            if (args.length() == 0 && enforced.isNotEmpty()) {
                return "Tool '$name' was called with empty arguments {} but requires: ${enforced.joinToString(", ")}."
            }
            val missing = mutableListOf<String>()
            for (field in enforced) {
                // Absent — or present as an explicit JSON null. org.json reports
                // has() == true for `{"x": null}` and opt() hands back
                // JSONObject.NULL, which is not a String, so a null previously
                // slipped through BOTH checks and reached the tool as a non-String
                // value. Both spellings are genuinely missing.
                if (!args.has(field) || args.isNull(field)) {
                    missing.add(field)
                    continue
                }
                val raw = args.opt(field)
                // Only the truly-empty literal "" is rejected — NOT whitespace.
                // The earlier `.trim().isEmpty()` over-rejected legitimate payloads,
                // most notably file_edit with `new_string: "\n"` (replace a block
                // with a newline) or `old_string: "  "` (match consecutive spaces).
                // Both are valid edits, neither is stream corruption.
                //
                // And even "" is legal for whitelisted (tool, field) pairs:
                // file_edit.new_string == "" is the documented "delete old_string"
                // form, not a missing value. [T-preflight-empty-string-allowed]
                if (raw is String && raw.isEmpty() &&
                    !preflightEmptyStringAllowed(name, field)
                ) {
                    missing.add(field)
                }
            }
            if (missing.isNotEmpty()) {
                return "Tool '$name' is missing required parameter(s): ${missing.joinToString(", ")}."
            }
            // [T-preflight-enum-and-type] The schema published to the model has
            // always carried `type` and `enum` (AgentToolParam.toJson), but this
            // validator only ever read `required` — so an off-schema payload
            // reached the tool and was resolved by whatever fallback that tool
            // happened to have. Two families are worth refusing here:
            //
            //  * Enum membership. memory_get's `scope` is the canonical case:
            //    only `scope == "all"` takes the all-logs branch
            //    (MemoryRepository), so "ALL" or "al" silently searched dailies
            //    only while the answer still looked complete.
            //  * A scalar parameter handed an object/array. ToolJsonRepair used
            //    to `toString()` those into JSON text; it now leaves them alone
            //    precisely so this check can refuse them (see Strategy 2 there).
            //
            // Deliberately NOT policed: integer/number/boolean spelling. org.json
            // reports Integer/Long/Double/BigDecimal by parse path, and the
            // coercion above exists to accept `30` for a string field.
            for ((field, param) in toolDef.parameters) {
                if (!args.has(field) || args.isNull(field)) continue
                val raw = args.opt(field)
                if (raw is JSONObject || raw is JSONArray) {
                    if (param.type in PREFLIGHT_SCALAR_TYPES) {
                        val shape = if (raw is JSONObject) "an object" else "an array"
                        return "Tool '$name' parameter '$field' expects ${param.type} but received $shape."
                    }
                    continue
                }
                val allowed = param.enumValues ?: continue
                if (raw is String && raw !in allowed) {
                    return "Tool '$name' parameter '$field' must be one of ${allowed.joinToString(", ")} but was '$raw'."
                }
            }
            return null
        }
        // [T-android-stream-flush-dualpath] Newline fast-path thresholds (iOS parity).
        internal const val NEWLINE_FLUSH_MIN_CHARS = 50
        internal const val NEWLINE_FLUSH_MAX_LEN = 5_000
        // [T-android-larky-longsession-followup] see uiMessages / hasOlderMessages.
        /** Tail window size used by [uiMessages] when a session exceeds it. */
        const val INITIAL_VISIBLE_MESSAGE_CAP: Int = 200
        /** Each "load older" tap grows the cap by this many messages. */
        const val VISIBLE_MESSAGE_CAP_STEP: Int = 100
        /**
         * Sessions with this many or fewer messages bypass the windowing
         * machinery entirely — the derived `uiMessages` returns the same
         * list reference as `messages`, so Compose sees identity-equal
         * snapshots and the existing flat/stream pipeline is untouched.
         */
        const val LONG_SESSION_THRESHOLD: Int = 300
        // T258: tool block statuses with no committed tool_result. retryLast()
        // drops blocks in any of these states because they would orphan the
        // assistant tool_use entry on retry (the API rejects unmatched
        // tool_use_ids). SUCCESS / FAILED / TIMEOUT / CANCELLED all have a
        // matching tool_result row already persisted and survive the retry.
        internal val IN_FLIGHT_TOOL_STATUSES = setOf(
            ToolBlockStatus.STREAMING,
            ToolBlockStatus.PENDING,
            ToolBlockStatus.RUNNING,
        )
        // T145 phase 1: dedicated tag so the streaming-state debug pipeline
        // can be filtered with `adb logcat -s Minis.ChatVMStream:D`.
        // Removed once the retry-state regression is rooted out.
        internal const val TAG_STREAM = "ChatVMStream"
        /**
         * Hard ceiling on agent loop iterations within a single user turn.
         * Backstop against runaway tool-call cycles that slip past
         * [ToolLoopDetector] (e.g. visited args/results vary just enough to
         * dodge the global circuit breaker). On reaching the limit the loop
         * finalizes as resumable — see runAgentLoop's tail and
         * [finalizeAtTurnLimit] — so the user gets an inline explanation +
         * Resume button rather than a silently stuck "thinking" indicator.
         * Mirrors iOS AIChatViewModel.maxAgentTurns.
         */
        internal const val MIN_MAX_TOKENS = 1024
        // [fix/voice-crash-observability] Generous cap on the persisted draft
        // string (see syncComposerDraft). Covers the vast majority of voice
        // dictations while bounding per-keystroke SharedPreferences serialization
        // cost during high-frequency IME bursts.
        private const val MAX_PERSISTED_DRAFT_CHARS = 5000
        /**
         * Hard ceiling on max_tokens we ever send to a provider, regardless
         * of what the model itself claims. Some models advertise 128K+
         * output windows that in practice produce wandering, low-signal
         * responses and burn through context budget; cap so a single turn
         * can't run away. Mirrors iOS AIChatViewModel.globalMaxTokensCeiling.
         * [T-android-global-max-tokens-128k] Raised 64K → 128K (iOS 8a401ab6):
         * 64K clipped newer large-output models AND the number-budget thinking
         * tiers whose budget is carved out of max_tokens (Anthropic legacy
         * high/xhigh/max, Qwen thinking_budget — DashScope clamps it strictly
         * below max_completion_tokens). Raising only lifts the upper bound —
         * the value is still clamped by the model's own maxOutputTokens and
         * the remaining context window in dynamicMaxTokens().
         */
        internal const val GLOBAL_MAX_TOKENS_CEILING = 128_000
        /**
         * Number of recent user-text turns kept verbatim as inference anchors when
         * compactAll runs. The summary stands in for everything older; the LLM
         * still sees the last N user-text turns + their assistant replies + tool
         * I/O so it can answer follow-ups that need verbatim detail rather than
         * the summary's distilled form. Mirrors iOS `compactKeepRecentUserTurns`.
         */
        internal const val COMPACT_KEEP_RECENT_USER_TURNS = 3

        // [fix/compact-quiet-first-1001] Compaction-summary latency caps.
        // Measured 2026-10-01 (error-snapshot-141020): the summary call on a
        // thinking model the relay cannot silence (GLM-5.3-Flash @ tierflow,
        // declaresNoEffortTiers=true → ThinkingLevel.OFF never reaches the
        // server) streamed reasoning-only for 71s — 3476 SSE events, 10486
        // reasoning chars, ZERO content chars — until the gateway reset the
        // stream. The compact chain then burned ~82s total per round (71s
        // doomed attempt + 11s fallback) and, with a fallback chain of 7
        // candidates, the halving retry loop could stall a chat for minutes.
        // Three caps, each with a measured basis:
        //  · per-candidate wall budget: 30s — ~4× the observed quiet-success
        //    latency (11s), stays below the ~70s gateway RST so the client
        //    cuts before the relay does;
        //  · fallback-chain length: a slow relay must not multiply by the
        //    whole group — 3 candidates × 30s ≈ 90s is already long for a
        //    background task a user cannot even see running;
        //  · whole-operation deadline: hard stop so compaction can fail
        //    (chat proceeds) instead of holding the send queue hostage.
        // ponytail: budgets are latency-floor observations from one incident
        // log set | 天花板: a genuinely slow-but-working relay member (legit
        // 35s summary) gets cut and demoted to last-resort | 升级触发: compact
        // failures reported on members that succeed within 30-60s → raise
        // COMPACT_SUMMARY_CANDIDATE_BUDGET_MS or make it adaptive.
        // ↑ 触发已命中（2026-10-22，见下方 [fix/compact-timeout-budget-1022] 常量）。
        internal const val COMPACT_SUMMARY_CANDIDATE_BUDGET_MS = 30_000L
        // [fix/compact-timeout-budget-1022] Material-size adaptive budget — the
        // upgrade trigger declared on the ponytail note above fired on
        // 2026-10-22: a long agent run has no new user turn to fold, so the
        // budget anchor hands the whole agent history to ONE summary call
        // (estTokens 110670 / 140490 in the range-composition line) and the
        // chain then TIMEOUT'd on every candidate at exactly 30000ms — 25
        // timeouts that day, 32 "Compact failed", 119 "folded nothing", and 8
        // runs ended on `finish=length ×3 empty output — giving up` because
        // nothing folded while the hard trim could not keep the context under
        // the window. Those candidates are NOT declared
        // [LLMModel.declaresNoEffortTiers] — a user-configured relay entry
        // never declares it — so they drew the 30s quiet floor while their own
        // success latencies that same day sat at 25.0s / 28.2s / 29.1s: a
        // working member cut by the wall. The material-size proxy separates
        // the two measured regimes cleanly (≤ ~700 est tokens → every small
        // fold succeeded in 6.8–25.1s; ≥ ~2 100 est tokens → all 25 failures),
        // so anything larger than this threshold takes the noisy 60s budget.
        // The 120s chain deadline still clamps every candidate, and
        // within-chain timeout de-duplication ([compactionCandidateKey]) keeps
        // a chain of same-route members from spending that deadline three
        // times over.
        internal const val COMPACT_SUMMARY_LARGE_MATERIAL_TOKENS = 1_000
        // [fix/compact-truncation-guard-1005] Noisy-member adaptation of the
        // per-candidate budget: a member that declares no effort tiers
        // (declaresNoEffortTiers == true → ThinkingLevel.OFF has no wire
        // form, the relay keeps thinking) can only deliver content after its
        // untellable reasoning finishes — for it the 30s wall is a
        // guaranteed loss (71s reasoning-only incident, error-snapshot-141020;
        // real-device compacts 10-04 21:12 and 10-05 07:24 both burned the
        // whole "TIMEOUT after 30001ms candidate=1/1 (active GLM-5.3-Flash)"
        // while the same model returned in ~7s during a quiet window). 60s
        // gives "think first, then write" a budget it can plausibly finish
        // within; the 120s chain deadline still clamps every candidate, so an
        // overrun just hands the remainder to the next one.
        internal const val COMPACT_SUMMARY_NOISY_CANDIDATE_BUDGET_MS = 60_000L
        internal const val COMPACT_SUMMARY_FALLBACK_LIMIT = 3
        internal const val COMPACT_SUMMARY_TOTAL_BUDGET_MS = 120_000L

        /// [T-context-limit-enforce] Minimum number of newest complete turns the
        /// hard-cap trim preserves. Smaller = more aggressive trimming (cheaper),
        /// larger = safer for the current task's context. Chosen to mirror the
        /// `COMPACT_KEEP_RECENT_USER_TURNS` philosophy (current task stays warm)
        /// while trimming much more greedily than compact's 3-turn lookback.
        /// Max per-tool-call retained `accumulated` JSON snapshots from
        /// `ToolInputDelta`. Drained on preflight failure for diagnosis.
        /** Auto-retry backoff schedule (seconds). Mirrors iOS retryDelays, scaled to task spec: 1s → 2s → 4s. */

        /**
         * Factory for use with `viewModel(factory = ...)`. Binds the ChatViewModel
         * to a NavBackStackEntry's ViewModelStore so the streaming job survives
         * configuration changes (rotation) and re-entering the chat screen while
         * the backstack entry is alive.
         */
        fun factory(
            sessionId: String,
            chatRepository: ChatRepository,
            providerRepository: ProviderRepository,
            appContext: Context,
            memoryRepository: MemoryRepository?,
            skillRepository: com.rikkaminis.app.data.repository.SkillRepository?,
            mcpRepository: com.rikkaminis.app.data.repository.MCPRepository? = null,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ChatViewModel(
                    sessionId = sessionId,
                    chatRepository = chatRepository,
                    providerRepository = providerRepository,
                    context = appContext,
                    memoryRepository = memoryRepository,
                    skillRepository = skillRepository,
                    mcpRepository = mcpRepository,
                ) as T
            }
        }
    }

    internal val mediaStore = com.rikkaminis.app.data.storage.MediaStore(context)

    internal val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    // [T-chat-sysinfo-coalesce] Pending coalesce window for appendSystemInfo.
    // Same-iconKind calls within SYSINFO_COALESCE_WINDOW_MS are merged into one
    // ChatMessage with accumulated toolBlocks; different iconKind flushes the
    // current window immediately.
    //
    // [FIX-G da1016-sysinfo-race] The window STATE (iconKind/firstId/payload/
    // blocks) lives in [SysInfoCoalescer] behind a single lock: two callers
    // reach it from different threads — the agent loop (sendMessage →
    // Dispatchers.IO) reaches appendSystemInfo through
    // ChatContextWindow.trimContextHistoryWindow, while the UI / slash-command /
    // compact paths (checkContextBeforeSend, /compact, revertCompact,
    // setProviderName) run on Main. The old loose fields had no mutual
    // exclusion: an IO append interleaved with a Main flush could lose a
    // notice, emit a ChatMessage whose id and toolBlocks came from different
    // windows, or crash the UI thread on a torn ArrayList.
    // Only the timer handle is kept here — it is written last-wins per thread
    // and every cancel precedes the cancelling thread's own re-assign, so the
    // handle can never end up dead while a window is pending.
    private val sysInfoCoalescer = SysInfoCoalescer<AssistantBlock>(idOf = { it.id })
    private var sysInfoFlushJob: Job? = null

    // ── Long-session window cap ────────────────────────────────────────
    //
    // [T-android-larky-longsession-followup] On sessions with hundreds of
    // ChatMessage entries (Larky's 612-row monster, totalChars ~1.9MB)
    // feeding the whole list into the LazyColumn pipeline caused cascading
    // main-thread cost: per-frame regex/matcher churn from streaming-side
    // detection, repeated AnnotatedString construction for re-anchored
    // items, and LRU thrash on the markdown caches. The list-virtualization
    // is fine on its own, but the streaming pipeline (combine + sample) and
    // the FlatChat flattening both walk the full list every tick.
    //
    // Strategy: keep `_messages` as the canonical full list (every legacy
    // caller — compact / fork / regenerate / agentHistory / send pipeline —
    // still sees the whole thing) and expose a derived `uiMessages` that
    // takes the TAIL N. ChatScreen consumes `uiMessages`; everything else
    // keeps reading `messages`. When the list is short (<= cap) the derived
    // value IS the source list (same reference), so this is zero-overhead
    // for normal sessions.
    //
    // Users scroll up through the windowed slice; when they reach the top
    // of the tail-window AND older messages exist, [loadOlderMessages]
    // bumps the cap by [WINDOW_STEP] and the derived flow re-emits with
    // the older slice included.
    //
    // Reset on session load (different sessionId) is wired in loadSession.

    internal val _visibleMessageCap = MutableStateFlow(INITIAL_VISIBLE_MESSAGE_CAP)
    /**
     * Current tail cap. Reflective via [uiMessages]; bump with
     * [loadOlderMessages] when the user scrolls past the windowed top.
     * Reset to [INITIAL_VISIBLE_MESSAGE_CAP] each time [loadSession]
     * (re)mounts a session — different sessions shouldn't inherit each
     * other's caps.
     */
    val visibleMessageCap: StateFlow<Int> = _visibleMessageCap.asStateFlow()

    /**
     * Tail-windowed view of [messages] for ChatScreen's LazyColumn. For
     * sessions with `count <= LONG_SESSION_THRESHOLD` or `count <= cap`
     * this returns the EXACT SAME list reference as `_messages.value` —
     * Compose / collectAsState gets identity-equal snapshots, no extra
     * allocation, no behavior change for normal sessions.
     */
    val uiMessages: StateFlow<List<ChatMessage>> =
        kotlinx.coroutines.flow.combine(_messages, _visibleMessageCap) { raw, cap ->
            // [T-bridge-message-ui-leak-android] Both UI readers share the
            // same bridge filter and tail window, including identity reuse.
            visibleChatMessages(raw, cap, LONG_SESSION_THRESHOLD)
        }.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.Eagerly,
            emptyList(),
        )

    private val chatRenderReader = ChatRenderReader()

    /** Main-thread render read: no asynchronous uiMessages payload can lag a drain. */
    internal fun currentChatRenderSnapshot(): ChatRenderSnapshot = chatRenderReader.read(
        _messages.value,
        _visibleMessageCap.value,
        LONG_SESSION_THRESHOLD,
        _streamingById.value,
        currentStreamEpoch(),
    )

    /**
     * Whether the current session has older messages above the window.
     * ChatScreen uses this to show / hide the "Load older messages" header
     * pill on the LazyColumn.
     */
    val hasOlderMessages: StateFlow<Boolean> =
        kotlinx.coroutines.flow.combine(_messages, _visibleMessageCap) { full, cap ->
            full.size > LONG_SESSION_THRESHOLD && full.size > cap
        }.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.Eagerly,
            false,
        )

    /**
     * Bump the visible cap by [VISIBLE_MESSAGE_CAP_STEP], saturating at
     * the total message count. Safe to call when there are no older
     * messages — it's a no-op (cap clamps to size). Called by the
     * LazyColumn's "load older" header when the user reaches the top of
     * the windowed slice.
     */
    fun loadOlderMessages() {
        val totalNow = _messages.value.size
        if (totalNow <= LONG_SESSION_THRESHOLD) return
        val next = (_visibleMessageCap.value + VISIBLE_MESSAGE_CAP_STEP).coerceAtMost(totalNow)
        if (next != _visibleMessageCap.value) {
            _visibleMessageCap.value = next
        }
    }

    /**
     * Streaming side-channel — see [StreamingDelta]. During a live agent
     * turn, [updateAssistantMessage] writes delta-bearing fields here
     * INSTEAD of mutating the messages list. This isolates per-token
     * updates from ChatScreen's top-level recompose scope (the 8980-line
     * mega-composable was being walked at full slot-table cost on every
     * token, costing ~94 ms per recompose). Top-level subscribers
     * (`messages.any/.associate/.isNotEmpty/.lastOrNull`) only see a new
     * list reference at turn *boundaries* — at start (message added) and
     * end (final content synced back).
     *
     * Renderers that need streaming content (AssistantText, Thinking,
     * tool pills, etc.) read this flow per-item inside their composable
     * scope so Compose's stable-skip restricts the recompose blast radius
     * to that one item.
     *
     * The map is keyed by the assistant message id; absent ⇒ no live
     * stream (turn either hasn't started or has already flushed).
     */
    internal val _streamingById = MutableStateFlow<Map<String, StreamingDelta>>(emptyMap())
    val streamingById: StateFlow<Map<String, StreamingDelta>> = _streamingById.asStateFlow()

    /**
     * 单调递增回合纪元：每开一个新回合 +1，旧回合晚到 delta 由渲染层按 epoch 忽略。
     *
     * [audit-0920] `@Volatile` is load-bearing, not decorative: 4 of the 7
     * bump sites run inside `viewModelScope.launch(Dispatchers.IO)`
     * (ChatModelRouting, ChatQueueInterruption, the send path and the resume
     * path in this file) while every read site is on Main
     * (`ChatScreen`'s `currentStreamEpoch()` for [mergeStreamingOverlay] and
     * the slash-token stats). Without it the Main thread can keep observing
     * the pre-bump value after a worker-thread turn has already started, and
     * `mergeStreamingOverlay`'s `delta.epoch != currentEpoch` gate then drops
     * the NEW turn's own deltas wholesale — the row never renders.
     * [streamingClaimEpoch] next to it carries the same annotation for the
     * same reason.
     */
    @Volatile internal var streamEpoch = 0L

    /**
     * [feat/hermes-tier1] Session-scoped system prompt freeze (Hermes prompt
     * cache invariant port: "Per-conversation prompt caching is sacred").
     *
     * buildSystemPrompt() re-reads disk every call (memory fragments, skills,
     * MCP disclosure, rollup). The pieces it assembles change between turns
     * — a memory write mid-session, a skill install, a daily-log rollup —
     * and every change mutates the request prefix AFTER the tools' cached
     * prefix, so provider prefix caches (OpenAI/DeepSeek automatic, Anthropic
     * cache_control) miss on EVERY turn that follows a fragment change.
     * Freezing the prompt for the lifetime of the session keeps the prefix
     * byte-stable, which is exactly what prefix caches key on.
     *
     * Invalidation anchors (all session-scoped, matching Hermes' deferred
     * invalidation default):
     *  - session switch (activeSessionId change) — new conversation, new prompt
     *  - retry/rerun/resume paths reuse the frozen prompt: the conversation
     *    is the same, and re-reading disk would put DIFFERENT prefixes on
     *    the same logical turn.
     *  - memory toggle, skill install etc. take effect next session
     *    (cache-aware deferred invalidation — same trade Hermes makes).
     */
    private var frozenSystemPrompt: String? = null
    private var frozenSystemPromptSessionId: String? = null

    /**
     * Return the system prompt for the current session, rebuilding only when
     * the session id changed (or the frozen value was cleared). All turn
     * entry points (send / retryLast / resume / rerun tail / queue drain /
     * resumeQueueAfterCancel) must go through this instead of calling
     * [buildSystemPrompt] directly.
     */
    internal fun systemPromptForSession(): String? {
        val sid = activeSessionId
        val cached = frozenSystemPrompt
        if (cached != null && frozenSystemPromptSessionId == sid) {
            return cached
        }
        val built = buildSystemPrompt()
        frozenSystemPrompt = built
        frozenSystemPromptSessionId = sid
        return built
    }

    /**
     * Drop the frozen prompt so the next [systemPromptForSession] rebuilds.
     * Called on explicit session lifecycle transitions (new session created
     * by ensureSession, loadSession switching conversations) — NOT on every
     * send, which is the whole point.
     */
    internal fun invalidateSystemPromptCache() {
        frozenSystemPrompt = null
        frozenSystemPromptSessionId = null
    }

    /**
     * [T-stale-finally-vs-new-claim] Snapshot of [streamEpoch] taken by the
     * task that most recently CLAIMED the streaming state. New-turn entry
     * points do `streamEpoch++` then `_isStreaming=true` synchronously, then
     * set this — so between the increment and this snapshot, an OLD task's
     * finally block must NOT flip `_isStreaming` back to false even if its
     * `streamJob === coroutineContext[Job]` guard somehow still matches (the
     * new task hasn't reassigned `streamJob` yet — that happens later, after
     * DB sync + system-prompt build).
     *
     * Old-task finally blocks capture their epoch at job-launch time and
     * compare: lower than [streamingClaimEpoch] ⇒ a newer turn has taken
     * over ⇒ leave `_isStreaming` alone. Compare against the claim epoch,
     * NOT against the raw increment: a stale finally racing BETWEEN the
     * increment and the claim snapshot would still see the old value there.
     */
    @Volatile internal var streamingClaimEpoch = -1L

    /**
     * [T-claim-token-vs-stale-finally] Identity token of the turn that most
     * recently CLAIMED the streaming state.
     *
     * Every entry point that starts a turn (send / retryFromMessage /
     * rerunFromToolBlock / retryLast / resume / resumeQueueAfterCancel /
     * switchModelAndRerun) mints a fresh token BEFORE flipping `_isStreaming`
     * to true. A stream job captures the token it was launched under and may
     * only clear `_isStreaming` while it still owns it.
     *
     * Why a token on top of [streamingClaimEpoch]: the epoch snapshot is
     * published a few statements AFTER `_isStreaming = true` (in `send`, after
     * the orphan-delta sweep; elsewhere after a log write), so a predecessor's
     * finally landing inside that window still reads the OLD claim epoch and
     * passes the epoch gate, then flips `_isStreaming` off under the brand-new
     * turn. Field-observed 2026-10-12 14:40:12 (session b4c466fd):
     * `send _isStreaming=false` at .815 landed after
     * `switchModel-entry _isStreaming=true` at .809; the switch's loop kept
     * running, a retry 2.5s later saw the false flag and started a SECOND loop
     * (tierflow_pro and GLM-5.3-Flash interleaving turns into one session for
     * ~11 minutes, two providers, one transcript).
     *
     * The token is a single atomic write that happens BEFORE the flag flips,
     * so both interleavings are safe: stale finally first => flag cleared and
     * then re-set by the new claim; new claim first => the stale finally sees
     * a token mismatch and leaves the flag alone.
     */
    @Volatile internal var streamingClaimToken: Any = Any()

    /**
     * 当前活跃回合的 epoch，供 ChatScreen 传入 [mergeStreamingOverlay] 做过滤。
     * 新回合入口递增后，旧回合的 trailing-flush / 残余 delta 因 epoch 不匹配被忽略，
     * 不再产生第二条"正在思考…"残留行。
     */
    fun currentStreamEpoch(): Long = streamEpoch

    /**
     * [T-android-stream-flush-dualpath] Per-message streaming-flush state for
     * the dual-path throttle in [updateAssistantMessage]. Keyed by messageId so
     * the throttle accumulator survives the high-frequency token calls (the
     * earlier per-fragment produceState version reset every fragment rebuild and
     * so never actually throttled — diagnostics showed every tick flushing).
     * Mirrors iOS AIChatViewModel+SSEStream's lastTextDeltaFlush/…Length.
     */
    internal class StreamFlushState {
        var lastFlushMs: Long = 0L
        var lastFlushedLen: Int = 0
        var trailingJob: Job? = null
        // [T-android-stream-flush-review] Freshest suppressed delta. Updated on
        // EVERY throttled tick so the trailing job publishes the latest content
        // (not the stale value captured when the job was first scheduled) — a
        // burst of sub-throttle deltas followed by a pause would otherwise leave
        // the side channel several deltas behind.
        var pendingContent: String? = null
        var pendingBlocks: List<AssistantBlock> = emptyList()
        var pendingAwaiting: Boolean = false
    }
    /**
     * [T-android-stream-flush-dualpath] Per-message streaming-flush state.
     *
     * [audit-0920] `ConcurrentHashMap`, not `HashMap`. Verified access split:
     *   - written by the streaming-flush path via `getOrPut` in
     *     `ChatPromptAndTools` (updateAssistantMessage, publishStreamingDelta,
     *     flushPendingStreamingOnResume);
     *   - pruned by [retainStreamFlushStates] — three of its four call sites
     *     sit on `Dispatchers.IO`: `ChatModelRouting`'s rollback launch,
     *     `rerunFromToolBlock`'s launch (the one that also rebuilds
     *     agentHistory) and `truncateBeforeEdit`, reached from the send path's
     *     IO launch. The fourth (`retryFromMessage`) runs on Main.
     * So a writer on Main and a pruner on IO can hold this map at once, and a plain `HashMap`
     * can corrupt its bucket table on a concurrent resize (lost entries /
     * spin). A torn read here surfaces as a message whose trailing flush was
     * dropped — a turn that never renders its final text. The
     * `StreamFlushState` VALUES stay confined to the flush coroutines, so the
     * container is the only shared structure that needed the swap.
     */
    internal val streamFlushStates = java.util.concurrent.ConcurrentHashMap<String, StreamFlushState>()

    /**
     * [T-android-stream-flush-review] Cancel a message's pending trailing flush
     * and drop its throttle accumulator. Call from EVERY stream-termination
     * path (natural end, cancel, turn-limit, retry-truncate, clearChat) so a
     * trailing coroutine — which runs on viewModelScope, NOT streamJob, and is
     * therefore NOT cancelled by streamJob.cancel() — can't fire after the
     * side channel was drained and re-revive a stale "thinking" overlay row.
     */
    internal fun clearStreamFlushState(id: String) {
        streamFlushStates.remove(id)?.trailingJob?.cancel()
    }
    internal fun clearAllStreamFlushStates() {
        streamFlushStates.values.forEach { it.trailingJob?.cancel() }
        streamFlushStates.clear()
    }
    /** Cancel + drop flush states for any message id NOT in [keptIds] (retry/truncate). */
    internal fun retainStreamFlushStates(keptIds: Set<String>) {
        val drop = streamFlushStates.keys.filter { it !in keptIds }
        for (id in drop) streamFlushStates.remove(id)?.trailingJob?.cancel()
    }

    /**
     * [fix/cancel-stale-publish] Message ids already reported as the target of
     * a dropped late publish — one warning per id keeps the diagnostic
     * reachable (the repo rule: never silently wrong) without letting a chatty
     * tool's queued publishes flood the log. Bounded: cleared when it exceeds
     * [STALE_PUBLISH_WARN_CAP], so a long session can't grow it unbounded.
     */
    private val stalePublishWarnedIds = mutableSetOf<String>()

    /**
     * [fix/cancel-stale-publish] Record that a late `isStreaming = true`
     * publish for [id] was dropped because the row was already finalized (see
     * [StaleStreamPublishPolicy]). Logs at most once per message id — the
     * dropped publishes arrive in bursts (one per streamed shell line), and
     * the count is not the signal, the fact is.
     */
    internal fun noteStaleStreamPublish(id: String) {
        if (stalePublishWarnedIds.size >= STALE_PUBLISH_WARN_CAP) stalePublishWarnedIds.clear()
        if (!stalePublishWarnedIds.add(id)) return
        AppLogger.warning(
            TAG_STREAM,
            "dropped late streaming publish for finalized message id=$id " +
                "(row isStreaming=false, no side-channel entry) — " +
                "interrupt/teardown raced the writer",
        )
    }

    // Dual-path flush thresholds — ported from iOS. Time tiers scale with total
    // length; the newline fast-path flushes immediately on a line break once
    // enough new chars have accumulated, gated to short docs so dense
    // box-drawing streams don't pin the flush rate to the per-token cadence.
    internal val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    /**
     * [dv25-B08 / deep-audit-1045 B-08] The composer's pending 150 ms IME burst
     * snapshot, published by `ChatInputArea` (the only place that can see the
     * field's live `TextFieldValue`).
     *
     * `_inputText` is committed per keystroke for ordinary typing but a large
     * burst (voice dictation / pinyin, see `shouldDebounceImeBurst`) is buffered
     * locally and flushed 150 ms later. Anything that must act on "what the user
     * has typed" outside the composer — today only `promoteDraftIfNeeded` — would
     * otherwise read the PRE-burst string and silently drop the tail. The field
     * publishes the snapshot here while it is pending and nulls it the moment the
     * field commits past it, so this value is always the newest one and never
     * outlives its own flush (the `fix/ttfb-thinktag-composer` lesson).
     */
    internal val _pendingComposerText = MutableStateFlow<String?>(null)

    /** [dv25-B08] See [_pendingComposerText]. Null = the field and [_inputText] agree. */
    fun publishPendingComposerText(text: String?) {
        if (_pendingComposerText.value != text) _pendingComposerText.value = text
    }

    /**
     * [dv25-B08 / deep-audit-1045 B-08] Session ownership bit for a draft
     * promotion in flight.
     *
     * `promoteDraftIfNeeded` inserts the session row (`ensureSession`) and writes
     * the first message several suspends later. In that window the row exists but
     * has `messageCount == 0`, which is exactly what `cleanupIfEmptyOnExit` (fired
     * from `ChatScreen`'s onDispose when the user taps the top-bar New Chat) reads
     * before deleting the row and releasing this ViewModel — cancelling the
     * promotion coroutine after the composer copy was already dropped.
     *
     * `@Volatile`: written on the main thread by the promotion, read by
     * `cleanupIfEmptyOnExit` from wherever the caller happens to run it. The bit
     * is the guard; it is not a time window, so it needs no timer and no grace
     * period.
     */
    @Volatile
    internal var promoteInFlight: Boolean = false

    // [T-context-exhausted-dialog] iOS-parity prompt for send-at-capacity. When
    // the context reaches EXHAUSTED the send is NOT silently dropped (Android
    // pre-fix behaviour) nor hard-blocked behind an inline message — instead
    // the pending message is stashed and the user is asked what to do
    // (New Session / Clear Chat / Cancel), mirroring iOS AIChatView's
    // "Context Full" alert. Cancel restores the stashed text+attachments to
    // the input field.
    private val _showContextExhaustedDialog = MutableStateFlow(false)
    val showContextExhaustedDialog: StateFlow<Boolean> = _showContextExhaustedDialog.asStateFlow()
    private var pendingExhaustedText: String = ""
    private var pendingExhaustedHasAttachments = false

    /**
     * [T-android-slash-menu-align-ios-prepend] One-shot caret position the
     * composer should apply on the NEXT inputText emission, mirroring iOS
     * `pendingCaret`. Null means "no override — caret to end" (the existing
     * default). Set when the slash flow prepends "/ " (caret lands at 1, right
     * after the slash, so typing filters the menu) or inserts "/<skill> "
     * (caret after the prefix, before the preserved body). The composer reads
     * it once in its inputText LaunchedEffect and clears it via [consumePendingCaret].
     */
    internal val _pendingCaret = MutableStateFlow<Int?>(null)
    val pendingCaret: StateFlow<Int?> = _pendingCaret.asStateFlow()

    /** Read-and-clear the pending caret so it applies exactly once. */
    fun consumePendingCaret(): Int? {
        val c = _pendingCaret.value
        _pendingCaret.value = null
        return c
    }

    /**
     * Chat list scroll state. Hoisted onto the VM so it survives ChatScreen
     * recomposition / disposal triggered by forward navigation (file preview,
     * env-vars push, etc.). `rememberSaveable` was insufficient because the
     * surrounding composition is re-entered on pop and the SaveableStateHolder
     * scope doesn't always restore in time — keeping the LazyListState on the
     * session-scoped VM (kept alive by ChatViewModelStore) guarantees both the
     * firstVisibleItemIndex/offset and the layoutInfo cache survive intact, so
     * the LazyColumn paints its previous viewport on the first frame instead of
     * remeasuring from index 0 (white flash).
     */
    val listState: LazyListState = LazyListState(0, 0)

    /**
     * [fix/setinputtext-caret-intent] Replaces the composer text and, when the
     * caller knows where the caret must land, tags an explicit one-shot caret.
     *
     * [caretOverride] is authoritative: when non-null it is written to
     * [_pendingCaret] (wiping any stale value) so the consuming LaunchedEffect
     * positions the selection exactly there. Use it for EVERY external rewrite
     * that must control the cursor (mention insert, draft restore, slash
     * response). Omit it only when the caller is NOT touching the caret intent
     * at all (IME onValueChange pass-through) — then [_pendingCaret] stays
     * untouched and the editor preserves the user's current cursor via
     * lastTrueCaretEnd.
     */
    fun setInputText(value: String, caretOverride: Int? = null) {
        _inputText.value = value
        if (caretOverride != null) _pendingCaret.value = caretOverride
        syncComposerDraft(value)
    }

    /**
     * [composer-draft-v1] Mirror the composer text of a draft session
     * (__new__<id>) into [ComposerDraftStore] so it survives session switches
     * and process death. A draft has NO row in the sessions table (that was
     * the empty-session residue bug), so the store is its only durable copy.
     * Blanking the composer (manual clear or send) frees the draft slot.
     */
    private fun syncComposerDraft(value: String) {
        // Only the plain, still-unsent draft owns the persistent slot:
        //  - isDraft: real sessions keep the in-memory composer behavior.
        //  - realSessionId empty: after the first send this route is an alias
        //    of a real conversation. Re-claiming the slot here would make the
        //    next "New Chat" resolve back into the sent chat instead of a
        //    fresh draft.
        //  - no __grp__ suffix: group-bound drafts stay transient (v1 scope);
        //    letting them claim the slot would bind the next "New Chat" to
        //    that group.
        if (!isDraft || realSessionId.isNotEmpty() || sessionId.contains("__grp__")) return
        if (value.isBlank()) {
            com.rikkaminis.app.data.ComposerDraftStore.clearDraft(context, sessionId)
        } else {
            // [fix/voice-crash-observability] Cap the persisted draft length.
            // IME voice dictation drives onValueChange with high-frequency,
            // large text bursts; persisting the FULL draft on every burst means
            // re-serializing a multi-KB string into SharedPreferences on every
            // keystroke — pure memory/GC pressure on the main thread (the same
            // thread that is also reconciling the whole history list). Truncating
            // the persisted copy to a generous ceiling bounds that cost without
            // changing any user-visible behavior except recovering a (rare,
            // >MAX_PERSISTED_DRAFT_CHARS long) draft slightly shortened after
            // process death. The in-memory composer is untouched.
            val persisted = if (value.length > MAX_PERSISTED_DRAFT_CHARS) {
                value.substring(0, MAX_PERSISTED_DRAFT_CHARS)
            } else {
                value
            }
            com.rikkaminis.app.data.ComposerDraftStore.saveText(context, sessionId, persisted)
        }
    }

    /**
     * [feat/paste-fold-marker] Long pasted blocks folded out of the composer,
     * each represented there by a `[Pasted#N]` literal.
     *
     * Scoped to this ViewModel, so it is per-session by construction: the
     * store hands each session its own instance, and switching chats cannot
     * leak an id from one buffer into another's markers.
     *
     * MEMORY-ONLY, deliberately. Our composer text survives process death
     * ([ComposerDraftStore]); this buffer does not. That mismatch is handled
     * fail-closed in the composer ([unexpandedPasteMarkers] → sending disabled
     * + an inline notice) instead of by persisting the buffer: a persisted
     * buffer would be a new field across model / entity / snapshot /
     * serialization plus a reclamation policy for markers nothing references,
     * which is the four-way-sync surface this feature does not need.
     */
    private val _pastedTexts = MutableStateFlow<List<PastedText>>(emptyList())
    val pastedTexts: StateFlow<List<PastedText>> = _pastedTexts.asStateFlow()

    /**
     * Ids are allocated on demand from the smallest FREE value (see
     * [nextFreePasteId]): an id is free once no buffer row and no literal on
     * screen references it. Monotonic growth made "delete #1, paste again →
     * #2" read as the app counting the user's pastes — visible bookkeeping
     * with no benefit. The collision that made monotonic growth tempting (a
     * stale literal of a restored draft) is handled by [pasteMarkerIdsIn]:
     * literals still on screen count as used.
     */

    /**
     * [feat/paste-fold-marker] Markers that came back inside a RESTORED draft
     * and can never be expanded this session (the buffer died with the process).
     *
     * This is the provenance that makes the send guard fail-closed without
     * punishing a marker the user typed by hand: only literals recorded here
     * block a send. It is filled at the single restore point in [init] and
     * never grows afterwards, so ordinary typing — including a hand-typed
     * `[Pasted#99]`, which the design says must not fail a send — is untouched.
     *
     * The literal (not the id) is stored: once the user deletes the marker from
     * the composer the condition clears by itself, with no bookkeeping.
     */
    private var orphanPasteMarkers: Set<String> = emptySet()

    /**
     * [feat/paste-fold-marker] The orphan markers [text] still carries — what
     * the composer quotes in its notice. Empty for every ordinary composer.
     */
    fun blockingPasteMarkers(text: String): List<String> {
        val orphans = orphanPasteMarkers
        if (orphans.isEmpty() || text.isEmpty()) return emptyList()
        return orphans.filter { text.contains(it) }
    }

    /**
     * [feat/paste-fold-marker] True when [text] still carries a marker this
     * session cannot expand. Drives the composer's disabled-send state; the
     * expansion itself stays lenient (see [expandPastePlaceholders]) so
     * non-composer callers never have to care.
     */
    fun pasteSendBlockedBy(text: String): Boolean = blockingPasteMarkers(text).isNotEmpty()

    /**
     * [feat/paste-fold-marker] Record the unexpandable markers of a restored
     * draft so the composer can refuse to send them.
     *
     * Their ids are never handed out again: [stashPastedText] counts the
     * literals still on screen as used, so a fresh paste cannot take over a
     * restored `[Pasted#1]` and make that stale literal expand to the NEW
     * block's text — content the user never placed there.
     */
    private fun adoptRestoredDraftPasteMarkers(restored: String) {
        val orphans = unexpandedPasteMarkers(restored, _pastedTexts.value)
        if (orphans.isEmpty()) return
        orphanPasteMarkers = orphans.toSet()
        AppLogger.warning(
            TAG,
            "[Paste] restored draft carries ${orphans.size} unexpandable marker(s) " +
                "→ send disabled until deleted",
        )
    }

    /**
     * [feat/paste-fold-marker] Buffer [text] and, when the composer is to keep
     * a literal for it, return the marker to put in the field.
     *
     * Called from the composer's onValueChange via [foldLongPasteIfNeeded],
     * which runs BEFORE the IME-burst debounce — the fold has to happen while
     * the text is still short, or the 150 ms flush would write the raw block
     * back over the marker.
     *
     * @param inlineMarker `false` for a paste into an EMPTY field: no literal
     *   is written and null is returned, so the composer stays visually clean
     *   and the chip row is the only trace. `true` keeps the current
     *   `[Pasted#N]`-in-text contract for a paste into existing text.
     */
    fun stashPastedText(text: String, inlineMarker: Boolean): String? {
        val used = _pastedTexts.value.mapTo(mutableSetOf()) { it.id }
        // Literals still on screen stay reserved even when their row is gone
        // (a restored draft's orphan): reusing the id would expand the stale
        // literal to this new block.
        used += pasteMarkerIdsIn(_inputText.value)
        used += orphanPasteMarkers.mapNotNullTo(mutableSetOf()) { pasteMarkerId(it) }
        val entry = PastedText(
            id = nextFreePasteId(used),
            text = text,
            inlineMarker = inlineMarker,
        )
        _pastedTexts.value = _pastedTexts.value + entry
        AppLogger.info(
            TAG,
            "[Paste] stashed #${entry.id} (${text.length} chars, inline=$inlineMarker)",
        )
        return if (inlineMarker) entry.placeholder else null
    }

    /**
     * [feat/paste-fold-marker] Drop one buffered entry (the chip's delete
     * button). The caller removes the marker from the composer text in the SAME
     * edit — see ChatInputArea — so buffer and text never disagree.
     */
    fun removePastedText(id: Int) {
        _pastedTexts.value = _pastedTexts.value.filterNot { it.id == id }
    }

    /**
     * [fix/composer-paste-lifecycle] Drop every buffered paste (audit P1-C).
     *
     * Called from the composer's clear funnel. A detached entry has no literal
     * in the field, so nothing in the text or the UI can tell that it is stale
     * after a clear; left alone it is appended to the NEXT message. Inline
     * entries lose their marker with the text in the same edit, and an orphan
     * row keeps its id reserved forever — both go here.
     *
     * Attachments are deliberately NOT cleared here: every clear entrance today
     * keeps them (the send path clears them inside `sendMessage`), so changing
     * that would be a different behaviour change, not a lifecycle fix.
     */
    fun clearPastedText() {
        if (_pastedTexts.value.isEmpty() && orphanPasteMarkers.isEmpty()) return
        _pastedTexts.value = emptyList()
        orphanPasteMarkers = emptySet()
    }

    /**
     * [feat/paste-fold-marker] Expand every marker this session can resolve,
     * append every detached block after the body, then drop exactly the
     * entries that were consumed.
     *
     * Clearing eagerly (here) rather than at the dispatch point is safe because
     * every early return in [sendMessage] that keeps the user's text puts the
     * EXPANDED string back in the composer or in a stash — no path re-derives
     * from the raw composer text, so nothing is left pointing at a dead entry.
     * Orphan entries (buffer rows whose marker was deleted by hand) are left
     * alone: they are harmless, and their ids only come back once no literal
     * on screen references them ([pasteMarkerIdsIn] keeps that reservation).
     */
    internal fun expandPastedText(raw: String): String = expandPastedTextWithSplit(raw).text

    /**
     * [fix/fold-paste-split-1114] The send-time expansion plus the offset where
     * the pasted block starts.
     *
     * The offset is what lets the bubble render "what the user typed" in full
     * and fold only the material — before this, the whole body collapsed into
     * one card and the user's own 48-char instruction vanished inside it.
     *
     * `pasteStart` is null in three cases, all of which fold as ONE body (the
     * pre-fix behaviour, i.e. graceful degradation rather than a lost half):
     *   - no paste in the composer at all;
     *   - the composer held ONLY the paste (nothing typed to keep outside);
     *   - a legacy INLINE entry (`[Pasted#N]`) expanded, which places its block
     *     at an arbitrary caret position — an offset there would be a guess.
     */
    internal fun expandPastedTextWithSplit(raw: String): ExpandedPaste {
        val buffer = _pastedTexts.value
        if (buffer.isEmpty()) return ExpandedPaste(raw, null)
        val (expanded, consumed) = if (raw.contains('#')) {
            expandPastePlaceholders(raw, buffer)
        } else {
            raw to emptySet()
        }
        // Detached blocks were pasted into an empty field: no literal exists for
        // them, so they ride after the typed body (see [appendUnlinkedPastes]).
        val detached = buffer.filter { !it.inlineMarker }
        val detachedIds = detached.mapTo(mutableSetOf()) { it.id }
        if (consumed.isEmpty() && detachedIds.isEmpty()) return ExpandedPaste(raw, null)
        val out = appendUnlinkedPastes(expanded, buffer)
        _pastedTexts.value = _pastedTexts.value.filterNot { it.id in consumed || it.id in detachedIds }
        AppLogger.info(
            TAG,
            "[Paste] expanded ${consumed.size} marker(s) + ${detachedIds.size} detached block(s) on send",
        )
        // Only the detached arm has a well-defined boundary: everything before
        // the first appended block is the typed body.
        val split = if (consumed.isEmpty() && expanded.isNotEmpty() && out.length > expanded.length) {
            // appendUnlinkedPastes joins with "\n\n"; the block starts after it.
            (expanded.length + 2).takeIf { it in 1 until out.length }
        } else {
            null
        }
        return ExpandedPaste(out, split)
    }

    /**
     * [T-selection-add-to-input] Append [snippet] to the chat composer
     * with a single trailing space:
     *   - composer empty → `"<snippet> "`
     *   - composer non-empty → `"<existing> <snippet> "`
     *
     * Whitespace between [existing] and [snippet] is normalized to a
     * single space so we never produce `"foo  bar "` when the user's
     * draft happens to end in a trailing space already.
     */
    fun appendToInputText(snippet: String) {
        val cleaned = snippet.trim()
        if (cleaned.isEmpty()) return
        // [dv24/B-05] The append target is the composer's LIVE text, not
        // [inputText] — that copy lags a dictation / paste burst by the 150 ms
        // IME debounce, so appending here pasted the snippet onto a stale
        // string and the burst's own flush then overwrote the result. The
        // composer resolves it (minimal `appendToInputText` semantics kept:
        // separator " ", trimmed tail, one trailing space).
        requestComposerCommand(
            ComposerCommand.AppendText(
                text = cleaned,
                separator = " ",
                trimExistingEnd = true,
                trailingSpace = true,
            ),
        )
    }

    internal val _isStreaming = MutableStateFlow(false)

    /**
     * [feat/provider-exec-concurrency] Queue position for the active stream,
     * as reported by the :modelservice worker (requests ahead of us waiting
     * for an execution slot). -1 = not queued / unknown (idle or running).
     * The UI reads this to render "queued behind N" on the typing indicator
     * instead of an indistinguishable silent wait.
     */
    private val _queueWaitingAhead = MutableStateFlow(-1)
    val queueWaitingAhead: StateFlow<Int> = _queueWaitingAhead.asStateFlow()

    /**
     * [fix/zero-chunk-cancel] When the in-flight request last went out to the
     * provider, or 0 when nothing is awaiting a response.
     *
     * Distinguishes "the model is thinking" from "the request is out and the
     * network has gone quiet" — the two states the user could not tell apart on
     * 2026-09-21, when a wedged proxy held a 255 KB request for 60 s while the
     * UI showed the same three dots throughout (they found out only by
     * switching proxies). TypingIndicator renders an elapsed-seconds counter
     * from this while it is non-zero.
     *
     * Set at dispatch and cleared on the first content chunk, so the counter
     * only ever describes a real network wait — never a finished message.
     */
    internal val _awaitingResponseSinceMs = MutableStateFlow(0L)
    val awaitingResponseSinceMs: StateFlow<Long> = _awaitingResponseSinceMs.asStateFlow()

    /**
     * [audit-0907 B2] Reset the queue-position state. Every streamJob entry
     * point's finally calls this (send / retryLast / resume /
     * runRerunStreamTail / resumeQueueAfterCancel) — the field itself stays
     * private so extension-file code can only reset, never set.
     */
    internal fun resetQueueWaitingAhead() {
        _queueWaitingAhead.value = -1
    }

    /**
     * [fix/zero-chunk-cancel] Mirror of [resetQueueWaitingAhead] for the
     * network-wait clock. Called from the same streamJob finally sites so the
     * counter cannot outlive the turn it describes.
     */
    internal fun resetAwaitingResponseSince() {
        _awaitingResponseSinceMs.value = 0L
    }

    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    /**
     * T261: tool detail sheet visibility, persistent across LazyColumn
     * recomposition / item disposal so a streaming tool's sheet doesn't
     * snap shut when its pill scrolls out of viewport. Stable key = tool
     * block id (server-assigned tool_use_id). Null = closed.
     *
     * Lifecycle: opened by [openToolDetail], closed by [closeToolDetail]
     * (user dismiss) or by ChatScreen's existence-guard LaunchedEffect when
     * the underlying block is gone (T258 retry-preserve drops in-flight
     * tools, session switch, etc.). Not persisted to disk — sheet is a
     * transient UI state.
     */
    internal val _selectedToolDetailId = MutableStateFlow<String?>(null)
    val selectedToolDetailId: StateFlow<String?> = _selectedToolDetailId.asStateFlow()

    // [T-android-split-chat] openToolDetail / closeToolDetail moved to ChatViewModelUiStateExt.kt.

    /**
     * True when the user cancelled mid-turn and the conversation can be
     * resumed by re-prompting the model to pick up where it left off.
     * Mirrors iOS AIChatViewModel.canResume. Cleared by [resume], by the
     * next real [sendMessage], or on error.
     */
    internal val _canResume = MutableStateFlow(false)
    val canResume: StateFlow<Boolean> = _canResume.asStateFlow()

    // ── [gpt62-chat-state S2] live bubble → persisted row identity ──────────
    /**
     * The DB row ids each LIVE assistant bubble actually stands for.
     *
     * A bubble restored from disk carries its rows in [ChatMessage.sourceDbIds]
     * because the transcript rebuild filled them in. A bubble the RUNNING turn
     * created carries nothing: its id is a runtime `assistant_<millis>` that
     * exists in no table, and its rows are minted later by the agent loop under
     * the deterministic `TranscriptCommit.rowIdFor` names. Deleting a turn in
     * that window therefore matched nothing for the assistant bubble and left
     * the answer on screen over a transcript that no longer had it (AS-01) —
     * and the same empty identity made the tail look untouched, so Resume /
     * fallback / error survived a delete that had in fact removed the tail.
     *
     * This is the missing half of that mapping, filled by
     * [persistAssistantTurn] as each row lands. Not derived from the bubble id
     * (that would be guessing): it is the id the insert actually returned.
     */
    private val liveRowIdsByBubble =
        java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /**
     * The bubble the current turn is writing rows into — set when the turn's
     * placeholder is appended, replaced when the next turn's is. One session
     * runs one agent loop at a time (the streaming claim guarantees it), so
     * "the bubble I created for this run" is unambiguous and needs no
     * per-call plumbing through [AgentLoopHost].
     */
    @Volatile internal var persistingBubbleId: String? = null

    internal fun liveRowIdsSnapshot(): Map<String, List<String>> = liveRowIdsByBubble.toMap()

    /** Record that [rowId] was persisted for [bubbleId]. Idempotent. */
    internal fun recordLiveRow(bubbleId: String?, rowId: String?) {
        if (bubbleId.isNullOrEmpty() || rowId.isNullOrEmpty()) return
        liveRowIdsByBubble.compute(bubbleId) { _, prev ->
            if (prev != null && rowId in prev) prev else prev.orEmpty() + rowId
        }
    }

    /**
     * Drop the live identity of a bubble whose rows are gone (or whose session
     * was reloaded from disk, where `sourceDbIds` takes over).
     */
    internal fun forgetLiveRows(bubbleIds: Collection<String>) {
        for (id in bubbleIds) liveRowIdsByBubble.remove(id)
    }
    // Arm-only explicit continuation for a fully exhausted group fallback.
    // Separate from `_canResume` on purpose — see [FallbackContinueState].
    internal val _fallbackContinue = MutableStateFlow(FallbackContinueState())
    internal val fallbackContinue: StateFlow<FallbackContinueState> = _fallbackContinue.asStateFlow()

    /**
     * T187: id of a user message currently being re-edited via the
     * long-press → Edit context menu. While non-null, the composer
     * shows an "Exit Edit Mode" pill, and the next sendMessage()
     * call truncates the conversation from this message (inclusive)
     * before persisting the new content as a fresh user turn.
     * Mirrors iOS AIChatViewModel.editingMessageIndex.
     */
    // [sweep-p1] flipped private->internal: removeAttachment/clearAttachments
    // (ChatViewModelUiStateExt.kt) must sync the edit snapshot while editing,
    // same visibility convention as the other backing state fields.
    internal val _editingMessageId = MutableStateFlow<String?>(null)
    val editingMessageId: StateFlow<String?> = _editingMessageId.asStateFlow()
    // [T-edit-resend-attachment-loss-1008] Pre-edit composer attachment
    // staging, snapshotted when edit mode starts and restored by
    // cancelEdit(). A successful send consumes the snapshot together with
    // the edited turn (the send path clears _attachments itself).
    internal val _preEditAttachments = MutableStateFlow<List<InputAttachment>?>(null)

    /**
     * [incr1116-B F-05] The paste chips the composer held when edit mode
     * started, for the same snapshot-once / restore-on-cancel contract as
     * [_preEditAttachments].
     *
     * Re-folding an edited message's paste appends a chip
     * ([stashPastedText]), and nothing ever took it back: edit A → cancel →
     * edit B left chip #1 behind, and the next send appended BOTH blocks —
     * the same 15K pasted twice. The snapshot is what makes cancel and
     * re-entry idempotent; a successful send clears it with the attachment
     * snapshot.
     */
    internal val _preEditPastes = MutableStateFlow<List<PastedText>?>(null)

    internal val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    internal val _modelName = MutableStateFlow("")
    val modelName: StateFlow<String> = _modelName.asStateFlow()

    /** T201: gate the init-time `config.collect` re-resolver so the StateFlow's
     *  replay cache can't beat [loadSession] to setting `_modelName`. Without
     *  this, opening a session that previously fell back mid-run flashes the
     *  default model name for one frame before the persisted binding settles. */
    internal val _sessionLoaded = MutableStateFlow(false)

    /**
     * [fix/history-open-at-bottom-04] Public read-only "data is ready" signal.
     * Flipped to true in [loadSession]'s `finally` (covers every path: normal
     * completion, early `return@launch` for draft/missing session, and
     * exception). Exposed for the init-time config re-resolver gate (below)
     * and any future data-ready consumers. NOTE: the INITIAL_OPEN scroll no
     * longer keys off this — that scroll is owned by the flatten collector's
     * first non-empty flatItems publish, because this signal flips BEFORE the
     * async flatten chain actually builds the rows.
     */
    val sessionLoaded: StateFlow<Boolean> = _sessionLoaded.asStateFlow()

    internal val _sessionTitle = MutableStateFlow("New Chat")
    val sessionTitle: StateFlow<String> = _sessionTitle.asStateFlow()

    /** T-chat-title-pill: category drives the icon shown in the sticky title
     *  pill (mirrors SessionRow's categoryStyle lookup). Null on draft sessions
     *  and until LLM title-generation tags the session. */
    internal val _sessionCategory = MutableStateFlow<String?>(null)
    val sessionCategory: StateFlow<String?> = _sessionCategory.asStateFlow()

    internal val _attachments = MutableStateFlow<List<InputAttachment>>(emptyList())
    val attachments: StateFlow<List<InputAttachment>> = _attachments.asStateFlow()

    /**
     * One-shot composer-side image-budget events (T-imgsize). Emitted by
     * [prepareUserAttachments] when [ImageBudget.applyMessageBudget] either
     * re-encodes oversize local attachments or drops images that would push
     * the message over the cumulative cap. ChatScreen collects this flow
     * and surfaces a localized Snackbar — provider-boundary compression
     * (history images) does not emit here to keep history-replay silent.
     */
    internal val _imageBudgetEvent = MutableSharedFlow<ImageBudget.BudgetResult>(extraBufferCapacity = 4)
    val imageBudgetEvent: SharedFlow<ImageBudget.BudgetResult> = _imageBudgetEvent.asSharedFlow()

    /**
     * Request-level image-budget events (T-request-imgsize). Emitted by
     * [applyRequestImageBudget] when the cumulative history image payload
     * exceeds the request-level image budget (ImageBudget.requestMaxBytes())
     * and older images had to be
     * elided to text placeholders. Distinct from [imageBudgetEvent] so the
     * UI Snackbar can show a different message ("older images compacted")
     * and the two events don't race.
     */
    internal val _requestBudgetEvent = MutableSharedFlow<ImageBudget.RequestBudgetPlan>(extraBufferCapacity = 4)
    val requestBudgetEvent: SharedFlow<ImageBudget.RequestBudgetPlan> = _requestBudgetEvent.asSharedFlow()

    /**
     * [T-android-tool-autoscroll] Fire-and-forget edge events that ask the
     * ChatScreen to scroll the LazyColumn to the visual bottom (index 0 under
     * reverseLayout). Distinct from the streaming-auto-follow collector — that
     * pipeline needs growth ticks to advance its distinctUntilChanged tuple,
     * but agent-loop START events (sendMessage, resume / "Continue", retry)
     * produce only a brief thinking placeholder before any content streams.
     * Without an explicit edge signal, the placeholder + composer interaction
     * area sits behind the input bar until the model's first token arrives
     * and the regular auto-follow finally fires. Each ViewModel entry that
     * starts a fresh agent-loop turn emits to this flow.
     */
    internal val _forceScrollToBottom = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val forceScrollToBottom: SharedFlow<Unit> = _forceScrollToBottom.asSharedFlow()

    /**
     * [fix/dv23-b3] Composer intents. The composer's single writer is
     * `ChatInputArea`: it alone owns the live field state
     * (`inputFieldValue.text`) and the 150 ms IME-burst job. ChatScreen used to
     * reach into the composer directly for the slash-menu toggle/dismiss and
     * the clear-chat wipe, resolving them against [_inputText] — the value that
     * LAGS the field by the debounce window — so a fresh dictation/paste was
     * rolled back to a stale snapshot (and, when the computed text equalled the
     * current value, the write was dropped by the StateFlow anyway). Those
     * intents now travel here and are executed by the composer with its own
     * live text.
     *
     * Fire-and-forget by design: with no composer on screen there is nothing to
     * command, and replaying a queued intent after re-entry would wipe a draft
     * the user typed in the meantime (hence no replay / no buffering across
     * an absent collector).
     */
    internal val _composerCommand = MutableSharedFlow<ComposerCommand>(extraBufferCapacity = 16)
    val composerCommand: SharedFlow<ComposerCommand> = _composerCommand.asSharedFlow()

    /** Route a composer intent to the composer (see [_composerCommand]). */
    fun requestComposerCommand(command: ComposerCommand) {
        _composerCommand.tryEmit(command)
    }

    internal val _availableGroups = MutableStateFlow<List<ModelGroup>>(emptyList())
    val availableGroups: StateFlow<List<ModelGroup>> = _availableGroups.asStateFlow()

    internal val _selectedGroupId = MutableStateFlow<String?>(null)
    val selectedGroupId: StateFlow<String?> = _selectedGroupId.asStateFlow()

    internal val _selectedGroupName = MutableStateFlow("")
    val selectedGroupName: StateFlow<String> = _selectedGroupName.asStateFlow()

    internal val _providerName = MutableStateFlow("")
    val providerName: StateFlow<String> = _providerName.asStateFlow()

    /** Incremented when a model fallback occurs — UI observes this to flash the model capsule. */
    private val _fallbackTrigger = MutableStateFlow(0)
    val fallbackTrigger: StateFlow<Int> = _fallbackTrigger.asStateFlow()

    /**
     * [T-error-no-permanent-scars] One-shot event for the UI to show a
     * transient snackbar/toast when a model-group fallback switches models.
     * The event is consumed by ChatScreen's LaunchedEffect and displayed as a
     * temporary Snackbar (auto-dismisses after a few seconds). Unlike the info
     * block that used to be inserted into the message stream, this leaves no
     * permanent trace in the chat record.
     */
    private val _fallbackToastEvent = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val fallbackToastEvent: SharedFlow<String> = _fallbackToastEvent.asSharedFlow()

    /**
     * [T-recovery] Per-member runtime health (429 cooldown / circuit breaker /
     * dead) lives in GroupRouter now — this class used to own an
     * `entryId → cooldown-until` map here that was declared and cleared but
     * never written or read (dead scaffolding; the recovery dimension was
     * designed in 08-08, partially migrated into a DB column, then rolled
     * back). The real implementation: GroupRouter.recordResult demotes on
     * failure, selection/fallback skip unhealthy members, and recovery is
     * automatic when Cooling / OpenCircuit expire.
     */

    internal val _activeEntryId = MutableStateFlow<String?>(null)
    val activeEntryId: StateFlow<String?> = _activeEntryId.asStateFlow()

    /** Prompts enqueued while the agent loop is running. Drained after the loop finishes. */
    internal val _promptQueue = MutableStateFlow<List<QueuedPrompt>>(emptyList())
    val promptQueue: StateFlow<List<QueuedPrompt>> = _promptQueue.asStateFlow()

    /**
     * Input-token count reported by the most recent API call, used by
     * [ContextPolicy] as the "estimated tokens" gate before sending. Zero
     * means either we've never called the model or the provider didn't return
     * a usage payload — in which case we treat the turn as low-pressure.
     */
    internal val _lastTurnContextTokens = MutableStateFlow(0)
    val lastTurnContextTokens: StateFlow<Int> = _lastTurnContextTokens.asStateFlow()

    /**
     * [T-adaptive-compact-reserve] Per-turn context growth measured from
     * consecutive API usage readings, fed by the agent loop
     * ([AgentLoopHost.recordContextGrowth]). Sizes the reserve that shifts the
     * auto-compact trigger earlier — see [effectiveContextPolicy] and
     * [ContextGrowthTracker]. Empty (zero reserve) until the first measured
     * turn, so cold-start behaviour is unchanged.
     */
    internal val contextGrowthTracker = ContextGrowthTracker()

    /**
     * Latest compact summary for the current session, loaded from the DB on
     * [loadSession] and re-populated after [compactAll] finishes. When non-null,
     * [effectiveAgentHistory] prepends it as a `<context-summary>` user message
     * so the model sees a condensed recap of the turns we folded away while
     * keeping the full [agentHistory] on disk as an audit trail. Mirrors iOS
     * Phase-B compact semantics (summary synthesized at inference time, never
     * baked back into agentHistory).
     */
    internal val _compactSummary = MutableStateFlow<String?>(null)
    val compactSummary: StateFlow<String?> = _compactSummary.asStateFlow()

    /** True when a compact-summary LLM call is in flight (UI disables further sends). */
    internal val _isCompacting = MutableStateFlow(false)
    val isCompacting: StateFlow<Boolean> = _isCompacting.asStateFlow()

    /** Current auto-retry attempt number (0 = not retrying, 1..MAX = nth retry in flight). */
    private val _autoRetryAttempt = MutableStateFlow(0)
    val autoRetryAttempt: StateFlow<Int> = _autoRetryAttempt.asStateFlow()

    /** Seconds remaining in the current auto-retry countdown (0 = not counting down). */
    private val _autoRetryCountdown = MutableStateFlow(0)
    val autoRetryCountdown: StateFlow<Int> = _autoRetryCountdown.asStateFlow()

    // [render-churn-1] Second-scale tool progress (shell delay countdown),
    // keyed by tool block id. This is the tool-pill-only side channel —
    // intentionally separate from message content: per-second writes to
    // message content invalidate the WHOLE message item (1Hz re-compose +
    // re-layout of the full block — the 09-07 render-churn incident). The
    // pill subscribes via LocalToolProgressById inside the running branch,
    // so completed blocks never read this flow. Mirror of the retry
    // countdown pattern above (AgentLoopHost.setAutoRetryCountdown).
    private val _toolProgressById = MutableStateFlow<Map<String, String>>(emptyMap())
    val toolProgressById: StateFlow<Map<String, String>> = _toolProgressById.asStateFlow()

    /** Publish/clear a tool block's progress text. Empty text removes the entry. */
    internal fun publishToolProgress(toolId: String, text: String) {
        _toolProgressById.value = if (text.isEmpty()) {
            _toolProgressById.value - toolId
        } else {
            _toolProgressById.value + (toolId to text)
        }
    }

    // [render-churn-3] Chat-screen visibility (app foreground), driven by
    // ProcessLifecycleOwner ON_STOP/ON_RESUME in ChatScreen. When false,
    // UI-only state publication (streaming deltas) is suppressed — the
    // engine keeps persisting content, but nothing recomposes in the
    // background (the 09-07 incident ran the 1Hz ticker 3 minutes in
    // background = pure waste). ON_RESUME flushes the freshest suppressed
    // delta once. Defaults true (the screen is visible at creation).
    private val _uiVisible = MutableStateFlow(true)
    val uiVisible: StateFlow<Boolean> = _uiVisible.asStateFlow()

    /** [render-churn-3] Set screen visibility; a transition back to visible flushes suppressed deltas. */
    internal fun setUiVisible(visible: Boolean) {
        if (_uiVisible.value == visible) return
        _uiVisible.value = visible
        if (visible) flushPendingStreamingOnResume()
    }

    // [T-android-stale-streamjob-clears-isstreaming] @Volatile so cross-coroutine
    // reads (the orphaned previous streamJob's tail block running on a different
    // dispatcher) see the latest assignment. Without it, an old job's
    // `if (streamJob === thisJob)` guard could read a cached reference and
    // wrongly reset _isStreaming on the new live job — the exact race XIN hit
    // 2026-06-12 20:22:26 / 20:23:25 (cancel → resume → cancel → retry, where
    // the cancelled resume's finally fired ~2s after the new retry was already
    // streaming, hiding the Stop button while the new turn was live).
    @Volatile
    internal var streamJob: Job? = null
    // [fix/compact-cancel-on-stop-1002] The auto-compact coroutine's job.
    // compactAll() launches fire-and-forget on Dispatchers.IO; without a
    // stored reference nothing could cancel it — a stop press left the
    // summary call burning tokens in the background for up to ~2 min
    // (2026-10-01 14:43:48 stop → 14:45:56 "11 UI bubbles folded"). The
    // CancellationException path is safe by construction up to the commit
    // block: the compact pipeline rethrows it everywhere and nothing is
    // persisted before that block, so a cancelled summary call leaves no
    // marker and no folded bubbles.
    //
    // [§47 N-2] That claim stops exactly AT the commit block, not before it.
    // The block — insertCompactMarker (a suspend DB write) →
    // _compactSummary.value → _cachedLatestMarker → withContext(Dispatchers.
    // Main) — has no suspension point BETWEEN the two in-memory writes, but a
    // cancel can still land on the insert itself: either before the row
    // commits (marker absent = the "no trace" half) or after the row landed
    // while the coroutine never resumes. In that second window a cancelled
    // compact leaves LESS text than it folded — a DB marker row without its
    // in-memory mirror, which the next session load rebuilds from the row —
    // and it never writes twice; it does not leave "zero trace". No
    // ensureActive/isActive guard is added there on purpose: the writes in
    // that window are finalize-only (one marker insert + two in-memory
    // assignments; there is nothing for a guard to undo), while a guard on
    // the normal cancel path would throw CancellationException out of the one
    // block where the work is already done — a hard failure replacing a
    // harmless "UI catches up on reload".
    @Volatile
    internal var compactJob: Job? = null
    // [fix/compact-cancel-on-stop-1002] sendMessage's outer shell job. The
    // shell awaits the auto-compact BEFORE streamJob is assigned, so during
    // that window (up to AUTO_COMPACT_MAX_WAIT_MS = 120s) streamJob is
    // null/stale and a stop press reached nothing — the shell then went on
    // to persist and send the user's message anyway ("zombie send", seen in
    // the 2026-10-01 logs: stop at 14:43:48, "timed out waiting for compact;
    // sending without it" at 14:45:34). The agent-loop streamJob is a CHILD
    // of this job, so cancelling the shell also cancels the stream;
    // streamJob?.cancel() stays because retry/rerun/resume/queue-drain
    // launch streamJob directly from other scopes.
    @Volatile
    internal var sendShellJob: Job? = null
    /**
     * [fix/thinking-level-ceiling-1118] Bumped on every replacement of
     * [currentProvider]. `currentProvider` is a plain var, so nothing downstream
     * re-derived when the model behind it changed — and `currentModelMaxThinkingLevel`
     * reads the provider's host. The switch paths set `_activeEntryId` BEFORE the
     * provider (ChatModelRouting:202/205, ChatSessionLifecycle:1570/1571, …), and on
     * `Dispatchers.Main.immediate` the entry emission can recompute the level flow
     * synchronously, i.e. while the provider is still the OLD member. Adding the
     * provider's own generation to the flow's sources makes the second half of the
     * switch land deterministically instead of leaving the badge on the previous
     * member's ceiling for the rest of the session.
     */
    private val _providerGeneration = MutableStateFlow(0)

    internal var currentProvider: LLMProvider? = null
        set(value) {
            field = value
            _providerGeneration.value = _providerGeneration.value + 1
        }
    internal var currentModel: LLMModel? = null

    /** Structured agent history for the agent loop (contentParts-based). */
    internal val agentHistory = mutableListOf<LLMMessage>()

    /**
     * All agent tool definitions, recomputed on each read so the memory
     * toggle gate (see [_memoryEnabled]) takes effect immediately when
     * the user flips /memory mid-session without forcing a VM rebuild.
     * The cost is negligible — [AgentTools.makeAgentTools] just builds a
     * fixed list of definition objects, no I/O.
     */
    internal val agentTools: List<AgentToolDefinition>
        get() = AgentTools.makeAgentTools(
            memoryEnabled = _memoryEnabled.value,
            subagentEnabled = com.rikkaminis.app.data.SubagentPrefs.isEnabled(context),
        )

    /**
     * Per-session loop detector. Reset alongside [agentHistory] whenever the
     * conversation is rewound (edit/regenerate) so a stale tool-call window
     * can't bleed warnings into a fresh prompt.
     */
    internal val toolLoopDetector = ToolLoopDetector()

    /**
     * Programmatic tool-failure logger (T3, ported from OmniBot's
     * SelfImprovingSkillFailureHook). Side-channel only: records a structured
     * block into the session's `.learnings/ERRORS.md` when a tool fails,
     * deduplicated by (toolName + summary) within a 10-minute window. Never
     * touches the ToolExecutionResult returned to the LLM.
     */
    internal val toolFailureHook = ToolFailureHook(writeErrorBlock = { block -> appendToolFailureBlock(block) })

    /**
     * Pure-JVM group routing engine (model-group strategy redesign, Phase 1).
     * Owns the "which member to use / in which order to fall back" decisions
     * that previously lived inline in resolveProviderFromGroup and
     * buildFallbackProviders, plus per-member runtime health (wired in
     * Phase 2). Same pattern as ToolFailureHook: no Android deps, injectable
     * clock, unit-testable.
     */
    internal val groupRouter = com.rikkaminis.app.data.routing.GroupRouter()

    /**
     * [T-per-message-load-balance] One-shot entry override for the NEXT new
     * user turn. Set by [selectGroupEntry] when the user hand-picks a member
     * inside a loadBalance group — that pick serves the next turn (instead of
     * the rotation advancing past the current member), and is consumed exactly
     * once by [ChatViewModel.rotateForNewTurn] so rotation resumes from the
     * user's pick afterwards. Null when no override is pending. Never
     * persisted (rotation anchoring is already durable via the session
     * binding's lastEntryId).
     */
    internal var pendingEntryOverride: String? = null

    /**
     * T9: agent execution trace recorder + T7 observation state, extracted to
     * [ChatAgentTraceObserver] (FE-5 route C step 1). Side-channel only —
     * records one JSONL line per event into the session's
     * `workspace/.traces/agent-<ts>.jsonl` so a full agent run (turns → tool
     * calls → results → token usage) can be replayed / filtered / exported
     * afterwards. The trace NEVER alters the LLM result path; a write failure
     * is swallowed like the failure hook.
     *
     * The trace dir resolution runs through PRootKernel per session; the
     * reducer-rejection warnings go through AppLogger with the original
     * TAG_STREAM tag so logcat filtering is unchanged.
     */
    internal val traceObserver = ChatAgentTraceObserver(
        traceDirResolver = { sid ->
            PRootKernel.resolveSessionHostPath(sid, "/var/minis/workspace/.traces", context)
        },
        wallClockMs = System::currentTimeMillis,
        monotonicClockMs = System::nanoTime,
        warn = { tag, msg -> AppLogger.warning(tag, msg) },
    )

    /**
     * [FE-5 route C step 3] Adapter exposing exactly the surface
     * [AgentLoopEngine] needs (AgentLoopHost) over this ViewModel's private
     * members. Lives as an inner class so it can call the private
     * implementations without widening their visibility. Every method is a
     * one-line delegation — behavior identical to the pre-extraction inline
     * references.
     */
    private inner class LoopHostAdapter : AgentLoopHost {
        override val activeSessionId: String get() = this@ChatViewModel.activeSessionId
        override fun string(resId: Int, vararg args: Any): String = context.getString(resId, *args)
        override fun emitFallbackToast(text: String) { _fallbackToastEvent.tryEmit(text) }
        override fun updateSessionPreview(text: String) {
            viewModelScope.launch { chatRepository.updateSessionPreview(realSessionId.ifEmpty { sessionId }, text) }
        }
        override val agentHistory: MutableList<LLMMessage> get() = this@ChatViewModel.agentHistory
        override val agentTools: List<AgentToolDefinition> get() = this@ChatViewModel.agentTools
        override fun sanitizeAgentHistory() {
            val guarded = guardAnthropicReplayHistory(agentHistory)
            for (i in guarded.indices) agentHistory[i] = guarded[i]
            this@ChatViewModel.sanitizeAgentHistory()
        }
        override fun effectiveContextWindowTokens(): Int? = this@ChatViewModel.effectiveContextWindowTokens()
        override fun effectiveAgentHistory(): List<LLMMessage> =
            this@ChatViewModel.guardEffectiveAnthropicReplayHistory(this@ChatViewModel.effectiveAgentHistory())
        override fun applyRequestImageBudget(messages: List<LLMMessage>): List<LLMMessage> =
            this@ChatViewModel.applyRequestImageBudget(messages)
        override fun checkContextBeforeSend(): Boolean = this@ChatViewModel.checkContextBeforeSend()
        override fun isContextExhausted(): Boolean = this@ChatViewModel.isContextExhausted()
        override fun offloadContextIfNeeded(contextWindow: Int, lastContextTokens: Int, force: Boolean): Int? {
            val result = this@ChatViewModel.offloadContextIfNeeded(contextWindow, lastContextTokens, force)
            if (result != null) clearAnthropicReplays(agentHistory)
            return result
        }
        override fun trimContextHistoryWindow(contextWindow: Int, lastContextTokens: Int) {
            val before = agentHistory.toList()
            this@ChatViewModel.trimContextHistoryWindow(contextWindow, lastContextTokens)
            if (before.size != agentHistory.size || before.indices.any { before[it] !== agentHistory[it] }) {
                clearAnthropicReplays(agentHistory)
            }
        }
        override suspend fun maybeAutoCompactInLoop(contextWindow: Int, lastContextTokens: Int): Boolean {
            val compacted = this@ChatViewModel.maybeAutoCompactInLoop(contextWindow, lastContextTokens)
            if (compacted) clearAnthropicReplays(agentHistory)
            return compacted
        }
        override fun unavailableGroupMembers(): List<String> = this@ChatViewModel.unavailableGroupMembers()
        override suspend fun addAssistantPlaceholder(assistantId: String, thinkingLevel: ThinkingLevel?) {
            // [gpt62-chat-state S2] From here until the next turn's placeholder,
            // every assistant row this run persists belongs to THIS bubble. That
            // is what lets a delete issued before a reload match the running
            // turn's rows: the bubble id is a runtime `assistant_<millis>` with
            // no row of its own, so without this binding its identity was empty.
            persistingBubbleId = assistantId
            // [T-android-stream-flush-review] Restores the placeholder-bubble
            // append lost in the FE-5 route C extraction (be7d3a5). Mirrors the
            // pre-extraction runAgentLoop entry: empty assistant message with
            // isStreaming=true + isAwaitingModelResponse=true so the "Minis is
            // thinking" indicator shows during the initial request gap, and the
            // streaming side-channel has a canonical message id to overlay onto.
            withContext(Dispatchers.Main) {
                _messages.value = _messages.value + ChatMessage(
                    id = assistantId, role = "assistant", content = "", isStreaming = true,
                    isAwaitingModelResponse = true,
                    thinkingLevel = thinkingLevel,
                )
                // [fix/zero-chunk-cancel] Start the network-wait clock at
                // dispatch: from here until the first content chunk the only
                // thing that can happen is a network wait, which is exactly
                // what the elapsed counter is meant to describe.
                _awaitingResponseSinceMs.value = System.currentTimeMillis()
            }
        }
        override fun updateAssistantMessage(
            assistantId: String, text: String, isStreaming: Boolean,
            blocks: List<AssistantBlock>, isAwaitingModelResponse: Boolean,
        ) = this@ChatViewModel.updateAssistantMessage(assistantId, text, isStreaming, blocks, isAwaitingModelResponse)
        override fun buildTurnParts(
            allToolBlocks: List<AssistantBlock>, turnStartBlockIndex: Int,
            toolCallInputs: Map<String, String>,
        ): List<AgentContentPart> = this@ChatViewModel.buildTurnParts(allToolBlocks, turnStartBlockIndex, toolCallInputs)
        override fun buildAssistantPartsJson(
            parts: List<AgentContentPart>, toolBlockMeta: Map<String, AssistantBlock>,
        ): String = this@ChatViewModel.buildAssistantPartsJson(parts, toolBlockMeta)
        override suspend fun persistAssistantTurn(
            parts: List<AgentContentPart>, usage: LLMUsage?, reasoningContent: String?,
            toolBlockMeta: Map<String, AssistantBlock>, modelId: String?, entryId: String?,
            stableId: String?, anthropicReplay: com.rikkaminis.app.data.model.AnthropicReplay?,
        ): String? = this@ChatViewModel.persistAssistantTurn(
            parts, usage, reasoningContent, toolBlockMeta, modelId, entryId, stableId, anthropicReplay)
        override suspend fun updatePersistedAssistantTurn(
            dbId: String, parts: List<AgentContentPart>, toolBlockMeta: Map<String, AssistantBlock>,
            anthropicReplay: com.rikkaminis.app.data.model.AnthropicReplay?,
        ) = this@ChatViewModel.updatePersistedAssistantTurn(dbId, parts, toolBlockMeta, anthropicReplay)
        override suspend fun persistToolResultMessage(
            parts: List<AgentContentPart>,
            transcriptRedactions: Map<String, String>,
        ): String? = this@ChatViewModel.persistToolResultMessage(parts, transcriptRedactions)
        override suspend fun executeTool(
            name: String, argsJson: String, toolId: String,
            toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
        ): ToolExecutionResult = this@ChatViewModel.executeTool(name, argsJson, toolId, toolBlocks, assistantId, currentText)
        override fun preflightValidateToolCall(
            name: String, args: JSONObject, tools: List<AgentToolDefinition>,
        ): String? = this@ChatViewModel.preflightValidateToolCall(name, args, tools)
        override fun setInlineError(errorText: String, detail: String?) {
            this@ChatViewModel.setInlineError(errorText, detail)
        }
        override fun setTransientInlineError(errorText: String) =
            this@ChatViewModel.setTransientInlineError(errorText)
        override fun clearInlineError() = this@ChatViewModel.clearInlineError()
        override fun dynamicMaxTokens(provider: LLMProvider, lastContextTokens: Int): Int =
            this@ChatViewModel.dynamicMaxTokens(provider, lastContextTokens)
        override fun streamChatTurnOffloaded(
            provider: LLMProvider, messages: List<LLMMessage>, systemPrompt: String?,
            maxTokens: Int, temperature: Double?, imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>, thinkingLevel: ThinkingLevel,
            turnId: String?,
            transcriptCommit: com.rikkaminis.app.sandbox.offload.TranscriptCommitHandle?,
        ): Flow<LLMStreamChunk> = this@ChatViewModel.streamChatTurnOffloaded(
            provider, messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel,
            turnId, transcriptCommit)
        override fun generateSessionTitleIfNeeded() = this@ChatViewModel.generateSessionTitleIfNeeded()
        // [fix/rv1014-g1] Semantic auto-title trigger (shared criterion with
        // the title-already-set guard inside generateSessionTitleIfNeeded).
        override val sessionTitleNeedsGeneration: Boolean
            get() = sessionTitleNeedsGenerationOf(_sessionTitle.value)
        override suspend fun injectQueuedPromptsAsNewTurn(
            finishedAssistantId: String,
            finishedAccumulatedText: String,
            finishedAllToolBlocks: List<AssistantBlock>,
        ): InjectedTurn? = this@ChatViewModel.injectQueuedPromptsAsNewTurn(
            finishedAssistantId, finishedAccumulatedText, finishedAllToolBlocks)
        override suspend fun drainQueuedPrompts(): String? {
            // The engine-facing surface is argless; the VM implementation
            // takes (provider, systemPrompt, fallbackStrategy) — those are
            // the values the original loop captured at send/retry/resume
            // entry. Rebuild them here exactly the way those callers did.
            val provider = currentProvider ?: return null
            val systemPrompt = systemPromptForSession()
            val activeFallbackStrategy = run {
                val groupId = _selectedGroupId.value
                groupId?.let { providerRepository.config.value.modelGroups.find { g -> g.id == it }?.fallbackStrategy }
                    ?: com.rikkaminis.app.data.model.FallbackStrategy.default
            }
            return this@ChatViewModel.drainQueuedPrompts(provider, systemPrompt, activeFallbackStrategy)
        }
        override fun finalizeAtTurnLimit(assistantId: String, text: String, blocks: List<AssistantBlock>, maxTurnsThisRun: Int) =
            this@ChatViewModel.finalizeAtTurnLimit(assistantId, text, blocks, maxTurnsThisRun)
        override fun finalizeBudgetStop(assistantId: String, text: String, blocks: List<AssistantBlock>, reason: String, maxProviderAttemptsThisRun: Int, maxTurnsThisRun: Int) =
            this@ChatViewModel.finalizeBudgetStop(assistantId, text, blocks, reason, maxProviderAttemptsThisRun, maxTurnsThisRun)
        override fun onQueueStatus(waitingAhead: Int) {
            _queueWaitingAhead.value = waitingAhead
        }
        override val toolLoopDetector: ToolLoopDetector get() = this@ChatViewModel.toolLoopDetector
        override val groupRouter: com.rikkaminis.app.data.routing.GroupRouter get() = this@ChatViewModel.groupRouter
        override val thinkingLevel: ThinkingLevel get() = this@ChatViewModel.effectiveThinkingLevel
        override val isStreaming: Boolean get() = _isStreaming.value
        override val enhancedCacheEnabled: Boolean get() = _enhancedCacheEnabled.value
        override val autoRetryAttempt: Int get() = _autoRetryAttempt.value
        override val autoRetryCountdown: Int get() = _autoRetryCountdown.value
        override val activeEntryId: String? get() = _activeEntryId.value
        override val promptQueueDepth: Int get() = _promptQueue.value.size
        override val activeConfigModelEntries: List<com.rikkaminis.app.data.model.ModelEntry>
            get() = providerRepository.config.value.modelEntries.toList()
        override fun providerInstanceLabel(instanceId: String): String? =
            providerRepository.instance(instanceId)?.label
        override fun setAutoRetry(attempt: Int, countdownSec: Int) {
            _autoRetryAttempt.value = attempt
            _autoRetryCountdown.value = countdownSec
        }
        override fun setAutoRetryCountdown(countdownSec: Int) { _autoRetryCountdown.value = countdownSec }
        override fun resetAutoRetry() {
            _autoRetryAttempt.value = 0
            _autoRetryCountdown.value = 0
        }
        override fun noteModelNames(modelName: String, providerName: String?, entryId: String?) {
            _modelName.value = modelName
            if (providerName != null) _providerName.value = providerName
        }
        override fun setActiveEntryId(entryId: String) { _activeEntryId.value = entryId }
        override fun setCanResume(value: Boolean) { _canResume.value = value }
        override fun bumpFallbackTrigger() { _fallbackTrigger.value++ }
        override fun setLastTurnContextTokens(tokens: Int) { _lastTurnContextTokens.value = tokens }
        override fun recordContextGrowth(deltaTokens: Int) {
            contextGrowthTracker.sample(deltaTokens.toLong())
            AppLogger.info(
                TAG,
                "[ContextGrowth] +$deltaTokens tokens/turn → estimate=${contextGrowthTracker.perTurnEstimate} " +
                    "samples=${contextGrowthTracker.samples} reserve=${contextGrowthTracker.reserveTokens(effectiveContextWindowTokens() ?: 0)}",
            )
        }
        override fun setEnhancedCache(enabled: Boolean) { _enhancedCacheEnabled.value = enabled }
        override fun updateCurrentModel(model: com.rikkaminis.app.data.model.LLMModel) {
            currentModel = model
        }
        override fun setCurrentProvider(provider: LLMProvider) {
            this@ChatViewModel.currentProvider = provider
        }
        override fun setProviderName(label: String) { _providerName.value = label }
    }

    /** Host adapter for the agent-loop engine (see [LoopHostAdapter]). */
    private val loopHost: AgentLoopHost by lazy { LoopHostAdapter() }


    /**
     * Cached reference to the lazily-created [BrowserTabPool] so
     * [ensureSession] can re-point it at the real session id after a rename.
     * Read only through [browserTabPool]; the backing `by lazy` fills this in.
     */
    @Volatile
    internal var _browserTabPoolRef: BrowserTabPool? = null

    /**
     * [audit-0917] Unsubscribe handle for the safe-mode-cleared listener.
     * CrashFrequencyDetector holds listeners in a process-lifetime singleton,
     * so registering without keeping the returned unsubscribe lambda pinned the
     * whole ChatViewModel (and its repositories / browser pool) for the life of
     * the process — one leak per chat screen the user opened.
     */
    private var safeModeClearedUnsubscribe: (() -> Unit)? = null

    /** Browser tab pool for browser_use tool. Lazily created on first access. */
    val browserTabPool: BrowserTabPool by lazy {
        BrowserTabPool(context).also {
            it.setSession(activeSessionId)
            // Surface download start/finish/failure as system-info notices in
            // this chat. May fire from the pool's IO scope — hop to Main since
            // appendSystemInfo does a read-modify-write on _messages.
            it.onDownloadEvent = { text ->
                viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                    appendSystemInfo(text, "info")
                }
            }
            _browserTabPoolRef = it
        }
    }

    internal val _showBrowserSheet = MutableStateFlow(false)
    val showBrowserSheet: StateFlow<Boolean> = _showBrowserSheet.asStateFlow()

    // [T-android-split-chat] toggleBrowserSheet / dismissBrowserSheet /
    // openBrowserSheetForUrl moved to ChatViewModelUiStateExt.kt.

    internal val _showMemorySheet = MutableStateFlow(false)
    val showMemorySheet: StateFlow<Boolean> = _showMemorySheet.asStateFlow()

    /** Set true by the slash-command "/clear" handler so ChatScreen can mirror
     *  it into the local Compose state that drives the existing
     *  showClearChatDialog confirmation. ChatScreen calls
     *  [ackClearChatConfirmRequest] after observing to reset back to false. */
    internal val _clearChatConfirmRequested = MutableStateFlow(false)
    val clearChatConfirmRequested: StateFlow<Boolean> = _clearChatConfirmRequested.asStateFlow()

    fun ackClearChatConfirmRequest() {
        _clearChatConfirmRequested.value = false
    }

    internal val _memoryToolRecords = MutableStateFlow<List<MemoryToolRecord>>(emptyList())
    val memoryToolRecords: StateFlow<List<MemoryToolRecord>> = _memoryToolRecords.asStateFlow()

    /**
     * Revoke a previously recorded memory_write by removing its entry from
     * today's or yesterday's daily log on disk, and dropping the row from
     * [memoryToolRecords] so the SessionMemorySheet reflects the removal.
     *
     * Returns the repository result so the UI can show a success / not-found
     * / I/O error dialog. The original ChatMessage tool block stays in the
     * conversation history untouched — only the on-disk entry and the
     * op-log row are mutated.
     */
    fun revokeMemoryRecord(record: MemoryToolRecord): com.rikkaminis.app.data.repository.MemoryRepository.EntryMutationResult {
        val repo = memoryRepository
            ?: return com.rikkaminis.app.data.repository.MemoryRepository.EntryMutationResult.IOError("Memory not available")
        val written = record.writtenContent
            ?: return com.rikkaminis.app.data.repository.MemoryRepository.EntryMutationResult.NotFound
        val result = repo.revokeEntry(written)
        if (result is com.rikkaminis.app.data.repository.MemoryRepository.EntryMutationResult.Success) {
            _memoryToolRecords.value = _memoryToolRecords.value - record
        }
        return result
    }

    /**
     * T149: revoke every `memory_write` tool block embedded in the supplied
     * messages. Used when a retry path truncates the conversation — the
     * deleted assistant turns may have written entries to today's daily
     * memory log, and leaving them on disk after the conversation rewinds
     * means user-visible history is gone but the side effects remain.
     *
     * We match by the `content` field of the tool args against
     * [MemoryToolRecord.writtenContent] (which is what `revokeMemoryRecord`
     * keys on). If multiple records share the same content body — possible
     * if the agent wrote the same note twice — we revoke them in the
     * reverse insertion order so the most recent disk write is removed
     * first; the repository's revokeEntry only removes the first match
     * each call, so subsequent records may end up NotFound on disk but
     * still get pulled from the in-memory record list.
     */
    internal fun revokeMemoryWritesInDeletedMessages(deletedMessages: List<ChatMessage>) {
        if (memoryRepository == null) return
        val deletedContents = mutableListOf<String>()
        for (msg in deletedMessages) {
            for (block in msg.toolBlocks) {
                if (block.kind != "tool_use") continue
                if (block.toolName != "memory_write") continue
                val content = try {
                    JSONObject(block.toolArgs).optString("content", "")
                } catch (_: Exception) { "" }
                if (content.isNotBlank()) deletedContents.add(content)
            }
        }
        if (deletedContents.isEmpty()) return
        Log.i(TAG, "revokeMemoryWritesInDeletedMessages: ${deletedContents.size} write(s) to revoke")
        for (content in deletedContents.asReversed()) {
            // Find the latest matching record so revoke targets the most
            // recent disk entry first. Snapshot value because revoke mutates
            // the flow.
            val record = _memoryToolRecords.value.lastOrNull {
                it.isWrite && it.writtenContent == content
            } ?: continue
            val result = revokeMemoryRecord(record)
            Log.i(TAG, "  revoke result: ${result::class.simpleName}")
        }
    }

    /**
     * Replace the body of a previously recorded memory_write with
     * [newContent]. Mirrors iOS `MemoryWriteDetailView.replaceEntryInLog`.
     * On success, also updates the in-memory [MemoryToolRecord] so a
     * subsequent revoke or revisit sees the new body.
     */
    fun replaceMemoryRecord(
        record: MemoryToolRecord,
        newContent: String,
    ): com.rikkaminis.app.data.repository.MemoryRepository.EntryMutationResult {
        val repo = memoryRepository
            ?: return com.rikkaminis.app.data.repository.MemoryRepository.EntryMutationResult.IOError("Memory not available")
        val old = record.writtenContent
            ?: return com.rikkaminis.app.data.repository.MemoryRepository.EntryMutationResult.NotFound
        val result = repo.replaceEntryBody(old, newContent)
        if (result is com.rikkaminis.app.data.repository.MemoryRepository.EntryMutationResult.Success) {
            _memoryToolRecords.value = _memoryToolRecords.value.map {
                if (it === record) it.copy(
                    writtenContent = newContent,
                    preview = newContent.lines().firstOrNull { line -> line.isNotBlank() }?.take(100) ?: "",
                ) else it
            }
        }
        return result
    }

    // ── Slash commands (mirrors iOS AIChatViewModel) ────────────────────

    // [T-memory-global-toggle-settings-ui-android] Seed from the global
    // pref so a fresh draft VM honors the user's "memory off by default"
    // choice from Settings. For loaded sessions, `loadSession()` later
    // overwrites this with the per-session DB value, which takes
    // precedence — the global pref only applies to drafts.
    internal val _memoryEnabled =
        MutableStateFlow(com.rikkaminis.app.data.MemoryGlobalPrefs.isGlobalEnabled(context))
    val memoryEnabled: StateFlow<Boolean> = _memoryEnabled.asStateFlow()

    // [feat/thinking-global-remember] Seed from the cross-conversation
    // last-tuned level instead of hard OFF: the user's explicit picker choice
    // must survive cold start even when the launch preference opens a fresh
    // draft. Existing sessions overwrite this from the per-session DB row in
    // loadSession(); the raw default (OFF) only applies when the user never
    // explicitly tuned thinking anywhere.
    internal val _thinkingLevel =
        MutableStateFlow(com.rikkaminis.app.data.ThinkingGlobalPrefs.lastLevel(context) ?: ThinkingLevel.OFF)

    /**
     * [T-thinking-effective-level] True once the USER (not a group default) has
     * expressed a thinking-level opinion for this VM's session. Guards
     * [applyGroupSessionDefaults] from clobbering a manual choice when the user
     * re-selects a group — see the B3 note there.
     *
     * Seeded from the persisted override on session load: a value already in
     * the DB is treated as an explicit choice and is never overwritten by a
     * group default.
     *
     * ponytail: in-memory only, no new DB column | 天花板: a group default that
     * was itself persisted to the DB reads back as "user-set" on cold start, so
     * a later change to the group's default no longer reaches that session |
     * 升级触发: a user reports "I changed the group default but this old chat
     * didn't pick it up" — then add a `thinking_override_source` column
     * (user|group) via a Room migration and seed this flag from it.
     */
    internal var thinkingLevelUserSet: Boolean = false

    /**
     * [T-thinking-effective-level] The level the UI must DISPLAY — i.e. what
     * will actually go on the wire this turn, not what the user once picked.
     *
     * Reading the raw [_thinkingLevel] here was the root of a user-visible
     * split: a group rotation onto a non-reasoning member left the badge
     * claiming "High" while AgentLoopEngine sent OFF, the level sheet showed
     * no ticked row, and every tap was silently swallowed. All three now
     * derive from this one expression, so they cannot disagree.
     *
     * Recomputed on every read (cheap: a few StateFlow `.value` reads), which
     * is what makes it track group rotation / model switch without extra
     * invalidation plumbing.
     */
    val effectiveThinkingLevel: ThinkingLevel
        get() = com.rikkaminis.app.provider.effectiveThinkingLevel(
            requested = _thinkingLevel.value,
            supportsReasoning = currentModelSupportsReasoning,
            ceiling = currentModelMaxThinkingLevel,
        )

    /**
     * [T-thinking-effective-level] Observable form of [effectiveThinkingLevel]
     * for Compose. Re-emits whenever any input to the rule changes: the user's
     * choice, the active entry (group rotation / model switch), or the
     * repository config (a model's declared tiers edited in Settings).
     */
    val thinkingLevel: StateFlow<ThinkingLevel> = combine(
        _thinkingLevel,
        _activeEntryId,
        providerRepository.config,
        // [fix/thinking-level-ceiling-1118] 回合边界刷新：学到的上限是**另一个进程**
        // （worker 里的 provider）在请求失败后写进文件的，它不在上面三个源的任何
        // 一个里。缺了这条，一次 400 学到 High 之后，选择器（读 getter）已经变了，
        // 而这块缓存流仍停在旧值——导航栏上的档位标签继续写着 XHigh。
        // 流状态翻转恰好就是"这一轮结束了"的信号，读一次新文件即可。
        isStreaming,
        // 切换模型时 `_activeEntryId` 先动、`currentProvider` 后动（见该字段的注释）。
        // 少了这一路，第二次赋值不会触发任何重算，标签就停在**上一个成员**的实测上限上
        // ——表现的正是"一个模型降了，组里其他模型跟着降"。
        _providerGeneration,
    ) { _, _, _, _, _ -> effectiveThinkingLevel }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ThinkingLevel.OFF)

    /**
     * [T-thinking-effective-level] Observable form of the RAW stored choice —
     * what the user last picked, BEFORE the model's capability and ceiling are
     * folded in.
     *
     * The picker needs both this and [thinkingLevel], and they are NOT
     * interchangeable: [thinkingLevel] (effective) drives the capsule
     * highlight, this one drives the orange "your setting is capped here"
     * up-arrow. Wiring the cue to the effective value makes `isCappedBy`
     * trivially false — the cue vanishes with no error anywhere (it was
     * reachable in 15 of the 64 (ceiling, choice) combinations on main, and 0
     * on a build that fed it the effective flow). Each consumer must read its
     * own source.
     */
    val requestedThinkingLevel: StateFlow<ThinkingLevel> = _thinkingLevel.asStateFlow()

    /**
     * [T-android-enhanced-cache] Enhanced Cache (1-hour Anthropic cache TTL)
     * toggle. Per-VM memory state, NOT persisted — mirrors iOS
     * `AIChatViewModel.enhancedCacheEnabled`. When true, the active turn's
     * AnthropicProvider is stamped with `enhancedCache = true` just before the
     * request (see the streamMessage choke point).
     */
    internal val _enhancedCacheEnabled = MutableStateFlow(false)
    val enhancedCacheEnabled: StateFlow<Boolean> = _enhancedCacheEnabled.asStateFlow()

    /**
     * [T-android-enhanced-cache] Whether the Enhanced Cache menu item is shown.
     * Mirrors iOS `showEnhancedCacheToggle` (commit 57aaf122): only visible when
     * the current session's resolved provider instance is the *official*
     * Anthropic API (`providerType == anthropic` AND `customBaseURL` is
     * blank) — relays / other providers hide it because they don't honor the
     * 1-hour cache TTL. Recomputes whenever the active entry or provider config
     * changes so switching model/provider updates visibility instantly.
     */
    val showEnhancedCacheToggle: StateFlow<Boolean> =
        kotlinx.coroutines.flow.combine(
            _activeEntryId,
            providerRepository.config,
        ) { entryId, config ->
            val entry = entryId?.let { id -> config.modelEntries.find { it.id == id } }
            val instance = entry?.let { e -> config.instances.find { it.id == e.providerInstanceId } }
            instance != null &&
                instance.providerType == com.rikkaminis.app.data.model.ProviderType.anthropic &&
                instance.customBaseURL.isNullOrBlank()
        }.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.Eagerly,
            false,
        )

    /** [T-android-enhanced-cache] True once the user accepted the one-time warning. */
    fun isEnhancedCacheConfirmed(): Boolean =
        com.rikkaminis.app.data.EnhancedCachePrefs.isConfirmed(context)

    /**
     * [T-android-enhanced-cache] Enable Enhanced Cache after the confirmation
     * dialog was accepted (records the durable acknowledgement) and flips the
     * in-memory toggle on.
     */
    fun confirmAndEnableEnhancedCache() {
        com.rikkaminis.app.data.EnhancedCachePrefs.setConfirmed(context)
        _enhancedCacheEnabled.value = true
    }

    /**
     * [T-android-enhanced-cache] Toggle the switch when confirmation is not
     * required (turning it OFF, or turning it ON after the user already
     * acknowledged). The confirmation-gated first enable is handled in the UI.
     */
    fun setEnhancedCacheEnabled(enabled: Boolean) {
        _enhancedCacheEnabled.value = enabled
    }

    /**
     * [T-codex-fast-mode] Fast Mode toggle state. APP-LEVEL and persisted
     * (FastModePrefs / iOS UserDefaults "codexFastModeEnabled") — unlike
     * Enhanced Cache it survives across sessions and process restarts; every
     * chat reads the same flag. The provider reads FastModePrefs directly at
     * request-build time, so this flow only drives the menu row + nav badge.
     */
    // [dv25-B05 / deep-audit-1045 B-05] Single source: the process-level flow
    // owned by FastModePrefs. This used to be a VM-local MutableStateFlow seeded
    // ONCE at construction, so an already-cached conversation (ViewModels live in
    // ChatViewModelStore) kept rendering the flag as it was when that chat was
    // first opened: toggle Fast Mode in chat A, go back to chat B, and the menu
    // row / nav ⚡ badge still showed the old value while every request builder
    // (FastModePrefs.isEnabled(), read per request) already used the new one. The
    // screen and the wire disagreeing about the same flag is the defect; one flow
    // read by both removes the second copy rather than re-syncing it.
    val fastModeEnabled: StateFlow<Boolean> = com.rikkaminis.app.data.FastModePrefs.enabled

    fun setFastModeEnabled(enabled: Boolean) {
        // FastModePrefs publishes to that same flow — no local mirror to update.
        com.rikkaminis.app.data.FastModePrefs.setEnabled(context, enabled)
    }

    /**
     * [T-codex-fast-mode] Whether the Fast Mode menu row (and, when enabled,
     * the nav ⚡ badge) is shown. Mirrors iOS activeModelSupportsFastMode
     * (838ba929): the active model id contains "gpt" (case-insensitive —
     * matches the official fast catalog gpt-5.6-sol/terra/luna, gpt-5.5,
     * gpt-5.4) AND the request travels the Responses path — the instance has
     * useResponsesAPI on (any credential/base; Responses relays like sub2api
     * pass the tier through). Chat-completions providers stay excluded.
     * Recomputes on entry/config changes like the Enhanced Cache gate above.
     */
    val showFastModeToggle: StateFlow<Boolean> =
        kotlinx.coroutines.flow.combine(
            _activeEntryId,
            providerRepository.config,
        ) { entryId, config ->
            val entry = entryId?.let { id -> config.modelEntries.find { it.id == id } }
            val instance = entry?.let { e -> config.instances.find { it.id == e.providerInstanceId } }
            entry != null && instance != null &&
                entry.model.id.contains("gpt", ignoreCase = true) &&
                instance.useResponsesAPI
        }.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.Eagerly,
            false,
        )

    internal val _showSlashMenu = MutableStateFlow(false)
    val showSlashMenu: StateFlow<Boolean> = _showSlashMenu.asStateFlow()

    internal val _slashFilter = MutableStateFlow("")
    val slashFilter: StateFlow<String> = _slashFilter.asStateFlow()

    internal val _slashMenuSelectedIndex = MutableStateFlow(-1)
    val slashMenuSelectedIndex: StateFlow<Int> = _slashMenuSelectedIndex.asStateFlow()

    /**
     * [T-android-slash-menu-align-ios-prepend] The user's ORIGINAL composer
     * text, saved when the slash menu is opened via the "/" button over
     * existing content. Non-null ⇒ "over-content" mode; null ⇒ the menu was
     * opened by typing a leading "/" (the input itself is the slash query).
     *
     * Mirrors iOS `savedInputBeforeSlash`. On open we PREPEND "/ " to the
     * composer so it reads `/ <original>`; the user's subsequent typing edits
     * only the `/<filter>` token (see [updateSlashMenuState]), while
     * `<original>` is preserved here. Every exit path restores/uses this saved
     * original — never the live `/ <original>` string — so the injected "/ "
     * prefix is always stripped and the body text is never lost.
     *
     * This is the iOS-parity replacement for the earlier boolean marker. It
     * does NOT regress e48fe7a0 ("don't clear input"): the original body is
     * saved and faithfully restored on dismiss / prepended on skill select; it
     * is never discarded. The only behavioral change is that the body now sits
     * AFTER the slash token (iOS semantics) instead of being edited live.
     */
    internal var savedInputBeforeSlash: String? = null

    // ── @ file-mention picker (mirrors iOS AIChatViewModel mention*) ─────
    /**
     * Per-app singleton — scans /var/minis/{workspace,attachments,shared,
     * skills,memory}/<sessionId>/ on demand, ranks matches by basename
     * fuzzy score + scope priority. The composer hooks update*MentionMenu*
     * on every keystroke; the popup composes against [mentionEntries].
     */
    val fileMentionIndex: FileMentionIndex by lazy {
        // T219: provide the SAF-mounted external folders so `@<mountName>`
        // resolves to /var/minis/mounts/<name>/... in the chat composer.
        // PRootKernel holds the MountedFoldersStore reference (set at app
        // launch by MinisApp); reading via a closure means the index sees
        // an up-to-date snapshot on every rescan without a manual refresh.
        FileMentionIndex(
            // [fix/sweep1014-b8] Was File(filesDir, "minis-global") — Layer 1
            // scanned minis-global/workspace/<sid>, which never exists (the
            // per-session trees live under filesDir/minis-sessions/<sid>/),
            // so session-local files were 100% invisible to `@`. Pass the
            // filesDir root; FileMentionIndex resolves both layers from it.
            filesDir = context.applicationContext.filesDir,
            mountsProvider = {
                com.rikkaminis.app.sandbox.PRootKernel
                    .mountEntriesForIndex(context.applicationContext)
            },
        )
    }

    internal val _showMentionMenu = MutableStateFlow(false)
    val showMentionMenu: StateFlow<Boolean> = _showMentionMenu.asStateFlow()

    internal val _mentionFilter = MutableStateFlow("")
    val mentionFilter: StateFlow<String> = _mentionFilter.asStateFlow()

    /** Caret index of the active `@` in [inputText], or -1 when no token is open. */
    internal val _mentionAnchor = MutableStateFlow(-1)

    /** Live-filtered candidate list. Combines the index's [FileMentionIndex.entries]
     * with [mentionFilter] so matches refresh as the user types and as the
     * background scan emits more entries. Capped at 50 like iOS. */
    val mentionEntries: StateFlow<List<FileMentionIndex.Entry>> = combine(
        fileMentionIndex.entries,
        _mentionFilter,
    ) { _, filter -> fileMentionIndex.matches(filter, limit = 50) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val isMentionScanning: StateFlow<Boolean>
        get() = fileMentionIndex.isScanning

    /**
     * T-at-filepicker-keyboard: highlighted row in the @-mention picker. -1 when
     * the menu is closed or the filtered list is empty. Mirrors iOS
     * `mentionSelectedIndex` so a hardware-keyboard user can Up/Down through
     * candidates and hit Return to commit the highlighted entry. Touch users
     * still tap rows directly — the highlight just shows which row Return
     * would land on.
     */
    internal val _mentionSelectedIndex = MutableStateFlow(-1)
    val mentionSelectedIndex: StateFlow<Int> = _mentionSelectedIndex.asStateFlow()

    // [deep-audit-1043 B-07] ONE live-model resolution for the four capability /
    // context readers below. `currentModel` is a snapshot written by
    // [AgentLoopHost.updateCurrentModel] from `newEntry.model` — the entry's
    // BASE model: 33 of the 39 built-in models carry no `contextWindow` /
    // `maxOutputTokens` / `inputModalities` of their own and depend on
    // models.dev enrichment, so reading the snapshot reported their window as
    // `HEURISTIC`, dropped the max-output row and under-reported vision
    // support. Re-resolving the active entry through
    // `ModelsDevApi.effectiveModel` gives every reader the same enriched +
    // override-folded model the real request would use; a group-resolved turn
    // (no active entry id) falls back to the snapshot, enriched the same way.
    internal fun liveEffectiveModel(): LLMModel? =
        _activeEntryId.value
            ?.let { id -> providerRepository.config.value.modelEntries.find { it.id == id } }
            ?.let { ModelsDevApi.effectiveModel(it) }
            ?: currentModel?.let { ModelsDevApi.enrichModel(it) }

    /**
     * [deep-audit-1044 B-03] THE model a provider-construction site must hand
     * to `ProviderFactory.create` — and, at the same time, to `currentModel`,
     * which is the snapshot every later reader (and the wire) trusts.
     *
     * `entry.model` is `baseModel.withOverrides(overrides)` and never touches
     * models.dev, so 33 of the 39 built-ins answer with no `inputModalities` /
     * `catalogMaxThinkingLevel` / `declaresNoEffortTiers` / `maxOutputTokens`.
     * The provider then re-decides those same capabilities FROM that object
     * (`"image" in model.inputModalities`, `clampThinkingLevel`,
     * `injectThinkingParams`) inside `:modelservice` — a process that never
     * initialises [ModelsDevApi] and only ever sees the serialised
     * `LLMModel` — so an un-enriched model silently downgrades an attachment
     * to `[attached image: …]` and clamps a `MAX` thinking pick back to XHIGH.
     *
     * Order matters: enrich the BASE first, fold the user's overrides SECOND
     * ([ModelsDevApi.effectiveModel]). The reverse — enriching the already
     * override-folded model — lets a registry `reasoning = true` overwrite an
     * explicit user `supportsReasoning = false` (dv23-A04).
     */
    internal fun providerModelFor(entry: ModelEntry): LLMModel =
        ModelsDevApi.effectiveModel(entry)

    val currentModelSupportsReasoning: Boolean
        get() = liveEffectiveModel()?.supportsReasoning != false

    // §27a: does the currently-bound model actually consume images on the
    // wire? The providers gate the same predicate ("image" in
    // inputModalities) — an image part sent to a model that declares no
    // image input is downgraded to a text placeholder at the provider layer.
    // Lenient default (allow) when the model is unknown: never block on a
    // missing declaration.
    val currentModelSupportsImages: Boolean
        get() = liveEffectiveModel()?.inputModalities?.normalizeModalities()
            ?.any { it.equals("image", ignoreCase = true) } ?: true

    /**
     * [T-android-thinking-level-arch] The thinking ceiling the currently-bound
     * model actually supports. Prefers the active ModelEntry's
     * effectiveMaxThinkingLevel (so a user override on the entry is honored);
     * falls back to the resolved model's catalog default when no entry is
     * pinned (e.g. a group-resolved turn) or the model isn't known.
     */
    internal val currentModelMaxThinkingLevel: ThinkingLevel
        get() {
            val entry = _activeEntryId.value?.let { id ->
                providerRepository.config.value.modelEntries.find { it.id == id }
            }
            if (entry != null) {
                // [fix/effort-truth-1119b] 4 F-01: the declaration must come from the SAME
                // object the wire reads (`effectiveModel` enriches the base row first, then
                // folds the overrides). `entry.model` alone never touches models.dev, so
                // every built-in row would answer null here and the narrowing would silently
                // do nothing.
                return withLearnedCeiling(
                    entry.effectiveMaxThinkingLevel,
                    expectedModelId = entry.model.id,
                    declaredEffortValues = ModelsDevApi.effectiveModel(entry).reasoningEffortValues,
                )
            }
            // [deep-audit-1044 B-04] The no-entry fallback is reached by a
            // group-resolved turn and by any snapshot written before the
            // active entry was known. Reading `currentModel` raw skipped
            // models.dev, so a model whose effort tiers live in the registry
            // reported its catalogue default (or no ceiling at all) and the
            // picker offered tiers the wire would clamp. Route the fallback
            // through the same live exit as the other readers — it enriches
            // the snapshot exactly like the entry branch does.
            val model = liveEffectiveModel() ?: return ThinkingLevel.XHIGH
            // [fix/effort-truth-1119b] 4 F-01: `liveEffectiveModel` already holds the
            // enriched+overridden model, i.e. the same declaration the provider hands the
            // wire — pass it straight through.
            return withLearnedCeiling(
                model.catalogMaxThinkingLevel,
                expectedModelId = model.id,
                declaredEffortValues = model.reasoningEffortValues,
            )
        }

    /**
     * [fix/thinking-level-ceiling-1118] Lower [declared] to what the gateway has
     * already ACCEPTED for this host+model, when it has told us anything.
     *
     * Why the picker has to see this: the wire clamp lives in the provider, so before
     * this the composer kept offering XHigh while the request went out as High — a
     * silent downgrade, and the tier that 400'd survived on screen. Folding the learned
     * ceiling in here makes the existing "capped" cue do the work: the picker drops to
     * the reachable tiers and paints the orange up-arrow on the highest one
     * (`isClampedBy(requested, maxAvailable)`), with no new strings.
     *
     * Scoped exactly like the wire: the endpoint scope + model id (the learner's key).
     * A model group therefore degrades ONE member — switching to a member that has not
     * been refused keeps its own ceiling, and the user's stored choice is never
     * rewritten (only [com.rikkaminis.app.ui.chat.setThinkingLevel] persists, on an
     * explicit tap). The scope — not the bare host — is what keeps two instances of
     * one gateway on different ports / path prefixes from sharing a ceiling
     * ([fix/effort-key-1119]).
     *
     * [fix/effort-truth-1119b] The learned set is narrowed by [declaredEffortValues]
     * before it reaches `lowerCeiling` ([EffortTierLearner.learnedWithinOrNull]), which
     * is the rule the wire already applies. Without it a CEILING-shaped answer — a
     * ladder PREFIX that names tiers this model never declared — could RAISE the picker
     * above the declaration, and the user's next request at that tier was the 400 the
     * entry was learned from.
     */
    private fun withLearnedCeiling(
        declared: ThinkingLevel,
        expectedModelId: String?,
        declaredEffortValues: List<String>?,
    ): ThinkingLevel {
        val provider = currentProvider ?: return declared
        // The switch paths set `_activeEntryId` before `currentProvider`; until the
        // second assignment lands, this provider still fronts the PREVIOUS member.
        // Lending its learned ceiling to the newly selected model is exactly how one
        // member's downgrade appeared on every other member — so while the two disagree,
        // report the catalog ceiling and let `_providerGeneration` re-derive right after.
        if (expectedModelId != null && provider.model.id != expectedModelId) return declared
        val scope = provider.requestScope ?: return declared
        // [fix/effort-truth-1119b] 4 F-01 — the other half of [fix/effort-key-1119] F-02.
        // The wire narrows a CEILING-shaped learned set by the model's declaration
        // (`OpenAIProvider` → `learnedWithin`); this read used the raw `learned()`, so a
        // prefix naming tiers this model never declared still lifted the picker's ceiling
        // to them and every request made at that tier came back 400. Same rule, one
        // reader: `learnedWithinOrNull` returns null when nothing is learned, which is
        // what keeps `?: return declared` (catalog ceiling untouched) byte-identical.
        val learned = EffortTierLearner.learnedWithinOrNull(
            scope,
            expectedModelId ?: provider.model.id,
            declaredEffortValues,
        ) ?: return declared
        return ThinkingEffortLadder.lowerCeiling(declared, learned)
    }

    /**
     * [T-android-thinking-level-arch] Levels the chat composer picker should
     * offer: everything up to the current model's ceiling, EXCLUDING OFF —
     * mirrors iOS availableThinkingLevels (`filter { $0 != .off && $0 <= max }`).
     * There is no standalone "Off" capsule; tapping the already-selected level
     * toggles thinking off (see ThinkingLevelPicker). setThinkingLevel
     * additionally clamps as a belt-and-suspenders defense.
     */
    val availableThinkingLevels: List<ThinkingLevel>
        get() {
            val ceiling = currentModelMaxThinkingLevel
            return ThinkingLevel.entries.filter {
                it != ThinkingLevel.OFF &&
                    // [T-thinking-auto-level] AUTO is exempt from the ceiling
                    // (vendor-default choice, not an intensity).
                    (it == ThinkingLevel.AUTO || it.rank <= ceiling.rank)
            }
        }

    // [T-anthropic-context-window] Token Usage sheet's context-window row.
    // Route through contextWindowTokens (heuristic-backed) so models without an
    // explicit contextWindow — e.g. heuristic-only Claude/Gemini — still report
    // their real 1M window instead of showing blank.
    val currentModelContextWindow: Int?
        get() = effectiveContextWindowTokens()

    /**
     * [T-context-window-sources] Effective context window for capacity
     * judgment (compaction warnings, tool-output offload, empty-response
     * heuristic, Token Usage sheet). Reads LIVE state on every call instead of
     * the `currentModel` snapshot, so editing the model's context window or
     * the bound group's `contextLimitTokens` takes effect on the very next
     * judgment without re-picking the model/group (mirrors iOS fcc22b66):
     *   1. the active entry's model is re-resolved from the current repository
     *      config through [liveEffectiveModel] (models.dev enrichment + live
     *      ModelOverrides folded in), falling back to the snapshot only when
     *      the entry can't be found (e.g. synced sessions before config
     *      finished loading);
     *   2. the result is clamped by the bound group's `contextLimitTokens`
     *      (null / <=0 = no group override).
     *
     * [T-context-window-sources] GROUP-PRIORITY policy: when the model's
     * context window is only a heuristic id-guess (`[LLMModel.ContextWindowSource].HEURISTIC` —
     * no real metadata from models.dev / catalog / user override), the guess
     * has NO authority — a 1M-context model silently landing on the 128K guess
     * would waste paid context by capping offload/trim at ⅛ of real capacity.
     * In that case the user's explicit group `contextLimitTokens` IS the
     * authoritative budget (the user's deliberate expression of how much they
     * want to spend), so we use it directly instead of `minOf(guess, group)`.
     * The guess is only kept as a display/capacity fallback when the group has
     * no limit set either. When the model window is EXPLICIT (real
     * value), we keep the minOf clamp — never assume a window larger than the
     * model physically supports.
     */
    internal fun effectiveContextWindowTokens(): Int? {
        val liveModel = liveEffectiveModel()
        val window = liveModel?.contextWindowTokens ?: return null
        val config = providerRepository.config.value
        val groupLimit = _selectedGroupId.value
            ?.let { gid -> config.modelGroups.find { it.id == gid }?.contextLimitTokens }
            ?.takeIf { it > 0 }
        // Group-priority: if the model window is only guessed and the user set
        // an explicit group limit, the group limit IS the budget.
        if (liveModel?.contextWindowSource == LLMModel.ContextWindowSource.HEURISTIC && groupLimit != null) {
            // A legacy Int.MAX_VALUE limit meant "no override — use the model's
            // own window", so fall back to the model's (heuristic) window
            // rather than returning Int.MAX_VALUE as a real capacity.
            if (groupLimit == Int.MAX_VALUE) return window
            return groupLimit
        }
        return if (groupLimit != null) minOf(window, groupLimit) else window
    }

    /**
     * [T-context-window-sources] Source of the *model-side* context window,
     * so the Token Usage sheet can flag heuristic guesses (a 1M model whose
     * metadata wasn't reported silently lands on the 128K id-guess and wastes
     * paid context) and steer the user to correct the value in the model's
     * details screen. Mirrors [effectiveContextWindowTokens]'s live-model
     * resolution: re-resolve the active entry from the current repository
     * config (folding `ModelOverrides` in), so a user-set override classifies
     * as explicit. The group-limit clamp is intentionally NOT folded in here —
     * group clamping is a deliberate user decision, not a metadata gap, so it
     * must not raise the "heuristic guess" red flag.
     */
    val currentModelContextWindowSource: LLMModel.ContextWindowSource?
        get() = liveEffectiveModel()?.contextWindowSource

    val currentModelMaxOutputTokens: Int?
        get() = liveEffectiveModel()?.maxOutputTokens

    /**
     * The bound group's configured context limit for the current session,
     * exposed for the Token Usage sheet's transparency annotation. Lets the
     * sheet explain when the effective window is smaller than the group
     * limit — the model's physical window is the binding constraint (see
     * [effectiveContextWindowTokens]'s minOf clamp), which would otherwise
     * look like the sheet "disagrees" with the group editor.
     *
     * A legacy Int.MAX_VALUE group limit meant "no override". It is reported
     * as null here, matching the group editor's switch-off state, so the sheet
     * never surfaces a retired "unlimited" label.
     */
    val currentGroupContextLimit: GroupContextLimit?
        get() {
            val tokens = _selectedGroupId.value
                ?.let { gid -> providerRepository.config.value.modelGroups.find { it.id == gid }?.contextLimitTokens }
                ?: return null
            if (tokens <= 0 || tokens >= Int.MAX_VALUE) return null
            return GroupContextLimit(tokens)
        }

    /**
     * The bound group's context-limit configuration for the current session,
     * as read live by [currentGroupContextLimit]. `tokens` is the raw
     * `contextLimitTokens` value.
     */
    data class GroupContextLimit(
        val tokens: Int,
    )



    // [T-android-split-chat] toggleMemorySheet / dismissMemorySheet moved to ChatViewModelUiStateExt.kt.
    // [T-android-split-chat] slash command dispatcher (executeSlashCommand /
    // toggleMemoryEnabled / toggleThinking / setThinkingLevel /
    // persistThinkingOverride / tryExecuteInputAsSlashCommand) + token stats
    // (SessionTokenStats / ThinkingInfo / loadSessionTokenStats /
    // availableSlashCommands) moved to ChatSlashTokenExt.kt.

    // [T-android-split-chat] filteredSlashCommands / updateSlashMenuState /
    // showSlashMenuOverInput / dismissSlashMenu / slashMenuSetSelectedIndex moved
    // to ChatViewModelSlashExt.kt as ChatViewModel extension functions.

    // ── @ file-mention picker driver ──────────────────────────────────────
    // [T-android-split-chat] updateMentionMenuState / dismissMentionMenu /
    // mentionMenuUp / mentionMenuDown / executeSelectedMention / selectMention
    // moved to ChatViewModelMentionExt.kt as ChatViewModel extension functions.







    /**
     * Append a system-info block to the conversation. Not persisted — matches the
     * iOS `appendSystemInfo` behavior which surfaces a local notice in the chat
     * stream.
     *
     * [T-chat-sysinfo-coalesce] Consecutive same-iconKind calls within
     * [SYSINFO_COALESCE_WINDOW_MS] are merged into ONE ChatMessage whose
     * toolBlocks accumulate in call order; payload takes the last non-null
     * value. Different iconKind flushes the current window first.
     *
     * [FIX-G da1016-sysinfo-race] The merge no longer depends on the caller's
     * dispatcher: the window state AND the _messages.value read-modify-write
     * run inside [SysInfoCoalescer]'s lock, so a Main caller
     * (checkContextBeforeSend / `/compact` / revertCompact / setProviderName)
     * and an IO caller (the agent loop's trimContextHistoryWindow) can
     * interleave safely while still landing one write per flush — which is what
     * keeps the LazyColumn from recomposing on every system notice during
     * compact/revert failure chains.
     */
    internal fun appendSystemInfo(text: String, iconKind: String, payload: String? = null) {
        val block = AssistantBlock(
            id = "sysinfo_${System.currentTimeMillis()}",
            kind = "info",
            content = text,
            toolName = iconKind,
            // Reuse toolArgs as a freeform payload slot — for `iconKind="compact"`
            // this carries the full summary text so the UI can show an info-icon
            // affordance opening a detail sheet (mirrors iOS CompactSummarySheet).
            toolArgs = payload.orEmpty(),
        )
        // [FIX-G da1016-sysinfo-race] Window mutation, the "different iconKind
        // flushes first" rule and the drain+publish of that flush all happen
        // inside SysInfoCoalescer's lock, so a concurrent IO append can no
        // longer interleave with this thread's window bookkeeping.
        sysInfoCoalescer.append(block, iconKind, payload) { window ->
            publishSysInfoWindow(window)
        }
        // Schedule (or reschedule) the flush at the end of the window. This
        // handle is the only sysinfo state left outside the coalescer, and it is
        // safe unlocked: cancels only ever precede the cancelling thread's own
        // re-assign, so the last assignment in the write order is always a live
        // job (see the field comment).
        sysInfoFlushJob?.cancel()
        sysInfoFlushJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            kotlinx.coroutines.delay(SYSINFO_COALESCE_WINDOW_MS)
            flushPendingSysInfo()
        }
    }

    /**
     * Flush the pending coalesce window into a single ChatMessage. Idempotent.
     *
     * [FIX-G da1016-sysinfo-race] Deliberately does NOT cancel [sysInfoFlushJob]:
     * the timer is re-armed by the appender, and a stale timer that finds an
     * empty window is a no-op. Cancelling here would re-introduce the
     * cross-thread handle race the window lock just removed — a Main flush
     * could kill the timer an IO append had re-armed a moment earlier,
     * stranding the fresh window until the next sysinfo event.
     */
    private fun flushPendingSysInfo() {
        sysInfoCoalescer.flush { window -> publishSysInfoWindow(window) }
    }

    /**
     * Turn one drained coalesce window into a system notice row.
     *
     * [FIX-G da1016-sysinfo-race] Runs INSIDE [SysInfoCoalescer]'s lock (via the
     * publish lambda), which makes the read-modify-write on [_messages] below
     * atomic against a concurrent flush on another thread — otherwise two
     * flushes could each read the same snapshot and the second write would drop
     * the first notice. Keep it allocation-only: no suspension, no re-entry into
     * the coalescer. [window].blocks is never empty (the coalescer starts a
     * window and adds its first block in one critical section).
     */
    private fun publishSysInfoWindow(window: SysInfoCoalescer.Window<AssistantBlock>) {
        val list = _messages.value
        val notice = ChatMessage(
            id = window.firstId,
            role = "system",
            content = "",
            toolBlocks = window.blocks,
        )
        // [fix/compact-divider-ux] A system notice must never land *below*
        // an answer that is still growing. The in-loop auto-compact path
        // ([maybeAutoCompactInLoop]) fires while the trailing assistant
        // bubble is streaming: appending put "context full" / "N messages
        // compacted" AFTER that bubble, so the answer kept extending ABOVE
        // the divider and the divider drifted to the bottom of the
        // transcript — exactly the "the reply continues above the notice,
        // it should continue below it" report. Insert before the trailing
        // in-flight bubble instead, which is also where the cold-reload
        // path puts the divider (applyCompactMarkerGraying inserts it
        // after the anchor row, i.e. before the live tail).
        // [refactor/inflight-predicate] One predicate instead of an inline
        // re-derivation. Behavior fix: the old inline copy enumerated only
        // (isStreaming || isAwaitingModelResponse) and DROPPED isQueued, so
        // when the tail was a queued bubble with no in-flight row, the
        // notice landed AFTER it — contradicting this comment's own intent
        // ("before the live tail") and the graying boundary's full set.
        // isLiveRow includes isQueued, so the notice now inserts before a
        // queued prompt too (it relates to the state the prompt will run
        // into, and the prompt's run output starts below the divider).
        val inFlightIdx = list.indexOfLast { msg -> msg.isLiveRow() }
        _messages.value = if (inFlightIdx >= 0) {
            list.toMutableList().apply { add(inFlightIdx, notice) }
        } else {
            list + notice
        }
    }

    /**
     * Fold the current session history into a single summary stored in
     * `compact_markers`. Mirrors iOS `compactAll()` + Phase-B semantics:
     *
     *   1. Build a compact conversation transcript (role + parts preview).
     *   2. Call the **current provider's non-streaming `sendMessage`** with a
     *      hardcoded summarization system prompt that emphasises preserving
     *      paths/commands/IDs/decisions/errors/open tasks.
     *   3. Persist a `CompactMarkerEntity` via the DAO; publish via
     *      [_compactSummary] so [effectiveAgentHistory] starts injecting it.
     *   4. agentHistory itself is NOT truncated — the audit trail stays.
     *
     * Concurrency: gated by [_isCompacting] so the slash command can't
     * overlap with an in-flight streaming turn (`_isStreaming`) or another
     * compact. Runs on [Dispatchers.IO].
     */
    /**
     * Public entrypoint used by the debug RPC (`chat.session.compact`) to
     * trigger compaction without going through the ChatScreen slash-command
     * UI path. Mirrors what [executeSlashCommand]("compact") does — just
     * calls [compactAll]. RPC callers can then observe [isCompacting] flipping
     * back to false to know the run finished, and read [compactSummary] for
     * the resulting summary text.
     */
    fun runCompactNow() {
        // [fix/compact-exhausted-rescue-1005] Manual compact is a user action:
        // re-arm the EXHAUSTED rescue gate (reset #2, shared by the drawer
        // footer / "..." menu and the debug RPC chat.session.compact).
        rescueAttemptedForCompact = false
        compactAll()
    }

    /**
     * Public entrypoint for "compact up through this message" (mirrors iOS
     * AIChatViewModel.compactBefore). The chat list's long-press menu and
     * the debug RPC `chat.compact.before` route through here.
     *
     * @param dbMessageId the DB message id to use as the new marker's
     *   anchor. agentHistory range to compact = `[prevAnchor+1, anchorIdx]`
     *   where anchorIdx is the agentHistory position of this id.
     * @param includesBoundary accepted for ABI compatibility with iOS, but
     *   in v2 the anchor IS the caller-supplied message regardless — the
     *   flag is logged and ignored. (iOS made the same simplification.)
     *
     * If the id can't be resolved to an agentHistory entry, this falls
     * back to compactAll() behaviour so the user's gesture isn't lost.
     */
    fun compactBefore(dbMessageId: String, includesBoundary: Boolean = false) {
        AppLogger.info(
            TAG,
            "[Compact] compactBefore() id=${dbMessageId.take(8)} includesBoundary=$includesBoundary " +
                "(v2: includesBoundary ignored — caller-supplied id becomes the anchor)",
        )
        val history = agentHistory.toList()
        val idx = history.indexOfLast { it.dbMessageId == dbMessageId }
        if (idx < 0) {
            AppLogger.warning(
                TAG,
                "[Compact] compactBefore: id=${dbMessageId.take(8)} not in agentHistory — falling back to compactAll()",
            )
            compactAll(anchorIdxOverride = null)
            return
        }
        compactAll(anchorIdxOverride = idx)
    }


    /**
     * Revert the most recent compact on this session.
     *
     * Drops the latest CompactMarker (its summary is discarded), refreshes
     * [_cachedLatestMarker] / [_compactSummary] to whatever's left (or
     * null), and rebuilds the message list so the UI reflects the new (or
     * absent) divider. Effect by design:
     *   - If a previous (older) marker exists, divider snaps back to that
     *     marker's anchor; effectiveAgentHistory replays that summary.
     *   - If no previous marker exists, divider disappears, full history
     *     flows to the model again.
     *
     * Mirrors iOS `revertCompact()`. Refuses to run mid-stream.
     */
    fun revertCompact() {
        if (_isStreaming.value) {
            appendSystemInfo(context.getString(R.string.sysmsg_revert_busy_stream), "compact")
            return
        }
        if (_isCompacting.value) {
            appendSystemInfo(context.getString(R.string.sysmsg_revert_busy_compacting), "compact")
            return
        }
        val current = _cachedLatestMarker ?: run {
            appendSystemInfo(context.getString(R.string.sysmsg_revert_nothing), "compact")
            return
        }
        val sid = realSessionId.ifEmpty { sessionId }
        if (sid.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            AppLogger.info(TAG, "[Compact] ━━━ REVERT ━━━ session=${sid.take(8)} markerId=${current.id.take(8)} v=${current.version}")
            val removed = runCatching { chatRepository.dao.deleteCompactMarker(current.id) }.getOrNull() ?: 0
            if (removed <= 0) {
                Log.w(TAG, "[Compact] revert: deleteCompactMarker returned 0 rows for id=${current.id.take(8)}")
                withContext(Dispatchers.Main) {
                    appendSystemInfo(context.getString(R.string.sysmsg_revert_failed_db), "compact")
                }
                return@launch
            }

            // Refresh cache to next-most-recent marker (or null).
            val next = chatRepository.dao.latestCompactMarker(sid)
            _cachedLatestMarker = next
            _compactSummary.value = next?.summary

            // Rebuild UI from DB so the previous marker's divider re-emerges
            // (or all dividers vanish if there are no remaining markers).
            // Drop any stale compact-divider system rows first; the reload
            // path will re-insert one only if the new latest marker calls
            // for it.
            // [fix/silent-auto-compact] Shares the divider predicate with the
            // compact path (see [isCompactDividerRow]) — the inline copy here
            // matched the hard-trim / context-full / failure notices too, so
            // reverting a compact also wiped an unrelated notice.
            withContext(Dispatchers.Main) {
                _messages.value = _messages.value.filterNot { it.isCompactDividerRow() }
            }

            // Reload session messages — the existing path runs Phase 2.5
            // graying via applyCompactMarkerGraying() with the new cached
            // marker, so divider position falls back to the previous one
            // (or disappears entirely). loadSession() launches its own
            // viewModelScope job, so call from the Main thread.
            withContext(Dispatchers.Main) {
                reloadSessionFromDb()
            }

            if (next != null) {
                AppLogger.info(TAG, "[Compact] revert DONE: now showing previous marker id=${next.id.take(8)} v=${next.version}")
            } else {
                AppLogger.info(TAG, "[Compact] revert DONE: no remaining markers, full history active")
            }
        }
    }


    /**
     * Produce the LLM-facing view of agentHistory. Mirrors iOS
     * `effectiveAgentHistory` (AIChatViewModel.swift:3843-3876):
     *
     *   1) No marker / no summary → full agentHistory (zero-copy).
     *   2) Marker has a `firstKeptMessageId` (compactBefore at boundary) →
     *      `[summary] + agentHistory[boundaryIdx ...]`. The boundary message
     *      itself is the first kept entry.
     *   3) compactAll marker (`firstKeptMessageId = null`) → only summary +
     *      messages persisted AFTER the marker, located by
     *      `lastCompactedMessageId`. Messages inserted post-compact (the
     *      user's follow-up turn + the assistant's response) survive; the
     *      summary stands in for everything older.
     *   4) Marker present but no boundary resolvable in current history (e.g.
     *      the boundary message was deleted) → fall through to full history,
     *      same safety net iOS uses.
     *
     * Critically, we do NOT include `agentHistory[< boundaryIdx]` for case
     * (2/3) — that's how the model context stays clean after compact.
     * Earlier behaviour was [summary] + entire agentHistory, which both
     * over-stuffed the context AND duplicated tool_use/tool_result pairs the
     * marker had already replaced; that's what made follow-up turns appear
     * to lose continuity (the model got confused by the dual representation).
     */
    internal var _cachedLatestMarker: com.rikkaminis.app.data.db.CompactMarkerEntity? = null

    /**
     * [T5-auto-compact] Session-scoped timestamp of the last AUTO compact
     * (manual /compact does not touch it). Backs the
     * `RECENT_AUTO_COMPACT` debounce in [ContextCompactor.decide] so a
     * session near the compact line doesn't re-compact on every send.
     * Not persisted across cold starts on purpose: the compact marker
     * (lastCompactedMessageId) IS persisted, and after reload the tail-token
     * estimator naturally sees a small tail → TAIL_TOO_SMALL → no repeat.
     */
    @Volatile
    internal var lastAutoCompactAtMs = Long.MIN_VALUE

    /**
     * [T-ctx-offload-escalation] Set by [offloadContextIfNeeded] when a pass
     * fell well short of its token target — the signature of a long session
     * whose large tool results have all been offloaded already, leaving only
     * conversation text the offloader cannot touch. Read (and cleared) by
     * [maybeAutoCompactInLoop], which then compacts even though the context is
     * still below the compact line. Single-turn by construction: the consumer
     * resets it, so a stale flag can never escalate a compact minutes later.
     */
    @Volatile
    internal var offloadUnderDelivered = false

    /**
     * [fix/compact-exhausted-rescue-1005] EXHAUSTED 救援门（防风暴），形状对齐
     * [lastAutoCompactAtMs]：由调用方持有、传入 [ContextCompactor.decide]（decide
     * 保持纯函数）。false = 尚未救援过 → RESCUE；true = 已救援过 → 停摆兜底，
     * 救援失败不重试风暴。
     *
     * 复位（清回 false）= 用户动作，三处接线：
     *  1. [sendMessage] — 新 user 消息真正发出（守卫全部通过、即将 persist 时）；
     *  2. [ChatSlashTokenExt.tryExecuteInputAsSlashCommand] 的 `/compact` 别名 +
     *     [runCompactNow]（菜单/抽屉与 debug RPC 共用入口）— 手动压缩；
     *  3. [ChatSessionLifecycle.loadSession] — 会话打开。
     *
     * 线程模型与 [offloadUnderDelivered] 相同：auto-compact 裁决全部发生在
     * 主线程（sendMessage 同步段 / loop 回合边界），@Volatile 足够。不持久化：
     * 冷启动后 tail 估算自然变小，第一次超窗裁决即可再救援一次，风暴面不变。
     */
    @Volatile
    internal var rescueAttemptedForCompact = false

    /**
     * Result of a bounded walk-back. `priorIdx` is the agentHistory index
     * the caller should use as the start of preAnchor; `null` means even
     * the first user turn including anchor would exceed `maxMessages`, so
     * preAnchor should be empty.
     *
     * Mirrors iOS `WalkBackResult` in AIChatViewModel.swift (8b76cd74).
     */
    internal fun walkBackUserTurnsBounded(
        anchorIdx: Int,
        maxUserTextTurns: Int,
        maxMessages: Int,
    ): WalkBackResult = walkBackUserTurnsBounded(agentHistory, anchorIdx, maxUserTextTurns, maxMessages)





    /**
     * System prompt for the single-shot summarisation call. Matches iOS
     * wording so cross-device summaries stay stylistically aligned.
     *
     * [T5-auto-compact] Single source of truth moved to
     * `ContextCompactor.COMPACT_SUMMARY_SYSTEM_PROMPT` so the auto-compact
     * path, the manual /compact path, and the unit test all pin the same
     * MUST PRESERVE wording (file paths / URLs / UUIDs verbatim).
     */
    internal val compactSummarySystemPrompt: String
        get() = ContextCompactor.COMPACT_SUMMARY_SYSTEM_PROMPT

    // T203 part 2: these MUST be declared before `init { loadSession() }` below.
    // viewModelScope.launch defaults to Dispatchers.Main.immediate, which runs
    // the launch body synchronously up to the first suspend point — and the
    // launch body reads `isDraft` before its first suspend. If `isDraft` is
    // declared further down the class, its property initializer hasn't run yet,
    // so the read returns the JVM default (`false`), routing every draft
    // session through the load-from-DB branch. The DB lookup misses (no row
    // for `__new__…` keys), the function returns early, and no model name /
    // group name is ever set on the draft chat — exactly the bug T203 was
    // chasing through the wrong layer.
    /** Whether this is a draft session (not yet persisted to DB). */
    internal val isDraft: Boolean = sessionId.startsWith("__new__")

    /** Model group ID from long-press FAB, encoded in the draft session ID. */
    internal val initialGroupId: String? = sessionId.substringAfter("__grp__", "").takeIf { it.isNotEmpty() }

    /** The real session ID (same as sessionId for existing sessions, generated on first message for drafts). */
    internal var realSessionId: String = if (isDraft) "" else sessionId

    init {
        loadSession()
        // [composer-draft-v1] Restore the persisted unsent text of a resumed
        // draft session (__new__<id>) after a cold start. Non-draft sessions
        // keep the in-memory behavior (their VM survives in the store while
        // the process lives). The stale-id guard inside restoreText means a
        // draft whose slot was freed (sent / discarded) never resurrects.
        if (isDraft) {
            val restored = com.rikkaminis.app.data.ComposerDraftStore.restoreText(context, sessionId)
            if (restored.isNotEmpty()) {
                _inputText.value = restored
                // [feat/paste-fold-marker] The buffer is memory-only, so a
                // restored `[Pasted#N]` has nothing to expand to. Adopt those
                // markers here — the one place a draft comes back from disk —
                // so the composer can refuse to send them instead of shipping
                // the literal to the model (and so the next paste cannot
                // re-use their ids).
                adoptRestoredDraftPasteMarkers(restored)
            }
        }
        // [T-session-paused-badge-active-false-positive] Drive the session-list
        // PAUSED badge directly off canResume — the authoritative "this session
        // is interrupted (tap Resume)" flag. This is the single chokepoint over
        // every _canResume setter (background-suspend cleanup, cancel cleanup,
        // loadSession DB detection, …): canResume true → badge on; false
        // (resumed / new send / completed) → badge off. Replaces both the old
        // foreground heuristic AND clear-on-open, so a session the user merely
        // glanced at but didn't resume keeps its badge, and a running/resolved
        // session never shows one.
        viewModelScope.launch {
            canResume.collect { interrupted ->
                // [FIX-R4-P F-10] Key the badge by the id the session LIST
                // renders. A draft session (`__new__<uuid>`) has no row there,
                // so pushing under `sessionId` wrote a PAUSED entry nothing ever
                // reads — a chat started from "new" never showed the badge after
                // a Stop / turn-limit stop — and the stale key also survived
                // promotion. `activeSessionId` is the real id once ensureSession()
                // has promoted the draft, and equals `sessionId` for every VM
                // that was loaded from history (so no behaviour change there).
                val badgeKey = activeSessionId
                com.rikkaminis.app.service.SessionBadgeStore.publishPausedFromCanResume(
                    sessionId = badgeKey,
                    canResume = interrupted,
                    // Also clear a badge that was pushed under the
                    // pre-promotion draft key, otherwise that stale entry
                    // lingers in the persisted map for the life of the install.
                    alsoClear = if (interrupted) emptyList() else listOf(sessionId),
                )
            }
        }
        // T-android-crash-safe-mode-v2: when the user dismisses the
        // safe-mode dialog, retry the restore that we skipped during
        // cold start. loadSession() is idempotent (re-checks isSafeMode
        // on entry; sessionLoaded gate prevents double-population), so
        // this is a clean "now finish the work you skipped" hook.
        com.rikkaminis.app.crash.CrashFrequencyDetector
            .registerSafeModeClearedListener {
                viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                    runCatching { loadSession() }
                        .onFailure {
                            android.util.Log.w(
                                TAG,
                                "safe-mode-cleared retry loadSession failed: ${it.message}",
                            )
                        }
                }
            }
            // [audit-0917] Pin the unsubscribe lambda so onCleared() can drop
            // the registration — otherwise the singleton keeps this VM alive.
            .also { safeModeClearedUnsubscribe = it }
        // Re-resolve provider when config changes (models may load async)
        viewModelScope.launch {
            // T306: wait for loadSession to finish BEFORE observing config.
            //
            // Pre-T306 we used a "skip first replay" trick that broke under
            // a real race: loadSession suspends inside `chatRepository.getSession`,
            // so when ProviderRepository finishes its async config load and
            // emits the populated value, the collector can fire BEFORE
            // loadSession's `restoreFromBinding(session.modelBinding)` runs.
            // The collector then resolves to the default group's first
            // entry (X), `_modelName` flips to X, and seconds later
            // restoreFromBinding finds Y and re-sets `_modelName` to Y —
            // exactly the "top model picker first shows X, then flickers and switches to Y"
            // the user reported after a fallback persisted Y.
            //
            // Awaiting `sessionLoaded == true` here means loadSession has
            // already had its turn at the persisted binding (success or
            // failure). After that, the `currentProvider == null` guard
            // below correctly captures BOTH the draft case (no binding,
            // currentProvider may still be null because config hadn't
            // loaded yet during loadSession) AND the existing-session
            // case where binding restore failed, while leaving alone any
            // session whose binding successfully resolved to its target.
            _sessionLoaded.first { it }
            providerRepository.config.collect { config ->
                // T278: _availableGroups feeds the model picker sheet — it must
                // track the latest config on every emission, even after the user
                // has selected a model (currentProvider != null). The guard below
                // is for the fallback-resolution path which CAN trample the user's
                // selection; _availableGroups has no such risk because the sheet
                // re-reads it on each open.
                _availableGroups.value = config.modelGroups
                // [T-android-disabled-provider-still-selectable-via-group #34]
                // Runtime re-resolution when a GROUP-bound session's currently
                // active member has its provider DISABLED mid-session. The
                // selection paths (resolveProviderFromGroup → enabledMemberEntries)
                // already skip disabled members, but they only run while
                // currentProvider == null (cold start / fallback). Once a group
                // member is resolved, currentProvider is cached and the guard
                // below short-circuits — so if the user then disables that
                // member's provider (e.g. a Coding Plan whose quota ran out,
                // turned off to force fallback to the next provider), the stale
                // currentProvider keeps routing to the disabled provider's
                // pay-as-you-go model and bills them. Mirror iOS resolveCurrentEntry
                // (a306ce08): when the active entry's provider is no longer
                // enabled, re-resolve the group to its next enabled member. Only
                // for group bindings — a deliberate direct-entry pick is left
                // untouched (it has no in-group alternative to fall back to).
                val groupBound = _selectedGroupId.value
                val activeEntry = _activeEntryId.value
                if (currentProvider != null && groupBound != null && activeEntry != null &&
                    config.modelEntries.isNotEmpty() &&
                    !providerRepository.isEntryProviderEnabled(activeEntry)
                ) {
                    val before = activeEntry
                    if (resolveProviderFromGroup(groupBound)) {
                        AppLogger.info(
                            TAG,
                            "🔀RESOLVE group=$groupBound active entry=$before provider disabled — re-resolved to entry=${_activeEntryId.value} model=${currentModel?.id}",
                        )
                        // Persist the re-resolved member so a reload doesn't snap
                        // back to the disabled one. resolveProviderFromGroup set
                        // _activeEntryId to the actually-resolved member.
                        _activeEntryId.value?.let {
                            persistBinding("""{"type":"group","groupId":"$groupBound","lastEntryId":"$it"}""")
                        }
                    } else {
                        // Whole group is now unavailable (all members disabled /
                        // credential-less) — fall through to the default group /
                        // new-chat fallback chain by clearing the cached provider
                        // so the guard below re-runs the standard resolution.
                        AppLogger.warning(
                            TAG,
                            "🔀RESOLVE group=$groupBound active entry=$before provider disabled and group has no enabled member — falling back",
                        )
                        currentProvider = null
                    }
                }
                // [T-provider-live-route-edit] Route-field drift detection. Editing
                // a provider's route fields (custom base URL / v1 suffix / Responses
                // API / Azure / custom UA / image endpoint) in Settings updates the
                // repo config, but the cached [currentProvider] still holds the OLD
                // [ProviderInstance] snapshot that [ProviderFactory.create] captured
                // into instanceContext at creation time. Detect that drift and rebuild
                // the provider IN PLACE for the same entry (model + group binding
                // unchanged — we only refresh the route snapshot), so route edits take
                // effect without a process restart. Distinct from the disabled-provider
                // re-resolution above, which legitimately re-selects a member.
                val cachedProvider = currentProvider
                val cachedInstance = cachedProvider?.instanceContext
                if (cachedProvider != null && cachedInstance != null) {
                    val freshInstance = providerRepository.instance(cachedInstance.id)
                    if (freshInstance != null && providerRouteChanged(cachedInstance, freshInstance)) {
                        val freshKey = providerRepository.loadApiKey(freshInstance.id)
                        if (freshKey != null) {
                            // [T-provider-key-roulette] Rotation happens inside
                            // ProviderFactory.create.
                            currentProvider = ProviderFactory.create(
                                freshInstance,
                                freshKey,
                                // [deep-audit-1044 B-03] Rebuild IN PLACE for the
                                // same entry, so the model must stay the one the
                                // cached provider was created with — but resolved
                                // through the live exit (a provider built by a
                                // path that predates this fix still carries the
                                // raw, un-enriched base model).
                                liveEffectiveModel()?.takeIf { it.id == cachedProvider.model.id }
                                    ?: cachedProvider.model,
                                context,
                            )
                            AppLogger.info(
                                TAG,
                                "🔀RESOLVE route fields changed for provider=${freshInstance.label} — rebuilt cached provider in place",
                            )
                        } else {
                            // Credential removed mid-session: drop the cached provider so
                            // the standard resolution/fallback chain decides what's next.
                            currentProvider = null
                        }
                    }
                }
                if (currentProvider == null && config.modelEntries.isNotEmpty()) {
                    // T306: re-attempt the persisted binding now that config
                    // has entries. For an existing session whose loadSession
                    // ran before config finished (so restoreFromBinding fell
                    // through), the binding pointed at the right entry all
                    // along — we just couldn't resolve it. Try it again
                    // before falling back to the default group, so the
                    // fallback target survives a cold start that races
                    // ProviderRepository's async load.
                    val sid = realSessionId.takeIf { it.isNotEmpty() }
                    if (sid != null) {
                        val session = runCatching { chatRepository.getSession(sid) }.getOrNull()
                        if (session?.modelBinding != null && restoreFromBinding(session.modelBinding)) {
                            return@collect
                        }
                    }
                    val effectiveGroupId = initialGroupId ?: providerRepository.defaultPrimaryGroupId
                    var resolved = false
                    if (effectiveGroupId != null) {
                        resolved = resolveProviderFromGroup(effectiveGroupId)
                        if (resolved) {
                            _selectedGroupId.value = effectiveGroupId
                        }
                    }
                    if (!resolved) {
                        // [T-newchat-default-model-fallback-android] Same
                        // new-chat fallback chain as the draft branch in
                        // loadSession: last-used → newest-provider/newest-text.
                        // Was allVisibleEntries().firstOrNull().
                        applyNewChatDefaultModel()
                    }
                }
            }
        }
    }

    /**
     * Session ID that disk/shell-bound resources must use. Until the user sends
     * the first message, `realSessionId` is empty and we fall back to the draft
     * key. After `ensureSession()` runs, this returns the persisted id so
     * `/var/minis/{attachments,workspace,...}` mounts, browser artifacts, and
     * the PersistentShell all land in a single directory that survives re-entry.
     */
    internal val activeSessionId: String
        get() = realSessionId.ifEmpty { sessionId }

    /** Public accessor used by ChatScreen to resolve session-scoped minis:// links. */
    val currentSessionId: String
        get() = activeSessionId














    // [T-android-split-chat] addAttachment / removeAttachment / clearAttachments
    // moved to ChatViewModelUiStateExt.kt (extension functions).

    /**
     * [T-context-exhausted-dialog] Dismiss the 'Context Full' dialog.
     *
     * @param restoreInput true = Cancel: put the stashed pending message back
     *   into the input field so nothing the user typed is lost. false = the
     *   dialog led to New Session / Clear Chat, so the stash is discarded.
     */
    fun dismissContextExhaustedDialog(restoreInput: Boolean) {
        _showContextExhaustedDialog.value = false
        if (restoreInput) {
            // [dv24/B-05] Restore through the composer, which writes BOTH the
            // ViewModel string and the field. The old single write was dropped
            // whenever the composer's live text already equalled the stash
            // (equal StateFlow write) — and it never cancelled the pending IME
            // burst, so the burst's snapshot landed over the restored message.
            requestComposerCommand(ComposerCommand.ReplaceText(text = pendingExhaustedText))
        }
        pendingExhaustedText = ""
        pendingExhaustedHasAttachments = false
    }

    /**
     * T137: Wipe in-memory and on-disk message state for the current session
     * without touching the session's chat files (workspace/, attachments/,
     * offloads/). Mirrors iOS [AIChatViewModel.clearChat] — same surface area,
     * same "files survive" guarantee.
     *
     * Cancels any in-flight stream first so the UI doesn't race the wipe.
     */
    fun clearChat() {
        if (_isStreaming.value) cancelStream()
        // [fix/clearchat-compact-ce-1002] A compact with NO active stream
        // survives the guard above (cancelStream is only wired to the
        // streaming branch): its summary generation keeps burning tokens for
        // up to the ~120s budget while the wipe below deletes the session,
        // and the commit block then writes insertCompactMarker +
        // _compactSummary/_cachedLatestMarker over the wiped session — the
        // deleted transcript's summary becomes the context of the fresh
        // chat (old messages "revived" as compacted history). Cancellation
        // is safe for the transcript: see the compactJob KDoc — the pipeline
        // rethrows CE and nothing is persisted before the commit block (the
        // one window inside it is finalize-only: worst case a marker row
        // without its in-memory mirror, rebuilt on the next session load),
        // so a cancelled compact never writes twice; the next turn re-evaluates
        // context pressure from live state and re-fires a fresh compact if
        // still needed.
        compactJob?.cancel()
        val sid = activeSessionId
        // T-streaming-side-channel: ensure no stale stream delta survives a
        // session wipe; the messages list is about to be cleared, so any
        // pending key would be orphaned.
        // [T-android-stream-flush-review] also cancel pending trailing flushes
        // so none re-adds an orphan side-channel entry after the wipe.
        clearAllStreamFlushStates()
        _streamingById.value = emptyMap()
        // Memory state — match iOS clearChat() field list one-for-one.
        _messages.value = emptyList()
        agentHistory.clear()
        _error.value = null
        _cachedLatestMarker = null
        // [fix/clearchat-compact-ce-1002] The marker alone isn't enough: a
        // stale summary would survive here, and a fresh compact on the new
        // chat would merge("Previous context summary: <old>", …) — the
        // wiped transcript leaking back in through the new marker. Reset
        // both; the next turn re-evaluates pressure from live state.
        _compactSummary.value = null
        toolLoopDetector.reset()
        // [dv1101-review F-01] A wiped transcript is a new conversation, so the
        // session's loop ladders (repeat / no-effect / reread / failure) and its
        // outward-pacing history must go with it. Every `toolLoopDetector.reset()`
        // site is this guard's sibling — see ToolLoopScopeWiringTest.
        ToolLoopScope.onUserTurn(sid)
        // [FIX-R4-P F-02] The wiped transcript's pressure reading must not
        // survive the wipe: `contextPressure()` re-derives EXHAUSTED from a
        // stale `_lastTurnContextTokens`, so the Context-Full dialog the user
        // just cleared came straight back on the new chat's first send.
        resetContextPressureState()
        _canResume.value = false
        _fallbackContinue.value = _fallbackContinue.value.clear()
        _attachments.value = emptyList()
        // [incr1118 D1-F06] The paste chips are composer content, exactly like
        // the attachments above — and only a send or the composer's own clear
        // funnel used to drop them. The Context-Full dialog's "Clear Chat"
        // ([ChatScreen] clears the transcript directly, no ComposerCommand.Clear)
        // therefore left every chip alive: a wiped chat still showed paste
        // chips, and the next message carried blocks from the conversation the
        // user had just deleted. `clearPastedText` drops the rows AND the orphan
        // id reservations in one place.
        clearPastedText()
        // [sweep-p1] Editing state must go too (backlog §72): a mid-edit
        // clearChat used to leave _preEditAttachments/_editingMessageId
        // alive, so tapping "Exit Edit Mode" after the wipe restored the
        // stale pre-edit composer staging into the fresh chat.
        _preEditAttachments.value = null
        _preEditPastes.value = null
        _editingMessageId.value = null
        _promptQueue.value = emptyList()
        _hasInjectedShareContent.value = false
        // T261: tool-detail sheet is per-session UI state — clear it so a
        // newly cleared chat doesn't briefly flash a stale tool's sheet
        // before the existence-guard catches up.
        _selectedToolDetailId.value = null
        // Drop the browser tabs the agent spawned for this session, and
        // delete the persisted tab snapshot so a future open starts clean.
        // iOS calls BrowserTabPool.deletePersistedData(for:) +
        // BrowserUseOffloadBridge.releasePool(forSession:); on Android the
        // pool is per-VM (lazy), so discarding its tabs here is sufficient.
        // [fw-1030b A / r3-B09 F-05] `discardAllTabs()`, not `releaseAllTabs()`:
        // release keeps the live Tab objects on purpose (BrowserSheet's
        // takeover hands them to the user), so the delete below was undone by
        // the very next save — the pool's own trailing saveState() in release,
        // then the sheet's "+" (newTabFromUI), any browser_use action, or
        // trim/evict — and the cleared chat's tabs came back on reopen.
        _browserTabPoolRef?.discardAllTabs()
        runCatching {
            java.io.File(context.filesDir, "browser_tabs/$sid.json").delete()
        }
        // Persist: drop messages + compact markers. Files (workspace,
        // attachments, offloads) intentionally retained.
        viewModelScope.launch {
            chatRepository.dao.deleteMessages(sid)
            chatRepository.dao.deleteCompactMarkers(sid)
            Log.i(TAG, "clearChat: session=$sid wiped (files preserved)")
        }
    }

    // ─── Share Injection (T51) ────────────────────────────────────────────

    /**
     * Whether the current input was seeded from a system share intent.
     * The "Move to…" capsule above the chat list is gated on this — once
     * the user starts a new turn or moves the share elsewhere we flip it
     * back to false. Mirrors iOS AIChatView.hasInjectedShareContent.
     */
    private val _hasInjectedShareContent = kotlinx.coroutines.flow.MutableStateFlow(false)
    val hasInjectedShareContent: kotlinx.coroutines.flow.StateFlow<Boolean> =
        _hasInjectedShareContent.asStateFlow()

    fun markShareInjected() { _hasInjectedShareContent.value = true }
    fun clearShareInjectedFlag() { _hasInjectedShareContent.value = false }

    /**
     * Convert a staged share file (under filesDir/share_extension/) into
     * an [InputAttachment] and add it to the composer. Called by
     * ChatScreen when draining a [com.rikkaminis.app.share.PendingShare].
     */
    suspend fun addAttachmentFromStagedShare(file: java.io.File): InputAttachment? {
        if (!file.exists()) return null
        val ext = file.extension.lowercase()
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
        val kind = if (mime.startsWith("image/")) InputAttachment.Kind.IMAGE
                   else InputAttachment.Kind.DOCUMENT
        // T185 fix: ChatScreen wipes the share-extension directory right
        // after this call returns (`SharedShareStore.cleanSharedFiles`),
        // so a `Uri.fromFile(<staged file>)` would dangle by the time the
        // user actually sends — the byte-read in prepareUserAttachments
        // then fails to open the stream and the image never makes it into
        // the LLM payload, leaving the model staring at "what is this?" with no
        // picture. Copy the staged bytes into our own private dir so the
        // attachment outlives the share-extension cleanup.
        // [fix/da1024-A] deep-audit-1024 ISSUE-01: `mkdirs` + the 24h orphan prune
        // + the (100 MB-capable) stream copy are disk work — run them on IO so
        // draining a share cannot stall the UI thread; addAttachment stays on Main.
        val durable = withContext(Dispatchers.IO) {
            val durableDir = java.io.File(context.cacheDir, "share_inbound").apply { mkdirs() }
            // Nothing ever deleted this dir before (it is under cacheDir but not the
            // system cache, so the OS has no reason to reclaim it). A prune failure
            // must never block the copy.
            runCatching { pruneExpiredShareInboundFiles(durableDir, System.currentTimeMillis()) }
                .onFailure { Log.w(TAG, "share_inbound prune failed: ${it.message}") }
            val f = java.io.File(durableDir, "${java.util.UUID.randomUUID()}-${file.name}")
            try {
                file.inputStream().use { input ->
                    f.outputStream().use { output -> input.copyTo(output) }
                }
                f
            } catch (e: Exception) {
                Log.w(TAG, "failed to copy staged share file ${file.name}: ${e.message}")
                null
            }
        } ?: return null
        val attachment = InputAttachment(
            fileName = file.name,
            uri = android.net.Uri.fromFile(durable),
            mimeType = mime,
            kind = kind,
        )
        addAttachment(attachment)
        return attachment
    }

    // ─── Message Sending & Agent Loop ─────────────────────────────────────

    /**
     * [T-android-rerun-from-tool-block-position] Resolve the live UI assistant
     * bubble id that currently owns the tool block with [blockId] (== its
     * tool_use id). Returns null when no live bubble holds it. Used by the
     * debug RPC ([com.rikkaminis.app.debug.HeadlessChatRunner.rerunFromToolBlock])
     * because the in-memory bubble id is a volatile `assistant_<ts>` runtime id
     * (not the DB row id a caller would read from `chat.messages.list`), so the
     * harness can't supply it directly.
     */
    fun assistantMessageIdForToolBlock(blockId: String): String? =
        _messages.value.firstOrNull { m ->
            m.role == "assistant" && m.toolBlocks.any { it.id == blockId }
        }?.id

    /**
     * [T-android-rerun-from-tool-block-position] Re-run the conversation from
     * the exact point a specific tool_use block was about to be issued —
     * BLOCK-boundary, not turn-boundary. Keeps the blocks BEFORE the target
     * tool_use in the same assistant turn; drops the target block + every
     * later block in that turn + its tool_result + all later turns, then
     * re-runs so the model re-decides from that point.
     *
     * Ported from iOS `retryFromToolBlock` (commit 0149457e). Anchor is the
     * block's tool_use id ([blockId], which for a tool_use [AssistantBlock]
     * equals its `id`) — stable + unique, NOT a positional count, so streaming
     * / merged-turn alignment can't drift the cut point.
     *
     * Degenerate case: when the target is the FIRST real block of its turn
     * (nothing precedes it), this is equivalent to truncating at the preceding
     * user message — delegate to [retryFromMessage] (the existing whole-turn
     * path) and skip the sub-message DB rewrite.
     *
     * Android does the cut DB-first (delete rows after the trimmed assistant
     * row, then rewrite that row's parts in place via
     * [ChatRepository.updateMessageParts]) and rebuilds agentHistory from the
     * trimmed DB state. The UI is trimmed in-memory (same as
     * [retryFromMessage]'s `retainedHead`, so compact-marker graying isn't
     * disturbed). Because the agent loop persists each turn as its own row and
     * `toChatMessages` merges consecutive assistant rows into one bubble, the
     * surviving trimmed turn and the new generation coalesce on the next
     * reload — no duplicate header (iOS needed an explicit resume-into-turn
     * fix for the same; Android gets it from the merge). The thinking
     * indicator shows immediately via [runAgentLoop]'s awaiting placeholder.
     *
     * No-op (returns false) when streaming, when the message/block isn't
     * found, or when the block isn't a tool_use. The caller gates the menu
     * item with the same `!isStreaming` rule, but the guard here is the source
     * of truth.
     */
    fun rerunFromToolBlock(assistantMessageId: String, blockId: String): Boolean {
        if (_isStreaming.value) return false
        val messages = _messages.value
        val asstIdx = messages.indexOfFirst { it.id == assistantMessageId }
        if (asstIdx < 0) return false
        val asstMsg = messages[asstIdx]
        val blockIdx = asstMsg.toolBlocks.indexOfFirst { it.id == blockId }
        if (blockIdx < 0) return false
        val targetBlock = asstMsg.toolBlocks[blockIdx]
        // Only a real tool_use block anchors a block cut — its id is the
        // tool_use id we match against in agentHistory / parts_json.
        if (targetBlock.kind != "tool_use" || targetBlock.id.isBlank()) return false
        // [T-android-tool-autoscroll] Start-of-turn snap — see resume().
        _forceScrollToBottom.tryEmit(Unit)
        val targetToolUseId = targetBlock.id

        // Degenerate: nothing of substance precedes the target in this turn —
        // a block cut here is identical to truncating at the preceding user
        // message, so reuse the existing whole-turn path. "Substance" = any
        // earlier block that isn't an empty text block (mirrors iOS
        // hasPrecedingContent).
        val hasPrecedingContent = asstMsg.toolBlocks.take(blockIdx).any { blk ->
            if (blk.isText) blk.content.isNotEmpty() else true
        }
        // [T-android-rerun-from-tool-deletes-earlier-turns] The degenerate
        // shortcut is ONLY equivalent to truncating at the preceding user
        // message when there is NOTHING between that user message and this
        // assistant turn. If an EARLIER assistant turn/bubble sits right before
        // this one (asstIdx-1 is also assistant), retryFromMessage(precedingUser)
        // would delete that earlier turn's tools too — exactly the "rerun from
        // the last tool wiped the tools above it / re-ran from the very start"
        // bug (logged: historySize 29 → 3 on the 2nd consecutive rerun). In
        // that case fall through to the DB-precise cut below, which keeps every
        // row before the target row (its cutPartIdx==0 branch deletes only the
        // target row onward) and preserves the earlier turns.
        val precededByUserOnly = asstIdx == 0 || messages[asstIdx - 1].role != "assistant"
        if (!hasPrecedingContent && precededByUserOnly) {
            val userMsg = (asstIdx - 1 downTo 0).asSequence()
                .map { messages[it] }
                .firstOrNull { it.role == "user" && it.content.isNotBlank() }
                ?: return false
            Log.i(TAG, "rerunFromToolBlock degenerate → retryFromMessage(precedingUser) tuId=${targetToolUseId.take(12)}")
            retryFromMessage(userMsg.id)
            return true
        }

        val initialProvider = currentProvider
        if (initialProvider == null) {
            _error.value = "No provider configured"
            return false
        }
        val claimToken = Any()
        var sendEpoch = -1L
        if (!claimStreamingSlot(_isStreaming) {
                streamingClaimToken = claimToken
                streamEpoch++
                streamingClaimEpoch = streamEpoch
                sendEpoch = streamingClaimEpoch
                _isStreaming.value = true
            }
        ) return false
        _canResume.value = false
        _fallbackContinue.value = _fallbackContinue.value.clear()
        _error.value = null

        // T149 parity: revoke memory_writes in the parts we're about to drop
        // so the on-disk daily log doesn't keep entries the user rewound past.
        // The dropped range is: the target turn's blocks FROM the target
        // onward (the target tool_use itself + any later same-turn blocks) +
        // every later message. The surviving earlier blocks of the target turn
        // are kept, so they're excluded.
        val droppedTargetTail = asstMsg.copy(
            toolBlocks = asstMsg.toolBlocks.drop(blockIdx),
        )
        val deletedMessages = listOf(droppedTargetTail) +
            messages.subList(asstIdx + 1, messages.size).toList()

        AppLogger.info(TAG_STREAM, "rerunFromToolBlock _isStreaming=true (sync, sid=$activeSessionId)")

        // [dv29-B01] Hold the setup shell in sendShellJob so cancelStream() can
        // kill the whole turn (same shape/rationale as sendMessage / resume).
        sendShellJob = viewModelScope.launch(Dispatchers.IO) {
            var streamLaunched = false
            try {
                val sid = realSessionId.takeIf { it.isNotEmpty() } ?: sessionId

                // Locate the DB assistant row holding the target tool_use, and
                // the parts-array index of that tool_use within it.
                val dbMessages = chatRepository.loadMessages(sid)
                var cutRow: MessageEntity? = null
                var cutPartIdx = -1
                outer@ for (entity in dbMessages) {
                    if (entity.role != "assistant") continue
                    val arr = try { org.json.JSONArray(entity.partsJson) } catch (_: Exception) { continue }
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optString("type") != "toolUse") continue
                        val tuId = o.optJSONObject("value")?.optString("toolUseId") ?: ""
                        if (tuId == targetToolUseId) {
                            cutRow = entity
                            cutPartIdx = i
                            break@outer
                        }
                    }
                }
                val row = cutRow
                if (row == null || cutPartIdx < 0) {
                    // Anchor not in DB (shouldn't happen for a rendered tool
                    // block). Abort cleanly without a half-applied truncation.
                    Log.w(TAG, "rerunFromToolBlock: toolUseId ${targetToolUseId.take(12)} not found in DB — aborting")
                    return@launch
                }

                // Trim the row's parts to those strictly before the target
                // tool_use, preserving array order (parts_json mirrors block
                // order). An assistant turn may hold text + several tool_use
                // parts; we keep everything ahead of the matched index.
                val srcArr = org.json.JSONArray(row.partsJson)
                val keptArr = org.json.JSONArray()
                for (i in 0 until cutPartIdx) keptArr.put(srcArr.get(i))

                if (cutPartIdx == 0) {
                    // Nothing precedes the target in its DB row — trimming would
                    // leave an empty assistant row. Drop the whole row instead
                    // (keepCount = its sort_order). The UI degenerate guard
                    // above normally catches this, but a merged-bubble layout
                    // could route a first-in-row tool_use here; handle it so we
                    // never persist a phantom empty assistant message.
                    chatRepository.deleteMessagesAfter(sid, row.sortOrder)
                    Log.i(TAG, "rerunFromToolBlock cut at row start (empty trim) tuId=${targetToolUseId.take(12)} keepCount=${row.sortOrder} row=${row.id.take(8)}")
                } else {
                    // Delete every row after the trimmed assistant row, then
                    // rewrite the trimmed row in place. deleteMessagesAfter
                    // keeps rows with sort_order < keepCount, so keepCount =
                    // thisRow.sortOrder + 1 drops the following tool_result row
                    // + all later turns while keeping (then overwriting) this one.
                    chatRepository.deleteMessagesAfter(sid, row.sortOrder + 1)
                    chatRepository.updateMessageParts(row.id, keptArr.toString())
                    // [R5-C C-C-04①] Sub-message cut: the row SURVIVES (rewritten
                    // in place), so its primary key stays in agentHistory and
                    // `dropCompactMarkerIfRewound` — "no anchor among the live
                    // ids" — reads this rewind as intact. But if the compaction
                    // marker folded the history up to and INCLUDING this row
                    // (`lastCompactedMessageId`, the v2 authoritative anchor),
                    // its summary now describes the tool call and turns this cut
                    // just dropped. Drop it explicitly here; the deleted-row case
                    // below is still covered by dropCompactMarkerIfRewound. The
                    // predicate-level fix ("this row's content was truncated")
                    // belongs to ChatSessionLifecycle (C1) — see the fix report's
                    // division-of-labour note.
                    dropCompactMarkerIfAnchoredOnRow(sid, row.id)
                    Log.i(TAG, "rerunFromToolBlock sub-message cut tuId=${targetToolUseId.take(12)} keepCount=${row.sortOrder + 1} partIdx=$cutPartIdx trimmedRow=${row.id.take(8)}")
                }

                // T149 parity: revoke memory writes in the dropped range.
                revokeMemoryWritesInDeletedMessages(deletedMessages)

                // Trim the UI in-memory (same approach as retryFromMessage's
                // `_messages.value = retainedHead`, which doesn't reload from
                // DB and so doesn't disturb compact-marker graying): keep the
                // target assistant message with only its blocks BEFORE the
                // target, and drop every later message. Block trim mirrors the
                // parts trim above so UI ↔ history stay in lockstep.
                withContext(Dispatchers.Main) {
                    val cur = _messages.value
                    val ai = cur.indexOfFirst { it.id == assistantMessageId }
                    if (ai >= 0) {
                        val keptBlocks = cur[ai].toolBlocks.take(blockIdx)
                        if (keptBlocks.isEmpty()) {
                            // [T-android-rerun-from-tool-deletes-earlier-turns]
                            // Target was the first block of its bubble — the DB
                            // side dropped the whole row (cutPartIdx==0). Drop
                            // the bubble in the UI too instead of leaving an
                            // empty assistant message; earlier bubbles (the
                            // turns that precede this one) are preserved by
                            // subList(0, ai).
                            _messages.value = cur.subList(0, ai).toList()
                        } else {
                            // Recompute `content` from the surviving text blocks
                            // so it doesn't keep text the renderer just dropped.
                            // The chat list renders ordering from toolBlocks, but
                            // `content` feeds previews / copy, so keep it in sync.
                            val keptText = keptBlocks.filter { it.isText }
                                .joinToString("") { it.content }
                            val trimmed = cur[ai].copy(
                                content = keptText,
                                toolBlocks = keptBlocks,
                                isStreaming = false,
                            )
                            _messages.value = cur.subList(0, ai).toList() + trimmed
                        }
                    }
                    // [fix/same-class-cleanup] Same re-attach as
                    // retryFromMessage and the loadSession tail: this
                    // truncation rewound past queued bubbles (they sit at the
                    // tail), but their _promptQueue entries survive — the
                    // bubble vanishes from the UI while the queue keeps it
                    // (invisible, not withdrawable, fires on the next drain).
                    // Re-attach so a queued prompt the rerun swept past stays
                    // visible and cancellable.
                    val droppedQueued = _promptQueue.value.filter { q ->
                        _messages.value.none { it.queuedPromptId == q.id }
                    }
                    if (droppedQueued.isNotEmpty()) {
                        _messages.value = _messages.value + droppedQueued.map { queuedPromptBubble(it) }
                    }
                }
                val keptIds = _messages.value.mapTo(mutableSetOf()) { it.id }
                retainStreamFlushStates(keptIds)
                if (_streamingById.value.isNotEmpty()) {
                    _streamingById.value = _streamingById.value.filterKeys { it in keptIds }
                }

                // Rebuild agentHistory from the trimmed DB state.
                agentHistory.clear()
                toolLoopDetector.reset()
                // [dv1101-review F-01] Rewinding to a tool block abandons the
                // branch that got stopped — the new attempt starts clean.
                ToolLoopScope.onUserTurn(sid)
                for (entity in chatRepository.loadMessages(sid)) {
                    agentHistory.add(entity.toLLMMessage())
                }
                // [FIX-R4-P F-05/F-02] Block-boundary rerun is a rewind too:
                // everything from the target block onward was deleted, so a
                // marker anchored there summarizes removed turns, and the
                // pressure reading describes the pre-rewind transcript.
                dropCompactMarkerIfRewound(sid)
                resetContextPressureState()

                streamLaunched = runRerunStreamTail(initialProvider, "rerunFromToolBlock", sendEpoch, claimToken)
            } finally {
                if (!streamLaunched) {
                    // [T-stale-finally-vs-new-claim] Only clear under our own claim.
                    synchronized(_isStreaming) {
                        if (sendEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                            AppLogger.info(TAG_STREAM, "rerunFromToolBlock _isStreaming=false (setup aborted)")
                            _isStreaming.value = false
                        } else {
                            AppLogger.info(TAG_STREAM, "rerunFromToolBlock _isStreaming=false SKIPPED (superseded; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch)")
                        }
                    }
                }
            }
        }
        return true
    }

    /**
     * Retry from a specific user message: truncate all messages after it
     * (including the assistant response), rebuild agent history, and resend.
     * Mirrors iOS's edit/retry behavior — no duplicate user messages.
     */
    fun retryFromMessage(messageId: String) {
        if (_isStreaming.value) return
        _canResume.value = false
        _fallbackContinue.value = _fallbackContinue.value.clear()
        // T7-A: 观察 —— 用户请求重试消息（开启新 run；旧 run 若已关闭则事件落空无害）
        traceObserver.t7Retry(
            operationType = "user_retry",
            operationName = null,
            safetyLevel = null,
            outcome = AgentTraceRecorder.OUTCOME_SAFE_TO_RETRY,
            reason = "retryFromMessage",
            attempt = null,
            maxAttempts = null,
            willRetry = true,
        )
        val messages = _messages.value
        val index = messages.indexOfFirst { it.id == messageId }
        if (index < 0) return
        val message = messages[index]
        // [T-android-tool-autoscroll] Start-of-turn snap — see resume().
        _forceScrollToBottom.tryEmit(Unit)
        // [B-05 deep-audit-1037] The old guard was content-only: a pure
        // attachment message (blank caption, attachments present) could never
        // be retried. The verdict goes through the ONE shared predicate.
        if (message.role != "user" ||
            !userRowHasVisibleContent(message.content, message.imageUris, message.attachmentUris)
        ) return

        val initialProvider = currentProvider
        if (initialProvider == null) {
            _error.value = "No provider configured"
            return
        }
        val provider: LLMProvider = initialProvider
        val claimToken = Any()
        var sendEpoch = -1L
        if (!claimStreamingSlot(_isStreaming) {
                streamingClaimToken = claimToken
                streamEpoch++
                streamingClaimEpoch = streamEpoch
                sendEpoch = streamingClaimEpoch
                _isStreaming.value = true
            }
        ) return
        _error.value = null

        // T149: snapshot messages about to be truncated so we can revoke any
        // memory_write tool blocks they contain. Without this, a retry leaves
        // the on-disk daily log with entries the user has just rewound past.
        val deletedMessages = messages.subList(index + 1, messages.size).toList()

        // Truncate UI messages: keep up to and including this user message.
        // T189: if the retried bubble was still in the queued state (manual
        // retry of a queued message before resumeQueueAfterCancel's grace
        // window — or fallback when auto-resume is disabled), flip it out of
        // queued visuals and drop its queue entry so the upcoming send
        // doesn't double up against a later auto-drain.
        val retainedHead = messages.subList(0, index + 1).map { m ->
            if (m.id == messageId && m.isQueued) {
                m.queuedPromptId?.let { pid ->
                    _promptQueue.value = _promptQueue.value.filterNot { it.id == pid }
                }
                m.copy(isQueued = false, queuedPromptId = null)
            } else m
        }
        _messages.value = retainedHead
        // [fix/same-class-cleanup] The truncation above rewound past queued
        // bubbles too (they sit at the tail of _messages), but their
        // _promptQueue entries SURVIVE — the bubble vanishes from the UI
        // while the queue keeps it: invisible, not withdrawable (the
        // withdraw button lives on the bubble), and it fires later when the
        // drain runs. Mirror the reload path's re-attach
        // (loadSession tail) so a queued prompt the rewind swept past stays
        // visible and cancellable — same fix, another entry point.
        val droppedQueued = _promptQueue.value.filter { q ->
            _messages.value.none { it.queuedPromptId == q.id }
        }
        if (droppedQueued.isNotEmpty()) {
            _messages.value = _messages.value + droppedQueued.map { queuedPromptBubble(it) }
        }
        // T-streaming-side-channel: scrub stream deltas pointing at
        // messages we just truncated so they can't resurface later.
        val keptIds = retainedHead.mapTo(mutableSetOf()) { it.id }
        retainStreamFlushStates(keptIds)
        if (_streamingById.value.isNotEmpty()) {
            _streamingById.value = _streamingById.value.filterKeys { it in keptIds }
        }

        revokeMemoryWritesInDeletedMessages(deletedMessages)

        AppLogger.info(TAG_STREAM, "retry _isStreaming=true (sync, sid=$activeSessionId)")

        // [dv29-B01] Hold the setup shell in sendShellJob — see rerunFromToolBlock.
        sendShellJob = viewModelScope.launch(Dispatchers.IO) {
            // If setup throws before the inner streamJob is launched, the
            // streaming flag would be stuck true forever. Reset on the
            // unhappy paths; happy path resets in the streamJob's tail.
            var streamLaunched = false
            try {
            val sid = realSessionId.takeIf { it.isNotEmpty() } ?: sessionId

            // Find the DB sort_order cutoff for this user message.
            // UI visible user messages are the N-th user msg with actual text content.
            // Count which visible user message this is (0-based).
            val visibleUserIndex = messages.subList(0, index + 1).count { it.role == "user" } - 1
            val dbMessages = chatRepository.loadMessages(sid)
            // Walk DB rows, counting visible user messages (those with non-toolResult text)
            var visibleUserCount = 0
            var cutoffSortOrder = -1
            for (entity in dbMessages) {
                if (entity.role == "user") {
                    // Check if this user message has visible text (not toolResult-only).
                    // [T-ios-retry-anchor-synthetic-user] Synthetic user rows the
                    // agent loop persists WITHOUT a UI bubble — resume()'s
                    // stop-continue "<system-reminder>" message — must not count,
                    // or the cutoff anchors one user message too early and the
                    // retried bubble (plus the whole last turn) is silently
                    // dropped from the rebuilt history (mirrors the iOS fix).
                    // [B-05 deep-audit-1037] One shared predicate with
                    // truncateBeforeEdit: the old text-only copy disagreed with
                    // the edit path's XML-stripped count for pure-attachment
                    // rows (non-blank XML inventory text vs stripped-blank), so
                    // the two cutoffs landed on different rows. A mediaRef part
                    // (an attachment) IS a visible user turn.
                    val hasText = userPartsJsonHasVisibleContent(entity.partsJson)
                    if (hasText) {
                        if (visibleUserCount == visibleUserIndex) {
                            cutoffSortOrder = entity.sortOrder + 1
                            break
                        }
                        visibleUserCount++
                    }
                }
            }
            if (cutoffSortOrder >= 0) {
                chatRepository.deleteMessagesAfter(sid, cutoffSortOrder)
            }

            // Rebuild agentHistory from remaining DB messages
            agentHistory.clear()
            toolLoopDetector.reset()
            // [dv1101-review F-01] Retry is a rewind, not "the same loop again":
            // without this the guard a stopped turn installed would refuse every
            // managed action of the retried attempt — the standard recovery
            // gesture would be the one thing that cannot recover.
            ToolLoopScope.onUserTurn(sid)
            val remaining = chatRepository.loadMessages(sid)
            for (entity in remaining) {
                agentHistory.add(entity.toLLMMessage())
            }
            // [FIX-R4-P F-05] The retry deleted everything after the message
            // we are re-answering. A compaction marker anchored inside the
            // deleted range is now a summary of turns the user just removed —
            // and `loadSession()`'s createdAt heal would even re-anchor it to
            // the truncated tail and PERSIST that, so the deleted content keeps
            // coming back as context. Drop it here instead of at load time.
            // [FIX-R4-P F-02] Same rewind: the pressure reading described the
            // longer transcript that no longer exists.
            dropCompactMarkerIfRewound(sid)
            resetContextPressureState()

            streamLaunched = runRerunStreamTail(provider, "retryFromMessage", sendEpoch, claimToken)
            } finally {
                if (!streamLaunched) {
                    // [T-stale-finally-vs-new-claim] Only clear under our own claim.
                    synchronized(_isStreaming) {
                        if (sendEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                            AppLogger.info(TAG_STREAM, "retry _isStreaming=false (setup aborted)")
                            _isStreaming.value = false
                        } else {
                            AppLogger.info(TAG_STREAM, "retry _isStreaming=false SKIPPED (superseded; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch)")
                        }
                    }
                }
            }
        }
    }

    /**
     * T187: enter edit mode for [messageId]. Returns the cleaned text the
     * caller should drop into the composer (with any
     * `<user-attached-files>` XML stripped), or null when the message
     * cannot be edited (streaming in progress, message missing, or not
     * a user turn). Setting `_editingMessageId` is what flips the
     * composer into edit-mode UI; the next sendMessage call sees the
     * non-null id and truncates the conversation from that point.
     * Mirrors iOS AIChatViewModel.editMessage(_:) (L2468).
     */
    fun editMessage(messageId: String): String? {
        if (_isStreaming.value) return null
        val msg = _messages.value.firstOrNull { it.id == messageId } ?: return null
        if (msg.role != "user") return null
        var text = msg.content
        val startIdx = text.indexOf("<user-attached-files>")
        if (startIdx >= 0) {
            val endTag = "</user-attached-files>"
            val endIdx = text.indexOf(endTag, startIdx)
            text = if (endIdx >= 0) {
                (text.substring(0, startIdx) + text.substring(endIdx + endTag.length)).trim()
            } else {
                text.substring(0, startIdx).trim()
            }
        }
        // [T-edit-resend-attachment-loss-1008] Re-stage this turn's persisted
        // attachments into the composer. sendMessage() sources attachments
        // solely from _attachments (the composer), and truncateBeforeEdit()
        // deletes the original DB row — whose mediaRef parts carried the
        // file:// URIs — so without this the edited resend silently loses
        // every attachment (text survives, files vanish). The pure mapping
        // (restageEditAttachments, JVM-tested) walks attachmentNames in the
        // persisted image-first order; dead files are skipped (the send path
        // would skip them anyway).
        val restaged = restageEditAttachments(
            attachmentNames = msg.attachmentNames,
            imageUris = msg.imageUris,
            attachmentUris = msg.attachmentUris,
            fileExists = { path -> path?.let { java.io.File(it).exists() } == true },
        )
        // Snapshot-once / restore-on-cancel: while editing, the composer
        // REPRESENTS the edited turn (restaged attachments replace whatever
        // was staged). cancelEdit() puts the pre-edit staging back; a
        // successful send consumes both (cleared below + by the send path).
        if (_preEditAttachments.value == null) {
            _preEditAttachments.value = _attachments.value
        }
        // [incr1116-B F-05] Same snapshot-once rule for the paste chips: the row
        // visible while editing A is A's refolded chip, so editing B without
        // leaving A must never carry it over.
        // [incr1117-B F-03] …and the live chips are CLEARED on entry, the way
        // the attachment branch above replaces `_attachments` with the restaged
        // set — snapshot alone left the draft's own blocks in the buffer. While
        // editing, the composer represents this turn; the draft's chips wait in
        // the snapshot and come back on cancelEdit().
        //
        // [incr1117-B F-03] Re-entry (editing B without leaving A) must NOT
        // restore the snapshot. The draft's chips were parked in
        // `_preEditPastes` precisely so they stay out of the edited turn;
        // putting them back made the refold below append B's own block AFTER
        // them — two chips on screen, and `expandPastedTextWithSplit` (which
        // consumes every detached block) wrote the user's UNSENT draft paste
        // into history message B. Entry — first or repeated — always means
        // "snapshot once, live row empty"; only cancelEdit() hands the snapshot
        // back.
        val entry = editPastesOnEnter(_pastedTexts.value, _preEditPastes.value)
        _preEditPastes.value = entry.snapshot
        _pastedTexts.value = entry.live
        _attachments.value = restaged.map { r ->
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(
                    r.uri.path?.substringAfterLast('.')?.lowercase() ?: "",
                ) ?: "application/octet-stream"
            InputAttachment(
                fileName = r.fileName,
                uri = r.uri,
                mimeType = mime,
                kind = if (r.isImage) InputAttachment.Kind.IMAGE
                       else InputAttachment.Kind.DOCUMENT,
            )
        }
        if (restaged.isNotEmpty()) {
            AppLogger.info(TAG_STREAM, "✏️ editMessage restaged ${restaged.size} attachment(s)")
        }
        _editingMessageId.value = messageId
        // [fix/fold-paste-split-1114] Re-fold the paste half before it reaches
        // the composer.
        //
        // Editing a message that carried a 15K paste used to dump all 15K into
        // the input field (the edit prefill bypasses `foldLongPasteIfNeeded`,
        // which only runs on user edits): the caret fell off the bottom, the
        // field scrolled for pages, and the typed instruction — the part being
        // edited — was pushed out of sight. The paste is material, not something
        // anyone edits, so it goes back into the chip row exactly as a fresh
        // paste would, and the composer shows the prompt.
        //
        // Only when the row HAS a paste boundary: a legacy row (or a body with
        // no paste) keeps the old whole-text prefill, because guessing where to
        // cut is how a user loses text they were trying to edit.
        var prefill = text
        var refolded = false
        msg.pasteStartIndex?.let { at ->
            val halves = splitMessageBody(text, at)
            val paste = halves.paste
            if (paste != null && isLongPastedText(paste)) {
                stashPastedText(paste, inlineMarker = false)
                prefill = halves.prompt
                refolded = true
            }
        }
        AppLogger.info(TAG_STREAM, "✏️ editMessage id=${messageId.take(8)} text=${prefill.length}ch (paste refolded=$refolded)")
        return prefill
    }

    /**
     * T187: leave edit mode without sending. Just clears the id flag —
     * caller (ChatScreen) is responsible for clearing inputText. iOS
     * parity: AIChatViewModel.cancelEdit (L2522).
     */
    fun cancelEdit() {
        if (_editingMessageId.value != null) {
            AppLogger.info(TAG_STREAM, "✏️ cancelEdit")
        }
        // [T-edit-resend-attachment-loss-1008] Restore whatever the composer
        // was staging before edit mode started (snapshot-once /
        // restore-on-cancel; _attachments may have been replaced by the
        // restage in editMessage()).
        _preEditAttachments.value?.let { _attachments.value = it }
        _preEditAttachments.value = null
        // [incr1116-B F-05] Drop the chips this edit re-folded; leaving them
        // would append the same block to the next message the user sends.
        // [incr1118 D1-F02] …and hand the draft's own chips back in the shape
        // the composer can still honour: an INLINE chip is only expandable
        // while its `[Pasted#N]` literal is in the text, and the exit path
        // clears the text (the edit prefill was never the draft). Restoring it
        // as inline left a chip whose content no send could resolve —
        // `expandPastePlaceholders` matches literals, `appendUnlinkedPastes`
        // only takes detached rows — i.e. a visible chip that silently dropped
        // its text. See [pastesAfterCancelEdit].
        _preEditPastes.value?.let { snapshot ->
            _pastedTexts.value = pastesAfterCancelEdit(snapshot, _inputText.value)
        }
        _preEditPastes.value = null
        _editingMessageId.value = null
    }

    /**
     * [incr1118 D2-F02] The blocks a "Move to…" must carry besides the text.
     *
     * Read against the composer's live text: a `[Pasted#N]` literal still on
     * screen is carried BY [expandPastedText] inside the transfer payload, so
     * only the rows with no literal left (detached paste, orphan row) need to
     * travel as chips. Kept here (not at the call site) so the move call stays
     * compact — the composer-clear criteria measure the distance from the stash
     * call to the clear funnel.
     */
    fun pastesForMove(composerText: String): List<PastedText> =
        pastesCarriedByMove(_pastedTexts.value, composerText)

    /**
     * [incr1118 D1-F02] The draft's folded chips, for the one caller that has to
     * hand them back AFTER clearing the composer.
     *
     * The exit-edit pill is three steps and the middle one is destructive:
     * remember the chips → [cancelEdit] (restores attachments + the snapshot) →
     * the composer's clear funnel (which drops the paste buffer by design, audit
     * P1-C). Anything still needed after that has to be read before it.
     */
    fun peekPreEditPastes(): List<PastedText> = _preEditPastes.value.orEmpty()

    /**
     * [incr1118 D1-F02] Put back the chips read by [peekPreEditPastes], once the
     * composer has been cleared.
     *
     * They come back in the only shape a send can still expand after that clear:
     * detached. Their `[Pasted#N]` literals died with the edit prefill, so an
     * inline row would render a chip whose content no path can resolve — the
     * exact silent-loss shape this finding is about.
     */
    fun restoreDraftPastesAfterClear(pastes: List<PastedText>) {
        if (pastes.isEmpty()) return
        val restored = pastesAfterCancelEdit(pastes, _inputText.value)
        if (restored.isEmpty()) return
        val restoredIds = restored.mapTo(mutableSetOf()) { it.id }
        _pastedTexts.value = restored + _pastedTexts.value.filterNot { it.id in restoredIds }
    }

    /**
     * Queue a prompt to be injected into the currently running agent loop.
     * The message appears immediately with isQueued=true; when the current
     * agent loop finishes, drainQueuedPrompts() consumes the queue.
     * Mirrors iOS AIChatViewModel.enqueuePrompt().
     */
    fun enqueuePrompt(text: String) {
        enqueuePromptIfStreaming(text)
    }

    /** Returns true only when the prompt was accepted into the active queue. */
    private fun enqueuePromptIfStreaming(text: String): Boolean {
        val trimmed = text.trim()
        val pendingAttachments = _attachments.value
        if ((trimmed.isBlank() && pendingAttachments.isEmpty()) || !_isStreaming.value) return false

        val prompt = QueuedPrompt(
            id = "queued_${System.currentTimeMillis()}_${(Math.random() * 1_000_000).toInt()}",
            text = trimmed,
            attachments = pendingAttachments,
        )
        _promptQueue.value = _promptQueue.value + prompt

        // [fix/compact-revert-drops-queued] Bubble shape extracted to
        // queuedPromptBubble() — the reload re-attach path
        // (reloadSessionFromDb) renders through the same builder so the
        // two can't drift.
        _messages.value = _messages.value + queuedPromptBubble(prompt)
        clearAttachments()
        // [incr1117-B F-05] Handing the draft to the running agent loop consumes
        // it — the share arm is spent too, otherwise the "Move to…" capsule
        // stays armed and reappears over the next draft the user types.
        if (_hasInjectedShareContent.value) _hasInjectedShareContent.value = false
        Log.i(TAG, "Enqueued prompt (${trimmed.length}ch, ${pendingAttachments.size} attachments), queue=${_promptQueue.value.size}")
        return true
    }

    /** Remove a queued prompt and its chat message by prompt id. */
    fun removeQueuedPrompt(promptId: String) {
        _promptQueue.value = _promptQueue.value.filterNot { it.id == promptId }
        _messages.value = _messages.value.filterNot { it.queuedPromptId == promptId }
    }

    /** Withdraw a queued message before it gets injected into the agent loop. */
    fun withdrawQueuedMessage(messageId: String) {
        val msg = _messages.value.firstOrNull { it.id == messageId } ?: return
        if (!msg.isQueued) return
        val pid = msg.queuedPromptId ?: return
        _promptQueue.value = _promptQueue.value.filterNot { it.id == pid }
        _messages.value = _messages.value.filterNot { it.id == messageId }
        Log.i(TAG, "Withdrew queued message, queue=${_promptQueue.value.size}")
    }

    /**
     * [T-consecutive-user-bridge] Enforce the provider protocol invariant
     * "roles must alternate" *) just before appending a user message to
     * [agentHistory] from a *fresh* entry point ([sendMessage] or
     * [drainQueuedPrompts]).
     *
     * Normally those entry points follow a completed assistant turn, so the
     * tail is already an assistant message and this is a no-op. But when the
     * preceding agent loop was interrupted (user Stop) or capped
     * (MAX_AGENT_TURNS) *after* a tool_result landed — tool results are
     * persisted to agentHistory as role=USER messages — the tail can be a
     * user(tool_result). Blindly appending another user then yields:
     *
     *   - Anthropic: hard 400 `roles: must alternate between "user" and
     *     "assistant"`.
     *   - OpenAI: two consecutive "user" roles merged into one message,
     *     silently swallowing the tool_result's pairing semantics.
     *
     * Fix: if the tail is a user message, inject a lightweight assistant
     * bridge (agentHistory-only, never persisted — same pattern as
     * [injectQueuedPromptsAsNewTurn], which guards the mid-loop queued
     * interrupt for exactly this reason) so the appended user starts a clean
     * turn. Pure logic lives in the top-level
     * [ensureRoleAlternationBeforeUserAppend] so it is JVM-testable.
     */
    internal fun ensureTrailingRoleAlternativeBeforeUserAppend() {
        if (agentHistory.lastOrNull()?.role == LLMMessage.Role.USER) {
            Log.w(TAG, "append user whose history tail is user (tool_result likely) — injecting assistant bridge")
        }
        ensureRoleAlternationBeforeUserAppend(agentHistory)
    }

    /**
     * [T-android-queued-message-interrupt-on-toolclose] Mid-tool-loop
     * interrupt: take everything in [_promptQueue] right now, finalize the
     * just-finished assistant bubble in the UI, persist a fresh user
     * message carrying the queued text + attachments, append an assistant
     * "bridge" entry into [agentHistory] (so Anthropic's
     * mergeConsecutiveSameRole doesn't fold the queued user msg into the
     * preceding tool_result), and spawn a new assistant placeholder for
     * the next iteration's response.
     *
     * Returns an [InjectedTurn] carrying the new assistantId (which the
     * caller swaps into its loop-scope `assistantId` before `continue`-ing
     * the agent loop), or `null` if every queued prompt was empty after
     * attachment processing (caller falls through to a normal next-turn
     * dispatch in that case).
     *
     * Mirrors iOS `injectQueuedPromptsAsNewTurn`
     * (AIChatViewModel.swift:2794). Unlike iOS we don't persist the bridge
     * entry — its sole purpose is to break up the consecutive-user run for
     * the next API call; chat history reconstruction would just hide it.
     */
    // [FE-5 route C step 3] Loop-session queue types — InjectedTurn moved to
    // AgentLoopHost.kt (the engine returns/consumes it); the VM keeps its own
    // alias-free references. The old private nested data class is gone.

    /**
     * [W1118-COMPOSER F-06] Hand the user's text back after a send is REFUSED.
     *
     * The send contract is "ChatInputArea clears the composer first, then calls
     * sendMessage", so every refusal owes the text back. A bare `setInputText`
     * restores only the ViewModel string and leaves the FIELD and the caret
     * alone: the mirror then put the text back with the caret at index 0, and
     * did nothing at all while an IME was dictating (the mirror is suppressed
     * then), leaving the user with an empty box over a ViewModel that still held
     * the message. Routing it through the composer's intent channel writes both
     * copies AND lands the caret where it was when he sent.
     *
     * One shared function, not three copies: the three refusal branches are
     * exactly the "multi-entry, one contract" surface that drifts, and the shape
     * test that guards them measures a bounded window — a 15-line rationale at
     * each call site pushes the statement out of that window and the arm fails
     * for the wrong reason.
     */
    private fun restoreComposerAfterRefusal(text: String) {
        requestComposerCommand(
            ComposerCommand.ReplaceText(text = text, caretOverride = text.length),
        )
    }

    /**
     * Send or queue a user prompt.
     *
     * [SendAdmission] distinguishes a live turn from a prompt accepted into
     * the preempt queue. Headless session dispatch must use this admission
     * result instead of sampling the global streaming flag during hand-off.
     */
    internal fun sendMessage(rawText: String, pasteStartIndex: Int? = null): SendAdmission {
        // [feat/paste-fold-marker] Folded pastes come back BEFORE anything else
        // reads the text: this function is the single funnel for the UI (send
        // button, Enter/swipe), the debug RPC and the headless runner, so
        // expanding here covers every persistence path at once. The expansion
        // is single-pass over the original string (see
        // [expandPastePlaceholders]) and drops exactly the entries it consumed.
        // Unknown ids survive as literal text — a send must never fail because
        // of a marker nobody minted; the composer-side guard is what stops a
        // restored draft from shipping one silently.
        val text = Utf16Sanitizer.sanitize(expandPastedText(rawText))
        // [fix/fold-paste-split-1114] Where the pasted block starts, in `text`
        // coordinates. The composer computes the split while expanding (that is
        // the last moment the block and the typed body are still separable);
        // `sendMessage` re-derives the index here so the persisted offset can
        // never disagree with the persisted text.
        //
        // Verified by content, not by arithmetic: `Utf16Sanitizer.sanitize` can
        // drop a lone surrogate, which would shift a raw offset by one and cut
        // the prompt in the wrong place. Sanitizing the paste half and requiring
        // the result to be a SUFFIX of `text` makes a mis-computed offset fall
        // back to "one body" (the pre-fix behaviour) instead of corrupting the
        // split.
        val pasteSplitInText: Int? = run {
            val rawSplit = pasteStartIndex ?: return@run null
            val halves = splitMessageBody(rawText, rawSplit)
            val paste = halves.paste ?: return@run null
            val sanitizedPaste = Utf16Sanitizer.sanitize(paste)
            if (sanitizedPaste.isEmpty() || !text.endsWith(sanitizedPaste)) return@run null
            val at = text.length - sanitizedPaste.length
            // Require at least the joiner ("\n\n") plus one prompt char, so the
            // bubble never renders an empty prompt with everything folded.
            if (at < 2) return@run null
            at
        }
        // [backlog #1 / fix/utf16-lone-surrogate] User input is one of the two
        // text boundaries into the app (the other is the provider stream): a
        // clipboard paste can carry an unpaired UTF-16 surrogate, which later
        // trips strict encoders far away from the source. The sanitize above
        // runs on the EXPANDED text, so the folded block is covered too; use
        // `text` for every downstream path, queue included.
        // [mem-spike-diag] 用户发送是三条高开销路径的起点：会话加载 ->
        // 上下文构建（phase:build-request）-> 流式渲染。这里只标起点，让日志
        // 能把「发消息之后」的内存曲线按会话对齐（2026-09-13 16:54 那次尖峰
        // 全程没有 cmd 记录，就是缺了起点标记才只能靠时间猜）。
        com.rikkaminis.app.diagnostics.MemorySpikeRecorder.onEvent(
            "ui:send",
            "session=${SessionIdAliases.resolve(sessionId)} chars=${text.length} attachments=${_attachments.value.size} streaming=${_isStreaming.value}",
        )
        val trimmed = text.trim()
        // [fix/fold-paste-split-1114] Same offset, rebased onto `trimmed` —
        // `trim()` can drop leading whitespace, which would move the boundary.
        val pasteSplitInTrimmed: Int? = pasteSplitInText?.let { at ->
            val lead = text.length - text.trimStart().length
            (at - lead).takeIf { it in 1 until trimmed.length }
        }
        // While streaming, enqueue instead of silently dropping (iOS: send vs enqueuePrompt).
        if (_isStreaming.value) {
            // [FIX-R4-P F-13] An edit is a REWRITE of the transcript, not a new
            // turn. Queueing it — the branch below — appends the edited text as
            // a fresh message at the tail, never runs the truncation the edit
            // implies, and never consumes `_editingMessageId` (that happens far
            // below, past this early return), so the "Editing message" banner
            // sticks until the user cancels it manually. The state IS reachable
            // even though editMessage() refuses to start editing mid-stream: a
            // queued drain / resume can start a turn while the user is already
            // editing. Refuse to queue in that case, keep the edit state intact
            // and put the text back in the composer (ChatInputArea clears the
            // field before calling us), so nothing is lost.
            if (_editingMessageId.value != null) {
                appendSystemInfo(
                    text = context.getString(R.string.sysmsg_edit_wait_stream),
                    iconKind = "info",
                )
                restoreComposerAfterRefusal(text)
                return SendAdmission.REJECTED
            }
            val queued = enqueuePromptIfStreaming(text)
            if (!queued) return SendAdmission.REJECTED
            // [T-user-message-preempts-agent] User messages win over the
            // running agent task: immediately cancel the in-flight stream so
            // the queued prompt drains as a fresh turn (cancelStream() ->
            // resumeQueueAfterCancel()) instead of sitting behind however
            // many tool calls the current plan still has.
            //
            // Previously the queued bubble waited for the agent loop to reach
            // its post-tool-result QueueInterrupt checkpoint, which is far
            // from "now" when a single tool call is long-running (yt-dlp,
            // gradle, gh release upload...) — so the user's message could be
            // visibly delayed for minutes while the task kept going. The user
            // had to manually tap Stop first, THEN the queue drained.
            // Now sending IS the preempt: same cancel semantics as the Stop
            // button (stream job killed, current shell stopped), and the
            // injected bridge tells the model to decide for itself whether
            // the abandoned task should continue after addressing the new
            // message.
            cancelStream()
            return SendAdmission.QUEUED
        }
        // T180: allow attachments-only sends (no caption). Mirrors iOS, where
        // an empty text + non-empty attachments still produces a valid user
        // message. Without this an image-only "look at this" send dropped.
        if (trimmed.isBlank() && _attachments.value.isEmpty()) return SendAdmission.REJECTED
        if (_isCompacting.value) {
            appendSystemInfo(
                text = context.getString(R.string.sysmsg_wait_compact),
                iconKind = "compact",
            )
            // [incr1118 D1-F04] A refused send must hand the composer back.
            // ChatInputArea clears the field (and the paste buffer) BEFORE it
            // calls us — that is the send contract, and every other early
            // return honours it by re-stashing ([R5-C C-C-05] edit, the
            // context-exhausted dialog's pending stash, the queued-prompt
            // path). This branch returned bare, so a wall of text the user just
            // typed (or a paste it had already expanded) was dropped in
            // exchange for an inline "wait for compaction" notice.
            restoreComposerAfterRefusal(text)
            return SendAdmission.REJECTED
        }
        // Context pressure check — warns at the needsCompact threshold but
        // BLOCKS the send at the exhausted threshold (mirroring iOS's
        // compact-before-send dialog). /compact folds history to continue.
        // [T-context-exhausted-dialog] On EXHAUSTED we don't just drop the
        // send: stash the pending message and ask the user via dialog whether
        // to start a new session / clear chat / cancel (iOS 'Context Full'
        // alert parity) instead of leaving them stranded behind an inline
        // "Send blocked" notice.
        //
        // [R5-C C-C-05] An edit send REWRITES the transcript tail, so the
        // pressure these gates read (`_lastTurnContextTokens` from the last
        // turn of the FULL history) describes turns this send is about to
        // delete. Running them first blocked a shortening edit behind the
        // context-full dialog — and the dialog's Cancel left
        // `_editingMessageId` alive, so the NEXT plain send consumed it and
        // ran truncateBeforeEdit against a message the user was no longer
        // editing (visible history silently deleted). And at NEEDS_COMPACT it
        // fired a full compaction over the very history the edit discards.
        // The edit path truncates first and calls resetContextPressureState()
        // inside the shell, so pressure re-derives from the post-edit
        // transcript on the next send — skip all three gates for edits.
        val editingSend = _editingMessageId.value != null
        if (!editingSend && !checkContextBeforeSend()) {
            // [R5-C C-C-05] Structural invariant for this stash path: a refused
            // send must never leave edit state owned by a send that never
            // happened. With the edit-skip above this branch cannot see an edit
            // today; the clear keeps the invariant if the gate order is ever
            // re-tightened (the stale-edit chain it guards against is the
            // data-loss arm of this finding).
            if (_editingMessageId.value != null) {
                _editingMessageId.value = null
                _preEditAttachments.value = null
                _preEditPastes.value = null
            }
            pendingExhaustedText = trimmed
            pendingExhaustedHasAttachments = _attachments.value.isNotEmpty()
            _showContextExhaustedDialog.value = true
            return SendAdmission.REJECTED
        }
        val initialProvider = currentProvider
        if (initialProvider == null) {
            _error.value = "No provider configured"
            // The caller cleared the field; refusals owe the expanded text back.
            restoreComposerAfterRefusal(text)
            return SendAdmission.REJECTED
        }
        var provider: LLMProvider = initialProvider
        val claimToken = Any()
        var sendEpoch = -1L
        // [R1-CHAT-01] The early idle read is advisory. A drain may have won
        // since then: claim BEFORE changing the route, history, draft or run state.
        val claimed = claimStreamingSlot(_isStreaming) {
            streamingClaimToken = claimToken
            // Pre-send compact must still see streaming=false. This synchronous
            // preparation belongs to the winner and stays inside the same monitor.
            if (!editingSend) maybeTriggerAutoCompact()
            rescueAttemptedForCompact = false
            _canResume.value = false
            _fallbackContinue.value = _fallbackContinue.value.clear()
            rotateForNewTurn("send")
            provider = currentProvider ?: initialProvider
            // Sweep the old turn's overlays BEFORE advancing the render epoch.
            if (_streamingById.value.isNotEmpty()) {
                AppLogger.warning(TAG_STREAM, "send: sweeping ${_streamingById.value.size} orphan streaming delta(s) before new turn")
                flushAllStreamingDeltas()
            }
            streamEpoch++
            streamingClaimEpoch = streamEpoch
            sendEpoch = streamingClaimEpoch
            // Only a send that actually won may spend the share arm.
            if (_hasInjectedShareContent.value) _hasInjectedShareContent.value = false
            _isStreaming.value = true
        }
        if (!claimed) {
            // Keep attachments/edit/share staging intact; do not preempt the winner.
            restoreComposerAfterRefusal(text)
            return SendAdmission.REJECTED
        }
        AppLogger.info(TAG_STREAM, "send _isStreaming=true (sync, sid=$activeSessionId)")
        _error.value = null
        val currentAttachments = _attachments.value
        clearAttachments()

        // T187: when the user is editing a previous message, truncate the
        // conversation from that message (inclusive) before persisting the
        // edited text as a fresh user turn. Snapshot + clear the id here so
        // any error in the truncate path doesn't leave the composer stuck
        // in edit mode.
        val editingId = _editingMessageId.value
        if (editingId != null) {
            _editingMessageId.value = null
            // [T-edit-resend-attachment-loss-1008] The send consumes the edit
            // session: drop the pre-edit snapshot so a later cancelEdit() (or
            // a later edit of another message) can't resurrect stale staging.
            // The composer now carries the restaged attachments; the existing
            // `currentAttachments` snapshot + clearAttachments() below is what
            // the send path will persist.
            _preEditAttachments.value = null
            // [incr1116-B F-05] The send consumed the chips (expanded into the
            // message), so the snapshot must go with the attachment one.
            _preEditPastes.value = null
        }

        // [fix/compact-cancel-on-stop-1002] Store the shell job so
        // cancelStream can kill the whole turn (see sendShellJob KDoc):
        // during the compact-wait window streamJob is not yet assigned, so
        // streamJob?.cancel() alone reached nothing — the shell kept waiting
        // and then sent the message anyway ("zombie send").
        sendShellJob = viewModelScope.launch(Dispatchers.IO) {
            var streamLaunched = false
            try {
            // [T5-auto-compact] If maybeTriggerAutoCompact() fired a compact
            // above, wait for it to finish so the persisted user message is
            // appended AFTER the compacted range. The outgoing request then
            // sees: summary + recent tail + the new user message.
            // [R5-C C-C-05] Skipped for edit sends: an edit never fired a
            // compact (gate skipped above), so awaiting one here would either
            // no-op or — if a compact was queued from elsewhere — run it over
            // the pre-edit transcript the shell is about to truncate.
            if (!editingSend) awaitAutoCompactIfNeeded()
            // Ensure session exists in DB (creates on first message for draft sessions)
            val activeSessionId = ensureSession()

            if (editingId != null) {
                truncateBeforeEdit(editingId)
                // [FIX-R4-P F-05] Editing an old message truncates everything
                // after it — markers anchored in the deleted range summarize
                // content the user just removed, and `loadSession()`'s created-
                // at heal would re-anchor + persist them over the short tail.
                // [FIX-R4-P F-02] And the context-pressure reading belongs to
                // the pre-edit transcript.
                dropCompactMarkerIfRewound(activeSessionId)
                resetContextPressureState()
            }

            val prepared = prepareUserAttachments(currentAttachments, activeSessionId)

            // Save user message — text + persisted mediaRef parts so images survive
            // a session reload (T128). Non-image attachments still only contribute
            // their name (rendered as a file tile) and are not persisted.
            val userPartsJson = buildUserPartsJson(
                trimmed,
                prepared.mediaRefPartsJson,
                prepared.attachedFilesXml,
                // [fix/fold-paste-split-1114] Persist the prompt/paste boundary
                // so a reload folds only the pasted material. Null (no paste, or
                // a legacy inline `[Pasted#N]` expansion) omits the key
                // entirely — the column shape stays byte-identical to what the
                // pre-fix build wrote.
                pasteStartIndex = pasteSplitInTrimmed,
            )
            val persistedUser = chatRepository.appendMessage(activeSessionId, "user", userPartsJson)

            // [feat/tool-loop-guard] A new user turn is a new chance: the session's loop ladders
            // (repeat / no-effect / reread / failure) and its outward-pacing history start from
            // zero, so a stop from the previous turn cannot leak into this one. Placed after the
            // user row is durable — everything the agent loop does for this message happens
            // after it.
            ToolLoopScope.onUserTurn(activeSessionId)

            val userMsg = ChatMessage(
                id = persistedUser.id,
                role = "user",
                content = trimmed,
                imageUris = prepared.imageUris,
                attachmentNames = prepared.attachmentNames,
                attachmentUris = prepared.nonImageUris,
                // [fix/fold-paste-split-1114] The live bubble must fold the same
                // way a reloaded one does — otherwise the just-sent message shows
                // the whole paste and only a session reload folds it.
                pasteStartIndex = pasteSplitInTrimmed,
            )
            _messages.value = _messages.value + userMsg
            val imageParts = prepared.imageParts

            // T132: build the user contentParts in iOS order — caption first
            // (only if non-empty), then per image emit
            //   text("[attached image: /var/minis/attachments/uploads/<f>]")
            //   ImageData(<bytes>, <mime>)
            // so the caption sits adjacent to the image in the wire payload,
            // and the agent's read_image tool can resolve the same path back
            // to bytes. Trailing <user-attached-files> XML block lets the
            // model see filenames/sizes without needing tool calls.
            val userContentParts = mutableListOf<AgentContentPart>()
            if (trimmed.isNotEmpty()) userContentParts.add(AgentContentPart.Text(trimmed))
            imageParts.forEachIndexed { idx, part ->
                val path = part.linuxPath
                if (path != null) userContentParts.add(AgentContentPart.Text("[attached image: $path]"))
                userContentParts.add(AgentContentPart.ImageData(part.data, part.mimeType, linuxPath = path))
            }
            prepared.attachedFilesXml?.let { userContentParts.add(AgentContentPart.Text(it)) }

            // [T-consecutive-user-bridge] A fresh send usually follows a
            // completed assistant turn (tail = assistant). But if the prior
            // agent loop was interrupted/capped after a tool_result landed
            // (tail = user(tool_result)), appending this user would create two
            // consecutive user roles → deterministic 400 on Anthropic /
            // folded-away on OpenAI. Inject an assistant bridge first
            // (agentHistory-only, mirrors injectQueuedPromptsAsNewTurn).
            ensureTrailingRoleAlternativeBeforeUserAppend()

            agentHistory.add(LLMMessage(
                role = LLMMessage.Role.USER,
                content = trimmed,
                imageParts = imageParts,
                contentParts = userContentParts,
                dbMessageId = persistedUser.id,
            ))

            // Build system prompt
            val baseSystemPrompt = systemPromptForSession()
            val systemPrompt = baseSystemPrompt

            // Start agent loop with fallback. _isStreaming was set synchronously at top.
            // [dv29-B01] Second line of defence (the shell itself is held in
            // sendShellJob and cancelStream() cancels it, so a stopped turn
            // normally never reaches here): the claim can also be SUPERSEDED
            // while this shell runs — cancelStream() mints a fresh token and a
            // newer turn claims — and a superseded shell must not start a
            // stream. Same guard shape as resume().
            if (!isActive ||
                !_isStreaming.value ||
                sendEpoch != streamingClaimEpoch ||
                claimToken !== streamingClaimToken
            ) {
                AppLogger.info(TAG_STREAM, "send shell aborted before stream (claim revoked; sid=$activeSessionId)")
                return@launch
            }
            synchronized(_isStreaming) {
                // [R1-CHAT-01] Revalidate at the actual publication point; a stale
                // setup must neither start work nor overwrite the winner's handle.
                if (!isActive || !_isStreaming.value || sendEpoch != streamingClaimEpoch || claimToken !== streamingClaimToken) {
                    return@synchronized
                }
                streamLaunched = true
                streamJob = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    AppLogger.info(TAG_STREAM, "send streamJob ENTER sid=$activeSessionId")
                    try {
                        // Acquire concurrency slot (suspends if at max)
                        SessionConcurrencyManager.acquireSlot(activeSessionId)
                        AppLogger.debug(TAG_STREAM, "send streamJob slot acquired")

                        try {
                            // [audit-0920] setActive + buildFallbackProviders live
                            // INSIDE this guarded region so the `finally` below is
                            // the one that returns the concurrency slot. They used
                            // to sit between the outer try and this one: a non-CE
                            // throw from either (tracker callback registration, a
                            // provider-config read) skipped releaseSlot entirely,
                            // and with `maxConcurrent` defaulting to 2 the session
                            // then queued forever behind a phantom holder. The
                            // exception also escaped the coroutine (no
                            // CoroutineExceptionHandler in the tree) and killed the
                            // process instead of showing the error banner. Same
                            // shape as the [audit-0917] fix in ChatTurnPersistence.
                            SessionActivityTracker.setActive(activeSessionId, onStop = { cancelStream() })

                            // Resolve the active group's fallback strategy
                            val activeFallbackStrategy = run {
                                val groupId = _selectedGroupId.value
                                groupId?.let { providerRepository.config.value.modelGroups.find { g -> g.id == it }?.fallbackStrategy }
                                    ?: com.rikkaminis.app.data.model.FallbackStrategy.default
                            }

                            // Build full fallback provider list upfront (mirrors iOS triedEntries approach)
                            val fallbackProviders = buildFallbackProviders(provider)

                            AppLogger.info(TAG_STREAM, "send runAgentLoop CALL")
                            runAgentLoop(
                                provider = provider,
                                systemPrompt = systemPrompt,
                                fallbackProviders = fallbackProviders,
                                fallbackStrategy = activeFallbackStrategy,
                            )
                            AppLogger.info(TAG_STREAM, "send runAgentLoop RETURN normal")
                            // Drain any prompts the user queued while this loop was running.
                            // Skipped on cancel: cancelled job won't reach here.
                            drainQueuedPrompts(provider, systemPrompt, activeFallbackStrategy)
                            AppLogger.info(TAG_STREAM, "send drainQueuedPrompts RETURN")
                        } catch (e: CancellationException) {
                            AppLogger.info(TAG_STREAM, "send runAgentLoop CANCELLED")
                            Log.d(TAG, "Agent loop cancelled")
                        } catch (e: Exception) {
                            AppLogger.error(TAG_STREAM, "send runAgentLoop EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
                            Log.e(TAG, "Agent loop error (all fallbacks exhausted)", e)
                            reportAgentLoopError(e)
                            // T298: completion notifier should show the ❌ variant.
                            SessionActivityTracker.markStreamError(activeSessionId)
                        } finally {
                            AppLogger.info(TAG_STREAM, "send streamJob FINALLY enter")
                            // [T-claim-token-vs-stale-finally] Run-state teardown is
                            // owned by the CURRENT turn only. An orphaned job's
                            // finally landing after a newer claim would otherwise
                            // wipe the live turn's running indicator (queue clock,
                            // overlay excerpt, activity flag) while it still
                            // streams — field-observed 2026-10-12 14:51 (message
                            // area lost its running marker while content kept
                            // arriving). releaseSlot below stays unconditional.
                            synchronized(_isStreaming) {
                                if (claimToken === streamingClaimToken) {
                                    // [feat/provider-exec-concurrency] Reset queue-position
                                    // state — the run is over, whatever it showed must not
                                    // leak into the next one.
                                    resetQueueWaitingAhead()
                                    // [fix/zero-chunk-cancel] Same rationale for the network-wait clock.
                                    resetAwaitingResponseSince()
                                    // [T-android-overlay-reply-status-34599] Surface
                                    // the assistant's most recent reply text to the
                                    // overlay BEFORE setInactive so the post-completion
                                    // overlay state (no-running, has-outcome) carries a
                                    // non-null excerpt. Reading _messages here is safe:
                                    // we're in the finally block of the agent loop and
                                    // the stream has already flushed its last delta.
                                    publishOverlayReplyExcerpt(activeSessionId)
                                    SessionActivityTracker.setInactive(activeSessionId, _canResume.value)
                                }
                            }
                            SessionConcurrencyManager.releaseSlot(activeSessionId)
                            AppLogger.info(TAG_STREAM, "send streamJob FINALLY exit")
                        }
                    } catch (e: CancellationException) {
                        AppLogger.info(TAG_STREAM, "send streamJob CANCELLED waiting for slot")
                        Log.d(TAG, "Cancelled while waiting for concurrency slot")
                    }
                    // [T-android-stale-streamjob-clears-isstreaming] guard — see
                    // `var streamJob` KDoc; identical pattern as runRerunStreamTail,
                    // plus the epoch gate against the claim window.
                    synchronized(_isStreaming) {
                        if (streamJob === coroutineContext[Job] && sendEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                            AppLogger.info(TAG_STREAM, "send _isStreaming=false (about to set)")
                            _isStreaming.value = false
                        } else {
                            AppLogger.info(TAG_STREAM, "send _isStreaming SKIPPED (stale job; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch claimSuperseded=${claimToken !== streamingClaimToken})")
                        }
                    }
                    AppLogger.info(TAG_STREAM, "send streamJob EXIT")
                }
                streamJob?.start()
            }
            } finally {
                if (!streamLaunched) {
                    // [T-stale-finally-vs-new-claim] Only clear under our own claim.
                    synchronized(_isStreaming) {
                        if (sendEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                            AppLogger.info(TAG_STREAM, "send _isStreaming=false (setup aborted)")
                            _isStreaming.value = false
                        } else {
                            AppLogger.info(TAG_STREAM, "send _isStreaming=false SKIPPED (superseded; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch)")
                        }
                    }
                }
            }
        }
        return SendAdmission.STARTED
    }



    // [refactor/split-vm] retryLast moved verbatim to ChatRetryOps.kt
    // (as an internal extension function; all VM members it touches are
    // already internal).




    internal suspend fun runAgentLoop(
        provider: LLMProvider,
        systemPrompt: String?,
        fallbackProviders: List<FallbackCandidate> = emptyList(),
        fallbackStrategy: com.rikkaminis.app.data.model.FallbackStrategy = com.rikkaminis.app.data.model.FallbackStrategy.default,
    ) {
        // [FE-5 route C step 3] The ~1940-line loop body now lives in
        // AgentLoopEngine (verbatim lift; VM member refs became host calls).
        // The VM stays the AgentLoopHost implementation so UI state,
        // persistence and routing semantics are unchanged.
        AgentLoopEngine(host = loopHost, traceObserver = traceObserver)
            .runAgentLoop(provider, systemPrompt, fallbackProviders, fallbackStrategy)
    }

    /**
     * Build the ordered AgentContentPart list for this turn by walking the slice of
     * `allToolBlocks` that belongs to the current turn (from `turnStartBlockIndex` to
     * the end). Text blocks become `Text`, tool_use blocks become `ToolUse` — the
     * original stream order is preserved by the list slice order. Thinking and info
     * blocks are skipped (they're persisted via `reasoningContent` or not at all).
     */
    internal fun buildTurnParts(
        allToolBlocks: List<AssistantBlock>,
        turnStartBlockIndex: Int,
        toolCallInputs: Map<String, String>,
    ): List<AgentContentPart> =
        // RC3: delegate to the top-level pure builder (production-used) so the
        // turn-persistence semantics are directly JVM-testable and cannot drift
        // from its tests. See F-T01-01 acceptance invariant.
        buildTurnPartsPure(allToolBlocks, turnStartBlockIndex, toolCallInputs)




    // ─── Misc Helpers ────────────────────────────────────────────────────

    internal var titleGenerationAttempts = 0
    internal var titleGenerationInFlight = false
    internal val TITLE_MAX_ATTEMPTS = 3

    /**
     * [T-android-overlay-reply-status-34599] Pull the most recent
     * assistant text out of `_messages` and hand it to
     * [SessionActivityTracker.publishLastReply]. The tracker truncates
     * to a fixed-width excerpt and pairs it with [sessionId] so the
     * floating overlay can render a "tap to open this chat" capsule
     * after the stream completes. No-op when no assistant message has
     * content yet (e.g. fail during the very first turn).
     */
    internal fun publishOverlayReplyExcerpt(sessionId: String) {
        val snapshot = _messages.value
        val text = snapshot.asReversed().firstOrNull { msg ->
            msg.role == "assistant" && msg.content.isNotBlank()
        }?.content
        SessionActivityTracker.publishLastReply(sessionId, text)
    }

    fun cancelStream() {
        synchronized(_isStreaming) {
            AppLogger.info(TAG_STREAM, "cancelStream invoked _isStreaming=false (sid=$activeSessionId)")
            val epochAtCancel = streamEpoch
            streamJob?.cancel()
            // [fix/compact-cancel-on-stop-1002] Stop is a full-turn stop: the
            // in-flight auto-compact dies with the stream (it is turn-scoped
            // side work — silent, invisible, still burning tokens for up to the
            // 120s summary budget), and the send shell dies so a message held in
            // the compact-wait window is never persisted+sent after the stop
            // ("zombie send"). Uniform across cancelStream callers: every caller
            // (stop button, notification onStop, mid-stream preempt, clearChat,
            // headless teardown) means "this turn's work stops NOW", and a
            // killed compact is always safe for the transcript (nothing is
            // persisted before the commit block; inside it the worst case is a
            // marker row the next session load rebuilds from — see the
            // compactJob KDoc) — the next turn re-evaluates context pressure from live
            // state and re-fires a fresh compact if still needed.
            compactJob?.cancel()
            sendShellJob?.cancel()
            // [audit-0917] Guard the flag with the same epoch discipline every
            // other clear site uses (rerunFromToolBlock / retry / resume finally
            // blocks all compare sendEpoch == streamingClaimEpoch). An
            // unconditional assignment could clear the flag of a turn that had
            // already claimed streaming in the meantime — a stale cancel landing
            // after the new claim but before the new job is established.
            if (streamEpoch == epochAtCancel) {
                _isStreaming.value = false
            } else {
                AppLogger.info(
                    TAG_STREAM,
                    "cancelStream _isStreaming=false SKIPPED (superseded; epoch=$epochAtCancel now=$streamEpoch)",
                )
            }
            // T7-A: 观察 —— 用户取消（T5 UserCancelled 语义，进入收尾）
            traceObserver.t7State(
                traceObserver.t7ObservedPhase ?: ChatAgentTraceObserver.t7PhaseSchema(AgentRunPhase.CALLING_MODEL),
                ChatAgentTraceObserver.t7PhaseSchema(AgentRunPhase.FINALIZING),
                "UserCancelled",
            )
            // T7-D: 旁路验证 —— 用户取消
            traceObserver.t7Reduce(AgentRunEvent.UserCancelled("user_stop"))
            // T-streaming-side-channel: flush any in-flight delta back into the
            // canonical message so the rest of cancelStream's cleanup (publish
            // overlay excerpt, persist, retry-eligible state) sees the real
            // content rather than a stale pre-stream snapshot.
            flushAllStreamingDeltas()
            // T171: drop activity tracker immediately, don't wait for the
            // streamJob's finally block. When OkHttp is wedged in a blocking
            // execute() call.cancel() may unwind eventually but the finally
            // doesn't run until then — meanwhile RPC chat.session.status would
            // still report isRunning=true and the user thinks the stop button
            // did nothing.
            // [T-android-overlay-reply-status-34599] User-initiated cancel:
            // surface any reply we already streamed + tag outcome as
            // Cancelled so the overlay's glyph reflects the actual end
            // state (⊘) instead of carrying over the prior tool's outcome.
            publishOverlayReplyExcerpt(activeSessionId)
            SessionActivityTracker.clearToolRunning(com.rikkaminis.app.service.ToolOutcome.Cancelled)
            SessionActivityTracker.setInactive(activeSessionId, _canResume.value)
            if (isDraft && realSessionId.isNotEmpty() && activeSessionId != sessionId) {
                // The draft key is not rendered by the session list; never
                // publish a paused badge under it, only clear any stale one.
                SessionActivityTracker.setInactive(sessionId, canResumeAtEnd = false)
            }
            // Stop whichever shell the agent loop is actually dispatching against.
            // Before `ensureSession()` that is the draft id; after, the real id.
            // Stopping the wrong one leaves a runaway yt-dlp/ffmpeg alive.
            ExecutionCoordinator.stopCurrentCommand(activeSessionId)
            if (isDraft && realSessionId.isNotEmpty() && activeSessionId != sessionId) {
                // Mid-turn rename: sweep any lingering draft shell too.
                ExecutionCoordinator.stopCurrentCommand(sessionId)
            }
            handleUserCancelledCleanup()

            // T189: iOS parity (AIChatViewModel.swift L2592-2610). If the user
            // enqueued prompts during the cancelled stream, auto-resume the drain
            // instead of leaving them stuck as dashed bubbles waiting for a manual
            // long-press retry.
            val pending = _promptQueue.value
            if (pending.isNotEmpty()) {
                AppLogger.info(TAG_STREAM, "cancel — ${pending.size} queued prompt(s) remain, restarting drain")
                resumeQueueAfterCancel()
            }
        }
    }

    fun resume() {
        if (_isStreaming.value || !_canResume.value) return
        val provider = currentProvider ?: run {
            _error.value = "No provider configured"
            return
        }
        val claimToken = Any()
        var sendEpoch = -1L
        if (!claimStreamingSlot(_isStreaming) {
                streamingClaimToken = claimToken
                streamEpoch++
                streamingClaimEpoch = streamEpoch
                sendEpoch = streamingClaimEpoch
                _isStreaming.value = true
            }
        ) return
        _canResume.value = false
        _fallbackContinue.value = _fallbackContinue.value.clear()
        _error.value = null
        // [T-error-persist-android] resume() follows finalizeAtTurnLimit's
        // setInlineError (which persisted an error sticker on the last assistant
        // row). Clear it now so a successful resume doesn't merge-resurrect the
        // turn-limit banner on the next reload.
        clearPersistedLastAssistantError()
        AppLogger.info(TAG, "▶️ resume: continuing partial assistant message (no new header emitted)")
        // [T-android-tool-autoscroll] Start-of-turn snap. The thinking
        // placeholder is the only visible delta until the model's first
        // token, and the auto-follow tuple won't advance until content
        // streams — ChatScreen would otherwise leave the placeholder
        // behind the input bar.
        _forceScrollToBottom.tryEmit(Unit)

        AppLogger.info(TAG_STREAM, "resume _isStreaming=true (sync, sid=$activeSessionId)")

        // [FIX-R4-P F-07] The continue reminder used to be appended HERE, before
        // the setup shell ran. It is a real persisted user turn, so writing it
        // outside the claim window meant a Stop during the prompt build left a
        // reminder pinned to the tail with no answer behind it (see the block
        // inside the shell below for the full consequences). It now lives
        // inside the shell, after the claim-revocation check.

        // [B-08 deep-audit-1048] Hold the setup shell in sendShellJob so
        // cancelStream() can kill the whole turn (same rationale + shape as the
        // send path's shell): during the prompt build below `streamJob` is still
        // null, so `streamJob?.cancel()` alone reaches nothing and the shell
        // would go on to start a stream after the user pressed Stop.
        sendShellJob = viewModelScope.launch(Dispatchers.IO) {
            var streamLaunched = false
            try {
                val baseSystemPrompt = systemPromptForSession()
                val systemPrompt = baseSystemPrompt

                // [B-08 deep-audit-1048] The claim published above can be
                // revoked while the prompt build runs: cancelStream() clears
                // _isStreaming under this same epoch, and a newer turn mints a
                // fresh claim token. Never start a stream for a stopped turn.
                if (!isActive ||
                    !_isStreaming.value ||
                    sendEpoch != streamingClaimEpoch ||
                    claimToken !== streamingClaimToken
                ) {
                    AppLogger.info(TAG_STREAM, "resume shell aborted before stream (claim revoked; sid=$activeSessionId)")
                    return@launch
                }

                // [FIX-R4-P F-07 → R5-C C-C-06] The continuation reminder moved
                // INTO the streamJob, after the concurrency slot is acquired
                // (see the reminder block inside the inner try). It is a real
                // persisted USER row: writing it before the slot wait still left
                // two stop-windows with a broken tail — a Stop while this job
                // queued on the slot saw historyEndsWithAssistant=false (the
                // reminder, not the run), so handleUserCancelledCleanup took the
                // persist arm and appended the PREVIOUS turn's committed text a
                // second time (duplicate pair); a Stop after the placeholder
                // insert but before the first packet dropped the placeholder and
                // left the reminder orphaned with _canResume=false. Keeping the
                // write inside the claim window AND behind the slot wait makes
                // the reminder exactly as cancellable as the turn it belongs to
                // (same invariant as F-07, one window later), and the stop
                // cleanup's reminder-tail probe (planStopCleanup) now self-heals
                // the remaining pre-first-packet window.

                synchronized(_isStreaming) {
                    if (!isActive || !_isStreaming.value || sendEpoch != streamingClaimEpoch || claimToken !== streamingClaimToken) {
                        return@synchronized
                    }
                    streamLaunched = true
                    streamJob = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    AppLogger.info(TAG_STREAM, "resume streamJob ENTER sid=$activeSessionId")
                    try {
                        SessionConcurrencyManager.acquireSlot(activeSessionId)
                        AppLogger.debug(TAG_STREAM, "resume streamJob slot acquired")

                        try {
                            // [audit-0920] Guarded region widened — same fix and
                            // same rationale as the send path above (and the
                            // [audit-0917] template in ChatTurnPersistence):
                            // setActive / strategy / fallback-build must be inside
                            // the try that owns the releaseSlot finally, or a
                            // non-CE throw from any of them leaks the concurrency
                            // slot and escapes the coroutine.

                            // [R5-C C-C-06] Continue reminder — written HERE,
                            // after the slot is acquired, Case 2 only (history
                            // ends with an ASSISTANT: a text-cancel committed a
                            // partial turn, so the next request needs a user turn
                            // to answer; a tool_result tail is already a valid
                            // starting point). A Stop before this point cancels
                            // the job while it is still queued on the slot, so no
                            // reminder row exists and the stop cleanup sees the
                            // true tail shape; a Stop after this point is handled
                            // by the reminder-tail arm in planStopCleanup.
                            // Capture the row id: the reminder is a real
                            // transcript row, so the in-memory entry must know
                            // its dbMessageId or compact boundary resolution
                            // (which is id-based) cannot see it. Text is
                            // single-sourced as CONTINUATION_REMINDER_TEXT
                            // (StopCleanupPlan.kt) so the tail matcher agrees
                            // verbatim with the writer.
                            if (!isActive ||
                                !_isStreaming.value ||
                                sendEpoch != streamingClaimEpoch ||
                                claimToken !== streamingClaimToken
                            ) {
                                AppLogger.info(TAG_STREAM, "resume streamJob aborted after slot (claim revoked; sid=$activeSessionId)")
                                return@launch
                            }
                            if (agentHistory.lastOrNull()?.role == LLMMessage.Role.ASSISTANT) {
                                val reminder = CONTINUATION_REMINDER_TEXT
                                val parts = listOf<AgentContentPart>(AgentContentPart.Text(reminder))
                                // [FIX-DEFERRED-1119 F-21] `runCatching` also
                                // catches the CancellationException a Stop
                                // raises out of this suspend Room write, so a
                                // cancelled resume kept running: it appended a
                                // `user` turn to the in-memory history (with
                                // `dbMessageId = null` — the row may never have
                                // been written) and re-armed
                                // SessionActivityTracker. attemptUnlessCancelled
                                // reports a real failure and rethrows the
                                // cancellation, so the enclosing
                                // `catch (CancellationException)` unwinds the
                                // turn instead of letting it continue.
                                val reminderRow = attemptUnlessCancelled(
                                    onFailure = {
                                        AppLogger.warning(TAG, "resume: continue-reminder persist failed: ${it.message}")
                                    },
                                ) {
                                    chatRepository.appendMessage(
                                        activeSessionId,
                                        "user",
                                        """[{"type":"text","value":${escapeJson(reminder)}}]""",
                                    )
                                }
                                agentHistory.add(
                                    LLMMessage(
                                        role = LLMMessage.Role.USER,
                                        content = reminder,
                                        contentParts = parts,
                                        dbMessageId = reminderRow?.id,
                                    )
                                )
                            }

                            SessionActivityTracker.setActive(activeSessionId, onStop = { cancelStream() })
                            val activeFallbackStrategy = run {
                                val groupId = _selectedGroupId.value
                                groupId?.let {
                                    providerRepository.config.value.modelGroups.find { g -> g.id == it }?.fallbackStrategy
                                } ?: com.rikkaminis.app.data.model.FallbackStrategy.default
                            }
                            val fallbackProviders = buildFallbackProviders(provider)
                            AppLogger.info(TAG_STREAM, "resume runAgentLoop CALL")
                            runAgentLoop(
                                provider = provider,
                                systemPrompt = systemPrompt,
                                fallbackProviders = fallbackProviders,
                                fallbackStrategy = activeFallbackStrategy,
                            )
                            AppLogger.info(TAG_STREAM, "resume runAgentLoop RETURN normal")
                            drainQueuedPrompts(provider, systemPrompt, activeFallbackStrategy)
                            AppLogger.info(TAG_STREAM, "resume drainQueuedPrompts RETURN")
                        } catch (e: CancellationException) {
                            AppLogger.info(TAG_STREAM, "resume runAgentLoop CANCELLED")
                            Log.d(TAG, "Agent loop cancelled (resume)")
                        } catch (e: Exception) {
                            AppLogger.error(TAG_STREAM, "resume runAgentLoop EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
                            Log.e(TAG, "Agent loop error (resume)", e)
                            reportAgentLoopError(e)
                            // [fix/da1015-sched-errorprop] Flag the run as failed for
                            // the same reason the send / retryLast boundaries do: this
                            // finally unwinds through setInactive, and a resumed run
                            // that dies must not settle as a clean completion.
                            SessionActivityTracker.markStreamError(activeSessionId)
                        } finally {
                            AppLogger.info(TAG_STREAM, "resume streamJob FINALLY enter")
                            // [T-claim-token-vs-stale-finally] Only the current turn
                            // may tear down run-state — see the send path's finally.
                            synchronized(_isStreaming) {
                                if (claimToken === streamingClaimToken) {
                                    // [audit-0907 B2] Reset queue-position state — same
                                    // rationale as the send path's finally: whatever the
                                    // worker reported while queued must not leak into the
                                    // next run's typing indicator.
                                    resetQueueWaitingAhead()
                                    // [fix/zero-chunk-cancel] Same rationale for the network-wait clock.
                                    resetAwaitingResponseSince()
                                    // [T-android-overlay-reply-status-34599] Surface
                                    // the assistant's most recent reply text to the
                                    // overlay BEFORE setInactive so the post-completion
                                    // overlay state (no-running, has-outcome) carries a
                                    // non-null excerpt. Reading _messages here is safe:
                                    // we're in the finally block of the agent loop and
                                    // the stream has already flushed its last delta.
                                    publishOverlayReplyExcerpt(activeSessionId)
                                    SessionActivityTracker.setInactive(activeSessionId, _canResume.value)
                                }
                            }
                            SessionConcurrencyManager.releaseSlot(activeSessionId)
                            AppLogger.info(TAG_STREAM, "resume streamJob FINALLY exit")
                        }
                    } catch (e: CancellationException) {
                        AppLogger.info(TAG_STREAM, "resume streamJob CANCELLED waiting for slot")
                        Log.d(TAG, "Cancelled while waiting for concurrency slot (resume)")
                    }
                    // [T-android-stale-streamjob-clears-isstreaming] guard +
                    // epoch gate (see runRerunStreamTail).
                    synchronized(_isStreaming) {
                        if (streamJob === coroutineContext[Job] && sendEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                            AppLogger.info(TAG_STREAM, "resume _isStreaming=false (about to set)")
                            _isStreaming.value = false
                        } else {
                            AppLogger.info(TAG_STREAM, "resume _isStreaming SKIPPED (stale job; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch claimSuperseded=${claimToken !== streamingClaimToken})")
                        }
                    }
                    AppLogger.info(TAG_STREAM, "resume streamJob EXIT")
                }
                streamJob?.start()
                }
            } finally {
                if (!streamLaunched) {
                    // [T-stale-finally-vs-new-claim] Only clear under our own claim.
                    synchronized(_isStreaming) {
                        if (sendEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                            AppLogger.info(TAG_STREAM, "resume _isStreaming=false (setup aborted)")
                            _isStreaming.value = false
                        } else {
                            AppLogger.info(TAG_STREAM, "resume _isStreaming=false SKIPPED (superseded; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch)")
                        }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        // [audit-0917] Drop the safe-mode listener registration: the singleton
        // holds it for the process lifetime, so without this the whole VM
        // (repositories, browser pool) leaked per opened chat screen.
        safeModeClearedUnsubscribe?.invoke()
        safeModeClearedUnsubscribe = null
        // [T-chat-sysinfo-coalesce] Flush any pending coalesce window so the
        // last system notice isn't lost when the ViewModel is destroyed.
        flushPendingSysInfo()
        // Tear down whichever shell was actually serving this VM. Terminate
        // both ids when the rename happened, since a draft shell may still
        // linger if the agent ran a tool before `ensureSession()`.
        ExecutionCoordinator.sessionDidTerminate(activeSessionId)
        if (activeSessionId != sessionId) {
            ExecutionCoordinator.sessionDidTerminate(sessionId)
        }
        // [T-android-trim-memory] Permanently dispose the browser tab pool:
        // unregister ComponentCallbacks2 and destroy every WebView so renderer
        // processes are freed when the ViewModel goes away.
        _browserTabPoolRef?.dispose()
        _browserTabPoolRef = null
        // [audit-0919 F-282] Release this chat session's ASK_ONCE grants and
        // denials. OffloadPermissionManager's KDoc promises both maps are
        // "cleared when the hosting session ends" / "cleared with the session",
        // but clearSessionGrants had zero production callers — so a session's
        // "Allow in this session" leaked into every later session that reused
        // the id, and the map grew with session count. onCleared is the VM
        // teardown (leaving the chat screen), which is exactly the boundary the
        // KDoc describes. Both ids are released because a draft rename may have
        // left grants under either.
        OffloadPermissionManager.clearSessionGrants(activeSessionId)
        if (activeSessionId != sessionId) {
            OffloadPermissionManager.clearSessionGrants(sessionId)
        }
    }

    /**
     * T-android-new-chat-empty-residue: when the user leaves the chat screen,
     * drop sessions that were materialised in the DB (e.g. via a thinking /
     * memory toggle in `ensureSession()`) but never received a real message.
     * Without this hook, tapping "New chat" → toggling a session-scoped
     * setting → exiting leaves an empty row at the top of the session list.
     *
     * Called from ChatScreen's onDispose. Gates:
     *   - realSessionId must be non-empty (a row was actually inserted)
     *   - not currently streaming (background agent work would be lost)
     *   - no attachments staged (the user handed us files with no message yet)
     *   - no draft promotion in flight ([promoteInFlight] — the row belongs to
     *     the promotion; its first message row has not landed yet)
     *   - persisted message count == 0 (authoritative DB check — `_messages`
     *     also contains ephemeral system-info bubbles that aren't persisted,
     *     so a state-only check would over-count).
     *
     * Safe to call multiple times; the row-existence + count gates make it
     * idempotent. After deletion we release the cached VM so a stale entry
     * doesn't linger in `ChatViewModelStore`.
     */
    fun cleanupIfEmptyOnExit() {
        val sid = realSessionId
        // [dv25-B08 / deep-audit-1045 B-08] The four reasons a departure must NOT
        // reap the row live in one pure predicate (PromoteDraftPolicy) so the
        // decision is JVM-pinnable. `promoteInFlight` is a session-ownership bit,
        // not a grace period: between `ensureSession()` and the promotion's first
        // `messages` row the count IS legitimately zero, and deleting there also
        // releases this ViewModel — cancelling the very coroutine that was about
        // to fill the row, after the composer copy had already been dropped.
        if (shouldSkipCleanup(
                hasRealId = sid.isNotEmpty(),
                streaming = _isStreaming.value,
                hasAttachments = _attachments.value.isNotEmpty(),
                promoteInFlight = promoteInFlight,
            )
        ) {
            return
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val count = chatRepository.messageCount(sid)
                if (count > 0) return@launch
                // [dv25-B08] Re-read the ownership bit AFTER the IO hop: a
                // promotion that started while this coroutine was in flight owns
                // the row now, and the count is legitimately zero until its first
                // message lands. Deleting here would also release the ViewModel
                // and cancel the promotion itself.
                if (promoteInFlight) {
                    AppLogger.info(
                        TAG,
                        "cleanupIfEmptyOnExit: skipping $sid — a draft promotion owns it",
                    )
                    return@launch
                }
                AppLogger.info(
                    TAG,
                    "cleanupIfEmptyOnExit: deleting empty session $sid (no persisted messages)",
                )
                // Row-only: an empty session's dir may hold user files uploaded
                // before ever sending — never destroy those on an auto-sweep.
                chatRepository.deleteSessionRowOnly(sid)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    ChatViewModelStore.release(sid)
                }
            } catch (t: Throwable) {
                AppLogger.warning(TAG, "cleanupIfEmptyOnExit failed for $sid: ${t.message}")
            }
        }
    }

    fun clearError() {
        _error.value = null
    }

    /**
     * Convert a flat list of MessageEntity into ChatMessages, merging toolResult
     * data from user-role messages back into their corresponding AssistantBlocks.
     * This mirrors iOS's toChatMessage() which reads both toolUse and toolResult parts.
     */
    internal fun buildChatMessages(parsed: List<ParsedRow>): List<ChatMessage> =
        buildChatMessagesTranscript(parsed, mediaStore.mediaBaseDir) { msg ->
            Log.w(TAG, msg)
        }
    /**
     * [debt-1026 B1] `resizeForInference` makes the RELOAD path apply the same
     * downscale the composer applies before the first send (`resizeImageBytes`,
     * max edge 2000). Without it the original full-resolution bytes were
     * re-inlined on every reload, so a session with historical photos re-sent
     * megabytes of base64 per turn that the composer had deliberately shrunk.
     * The resizer is injected here rather than called from the builder because
     * `ChatStreamToolHelpers` is deliberately Android-free (and JVM-covered);
     * every caller of these two entry points is already on
     * `Dispatchers.IO` (verified: `sendShellJob`/rerun/retry launches and
     * `truncateBeforeEdit`), so the decode does not run on Main.
     */
    private fun inferenceImageResizer(rawBytes: ByteArray, mimeType: String): ByteArray? =
        resizeImageBytes(rawBytes, mimeType, maxEdge = 2000)

    internal fun MessageEntity.toLLMMessage(): LLMMessage {
        val parsed = tryParsePartsJson(partsJson)
        val parts = parsed?.stripOrphanThinkClosersForRole(role) ?: emptyList()
        val malformed = parsed == null && partsJson.isNotBlank()
        return buildSingleLlmMessage(
            this, partsJson, parts, malformed, mediaStore.mediaBaseDir,
            ::inferenceImageResizer,
        ).copy(anthropicReplay = null) // Single-row partial rebuild has no paired-results proof.
    }

    internal fun buildLlmMessages(parsed: List<ParsedRow>): List<LLMMessage> =
        buildLlmMessagesFromParsed(parsed, mediaStore.mediaBaseDir, ::inferenceImageResizer)

}

internal fun sanitizeAgentHistoryMessages(messages: MutableList<LLMMessage>) {
    // [T-compact-slice-tool-pairing] Pure implementation extracted to
    // SanitizeAgentHistory.kt so JVM unit tests exercise the exact
    // production code path. Logger injected here (Android side) so the pure
    // impl stays JVM-testable while the action stays observable in logcat.
    com.rikkaminis.app.ui.chat.sanitizeAgentHistoryMessagesImpl(messages) {
        Log.w("ChatViewModel", it)
    }
}

/**
 * [T-consecutive-user-bridge] Enforce "roles must alternate" just before a
 * fresh user message is appended to history from an entry point that is NOT
 * inside the agent-loop tool-result cycle ([sendMessage] /
 * [drainQueuedPrompts]).
 *
 * Normally the tail is a completed assistant turn and this is a no-op. But
 * if a prior agent loop was interrupted (user Stop) or capped (MAX_AGENT_TURNS)
 * *after* a tool_result landed — tool results live in history as role=USER
 * messages — the tail is user(tool_result). Appending another user then
 * yields a deterministic 400 on Anthropic (`roles: must alternate`) or a
 * silently merged-away payload on OpenAI. Injecting a lightweight assistant
 * bridge (history-only, never persisted — same pattern as the queue-interrupt
 * bridge in `injectQueuedPromptsAsNewTurn`) breaks the consecutive-user run.
 *
 * Pure + JVM-testable (no ViewModel dependencies).
 */

/**
 * [R5-C C-C-04①] Pure anchor test for sub-message truncation: does the live
 * compaction marker fold the history up to and INCLUDING [rowId]? The v2
 * marker's `lastCompactedMessageId` is the authoritative "everything to this
 * id is in the summary" anchor, so a sub-message cut that rewrites that row IN
 * PLACE (`updateMessageParts` keeps the primary key) leaves the summary
 * describing tool calls and turns that no longer exist.
 *
 * Pure + JVM-testable (no ViewModel dependencies).
 */
internal fun compactMarkerAnchoredOnRow(marker: CompactMarkerEntity?, rowId: String): Boolean =
    marker?.lastCompactedMessageId?.takeIf { it.isNotEmpty() } == rowId

/**
 * [R5-C C-C-04①] Drop the live compaction marker when the row it is anchored
 * on was just truncated IN PLACE by a sub-message tool rerun.
 *
 * Why a caller-side trigger: `dropCompactMarkerIfRewound` (ChatSessionLifecycle)
 * classifies a rewind as "no marker anchor among the live ids" — a sub-message
 * cut keeps the truncated row's primary key alive, so that predicate reads the
 * rewind as intact while the summary describes dropped content. The
 * predicate-level fix belongs to ChatSessionLifecycle (C1's file); until that
 * lands, the rerun call site triggers the drop explicitly here, scoped to the
 * ONE anchor whose content this cut actually invalidated
 * (`lastCompactedMessageId`). Anchors on earlier rows keep their summaries
 * (those turns were untouched by the cut); anchors on deleted rows are already
 * handled by `dropCompactMarkerIfRewound`.
 */
internal suspend fun ChatViewModel.dropCompactMarkerIfAnchoredOnRow(sid: String, truncatedRowId: String) {
    if (!compactMarkerAnchoredOnRow(_cachedLatestMarker, truncatedRowId)) return
    val deleted = runCatching { chatRepository.dao.deleteCompactMarkers(sid) }
        .onFailure {
            Log.w(ChatViewModel.TAG, "[Compact] anchor-row marker drop failed (sid=${sid.take(8)}): ${it.message}")
        }
        .isSuccess
    _cachedLatestMarker = null
    _compactSummary.value = null
    Log.i(
        ChatViewModel.TAG,
        "[Compact] rerun truncated the marker's anchored row (row=${truncatedRowId.take(8)}, deleted=$deleted) — summary cleared [R5-C C-C-04①]",
    )
}

/**
 * RC3: Roll the current turn's assistant blocks back to [turnStartBlockIndex],
 * dropping every block added since the current stream attempt began (the
 * failed attempt's partial / fake blocks). Blocks from earlier turns (all
 * indices before [turnStartBlockIndex]) are preserved.
 *
 * This is the canonical "no fake `tool_use` blocks survive a failed attempt"
 * semantic that BOTH the retry path and the fallback path of [runAgentLoop]
 * must honor. Extracted into a single production helper so the two paths
 * cannot drift (historically the fallback path missed this rollback and leaked
 * a failed provider's PENDING tool_use blocks into the completed turn's
 * persisted parts and the next request's sanitize-injected placeholder — see
 * F-T01-01). It operates on the mutable shared list in place and mirrors the
 * original `while (size > index) removeAt(last)` truncation.
 *
 * Pure + JVM-testable (no ViewModel/Android dependencies).
 *
 * @return true if any block was removed (i.e. there were partial blocks).
 */
internal fun rollbackTurnBlocksTo(
    blocks: MutableList<AssistantBlock>,
    turnStartBlockIndex: Int,
): Boolean {
    if (blocks.size <= turnStartBlockIndex) return false
    while (blocks.size > turnStartBlockIndex) {
        blocks.removeAt(blocks.size - 1)
    }
    return true
}

/**
 * RC3: Pure builder for a turn's persisted `AgentContentPart` list, walking the
 * slice of `allToolBlocks` that belongs to the current turn (from
 * [turnStartBlockIndex] to the end). Text blocks become `Text`, tool_use blocks
 * become `ToolUse` preserving stream order; thinking/info blocks are skipped.
 *
 * Extracted from the production instance method [ChatViewModel.buildTurnParts]
 * (which now delegates here) so the turn-persistence semantics are directly
 * JVM-testable and cannot drift from their tests. This is the seam that proves
 * the F-T01-01 acceptance invariant: after the fallback path rolls back a failed
 * provider's fake blocks via [rollbackTurnBlocksTo], the completed turn's parts
 * contain only tool_use blocks that were actually executed.
 *
 * Pure + JVM-testable (no ViewModel/Android dependencies).
 */
internal fun buildTurnPartsPure(
    allToolBlocks: List<AssistantBlock>,
    turnStartBlockIndex: Int,
    toolCallInputs: Map<String, String>,
): List<AgentContentPart> {
    if (turnStartBlockIndex >= allToolBlocks.size) return emptyList()
    val out = mutableListOf<AgentContentPart>()
    for (i in turnStartBlockIndex until allToolBlocks.size) {
        val block = allToolBlocks[i]
        when (block.kind) {
            "text" -> if (block.content.isNotEmpty()) {
                out.add(AgentContentPart.Text(block.content))
            }
            "tool_use" -> {
                val name = block.toolName
                if (name.isBlank()) continue
                val inputStr = toolCallInputs[block.id] ?: "{}"
                val inputJson = try { JSONObject(inputStr) } catch (_: Exception) { JSONObject() }
                out.add(AgentContentPart.ToolUse(block.id, name, inputJson))
            }
            // "thinking" / "info" → not persisted in parts
            else -> { /* skip */ }
        }
    }
    return out
}

// [T-chat-sysinfo-coalesce] Window in which consecutive same-iconKind
// appendSystemInfo calls are merged into one ChatMessage. Chosen to cover
// compact/revert failure chains (5+ calls typically fire within <100ms)
// without delaying a genuinely spaced user-facing notice.
private const val SYSINFO_COALESCE_WINDOW_MS = 200L

// [fix/cancel-stale-publish] Upper bound on the warn-once set of message ids
// whose late streaming publish was dropped (ChatViewModel.noteStaleStreamPublish).
// Interrupts are rare relative to turns, so 32 keeps a whole session's worth of
// ids without growing the set unboundedly; past that we start over (the
// diagnostic value is per-incident, not cumulative).
private const val STALE_PUBLISH_WARN_CAP = 32

/** Pure: identity pass-through today; reserved for future dedup/trim rules. */
internal fun coalesceSystemInfoBlocks(blocks: List<AssistantBlock>): List<AssistantBlock> = blocks

/** Pure: last non-null payload wins; all-null → null. */
internal fun resolveCoalescedPayload(payloads: List<String?>): String? =
    payloads.lastOrNull { it != null }

// [FIX-G da1016-sysinfo-race] Single home for the pending system-notice coalesce
// window. Before this class the window lived in four loose `pendingSysInfo*`
// fields on ChatViewModel that two threads mutated: Main (UI notices —
// checkContextBeforeSend, `/compact`, revertCompact, setProviderName) and the
// agent loop's IO coroutine (ChatContextWindow.trimContextHistoryWindow, reached
// from AgentLoopEngine :658 / :864). Interleaving them lost notices, emitted a
// ChatMessage whose id came from one window while its toolBlocks came from
// another, and could tear the backing ArrayList on the UI thread.
//
// Every mutation and every snapshot now happens under one lock, and the publish
// callback of a drain runs inside that lock, so the owner's read-modify-write on
// its message list is atomic as well.
//
// Generic on purpose: pure JVM, no Android/ViewModel dependency, so the state
// machine is directly unit-testable (SysInfoCoalescerTest).
internal class SysInfoCoalescer<T>(private val idOf: (T) -> String) {

    /**
     * One drained coalesce window.
     *
     * [blocks] is never empty: a window is created and given its first block
     * inside one critical section, and only an existing window can be drained.
     */
    internal class Window<T>(
        val firstId: String,
        val iconKind: String,
        /** Last non-null payload seen in the window; null when every call passed null. */
        val payload: String?,
        val blocks: List<T>,
    )

    /** Window identity — the trio that must never disagree with each other. */
    private class WindowState(val iconKind: String, val firstId: String, val payload: String?)

    private val lock = Any()
    private var current: WindowState? = null
    private val blocks = ArrayList<T>()

    /**
     * Append [block] to the pending window. A pending window of a different
     * [iconKind] is drained — and handed to [publish] — before the new window
     * starts, which preserves call order. [publish] runs INSIDE the lock.
     */
    fun append(block: T, iconKind: String, payload: String?, publish: (Window<T>) -> Unit) {
        synchronized(lock) {
            val open = current
            if (open != null && open.iconKind != iconKind) {
                publishLocked(publish)
            }
            val stillOpen = current
            if (stillOpen == null) {
                current = WindowState(iconKind = iconKind, firstId = idOf(block), payload = payload)
            } else if (payload != null) {
                // Last non-null payload wins — parity with the old
                // pendingSysInfoPayload write, which nothing consumed
                // (backlog :2525 R5 is a deliberate negative decision). Kept so
                // the write sequence stays identical; do NOT wire it up here.
                current = WindowState(stillOpen.iconKind, stillOpen.firstId, payload)
            }
            blocks.add(block)
        }
    }

    /**
     * Drain the pending window (if any) into [publish]. No-op when no window is
     * open, so a stale timer that fires after a flush cannot emit an empty card.
     * [publish] runs INSIDE the lock.
     */
    fun flush(publish: (Window<T>) -> Unit) {
        synchronized(lock) {
            publishLocked(publish)
        }
    }

    /** Caller must hold [lock]: snapshot the window, clear it, then publish. */
    private fun publishLocked(publish: (Window<T>) -> Unit) {
        val state = current ?: return
        val drained = Window(
            firstId = state.firstId,
            iconKind = state.iconKind,
            payload = state.payload,
            blocks = blocks.toList(),
        )
        current = null
        blocks.clear()
        publish(drained)
    }
}

// [fix/da1024-A] deep-audit-1024 ISSUE-01: retention window for the staged
// system-share copies under `cacheDir/share_inbound/`. 24h — the same window as
// the sibling cacheDir prunes (LargeContentGuard, FullscreenImageViewer,
// ChatMutationMethods.pruneStaleAttachments).
internal const val SHARE_INBOUND_TTL_MS = 24L * 60L * 60L * 1000L

/**
 * Delete `share_inbound` copies older than [maxAgeMs]; `0` when the dir is
 * missing or empty (`listFiles()` null). Pure JVM — no Android dependency — so
 * the TTL boundary is unit-testable. Only regular files count, and a failed
 * delete counts as kept: the prune must never block the copy it precedes.
 *
 * @param nowMs clock reading, injected so the boundary is testable.
 * @param maxAgeMs retention window; defaults to [SHARE_INBOUND_TTL_MS].
 *
 * ponytail: 只在入站拷贝前顺带清扫（无后台巡检）| 天花板: 分享过就不再分享的人，
 * 副本会留到 cache 被系统回收 | 升级触发: share_inbound 在存储诊断里成为可增长目录
 */
internal fun pruneExpiredShareInboundFiles(
    inboundDir: java.io.File,
    nowMs: Long,
    maxAgeMs: Long = SHARE_INBOUND_TTL_MS,
): Int {
    val children = inboundDir.listFiles() ?: return 0
    val cutoff = nowMs - maxAgeMs
    var deleted = 0
    for (f in children) {
        if (f.isFile && f.lastModified() < cutoff && runCatching { f.delete() }.getOrDefault(false)) {
            deleted++
        }
    }
    return deleted
}

/**
 * [fix/dv23-b3] Composer intents raised OUTSIDE the composer.
 *
 * The composer has exactly one writer: `ChatInputArea`. It owns the live field
 * state and the 150 ms IME-burst debounce, so any intent that touches the
 * composer must be resolved there, against the field's live text — never here
 * against [ChatViewModel.inputText], which lags by the debounce window.
 *
 * Intentionally tiny: an enum-like command set, not a general bus. Adding a
 * member is only justified when a caller cannot reach the composer state at all
 * (it lives in the child composable's `remember`).
 */
sealed interface ComposerCommand {
    /**
     * Toolbar `/` button: open the slash menu over the current text, or close
     * it when already open. Never clobbers existing composer content (see
     * `showSlashMenuOverInput`).
     */
    data object ToggleSlashMenu : ComposerCommand

    /** Tap outside / system back: close the slash menu, keep the body text. */
    data object DismissSlashMenu : ComposerCommand

    /**
     * Clear-chat confirmation: wipe the composer through the three-write funnel
     * (`clearComposerInput`) — a bare `setInputText("")` is dropped by the
     * StateFlow when the value already equals "".
     */
    data object Clear : ComposerCommand

    /**
     * [dv24/B-05] Replace the whole composer body with [text] — the message
     * edit prefill and the 'Context Full' restore.
     *
     * Resolved by the composer against its live text so the write reaches BOTH
     * copies (ViewModel string + field). Writing only the ViewModel string is
     * an equal write when the draft already reads [text], and `MutableStateFlow`
     * drops it: the field keeps its old selection and, worse, the still-live
     * 150 ms IME burst flushes its pre-edit snapshot over the edit.
     */
    data class ReplaceText(
        val text: String,
        /** null = caret to the end of [text]. */
        val caretOverride: Int? = null,
    ) : ComposerCommand

    /**
     * [incr1118 D2-F02] Put folded blocks back into the chip row — the
     * cross-session "Move to…" transfer's second cargo, after [AppendText].
     *
     * A command rather than a direct call because the paste buffer belongs to
     * the composer: ChatScreen (which drains the transfer) must not touch it,
     * and the ordinary write path already goes through this intent channel.
     * The receiving composer decides the shape (detached rows).
     */
    data class RestoreDraftPastes(val pastes: List<PastedText>) : ComposerCommand

    /**
     * [dv24/B-05] Append [text] to whatever the composer holds right now —
     * the system share injection, the cross-session Move-to transfer and the
     * selection "add to input" action.
     *
     * The separator is a parameter because the three callers disagree on
     * purpose (a shared paragraph starts on its own line; a text snippet is
     * inline), and [trimExistingEnd] / [trailingSpace] encode the two tail
     * conventions that were previously spelled out at each caller.
     */
    data class AppendText(
        val text: String,
        val separator: String = " ",
        val trimExistingEnd: Boolean = true,
        val trailingSpace: Boolean = true,
    ) : ComposerCommand
}

// ─────────────────────────────────────────────────────────────────────────────
// [incr1117-B F-03 / F-03b] Two composer decisions that used to be spelled
// inline inside a 4000-line class and a Compose effect — where no JVM test could
// reach them, which is why both shipped broken. They are pure on purpose: the
// bodies hold the rule, the call sites only apply it.
// ─────────────────────────────────────────────────────────────────────────────

/**
 * [incr1117-B F-03] What the paste row must look like when edit mode is entered.
 *
 * @property snapshot what `cancelEdit()` hands back — the user's draft, captured
 *   ONCE, on the first entry. A repeated entry (editing B without leaving A)
 *   keeps the original snapshot: the row visible while editing A is A's refolded
 *   chip, which is exactly what must NOT become the draft.
 * @property live the chips the composer holds while editing — always empty.
 *   Entering edit mode means "the composer represents this turn", the same way
 *   the attachment branch replaces `_attachments` with the restaged set; the
 *   edited turn's own paste is put back by the refold that follows, not by
 *   carrying anything over.
 *
 * The defect this replaces: re-entry assigned `live = snapshot`, so the draft's
 * detached blocks sat in the row next to the edited turn's. `stashPastedText`
 * appended B's block after them, and `expandPastedTextWithSplit` consumes EVERY
 * detached block at send time — the unsent draft paste was written permanently
 * into history message B.
 */
internal data class EditPastesEntry(
    val snapshot: List<PastedText>,
    val live: List<PastedText>,
)

/**
 * [incr1118 D1-F02] What the paste row must look like after `cancelEdit()`.
 *
 * The snapshot was taken while the composer still held the DRAFT: an inline
 * chip's `[Pasted#N]` literal sat in the draft text at a caret the user chose.
 * Entering edit mode replaced that text with the edited turn's prefill, and the
 * exit path clears the field on the way out (the prefill is not the draft) —
 * so the literal is gone while the block is not.
 *
 * An inline row without its literal is unexpandable: [expandPastePlaceholders]
 * matches literals only, [appendUnlinkedPastes] takes detached rows only, and
 * [unexpandedPasteMarkers] has nothing to complain about. The chip renders, the
 * send succeeds, the content is GONE. Re-typing the literal to "fix" that would
 * put noise in a field the user just emptied; the honest shape is the detached
 * arm — no literal, block appended after the body — which is exactly how the
 * same paste would travel if it were pasted today.
 *
 * Rule: keep an entry inline only when the composer still carries its literal
 * (a caller that cancels without clearing the field keeps the old shape).
 */
internal fun pastesAfterCancelEdit(
    snapshot: List<PastedText>,
    liveText: String,
): List<PastedText> = snapshot.map { entry ->
    if (entry.inlineMarker && entry.placeholder !in liveText) entry.copy(inlineMarker = false) else entry
}


/**
 * [incr1118 D2-F02] Which paste chips a "Move to…" transfer must carry.
 *
 * `PendingTransfer` used to ship the field text and the attachments only. The
 * source expands its inline markers into the text before stashing
 * ([ChatViewModel.expandPastedText] consumes every entry it can resolve), so
 * what is left in the buffer are the blocks that are NOT in the text: detached
 * pastes (the common "paste a report, then type an instruction" draft) and
 * orphan rows whose literal the user deleted. Both were dropped on the floor —
 * the source's `clearComposerInput()` then emptied the buffer, so the material
 * was unrecoverable and the target session silently sent the instruction alone.
 *
 * They travel as detached rows: nothing in the transferred text references
 * them, so the target appends them after the body on send (the documented
 * "body, then material" order) and no re-written literal can collide with the
 * target session's own chips.
 */
internal fun pastesCarriedByMove(
    pastes: List<PastedText>,
    movedText: String,
): List<PastedText> = pastes.filter { entry ->
    // An inline row whose literal is still in the moved text was already
    // carried BY the text — carrying the block again would send it twice.
    !(entry.inlineMarker && entry.placeholder in movedText)
}.map { entry ->
    if (entry.inlineMarker) entry.copy(inlineMarker = false) else entry
}

/** @see EditPastesEntry */
internal fun editPastesOnEnter(
    current: List<PastedText>,
    snapshot: List<PastedText>?,
): EditPastesEntry = EditPastesEntry(
    snapshot = snapshot ?: current.toList(),
    live = emptyList(),
)

/**
 * [incr1117-B F-03b] Did this drained system share put anything in the composer?
 *
 * The share drain used to call `markShareInjected()` unconditionally. When every
 * item failed to land — the staged file is gone, the byte copy threw, or the
 * shared "text" is whitespace — the flag was armed over an empty draft, so
 * `MoveToCapsuleGate.observeFrame` could never latch `sawContent` and therefore
 * could never spend the arm: the "Move to…" pill reappeared over the next
 * unrelated draft the user typed.
 *
 * @param attachmentLanded which attachment items `addAttachmentFromStagedShare`
 *   actually added (its return value, not its intent).
 */
internal fun shareDrainLanded(
    items: List<com.rikkaminis.app.share.PendingShare.Item>,
    attachmentLanded: (com.rikkaminis.app.share.PendingShare.Item) -> Boolean,
): Boolean = items.any { item ->
    when (item.kind) {
        com.rikkaminis.app.share.PendingShare.Item.Kind.INLINE_TEXT -> item.value.isNotBlank()
        com.rikkaminis.app.share.PendingShare.Item.Kind.ATTACHMENT -> attachmentLanded(item)
    }
}

/**
 * [FIX-DEFERRED-1119 F-21] Run one suspending step; report a real failure,
 * rethrow a cancellation.
 *
 * `runCatching { suspendCall() }` is a cancellation trap: `runCatching` catches
 * `Throwable`, so the `CancellationException` that a Stop raises out of a
 * suspended Room write lands in `onFailure` and the coroutine keeps executing
 * the statements that follow. On the resume path that meant the turn continued
 * past the enclosing `catch (CancellationException)`: it appended a `user` turn
 * to the in-memory history (with a null `dbMessageId`, because the row may
 * never have been written) and re-armed `SessionActivityTracker` after the user
 * had already stopped the run.
 *
 * The same species had already been repaired at least three times
 * (`ChatModelRouting`, `AgentLoopEngine`, `ConversationHistoryTool`), so the
 * rule lives in one expression here rather than as a fourth inline
 * `is CancellationException` test: cancellation always wins, an ordinary
 * failure is reported by the caller and answers null.
 *
 * Deliberately NOT reusing `Throwable.asConsumerSideCancellation()`: that
 * predicate exists to tell a *stream teardown* from a *stream error* and keys on
 * `cause == null`. A DB write's cancellation carries no such meaning — no
 * failure can be persisted anyway, so every `CancellationException` is
 * rethrown.
 */
internal suspend fun <T> attemptUnlessCancelled(
    onFailure: (Exception) -> Unit,
    block: suspend () -> T,
): T? {
    return try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onFailure(e)
        null
    }
}
