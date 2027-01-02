package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.rikkaminis.app.R
import com.rikkaminis.app.ui.components.pollWhileStarted

@Composable
internal fun RunPauseCard(viewModel: ChatViewModel, reason: String, switchModel: () -> Unit) {
    val isRate = reason.isRatePause()
    val compacting by viewModel.isCompacting.collectAsState()
    val canResume by viewModel.canResume.collectAsState()
    var now by remember(reason) { mutableStateOf(System.currentTimeMillis()) }
    var cooldown by remember(reason, viewModel) { mutableStateOf(viewModel.activeRateCooldown()) }
    var routeChanged by remember(reason, viewModel) {
        mutableStateOf(viewModel.contextPause.value?.let(viewModel::rateRouteChanged) == true)
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (isRate) {
        LaunchedEffect(viewModel, lifecycle, reason) {
            lifecycle.pollWhileStarted {
                now = System.currentTimeMillis()
                cooldown = viewModel.activeRateCooldown()
                routeChanged = viewModel.contextPause.value?.let(viewModel::rateRouteChanged) == true
            }
        }
    }
    val until = reason.rateResumeDeadline(routeChanged, cooldown)
    val quota = cooldown?.quotaExhausted == true
    val ready = !isRate || (!quota && until != null && now >= until)

    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (isRate) {
                Text(stringResource(R.string.rate_pause_title), style = MaterialTheme.typography.titleSmall)
                if (until != null && !quota && !ready) {
                    Text(stringResource(R.string.usage_run_wait) + "  " + usageClock(until - now))
                }
                val explanation = when {
                    quota -> R.string.provider_quota_exhausted
                    until == null -> R.string.provider_rate_limited
                    reason.startsWith(RATE_WAIT) -> R.string.rate_pause_auto
                    else -> R.string.rate_pause_manual
                }
                Text(stringResource(explanation), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = switchModel) { Text(stringResource(R.string.context_pause_switch_model)) }
            } else {
                Text(stringResource(R.string.usage_run_paused), style = MaterialTheme.typography.titleSmall)
                val limit = when (reason.removePrefix(RUN_BUDGET)) {
                    "turn_limit" -> R.string.runtime_limits_turns
                    "provider_attempt_limit" -> R.string.runtime_limits_provider_attempts
                    "deadline_reached" -> R.string.runtime_limits_deadline
                    "tool_call_limit" -> R.string.runtime_limits_tool_calls
                    "shell_command_limit" -> R.string.runtime_limits_shell_commands
                    else -> R.string.usage_run_budget
                }
                Text(stringResource(limit), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.budget_pause_resume), style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { viewModel.resume() }, enabled = ready && canResume && !compacting) {
                    Text(stringResource(R.string.resume_action))
                }
                TextButton(onClick = { viewModel.cancelStream() }) { Text(stringResource(R.string.browser_stop)) }
            }
        }
    }
}
