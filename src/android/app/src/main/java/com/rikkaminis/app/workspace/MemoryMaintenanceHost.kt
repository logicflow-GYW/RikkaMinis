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
 * Deliberately NOT a scheduler: the task contract allows the minimum honest
 * implementation ("run at a reliable existing execution opportunity"), and a
 * JobScheduler/AlarmManager path would need a device to prove Doze behaviour
 * that this batch cannot verify. `MinisApp.runMemoryMaintenanceIfDue()` is
 * called from the app's existing foreground/startup hooks, which is a real
 * opportunity on every launch and every return to the app.
 */
object MemoryMaintenanceHost {

    private const val TAG = "MemoryMaintenanceHost"

    /**
     * When a daily log was last appended to, in process memory.
     *
     * The write hook does NOT touch the state file: the loop owns that file and
     * writes it from its own coroutine, so a second writer here would be a
     * lost-update race on exactly the field that gates the next batch. A
     * volatile timestamp is enough — [syncConfig] folds it in before the next
     * cycle, and the cycle's own scan would have started the clock anyway
     * (this only starts it sooner, so a log written minutes before a resume is
     * not counted as "just arrived").
     */
    @Volatile
    private var pendingSignalledAtMs = 0L

    /** Called from the daily-log write path. Cheap, non-blocking, no I/O. */
    fun noteDailyLogWritten() {
        if (pendingSignalledAtMs == 0L) pendingSignalledAtMs = System.currentTimeMillis()
    }

    /** File the loop's bookkeeping lives in (next to the memory directory). */
    fun stateFile(memoryDir: File): File =
        File(memoryDir.parentFile ?: memoryDir, MemoryMaintenanceStore.FILE_NAME)

    /** The user's configured model choice, as prefs store it. */
    fun modelConfig(): MemoryMaintenanceStore.ModelConfig =
        MemoryMaintenanceStore.ModelConfig(
            primaryEntryId = AgentRuntimeLimitsPrefs.memoryMaintenancePrimaryEntryId(),
            fallbackEntryIds = AgentRuntimeLimitsPrefs.memoryMaintenanceFallbackEntryIds(),
        )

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
    fun syncConfig(
        runner: MemoryMaintenanceRunner,
        enabled: Boolean = AgentRuntimeLimitsPrefs.memoryMaintenanceAiEnabled(),
        config: MemoryMaintenanceStore.ModelConfig = modelConfig(),
    ) {
        val state = runner.loadState()
        var synced = config.toState(state).copy(aiEnabled = enabled)
        val signalled = pendingSignalledAtMs
        if (signalled != 0L && synced.pendingSinceMs == 0L) {
            synced = synced.copy(pendingSinceMs = signalled)
        }
        if (synced != state) runner.saveState(synced)
    }

    /**
     * Build a runner whose model call goes through the app's one provider path.
     *
     * Every call is a single non-streaming request with tools disabled: the
     * maintenance prompt asks for strict JSON and a tool-using answer would be
     * rejected by validation anyway, so offering tools only wastes tokens and
     * invites a schema the loop cannot consume.
     */
    fun runner(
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
        )
    }

    /**
     * One model call. Returns a typed outcome so the loop can apply its
     * fallback policy — this function never decides what to do next.
     */
    suspend fun callModel(
        context: Context,
        providerRepository: ProviderRepository,
        entryId: String,
        systemPrompt: String,
        userPrompt: String,
        chatDao: ChatDao? = null,
    ): MemoryMaintenanceRunner.ModelOutcome {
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
                    // [maintenance-ux-1203] A reasoning model can spend the
                    // whole output ceiling on thoughts and return ZERO content
                    // characters with `finish_reason=length`. Passing that empty
                    // string on made validation report `not_json`, which blamed
                    // the parser for a budget problem. The flag travels with the
                    // answer so the runner names the real cause; it is NOT a
                    // failure here because the ledger above must still record
                    // the tokens that were spent.
                    MemoryMaintenanceRunner.ModelOutcome.Answer(
                        text = result.response.text,
                        truncated = com.rikkaminis.app.provider.nonStreamOutputCeilingCut(
                            result.response.stopReason,
                        ),
                    )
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
