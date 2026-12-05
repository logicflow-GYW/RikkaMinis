package com.rikkaminis.app.workspace

import java.util.Calendar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Foreground opportunities only. B owns correctness, receipts, consent and the spend ledger. */
class MemoryMaintenanceCoordinator(
    private val scope: CoroutineScope,
    private val runner: MemoryMaintenanceRunner,
    private val syncConfig: () -> Unit,
    private val hotView: () -> MemoryRuleProjection.View?,
    private val availableEntryIds: () -> Set<String> = { emptySet() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * [maint-coverage-1205] Ledger dates that carry no rule. Appended AFTER the
     * existing positional parameters so no caller has to re-order its arguments
     * for a statistic; the host owns the read, this class only formats it.
     */
    private val emptyLedgerDates: () -> Int = { 0 },
) {
    companion object {
        const val MAX_NEW_BATCHES = 2
        const val SOFT_WINDOW_MS = 2 * MemoryMaintenancePolicy.CALL_DEADLINE_MS
        // Yield is persisted in B's nextAttemptAtMs, not a second scheduling ledger.
        const val YIELD_MS = 60_000L
        fun nextMidnight(now: Long): Long = Calendar.getInstance().run {
            timeInMillis = now
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            timeInMillis
        }
    }

    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val requestLock = Any()
    private var waitingManual: CompletableDeferred<MemoryMaintenanceRunner.Outcome>? = null
    private var flight: CompletableDeferred<MemoryMaintenanceRunner.Outcome>? = null
    @Volatile private var foreground = false
    private var timer: Job? = null
    private val mutableSnapshot = MutableStateFlow(MemoryMaintenanceCoordinatorSnapshot.unknown())
    val snapshots: StateFlow<MemoryMaintenanceCoordinatorSnapshot> = mutableSnapshot.asStateFlow()

    init {
        scope.launch {
            for (ignored in signals) {
                timer?.cancel(); timer = null
                val manual = synchronized(requestLock) {
                    val request = waitingManual
                    waitingManual = null
                    flight = request ?: CompletableDeferred()
                    request != null
                }
                val completion = synchronized(requestLock) { requireNotNull(flight) }
                val outcome = try {
                    syncConfig() // one writer, including pending registration while backgrounded
                    registerObservedVersions()
                    drain(manual)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    completion.cancel(c)
                    throw c
                } catch (_: Exception) {
                    MemoryMaintenanceRunner.Outcome("blocked", "maintenance storage unavailable; nothing retried")
                }
                refreshProgress()
                synchronized(requestLock) {
                    completion.complete(outcome)
                    flight = null
                }
                armTimer()
            }
        }
        signal()
    }

    /** Lifecycle/config/write callers only enqueue; they never construct another runner. */
    fun signal() { signals.trySend(Unit) }
    fun setForeground(value: Boolean) {
        foreground = value // immediate: an in-flight batch may finish, a next batch may not start
        signal()
    }

    /** Cancelling a waiter never cancels the app-owned operation or its paid receipt. */
    suspend fun runManual(): MemoryMaintenanceRunner.Outcome {
        val result = synchronized(requestLock) {
            flight ?: waitingManual ?: CompletableDeferred<MemoryMaintenanceRunner.Outcome>().also {
                waitingManual = it
                signal()
            }
        }
        return result.await()
    }

    /** Called at the real host's calling/answer checkpoints; strictly read-only. */
    fun refreshProgress() {
        mutableSnapshot.value = MemoryMaintenanceCoordinatorSnapshot.capture(
            runner.snapshot(), runCatching { runner.loadState() }.getOrNull(),
            availableEntryIds(), runCatching { hotView() }.getOrNull(), clock(), foreground,
            runCatching { emptyLedgerDates() }.getOrDefault(0),
        )
    }

    /** Register versions and due origin without running B or making any model call. */
    private fun registerObservedVersions() {
        val state = runner.loadState()
        val snapshot = runner.snapshot()
        if (snapshot.storageHealth !in setOf("valid", "missing", "write_failed")) return
        val merged = state.sources.associateBy { it.name }.toMutableMap()
        for (source in snapshot.sources) {
            val old = merged[source.name]
            merged[source.name] = (old ?: MemoryMaintenanceModel.SourceState(source.name)).copy(
                observedHash = source.hash,
                // An edited version is pending, not the terminal disposition of old bytes.
                disposition = if (old?.observedHash != source.hash) source.disposition else old?.disposition ?: source.disposition,
            )
        }
        val next = state.copy(sources = merged.values.sortedBy { it.name },
            pendingSinceMs = if (snapshot.pendingCount?.let { it > 0 } == true && state.pendingSinceMs == 0L)
                clock() else state.pendingSinceMs)
        if (next != state) runner.saveState(next)
    }

    private suspend fun drain(manual: Boolean): MemoryMaintenanceRunner.Outcome {
        refreshProgress()
        if (!foreground) return MemoryMaintenanceRunner.Outcome("queued", "waiting for a foreground opportunity")
        val started = clock()
        var boughtBatches = 0
        var outcome = MemoryMaintenanceRunner.Outcome("never")
        // Two new batches plus local receipt reconciliation; never an unbounded drain.
        repeat(MAX_NEW_BATCHES + 1) { index ->
            if (!foreground || boughtBatches >= MAX_NEW_BATCHES || clock() - started >= SOFT_WINDOW_MS) {
                persistYield()
                return outcome
            }
            // Every iteration re-reads configuration; no config snapshot is written back after a call.
            syncConfig()
            val before = runner.snapshot()
            val generationBefore = runner.loadState().generation
            val retry = before.retryAtMs
            if (!(manual && index == 0) && retry != null && retry > clock()) return outcome
            outcome = if (manual && index == 0) runner.runManual() else runner.runOnce()
            if (outcome.modelCalls > 0) boughtBatches++
            refreshProgress()
            val after = runner.snapshot()
            if (outcome.status !in setOf("published", "checked_no_rules", "partial") ||
                after.pendingCount == null || after.pendingCount == 0 ||
                (before.sources == after.sources && runner.loadState().generation == generationBefore)
            ) return outcome
        }
        persistYield()
        return outcome
    }

    private fun persistYield() {
        val state = runner.loadState()
        if (runner.snapshot().pendingCount?.let { it > 0 } == true && state.aiEnabled) {
            runner.saveState(state.copy(phase = "yielded",
                nextAttemptAtMs = maxOf(state.nextAttemptAtMs, clock() + YIELD_MS)))
        }
    }

    private fun armTimer() {
        refreshProgress()
        if (!foreground) return
        val now = clock()
        val s = snapshots.value
        // Midnight also discovers yesterday's log and rolls the daily budget; no periodic tree polling.
        var due = nextMidnight(now)
        if (s.maintenance.storageHealth in setOf("valid", "missing", "write_failed") &&
            s.enabled == true && s.primaryAvailable == true
        ) {
            val localRetry = s.maintenance.phase == "publish_pending"
            val claim = runCatching { runner.loadState().claim }.getOrNull()
            val candidate = when {
                claim != null -> claim.leaseUntilMs
                localRetry -> s.maintenance.retryAtMs
                s.maintenance.callsRemaining == 0 -> nextMidnight(now)
                else -> s.maintenance.nextDueAtMs
            }
            // An unchanged due/parked/unknown state gets no immediate re-enqueue (no busy loop).
            if (candidate != null && candidate > now) due = minOf(due, candidate)
        }
        mutableSnapshot.value = s.copy(nextWakeAtMs = due)
        timer = scope.launch {
            delay((due - clock()).coerceAtLeast(1L))
            signal()
        }
    }
}
