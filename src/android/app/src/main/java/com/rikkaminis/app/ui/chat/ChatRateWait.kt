package com.rikkaminis.app.ui.chat

import androidx.lifecycle.viewModelScope
import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.model.ModelEntry
import com.rikkaminis.app.data.model.ProviderConfig
import com.rikkaminis.app.data.model.ProviderInstance
import com.rikkaminis.app.data.routing.MemberHealth
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.service.DispatchTasks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun ChatViewModel.rateEntry(): String? =
    _activeEntryId.value ?: currentProvider?.let { "scope:" + it.contextWindowScope() }

internal fun ChatViewModel.activeRateCooldown(): MemberHealth.Cooling? =
    rateEntry()?.let(groupRouter::activeCooldown)

internal fun ChatViewModel.rateRouteChanged(pause: ContextPauseEntity): Boolean =
    pause.rateRouteChanged(currentProvider?.model?.id, currentProvider?.contextWindowScope().orEmpty())

internal fun ChatViewModel.observeRateWaits(providerGeneration: StateFlow<Int>) {
    viewModelScope.launch {
        combine(contextPause, isStreaming, isCompacting, rateRestoreReady, providerGeneration) { pause, streaming, compacting, ready, _ ->
            pause?.takeIf { ready && !streaming && !compacting && currentProvider != null && it.reason.startsWith(RATE_WAIT) }
        }.collectLatest { pause ->
            val deadline = pause?.reason?.rateDeadline() ?: return@collectLatest
            val entry = rateEntry() ?: return@collectLatest
            if (rateRouteChanged(pause)) {
                // A user-selected route can be resumed manually, but the old
                // timer must never send the saved request to that new route.
                consumeRateWake(pause, automatic = true, eligible = false)
                return@collectLatest
            }
            val eligible = awaitRateWake(deadline, { groupRouter.healthOf(entry) })
            // A refusal, invalid snapshot or changed provider leaves a manual
            // pause. Never silently move the saved request to a different model.
            consumeRateWake(pause, automatic = true, eligible = eligible)
        }
    }
}

/** Both the timer and a tap at the deadline must take the same Room claim.
 * Keep this short operation separate from collectLatest: publishing the
 * consumed row cancels the old timer and must not abort the commit. */
internal fun ChatViewModel.consumeRateWake(
    pause: ContextPauseEntity,
    automatic: Boolean,
    eligible: Boolean = true,
) {
    // The recovery runtime preserves imported child pauses byte-for-byte.
    // A timer must not consume their automatic wake before resume refuses it.
    if (DispatchTasks.requiresRecoveryUpdate(context, pause.sessionId)) return
    val execution = chatRepository.execution ?: return
    val provider = currentProvider ?: return
    val entry = rateEntry() ?: return
    val manual = pause.copy(reason = pause.reason.afterRateResume())
    if (manual == pause) return
    val wake = if (automatic) AutomaticRateWake(
        manual, providerRepository.config.value.modelEntries.find { it.id == entry }, provider.instanceContext,
    ) else null
    fun sameEnabledProvider() = wake?.matchesRoute(rateEntry(), providerRepository.config.value) == true
    fun ownsPause() = !DispatchTasks.requiresRecoveryUpdate(context, pause.sessionId) &&
        _contextPause.value === pause && activeSessionId == pause.sessionId &&
        rateRestoreReady.value && !_isStreaming.value && !_isCompacting.value && _canResume.value
    viewModelScope.launch {
        try {
            if (!ownsPause()) return@launch
            val allowed = !automatic || (eligible && sameEnabledProvider() && pause.conditionFingerprint.isNotEmpty() &&
                withContext(Dispatchers.IO) {
                    pause.matchesRateRequest(provider.model.id, provider.contextWindowScope(), contextConditionFingerprint())
                })
            if (!ownsPause() || !execution.replacePauseIfCurrent(pause, manual)) return@launch
            if (_contextPause.value !== pause) return@launch
            val resumeNow = ownsPause() && allowed && currentProvider === provider && entry == rateEntry() &&
                (!automatic || (sameEnabledProvider() && _editingMessageId.value == null && groupRouter.isUsable(entry)))
            _contextPause.value = manual
            // Main-thread handoff without suspension. resume() repeats clock,
            // cooldown and claim checks, including Stop at the commit boundary.
            if (resumeNow) {
                // The timer hands the check to this one synchronous claim.
                // A later manual tap must be able to choose a different model.
                pendingAutomaticRateWake = wake
                try { resume() } finally { pendingAutomaticRateWake = null }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLogger.warning(ChatViewModel.TAG, "Rate pause retained: ${failure.javaClass.simpleName}")
        }
    }
}

/** An automatic claim can wait for a session slot while settings change. */
internal class AutomaticRateWake(
    private val manual: ContextPauseEntity,
    private val selected: ModelEntry?,
    instance: ProviderInstance?,
) {
    private val expected = instance?.copy()

    fun matchesRoute(activeEntry: String?, config: ProviderConfig): Boolean {
        val entry = selected ?: return false
        val instance = expected ?: return false
        return activeEntry == entry.id && entry.baseModel.id == manual.modelId &&
            entry.providerInstanceId == instance.id && instance.isEnabled &&
            config.modelEntries.find { it.id == entry.id } == entry &&
            config.instances.find { it.id == instance.id } == instance
    }

    /** The automatic attempt has already been consumed in Room. If the
     * route changed, retain its manual row and reopenable dispatch identity. */
    fun admitAfterSlot(
        current: ContextPauseEntity?,
        background: BackgroundDispatch?,
        now: Long,
        routeReady: () -> Boolean,
    ): Boolean {
        if (current !== manual) {
            background?.finish("Cancelled")
            return false
        }
        if (manual.reason.rateDeadline()?.let { now >= it } == true && routeReady()) return true
        background?.enterRun(manual.runId)
        background?.finishTurn(manual.reason)
        return false
    }
}
