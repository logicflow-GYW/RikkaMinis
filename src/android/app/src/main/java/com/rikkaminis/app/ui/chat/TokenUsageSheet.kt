package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.rikkaminis.app.R
import com.rikkaminis.app.service.SessionConcurrencyManager
import com.rikkaminis.app.ui.components.pollWhileStarted
import com.rikkaminis.app.ui.settings.RuntimeLimitsScreen
import kotlinx.coroutines.flow.Flow

/** Keep the Room subscription independent of the clock, expansion and settings navigation. */
@Composable
fun TokenUsageSheet(viewModel: ChatViewModel, routeSessionId: String, onDismiss: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var persistentId by remember(viewModel) { mutableStateOf(viewModel.realSessionId) }
    val stats = key(viewModel) { rememberSessionUsage(persistentId, viewModel::observeSessionTokenStats) }
    var model by remember(viewModel) { mutableStateOf(viewModel.usageModel()) }
    var status by remember(viewModel) { mutableStateOf(viewModel.usageStatus()) }
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.pollWhileStarted {
            persistentId = viewModel.realSessionId
            model = viewModel.usageModel()
            status = viewModel.usageStatus()
        }
    }

    // The route survives ViewModel recreation and stays fixed when a draft is promoted.
    SessionUsagePanel(routeSessionId, stats, model, status, onDismiss, onSettingsReturn = {
        model = viewModel.usageModel()
        status = viewModel.usageStatus()
    })
}

@Composable
internal fun rememberSessionUsage(
    persistentId: String,
    observe: (String) -> Flow<SessionTokenStats>,
): SessionTokenStats? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var stats by remember(persistentId) { mutableStateOf<SessionTokenStats?>(null) }
    LaunchedEffect(lifecycle, persistentId) {
        val id = persistentId
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            observe(id).collect { stats = it }
        }
    }
    return stats
}

@Composable
internal fun SessionUsagePanel(
    sessionId: String,
    stats: SessionTokenStats?,
    model: UsageModel,
    status: UsageStatus?,
    onDismiss: () -> Unit,
    onSettingsReturn: () -> Unit,
) = key(sessionId) {
    var settings by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    var showCache by rememberSaveable { mutableStateOf(false) }
    var showModel by rememberSaveable { mutableStateOf(false) }
    var showRun by rememberSaveable { mutableStateOf(false) }
    if (settings) {
        val back = {
            onSettingsReturn()
            settings = false
        }
        ChatSheetFrame(
            onDismiss = back, onBackPress = back, heightFraction = 0.95f,
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            dragHandle = { UsageDragHandle() },
        ) {
            RuntimeLimitsScreen(onBack = back, focusContext = true)
        }
    } else {
        ChatSheetFrame(
            onDismiss = onDismiss, heightFraction = null,
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            dragHandle = { UsageDragHandle() },
            header = { UsageSheetHeader(onDismiss) },
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll)
                    .padding(horizontal = 20.dp).padding(top = 4.dp, bottom = 16.dp),
            ) {
                status?.let { RunStatus(it, showRun) { showRun = !showRun } }
                SessionTotals(stats, showCache) { showCache = !showCache }
                GroupDivider()
                ContextUsage(model, stats?.lastContext, showModel) { showModel = !showModel }
                GroupDivider()
                SettingsLink { settings = true }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UsageDragHandle() {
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
private fun UsageSheetHeader(onDismiss: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .padding(start = 20.dp, end = 8.dp)
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val type = MaterialTheme.typography
        val titleStyle = if (LocalConfiguration.current.screenWidthDp < 360) type.titleMedium else type.titleLarge
        Text(
            text = stringResource(R.string.token_usage_sheet_title),
            modifier = Modifier.weight(1f).padding(end = 8.dp, top = 8.dp, bottom = 8.dp),
            style = titleStyle.copy(lineBreak = LineBreak.Heading),
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.standard_sheet_close),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

internal data class UsageModel(
    val window: UsageWindow,
    val maxOutput: Int?,
    val thinking: ThinkingInfo?,
    val policy: ContextManagementPolicy,
)

private fun ChatViewModel.usageModel(): UsageModel {
    val model = liveEffectiveModel()
    return UsageModel(
        window = UsageWindow(
            currentModelContextWindow, model?.contextWindowSource,
            currentGroupContextLimit?.tokens, model?.contextWindow,
        ),
        maxOutput = model?.maxOutputTokens,
        thinking = thinkingInfo(),
        policy = ContextManagementPolicy.current(),
    )
}

private fun ChatViewModel.usageStatus(): UsageStatus? {
    val streaming = isStreaming.value
    val reason = contextPause.value?.takeIf { it.sessionId == activeSessionId }?.reason
    // A refusal without a retry deadline can end in an inline error instead
    // of a durable pause. Never attribute an unrelated chat's hold to idle UI.
    val cooldown = if (!streaming && (reason == null || reason.isRatePause())) activeRateCooldown() else null
    val resumable = !streaming && reason == null && canResume.value
    val assistant = if (reason == null && (cooldown != null || resumable)) {
        val current = messages.value
        current.getOrNull(current.currentAssistantIndex())
    } else null
    val failed = error.value != null || !assistant?.error.isNullOrBlank()
    return usageStatus(
        streaming, traceObserver.activeRunBudget?.displayBudget(), reason,
        cooldown, System.currentTimeMillis(), failed, resumable,
        providerLimited = assistant?.hasProviderLimit(rateEntry()) == true,
        queued = streaming && SessionConcurrencyManager.isSuspended(activeSessionId),
    )
}

@Composable
private fun SessionTotals(stats: SessionTokenStats?, expanded: Boolean, toggle: () -> Unit) {
    SectionToggle(R.string.session_usage_totals, R.string.session_usage_cache_rounds, expanded, toggle)
    val colors = MaterialTheme.colorScheme
    val labelSize = MaterialTheme.typography.labelLarge.fontSize
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .background(colors.secondaryContainer, MaterialTheme.shapes.medium)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // Reserve about eight em per label. Avoid intrinsic measurement of
        // auto-sized text: its pre-fit height left blank space at large scales.
        if (maxWidth < with(LocalDensity.current) { labelSize.toDp() } * 16) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InlineTotal(R.string.token_usage_input_with_cache, stats?.reportedInput)
                InlineTotal(R.string.token_usage_output, stats?.reportedOutput)
            }
        } else {
            Row(
                Modifier.fillMaxWidth().drawBehind {
                    val x = size.width / 2
                    drawLine(
                        colors.onSecondaryContainer.copy(alpha = 0.22f),
                        Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx(),
                    )
                },
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Total(R.string.token_usage_input_with_cache, stats?.reportedInput, Modifier.weight(1f))
                Total(R.string.token_usage_output, stats?.reportedOutput, Modifier.weight(1f))
            }
        }
    }
    if (stats != null && (stats.reports.inputs < stats.reports.rows || stats.reports.outputs < stats.reports.rows)) {
        Note(R.string.session_usage_partial_tokens)
    }
    if (expanded) Details {
        val reports = stats?.reports
        StatRow(
            R.string.token_usage_cache_read, tokens(stats?.reportedRead),
            partial = reports != null && reports.reads in 1 until reports.rows,
        )
        StatRow(
            R.string.token_usage_cache_write, tokens(stats?.reportedWrite),
            partial = reports != null && reports.writes in 1 until reports.rows,
        )
        val rate = stats?.cacheHitPercent?.let {
            if (it > 0 && it < 0.1) "<%.1f%%".format(0.1) else "%.1f%%".format(it)
        }
        StatRow(R.string.usage_label_cache_hit_rate, rate ?: UNKNOWN)
        if (reports != null) {
            Note(when {
                reports.reads == 0 && reports.writes == 0 -> R.string.session_usage_cache_missing
                reports.reads < reports.rows || reports.writes < reports.rows -> R.string.session_usage_cache_partial
                else -> R.string.session_usage_cache_included
            })
        }
        GroupDivider()
        StatRow(
            R.string.token_usage_total_loops, stats?.modelInteractionRounds?.toString() ?: UNKNOWN,
            partial = stats?.modelInteractionRounds != null && !stats.interactionCoverageComplete,
        )
        Note(R.string.token_usage_rounds_description)
        if (stats != null && !stats.interactionCoverageComplete) {
            Note(if (stats.interactionCoverageReason == "legacy_history") R.string.token_usage_rounds_legacy
                 else R.string.token_usage_rounds_incomplete)
        }
    }
}

@Composable
private fun InlineTotal(label: Int, value: Long?) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        TotalNumber(value, Modifier.weight(0.75f), TextAlign.End)
    }
}

@Composable
private fun Total(label: Int, value: Long?, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}) {
        Text(
            stringResource(label), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        TotalNumber(value, Modifier.fillMaxWidth(), TextAlign.Start)
    }
}

@Composable
private fun TotalNumber(value: Long?, modifier: Modifier, align: TextAlign) {
    BasicText(
        tokens(value), modifier,
        style = MaterialTheme.typography.headlineMedium.copy(
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum", textAlign = align,
        ),
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = 16.sp, maxFontSize = 28.sp, stepSize = 1.sp),
    )
}

@Composable
private fun ContextUsage(model: UsageModel, report: Int?, expanded: Boolean, toggle: () -> Unit) {
    SectionToggle(R.string.token_usage_section_context, R.string.session_usage_model_policy, expanded, toggle)
    val window = model.window
    val value = tokens(window.effective?.toLong())
    val source = when {
        window.effective == null -> null
        window.groupApplied -> R.string.session_usage_group
        window.estimated -> R.string.session_usage_estimate
        window.modelSource != null -> R.string.session_usage_model
        else -> null
    }
    StatRow(R.string.session_usage_last_report, tokens(report?.toLong()))
    StatRow(
        R.string.session_usage_window,
        if (source != null && (window.estimated || window.groupApplied)) "$value · ${stringResource(source)}" else value,
    )
    if (window.exceededBy(report)) Note(R.string.session_usage_window_changed)
    if (expanded) Details {
        StatRow(R.string.session_usage_source, source?.let { stringResource(it) } ?: UNKNOWN)
        if (window.groupApplied && !window.estimated && window.modelLimit != null) {
            StatRow(R.string.session_usage_model_limit, tokens(window.modelLimit.toLong()))
        } else if (window.groupLimit != null && !window.groupApplied) {
            StatRow(R.string.session_usage_group_limit, tokens(window.groupLimit.toLong()))
        }
        if (window.estimated) {
            Note(if (window.groupApplied) R.string.session_usage_group_override
                 else R.string.token_usage_context_window_heuristic_warning, warning = !window.groupApplied)
        }
        StatRow(R.string.token_usage_max_output, tokens(model.maxOutput?.toLong()))
        StatRow(
            R.string.thinking_level_sheet_title,
            when {
                model.thinking == null -> UNKNOWN
                !model.thinking.supported -> stringResource(R.string.slash_thinking_unsupported)
                else -> model.thinking.level
            },
        )
        GroupDivider()
        val on = stringResource(R.string.common_on)
        val off = stringResource(R.string.common_off)
        StatRow(R.string.runtime_auto_context_offload, if (model.policy.offload) on else off)
        StatRow(R.string.runtime_auto_compact, if (model.policy.compact) on else off)
        StatRow(R.string.runtime_auto_context_trim, if (model.policy.trim) on else off)
    }
}

@Composable
private fun SettingsLink(open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = open).heightIn(min = 52.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        val primary = MaterialTheme.colorScheme.primary
        Icon(Icons.Default.Tune, null, Modifier.size(20.dp), tint = primary)
        Text(
            stringResource(R.string.context_management_settings), Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge, color = primary,
        )
        Text(
            stringResource(R.string.session_usage_all_sessions), Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
        )
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), tint = primary)
    }
}

@Composable
private fun RunStatus(status: UsageStatus, expanded: Boolean, toggle: () -> Unit) {
    val queued = status == UsageStatus.Queued
    val warning = !queued && (status !is UsageStatus.Running || status.budget?.warning == true)
    val colors = MaterialTheme.colorScheme
    val tint = if (warning) colors.onErrorContainer else colors.primary
    val background = if (warning) colors.errorContainer else colors.surfaceContainerHigh
    Column(
        Modifier.fillMaxWidth().padding(top = 10.dp).background(background, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp),
    ) {
        Row(
            if (queued) Modifier.fillMaxWidth().heightIn(min = 48.dp) else Modifier.expandable(expanded, toggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(8.dp).background(tint, CircleShape))
            Text(
                statusTitle(status), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                color = if (warning) tint else colors.onSurface,
            )
            if (!queued) ExpandIcon(expanded)
        }
        if (expanded) {
            when (status) {
                UsageStatus.Queued -> return@Column
                is UsageStatus.Running -> {
                    status.budget?.let { budget ->
                        val low = budget.lowLimits
                        for (limit in UsageLimit.entries) {
                            StatRow(limit.label(), budget.value(limit), warning = limit in low)
                        }
                        if (budget.warning) Note(R.string.usage_run_warning, warning = true)
                    }
                    Note(R.string.usage_run_local_only)
                }
                is UsageStatus.RateLimit -> {
                    Note(when (status.action) {
                        RateAction.AUTO -> R.string.rate_pause_auto
                        RateAction.MANUAL -> R.string.rate_pause_manual
                        RateAction.RETRY -> R.string.provider_rate_limited
                    })
                    if (status.action != RateAction.AUTO) Note(R.string.session_usage_return_chat)
                }
                is UsageStatus.BudgetPause -> {
                    Note(R.string.budget_pause_resume)
                    Note(R.string.session_usage_return_chat)
                }
                is UsageStatus.Pause -> {
                    Note(when (status) {
                        UsageStatus.Pause.INTERRUPTED -> R.string.resume_banner_title
                        UsageStatus.Pause.QUOTA -> R.string.provider_quota_exhausted
                        UsageStatus.Pause.IMAGE -> R.string.context_pause_image_message
                        UsageStatus.Pause.COMPACT -> R.string.context_pause_waiting_compact_message
                        UsageStatus.Pause.PENDING_SEND -> R.string.context_pause_pending_send_message
                        UsageStatus.Pause.CONTEXT -> R.string.context_pause_message
                    })
                    Note(R.string.session_usage_return_chat)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun statusTitle(status: UsageStatus): String = when (status) {
    UsageStatus.Queued -> stringResource(R.string.task_list_queued)
    is UsageStatus.Running -> {
        val budget = status.budget
        val low = budget?.lowLimits.orEmpty()
        when {
            budget == null -> stringResource(R.string.session_usage_running)
            low.isEmpty() -> stringResource(R.string.session_usage_running_turns, budget.remaining.turnsRemaining)
            else -> {
                val first = low.first()
                val title = stringResource(
                    R.string.session_usage_low, stringResource(first.label()), budget.value(first),
                )
                if (low.size > 1) stringResource(R.string.session_usage_low_count, title, low.size) else title
            }
        }
    }
    is UsageStatus.RateLimit -> status.wait?.let { stringResource(R.string.session_usage_wait, it) }
        ?: stringResource(R.string.rate_pause_title)
    is UsageStatus.BudgetPause -> {
        val limit = when (status.limit) {
            "turn_limit" -> R.string.runtime_limits_turns
            "provider_attempt_limit" -> R.string.runtime_limits_provider_attempts
            "deadline_reached" -> R.string.runtime_limits_deadline
            "tool_call_limit" -> R.string.runtime_limits_tool_calls
            "shell_command_limit" -> R.string.runtime_limits_shell_commands
            else -> null
        }
        if (limit != null) stringResource(R.string.session_usage_limit, stringResource(limit))
        else stringResource(R.string.usage_run_paused)
    }
    UsageStatus.Pause.INTERRUPTED -> stringResource(R.string.sessionlist_badge_paused)
    UsageStatus.Pause.QUOTA -> stringResource(R.string.session_usage_quota)
    UsageStatus.Pause.IMAGE -> stringResource(R.string.session_usage_image)
    UsageStatus.Pause.COMPACT -> stringResource(R.string.session_usage_compact)
    UsageStatus.Pause.PENDING_SEND -> stringResource(R.string.session_usage_pending)
    UsageStatus.Pause.CONTEXT -> stringResource(R.string.session_usage_context)
}

private fun UsageLimit.label() = when (this) {
    UsageLimit.TURNS -> R.string.usage_run_turns
    UsageLimit.ATTEMPTS -> R.string.usage_run_attempts
    UsageLimit.TOOLS -> R.string.session_usage_tools
    UsageLimit.TIME -> R.string.usage_run_time
}

private fun RunBudgetDisplay.value(limit: UsageLimit) = when (limit) {
    UsageLimit.TURNS -> "${remaining.turnsRemaining} / $maxTurns"
    UsageLimit.ATTEMPTS -> "${remaining.providerAttemptsRemaining} / $maxAttempts"
    UsageLimit.TOOLS -> "${remaining.toolCallsRemaining} / $maxTools"
    UsageLimit.TIME -> usageClock(remaining.millisRemaining)
}

@Composable
private fun SectionToggle(title: Int, detail: Int, expanded: Boolean, toggle: () -> Unit) {
    Row(
        Modifier.expandable(expanded, toggle), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            stringResource(title), Modifier.weight(1f), fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            stringResource(detail), Modifier.weight(1.2f), textAlign = TextAlign.End,
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        )
        ExpandIcon(expanded)
    }
}

@Composable
private fun Modifier.expandable(expanded: Boolean, toggle: () -> Unit): Modifier {
    val state = stringResource(if (expanded) R.string.session_usage_expanded else R.string.session_usage_collapsed)
    return fillMaxWidth().clip(MaterialTheme.shapes.small).semantics { stateDescription = state }
        .clickable(role = Role.Button, onClick = toggle).heightIn(min = 48.dp)
}

@Composable
private fun ExpandIcon(expanded: Boolean) {
    Icon(
        if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null,
        Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun Details(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = 10.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.medium)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        content = content,
    )
}

@Composable
private fun GroupDivider() {
    HorizontalDivider(
        Modifier.padding(top = 12.dp, bottom = 4.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

@Composable
private fun StatRow(label: Int, value: String, partial: Boolean = false, warning: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(vertical = 3.dp)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(label), Modifier.weight(1.1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            when {
                partial -> stringResource(R.string.session_usage_recorded, value)
                warning -> stringResource(R.string.session_usage_low_value, value)
                else -> value
            },
            Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
            color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun Note(text: Int, warning: Boolean = false) {
    Text(
        stringResource(text), Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
        color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private const val UNKNOWN = "—"

private fun tokens(n: Long?): String = when {
    n == null -> UNKNOWN
    n >= 1_000_000L -> "%.1fM".format(n / 1_000_000.0)
    n >= 1_000L -> "%.1fK".format(n / 1_000.0)
    else -> n.toString()
}
