package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.rikkaminis.app.service.SessionConcurrencyManager
import com.rikkaminis.app.R
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.ui.components.MinisTextButton
import com.rikkaminis.app.ui.settings.RuntimeLimitsScreen
import com.rikkaminis.app.ui.components.pollWhileStarted

/**
 * Session Token Usage bottom sheet — mirrors iOS `TokenUsageSheet` and uses
 * the standardized chat sheet shell so its header/dismiss behavior matches
 * every other "⋯" menu sheet.
 *
 * Sections (top to bottom):
 *   - Context: Context Used / Context Window / Max Output
 *   - Run budget and application-wide session occupancy
 *   - Thinking (only when the model supports reasoning): On/Off / Level / Supported
 *   - Tokens (Session Total): Input (incl. cache) / Output
 *   - Cache (Session Total): Cache Read / Cache Write / Cache Hit Rate
 *   - Agent execution: persisted logical model-interaction rounds
 *
 * Room drives token history and the execution ledger. Only cheap in-memory
 * runtime values are sampled once a second while the host is STARTED.
 */
@Composable
fun TokenUsageSheet(
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
) {
    var showContextSettings by remember { mutableStateOf(false) }
    if (showContextSettings) {
        StandardChatSheet(
            title = null,
            onDismiss = { showContextSettings = false },
            onBackPress = { showContextSettings = false },
            heightFraction = 0.95f,
            showClose = false,
        ) {
            RuntimeLimitsScreen(onBack = { showContextSettings = false })
        }
        return
    }
    var persistentId by remember(viewModel) { mutableStateOf(viewModel.realSessionId) }
    var stats by remember(viewModel, persistentId) { mutableStateOf<SessionTokenStats?>(null) }
    var budget by remember(viewModel) { mutableStateOf(viewModel.traceObserver.activeRunBudget?.displayBudget()) }
    var occupancy by remember { mutableStateOf(SessionConcurrencyManager.occupancy()) }
    var pauseReason by remember(viewModel) { mutableStateOf(viewModel.contextPause.value?.reason) }
    var waitRemaining by remember(viewModel) { mutableStateOf<String?>(null) }
    var contextPolicy by remember {
        mutableStateOf(Triple(
            AgentRuntimeLimitsPrefs.autoContextOffloadEnabled(),
            AgentRuntimeLimitsPrefs.autoCompactEnabled(),
            AgentRuntimeLimitsPrefs.autoContextTrimEnabled(),
        ))
    }
    // Model and group settings can change even when the message table is idle.
    var contextWindow by remember { mutableStateOf(viewModel.currentModelContextWindow) }
    var contextWindowSource by remember { mutableStateOf(viewModel.currentModelContextWindowSource) }
    var groupLimit by remember { mutableStateOf(viewModel.currentGroupContextLimit) }
    var maxOutput by remember { mutableStateOf(viewModel.currentModelMaxOutputTokens) }
    var thinking by remember { mutableStateOf(viewModel.thinkingInfo()) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle, persistentId) {
        val id = persistentId
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.observeSessionTokenStats(id).collect { stats = it }
        }
    }
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.pollWhileStarted {
            persistentId = viewModel.realSessionId
            budget = viewModel.traceObserver.activeRunBudget?.displayBudget()
            occupancy = SessionConcurrencyManager.occupancy()
            pauseReason = viewModel.contextPause.value?.reason
            waitRemaining = pauseReason?.rateDeadline()?.let { deadline ->
                val cooldown = viewModel.activeRateCooldown()
                if (cooldown?.quotaExhausted == true) null
                else usageClock(maxOf(deadline, cooldown?.untilMs ?: 0L) - System.currentTimeMillis())
            }
            contextWindow = viewModel.currentModelContextWindow
            contextWindowSource = viewModel.currentModelContextWindowSource
            groupLimit = viewModel.currentGroupContextLimit
            maxOutput = viewModel.currentModelMaxOutputTokens
            thinking = viewModel.thinkingInfo()
            contextPolicy = Triple(
                AgentRuntimeLimitsPrefs.autoContextOffloadEnabled(),
                AgentRuntimeLimitsPrefs.autoCompactEnabled(),
                AgentRuntimeLimitsPrefs.autoContextTrimEnabled(),
            )
        }
    }

    StandardChatSheet(
        title = stringResource(R.string.token_usage_sheet_title),
        onDismiss = onDismiss,
        // Fit-content: the sheet grows to hold every stat section (Context /
        // Thinking / Tokens / Cache / Agent execution) so they're all visible the
        // moment it opens — a fixed 0.5 detent (the old T148 choice, iOS
        // `.medium` parity) clipped the lower sections behind a scroll.
        heightFraction = null,
        // Read-only stats sheet: swipe-down and scrim tap already dismiss it,
        // so the header close button is redundant — drop it.
        showClose = false,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            val s = stats
            val onText = stringResource(R.string.common_on)
            val offText = stringResource(R.string.common_off)
            val yesText = stringResource(R.string.common_yes)
            val noText = stringResource(R.string.common_no)
            StatSection(title = stringResource(R.string.token_usage_section_context)) {
                StatRow(stringResource(R.string.token_usage_context_used), formatTokens(s?.context ?: 0))
                contextWindow?.let { w ->
                    // [T-context-window-sources] Source-aware display.
                    //  * EXPLICIT model window: value = model window (minOf with
                    //    group limit). Annotate when clamped by the group limit.
                    //  * HEURISTIC model window (no metadata): group-priority —
                    //    if a group limit exists, w IS that limit (authoritative
                    //    budget), otherwise w is the id-guess. In both cases the
                    //    element's SelestialGuess shadow should not masquerade as
                    //    fact, and the running "group limit" provenance should be
                    //    called out.
                    val isHeuristic = contextWindowSource == LLMModel.ContextWindowSource.HEURISTIC
                    // [audit-0917] Snapshot the delegated property into a local
                    // val: Kotlin cannot smart-cast a `by remember` property.
                    val limit = groupLimit
                    val annotation = when {
                        isHeuristic && limit != null ->
                            // Model window guessed + group limit set → group limit
                            // is the authoritative budget we're running on.
                            stringResource(R.string.token_usage_context_window_group_limit_applied, formatTokens(w))
                        limit != null && w < limit.tokens ->
                            stringResource(
                                R.string.token_usage_context_window_group_limit,
                                formatTokens(limit.tokens),
                            )
                        else -> null
                    }
                    StatRow(
                        stringResource(R.string.token_usage_context_window),
                        if (annotation != null) formatTokens(w) + annotation else formatTokens(w),
                    )
                    if (isHeuristic) {
                        // Model side is only an id-guess (no models.dev / catalog
                        // metadata, no user override). A 1M model silently
                        // landing on the 128K guess wastes paid context, so flag
                        // it and point to the model-details fix. When a group
                        // limit is set it has already taken over as the budget,
                        // so this is informational about the model's real window.
                        Text(
                            text = stringResource(R.string.token_usage_context_window_heuristic_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                        )
                    }
                }
                maxOutput?.let { StatRow(stringResource(R.string.token_usage_max_output), formatTokens(it)) }
                StatRow(stringResource(R.string.runtime_auto_context_offload), if (contextPolicy.first) onText else offText)
                StatRow(stringResource(R.string.runtime_auto_compact), if (contextPolicy.second) onText else offText)
                StatRow(stringResource(R.string.runtime_auto_context_trim), if (contextPolicy.third) onText else offText)
                MinisTextButton(onClick = { showContextSettings = true }) {
                    Text(stringResource(R.string.context_management_settings))
                }
            }

            StatSection(title = stringResource(R.string.usage_run_budget)) {
                val current = budget
                when {
                    current != null -> {
                        val left = current.remaining
                        StatRow(stringResource(R.string.usage_run_turns), "${left.turnsRemaining} / ${current.maxTurns}", current.lowTurns)
                        StatRow(stringResource(R.string.usage_run_attempts), "${left.providerAttemptsRemaining} / ${current.maxAttempts}", current.lowAttempts)
                        StatRow(stringResource(R.string.runtime_limits_tool_calls), "${left.toolCallsRemaining} / ${current.maxTools}", current.lowTools)
                        StatRow(stringResource(R.string.usage_run_time), usageClock(left.millisRemaining), current.lowTime)
                        if (current.warning) {
                            Text(
                                text = stringResource(R.string.usage_run_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    waitRemaining != null -> StatRow(stringResource(R.string.usage_run_wait), waitRemaining.orEmpty())
                    pauseReason?.isRatePause() == true -> Text(
                        text = stringResource(if (viewModel.activeRateCooldown()?.quotaExhausted == true) R.string.provider_quota_exhausted else R.string.provider_rate_limited),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    pauseReason?.startsWith(RUN_BUDGET) == true -> Text(
                        text = stringResource(R.string.usage_run_paused),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    else -> Text(
                        text = stringResource(R.string.usage_run_idle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(
                        R.string.usage_run_sessions,
                        SessionConcurrencyManager.effectiveMax, occupancy.active, occupancy.waiting,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(
                    text = stringResource(R.string.usage_run_local_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            thinking?.let { t ->
                StatSection(title = stringResource(R.string.token_usage_section_thinking)) {
                    StatRow(stringResource(R.string.token_usage_thinking_label), if (t.enabled) onText else offText)
                    if (t.enabled) StatRow(stringResource(R.string.token_usage_thinking_level), t.level)
                    StatRow(stringResource(R.string.token_usage_thinking_supported), if (t.supported) yesText else noText)
                }
            }

            StatSection(title = stringResource(R.string.token_usage_section_tokens)) {
                val inputTotal = (s?.input ?: 0L) + (s?.cacheRead ?: 0L) + (s?.cacheWrite ?: 0L)
                StatRow(stringResource(R.string.token_usage_input_with_cache), formatTokens(inputTotal))
                StatRow(stringResource(R.string.token_usage_output), formatTokens(s?.output ?: 0L))
            }

            StatSection(title = stringResource(R.string.token_usage_section_cache)) {
                StatRow(stringResource(R.string.token_usage_cache_read), formatTokens(s?.cacheRead ?: 0L))
                StatRow(stringResource(R.string.token_usage_cache_write), formatTokens(s?.cacheWrite ?: 0L))
                val totalInput = (s?.input ?: 0L) + (s?.cacheRead ?: 0L) + (s?.cacheWrite ?: 0L)
                if (totalInput > 0L && (s?.cacheRead ?: 0L) > 0L) {
                    val rate = (s!!.cacheRead.toDouble() / totalInput) * 100
                    StatRow(stringResource(R.string.usage_label_cache_hit_rate), String.format("%.1f%%", rate))
                }
            }

            StatSection(title = stringResource(R.string.token_usage_section_agent_loop)) {
                StatRow(stringResource(R.string.token_usage_total_loops), s?.modelInteractionRounds?.toString() ?: "—")
                Text(
                    text = stringResource(R.string.token_usage_rounds_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (s != null && !s.interactionCoverageComplete) {
                    Text(
                        text = stringResource(
                            if (s.interactionCoverageReason == "legacy_history") R.string.token_usage_rounds_legacy
                            else R.string.token_usage_rounds_incomplete,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatSection(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title.uppercase(),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        content()
    }
}

@Composable
private fun StatRow(label: String, value: String, warning: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            modifier = Modifier.widthIn(max = 180.dp),
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace,
            color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
        )
    }
    HorizontalDivider(
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
    )
}

// iOS formatting: "%.1fM" >= 1M, "%.1fK" >= 1k, raw otherwise.
private fun formatTokens(n: Long): String = when {
    n >= 1_000_000L -> String.format("%.1fM", n / 1_000_000.0)
    n >= 1_000L -> String.format("%.1fK", n / 1_000.0)
    else -> n.toString()
}

private fun formatTokens(n: Int): String = formatTokens(n.toLong())
