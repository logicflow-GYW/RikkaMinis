package com.rikkaminis.app.workspace

import android.content.Context
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.ProviderConfig
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.data.repository.ProviderRepository
import com.rikkaminis.app.data.usage.InternalUsageRecorder
import com.rikkaminis.app.data.usage.InternalUsageSources
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.sandbox.offload.ProviderExecutionGateway
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * [memory-maintenance-batch-1203] Android wiring for the maintenance loop.
 *
 * Everything interesting lives in the pure layer; this file does the three
 * things that need a process:
 *
 *  - read the user's configuration out of prefs and hand it to the loop,
 *  - dispatch ONE non-streaming request per model through the existing
 *    `:modelservice` path (never in-process, never a second HTTP client),
 *  - run the cycle on an IO coroutine so a slow provider never blocks chat.
 *
 * One runner is installed by the main-process Application only. UI, tools,
 * lifecycle, preference and write hooks signal that owner; read surfaces never
 * create it. Foreground due scheduling lives in MemoryMaintenanceCoordinator.
 */
object MemoryMaintenanceHost {

    private const val TAG = "MemoryMaintenanceHost"
    @Volatile private var owner: MemoryMaintenanceCoordinator? = null
    private val unavailable = MutableStateFlow(MemoryMaintenanceCoordinatorSnapshot.unknown())
    // SharedPreferences stores listeners weakly. Keep the application-lifetime holder.
    private var configurationListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    @Synchronized
    fun install(
        context: Context,
        scope: CoroutineScope,
        repository: com.rikkaminis.app.data.repository.MemoryRepository,
        providerRepository: ProviderRepository,
        chatDao: ChatDao,
    ): MemoryMaintenanceCoordinator {
        owner?.let { return it }
        val app = context.applicationContext
        val runner = runner(app, repository.memoryDirectory(), providerRepository, chatDao)
        val coordinator = MemoryMaintenanceCoordinator(scope, runner, { syncConfig(runner) },
            repository::loadRollupView, { availableEntryIds(providerRepository) },
            emptyLedgerDates = repository::rollupEmptyLedgerDates)
        owner = coordinator
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            // B's monotonic revision primer is authoritative, regardless of listener order.
            AgentRuntimeLimitsPrefs.prime(app)
            coordinator.signal()
        }
        configurationListener = listener
        app.getSharedPreferences(AgentRuntimeLimitsPrefs.PREFS, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(listener)
        scope.launch { providerRepository.config.collect { coordinator.signal() } }
        return coordinator
    }

    /** Strict read surfaces: never install, normalize, run or clear parked work. */
    fun snapshots(): StateFlow<MemoryMaintenanceCoordinatorSnapshot> = owner?.snapshots ?: unavailable
    fun snapshot(): MemoryMaintenanceCoordinatorSnapshot = snapshots().value
    fun signal() { owner?.signal() }
    fun setForeground(foreground: Boolean) { owner?.setForeground(foreground) }
    suspend fun runManual(): MemoryMaintenanceRunner.Outcome = owner?.runManual()
        ?: MemoryMaintenanceRunner.Outcome("blocked", "main-process maintenance owner unavailable")

    /**
     * When a daily log was last appended to, in process memory.
     *
     * The write hook does NOT touch the state file: the loop owns that file and
     * writes it from its own coroutine, so a second writer here would be a
     * lost-update race on exactly the field that gates the next batch. The
     * signal is one-shot and CONSUMED once the loop has persisted it — see
     * [MemoryMaintenanceModel.PendingSignal] and [syncConfig] for why a signal
     * that is never consumed turns into an instant send on the next small
     * edit.
     */
    private val pendingSignal = MemoryMaintenanceModel.PendingSignal()

    /** Called from the daily-log write path. Cheap, non-blocking, no I/O. */
    fun noteDailyLogWritten() {
        pendingSignal.note()
        signal()
    }

    /** Test/诊断 hook: the unconsumed signal, 0 when there is none. */
    fun pendingSignalForTest(): Long = pendingSignal.peek()

    /** File the loop's bookkeeping lives in (next to the memory directory). */
    fun stateFile(memoryDir: File): File =
        File(memoryDir.parentFile ?: memoryDir, MemoryMaintenanceStore.FILE_NAME)

    /** The user's configured model choice, as prefs store it. */
    fun modelConfig(): MemoryMaintenanceStore.ModelConfig =
        MemoryMaintenanceStore.ModelConfig(
            primaryEntryId = AgentRuntimeLimitsPrefs.memoryMaintenancePrimaryEntryId(),
            fallbackEntryIds = AgentRuntimeLimitsPrefs.memoryMaintenanceFallbackEntryIds(),
        )

    fun configuration(): MemoryMaintenanceModel.Configuration =
        AgentRuntimeLimitsPrefs.memoryMaintenanceConfiguration().let {
            MemoryMaintenanceModel.Configuration(
                it.enabled && it.revisionHealthy, it.primaryEntryId, it.fallbackEntryIds,
                it.consentRevision, it.routeRevision,
            )
        }

    /** Entry ids the configured provider list actually still contains. */
    fun availableEntryIds(providerRepository: ProviderRepository): Set<String> =
        providerRepository.config.value.modelEntries.map { it.id }.toSet()

    /**
     * Push the prefs-based configuration into the loop's persisted state.
     *
     * Called before each cycle. The AI toggle and the model choice are prefs
     * (the user's settings), while the batch/coverage bookkeeping is the loop's
     * state file — keeping them apart is what lets a user change their model
     * without resetting coverage, and lets the loop advance without touching
     * preferences from a background coroutine.
     */
    private fun syncConfig(
        runner: MemoryMaintenanceRunner,
        enabled: Boolean = AgentRuntimeLimitsPrefs.memoryMaintenanceAiEnabled(),
        config: MemoryMaintenanceStore.ModelConfig = modelConfig(),
    ) {
        val state = runner.loadState()
        val live = configuration()
        val synced = MemoryMaintenanceModel.adoptPendingSignal(
            config.toState(state).copy(aiEnabled = enabled && live.enabled,
                consentRevision = live.consentRevision, routeRevision = live.routeRevision),
            // [gpt62-memory-1204 / M-04] CONSUME, don't just read. The old
            // code copied the timestamp in whenever `pendingSinceMs` was 0 and
            // never cleared it, so after one successful publish every later
            // small edit inherited that ancient timestamp and skipped the
            // 24-hour wait. Taking it here means the next edit starts its own
            // clock; restoring it on a failed write means a persistence error
            // cannot silently lose the signal either.
            pendingSignal.take(),
        )
        if (synced == state) return
        try {
            runner.saveState(synced)
        } catch (t: Throwable) {
            if (synced.pendingSinceMs != state.pendingSinceMs) {
                pendingSignal.restore(synced.pendingSinceMs)
            }
            throw t
        }
    }

    /**
     * Build a runner whose model call goes through the app's one provider path.
     *
     * Every call is a single non-streaming request with tools disabled: the
     * maintenance prompt asks for strict JSON and a tool-using answer would be
     * rejected by validation anyway, so offering tools only wastes tokens and
     * invites a schema the loop cannot consume.
     */
    private fun runner(
        context: Context,
        memoryDir: File,
        providerRepository: ProviderRepository,
        chatDao: ChatDao? = null,
    ): MemoryMaintenanceRunner {
        val appContext = context.applicationContext
        return MemoryMaintenanceRunner(
            memoryDir = memoryDir,
            stateFile = stateFile(memoryDir),
            clock = { System.currentTimeMillis() },
            availableEntryIds = { availableEntryIds(providerRepository) },
            log = { AppLogger.info(TAG, it) },
            modelCall = { entryId, systemPrompt, userPrompt ->
                callModel(appContext, providerRepository, entryId, systemPrompt, userPrompt, chatDao)
            },
            modelCallWithReceipt = { entryId, systemPrompt, userPrompt, saveReceipt ->
                callModel(appContext, providerRepository, entryId, systemPrompt, userPrompt, chatDao, saveReceipt)
            },
            liveConfiguration = { configuration() },
            // [gpt62-memory-1204 / M-06] The publish fence's consent source is
            // the user's PREFERENCE, not the state file. The state file is only
            // refreshed at cycle start, so a switch flipped while a request is
            // in flight would otherwise reach the fence minutes later — and
            // the answer would publish after the user said stop. The getter is
            // a @Volatile cache kept in sync by the prefs listener that
            // `AgentRuntimeLimitsPrefs.prime` installs at app start, so this is
            // a cheap read of live user intent, not an I/O on the publish path.
            liveConsentEnabled = { AgentRuntimeLimitsPrefs.memoryMaintenanceAiEnabled() },
        )
    }

    /**
     * One model call. Returns a typed outcome so the loop can apply its
     * fallback policy — this function never decides what to do next.
     */
    private suspend fun callModel(
        context: Context,
        providerRepository: ProviderRepository,
        entryId: String,
        systemPrompt: String,
        userPrompt: String,
        chatDao: ChatDao? = null,
        onAnswerReceived: (MemoryMaintenanceRunner.ModelOutcome.Answer) -> Unit = {},
    ): MemoryMaintenanceRunner.ModelOutcome {
        owner?.refreshProgress() // debit is already durable: collectors can see calling before the await
        val config: ProviderConfig = providerRepository.config.value
        val entry = config.modelEntries.firstOrNull { it.id == entryId }
            ?: return MemoryMaintenanceRunner.ModelOutcome.Missing
        val instance = config.instances.firstOrNull { it.id == entry.providerInstanceId }
            ?: return MemoryMaintenanceRunner.ModelOutcome.Missing
        if (!instance.isEnabled) {
            return MemoryMaintenanceRunner.ModelOutcome.Failed(
                "provider_disabled", "provider ${instance.label} is disabled",
            )
        }
        if (providerRepository.loadApiKey(instance.id) == null) {
            return MemoryMaintenanceRunner.ModelOutcome.Failed(
                "missing_api_key", "no API key configured for ${instance.label}",
            )
        }
        return try {
            // [memory-maintenance-batch-1203] A declared per-call deadline.
            // The gateway has its own dispatch timeout (3 min), but the batch
            // contract needs a bound it owns: without one, a worker that never
            // answers would hold the batch claim until the lease expired and
            // the "attempted, outcome unknown" accounting would never be
            // written. A timeout is recorded as attempted (the provider may
            // have billed it) and is NOT transferable to a fallback.
            //
            // The deadline covers the PROVIDER CALL ONLY — the ledger write
            // below happens outside it. If it were inside, an answer that
            // arrived just under the deadline could be thrown away as a
            // "timeout" because the bookkeeping insert ran a little long,
            // i.e. the batch would report a failure for a call it paid for
            // and actually received.
            val result = kotlinx.coroutines.withTimeout(MemoryMaintenancePolicy.CALL_DEADLINE_MS) {
                ProviderExecutionGateway.send(
                    context = context,
                    instance = instance,
                    model = com.rikkaminis.app.provider.ModelsDevApi.effectiveModel(entry),
                    messages = listOf(
                        LLMMessage(role = LLMMessage.Role.USER, content = userPrompt),
                    ),
                    systemPrompt = systemPrompt,
                    maxTokens = MemoryMaintenancePolicy.MAX_OUTPUT_TOKENS,
                    // null keeps the field out of the request: several newer
                    // families reject any temperature other than their default.
                    temperature = null,
                    // Tools are intentionally empty — see the KDoc above.
                    thinkingLevel = ThinkingLevel.OFF,
                )
            }
            when (result) {
                is ProviderExecutionGateway.SendResult.Success -> {
                    val usage = result.response.usage
                    val answer = MemoryMaintenanceRunner.ModelOutcome.Answer(
                        text = result.response.text,
                        truncated = com.rikkaminis.app.provider.nonStreamOutputCeilingCut(result.response.stopReason),
                        stopReason = result.response.stopReason.orEmpty(), actualEntryId = entry.id,
                        actualModelId = entry.model.id,
                        usageJson = org.json.JSONObject().apply {
                            usage?.let {
                                put("inputTokens", it.inputTokens); put("outputTokens", it.outputTokens)
                                put("cacheCreationInputTokens", it.cacheCreationInputTokens)
                                put("cacheReadInputTokens", it.cacheReadInputTokens)
                            }
                        }.toString(),
                        usageLedger = if (chatDao == null) "not_available" else "attempted_or_unknown",
                    )
                    // No suspension between gateway Success and atomic receipt.
                    // A death before this checkpoint is explicitly outcome_unknown.
                    // If the receipt write itself fails the answer is lost, but
                    // the tokens were still spent: record them and then rethrow
                    // so the caller marks the outcome unknown rather than silent.
                    var receiptFailure: Throwable? = null
                    try {
                        onAnswerReceived(answer)
                    } catch (t: Throwable) {
                        receiptFailure = t
                    }
                    // [T-internal-usage-events] Same rule as every other
                    // gateway call site: the tokens were spent, so the ledger
                    // must see them — including when the answer is later
                    // rejected by validation, which is why this sits on the
                    // Success branch rather than next to the publish.
                    // Null dao = a caller with no ledger (tests / previews);
                    // recording is then skipped rather than silently writing
                    // to a second store.
                    chatDao?.let { dao ->
                        InternalUsageRecorder.record(
                            dao = dao,
                            source = InternalUsageSources.MEMORY_MAINTENANCE,
                            modelId = entry.model.id,
                            entryId = entry.id,
                            sessionId = null,
                            usage = result.response.usage,
                        )
                    }
                    // The recorder has no cross-crash idempotency key and may
                    // swallow an insert failure. Never replay it from a receipt
                    // or call this exactly-once; retain attempted_or_unknown.
                    receiptFailure?.let { throw it }
                    answer
                }
                is ProviderExecutionGateway.SendResult.RemoteFailure ->
                    MemoryMaintenanceRunner.ModelOutcome.Failed(result.code, result.message)
                is ProviderExecutionGateway.SendResult.Unavailable ->
                    MemoryMaintenanceRunner.ModelOutcome.Failed("unavailable", result.reason)
            }
        } catch (t: kotlinx.coroutines.TimeoutCancellationException) {
            // The provider may still be working and may still bill it: this is
            // the "attempted, unknown" case, not a clean failure.
            MemoryMaintenanceRunner.ModelOutcome.Failed(
                "timeout",
                "no answer within ${MemoryMaintenancePolicy.CALL_DEADLINE_MS} ms",
            )
        } catch (c: kotlinx.coroutines.CancellationException) {
            // Scope cancellation must unwind, never be reported as a provider
            // error (that would leave a half-run batch looking retryable).
            throw c
        } catch (t: Throwable) {
            MemoryMaintenanceRunner.ModelOutcome.Failed(
                "exception", t.message ?: t.javaClass.simpleName,
            )
        }
    }
}
