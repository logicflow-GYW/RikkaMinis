package com.rikkaminis.app.ui.chat

import android.content.Context
import android.content.ContextWrapper
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.data.db.ChatExecutionDao
import com.rikkaminis.app.data.db.CompactMarkerEntity
import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.db.AppDatabase
import com.rikkaminis.app.data.db.ProviderDatabase
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMResponse
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.ProviderInstance
import com.rikkaminis.app.data.model.ProviderCredential
import com.rikkaminis.app.data.model.ProviderType
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.repository.ProviderRepository
import com.rikkaminis.app.provider.LLMProvider
import com.rikkaminis.app.sandbox.offload.ChatStreamJsonl
import com.rikkaminis.app.sandbox.offload.ModelExecutionMailbox
import com.rikkaminis.app.sandbox.offload.ModelExecutionRunDir
import com.rikkaminis.app.sandbox.offload.ModelExecutionService
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.service.SessionConcurrencyManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Real VM send / resume / queue / reload entries with generated Room DAOs.
 * Oversized fixtures use a provider tripwire and reject Android service dispatch.
 * The successful Resume and rerun fixtures substitute only Context.startService: a local
 * mailbox responder writes production JSONL frames instead of starting a worker.
 * The real gateway, stream reader, engine, VM and Room paths remain in those tests.
 * Run on a test installation; no remote model, real tool or installed-user DB is used.
 */
@RunWith(AndroidJUnit4::class)
class ContextPauseLifecycleInstrumentedTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var isolated: Context
    private lateinit var database: AppDatabase
    private lateinit var providersDb: ProviderDatabase
    private lateinit var repository: ChatRepository
    private lateinit var providers: ProviderRepository
    private lateinit var scratch: File
    private val stores = mutableListOf<ViewModelStore>()
    private val model = TripwireModel()
    private val workerRequests = CopyOnWriteArrayList<JSONObject>()
    private var mailboxResponder: ((File, JSONObject) -> Unit)? = null

    @Before fun setup() = runBlocking {
        val namespace = "context-pause-test-${UUID.randomUUID()}"
        scratch = File(target.cacheDir, namespace).apply { mkdirs() }
        isolated = object : ContextWrapper(target) {
            override fun getFilesDir(): File = scratch
            override fun getCacheDir(): File = File(scratch, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                target.getSharedPreferences("$namespace-$name", mode)
            override fun startService(service: Intent): ComponentName? {
                check(service.component?.className == ModelExecutionService::class.java.name) {
                    "Unexpected service in isolated test: ${service.component}"
                }
                val responder = checkNotNull(mailboxResponder) { "Blocked fixture reached Android worker dispatch" }
                val directory = File(requireNotNull(service.getStringExtra(ModelExecutionService.EXTRA_REQUEST_DIR)))
                check(directory.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator))
                val request = JSONObject(File(directory, ModelExecutionMailbox.FILE_REQUEST).readText())
                workerRequests += request
                responder(directory, request)
                return service.component
            }
        }
        database = Room.inMemoryDatabaseBuilder(isolated, AppDatabase::class.java).build()
        providersDb = Room.inMemoryDatabaseBuilder(isolated, ProviderDatabase::class.java).build()
        repository = ChatRepository(database.chatDao(), execution = ChatExecutionRepository(database.chatExecutionDao()))
        providers = ProviderRepository(
            isolated, isolated.getSharedPreferences("provider-config", 0), providersDb.providerConfigDao(),
            Executor { it.run() }, { isolated.getSharedPreferences("provider-secrets", 0) },
        )
        providers.awaitConfigLoaded()
        AgentRuntimeLimitsPrefs.prime(isolated)
        AgentRuntimeLimitsPrefs.saveAutoContextOffloadEnabled(isolated, false)
        AgentRuntimeLimitsPrefs.saveAutoCompactEnabled(isolated, false)
        AgentRuntimeLimitsPrefs.saveAutoContextTrimEnabled(isolated, false)
    }

    @After fun cleanup() = runBlocking {
        withContext(Dispatchers.Main) { stores.forEach { it.clear() } }
        database.close()
        providersDb.close()
        scratch.deleteRecursively()
        AgentRuntimeLimitsPrefs.prime(target)
    }

    private suspend fun createVm(sid: String): ChatViewModel {
        val vm = withContext(Dispatchers.Main) {
            ChatViewModel(sid, repository, providers, isolated).also { vm ->
                stores += ViewModelStore().also { it.put("test", vm) }
            }
        }
        withTimeout(10_000) { vm.sessionLoaded.first { it } }
        withContext(Dispatchers.Main) {
            vm.currentProvider = model
            vm.currentModel = model.model
        }
        return vm
    }

    private suspend fun awaitPaused(vm: ChatViewModel) {
        withTimeout(10_000) { vm.contextPause.first { it != null } }
        withTimeout(10_000) { vm.isStreaming.first { !it } }
    }

    @Test fun send_saves_user_before_block_and_unchanged_resume_preserves_queue_without_new_rows() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        assertEquals(SendAdmission.STARTED, withContext(Dispatchers.Main) { vm.sendMessage("Preserve this first instruction") })
        awaitPaused(vm)
        val paused = requireNotNull(vm.contextPause.value)
        assertEquals("context_limit", paused.reason)
        assertNotNull(repository.execution!!.pause(sid))
        assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
        assertFalse(SessionActivityTracker.isActive(sid))
        assertFalse(sid in SessionConcurrencyManager.runningSessions.value)

        assertEquals(SendAdmission.CONTEXT_PAUSED, withContext(Dispatchers.Main) { vm.sendMessage("Keep this queued") })
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isEmpty()) delay(10) }
        val before = repository.loadMessages(sid).map { it.id }
        repeat(3) { withContext(Dispatchers.Main) { vm.resume() } }
        assertFalse(vm.isStreaming.value)
        assertEquals(paused, vm.contextPause.value)
        assertEquals(before, repository.loadMessages(sid).map { it.id })
        assertEquals(1, vm.promptQueue.value.size)
        assertEquals(0, model.calls)
        assertEquals(0L, repository.execution!!.stats(sid).recordedRounds)
    }

    @Test fun queued_retry_cannot_rerun_the_paused_turn_or_consume_its_pending_input() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("Paused turn") }
        awaitPaused(vm)
        val pause = requireNotNull(vm.contextPause.value)
        withContext(Dispatchers.Main) { vm.sendMessage("Still pending") }
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isEmpty()) delay(10) }
        val bubble = vm.messages.value.single { it.isQueued }
        val epoch = vm.currentStreamEpoch()
        withContext(Dispatchers.Main) {
            vm.retryFromMessage(bubble.id)
            assertEquals(null, vm.editMessage(bubble.id))
        }
        assertEquals(epoch, vm.currentStreamEpoch())
        assertTrue(vm.canResume.value)
        assertEquals(pause, vm.contextPause.value)
        assertEquals(pause, repository.execution!!.pause(sid))
        assertEquals(bubble, vm.messages.value.single { it.isQueued })
        assertEquals(bubble.queuedPromptId, vm.promptQueue.value.single().id)
        assertEquals(bubble.queuedPromptId, repository.execution!!.queued(sid).single().id)
        assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
        assertEquals(0, model.calls)
    }

    @Test fun editing_paused_turn_keeps_pending_input_visible_and_withdrawable_after_recheck() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("Original") }
        awaitPaused(vm)
        val original = vm.messages.value.single { it.role == "user" }
        val oldSnapshot = vm.contextWorkingDirectory(sid).listFiles()!!.single()
        withContext(Dispatchers.Main) { vm.sendMessage("Pending") }
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isEmpty()) delay(10) }
        val queued = vm.messages.value.single { it.isQueued }
        withContext(Dispatchers.Main) {
            assertEquals("Original", vm.editMessage(original.id))
            assertEquals(SendAdmission.STARTED, vm.sendMessage("Edited"))
        }
        awaitPaused(vm)
        val users = vm.messages.value.filter { it.role == "user" }
        assertEquals(listOf("Edited", "Pending"), users.map { it.content })
        assertEquals(queued, users.last())
        assertEquals(users.first().id, repository.loadMessages(sid).single { it.role == "user" }.id)
        assertEquals(users.first().id, vm.contextPause.value?.historyAnchor)
        assertFalse(oldSnapshot.exists())
        assertEquals(queued.queuedPromptId, repository.execution!!.queued(sid).single().id)
        withContext(Dispatchers.Main) { vm.withdrawQueuedMessage(queued.id) }
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isNotEmpty()) delay(10) }
        assertTrue(vm.promptQueue.value.isEmpty())
        assertFalse(vm.messages.value.any { it.isQueued })
        assertEquals(0, model.calls)
    }

    @Test fun failed_edit_keeps_original_turn_pause_and_editor_until_replacement_commits() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id, title = "Edit test").id
        val first = repository.appendMessage(sid, "user", buildUserPartsJson("Old question", emptyList()))
        repository.appendMessage(sid, "assistant", buildUserPartsJson("Old answer", emptyList()))
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("Later question") }
        awaitPaused(vm)
        val before = repository.loadMessages(sid)
        val uiBefore = vm.messages.value
        val pause = requireNotNull(vm.contextPause.value)
        val sql = database.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER reject_edit BEFORE INSERT ON messages BEGIN SELECT RAISE(ABORT, 'edit rejected'); END")
        withContext(Dispatchers.Main) {
            assertEquals("Old question", vm.editMessage(first.id))
            assertEquals(SendAdmission.STARTED, vm.sendMessage("Replacement"))
        }
        withTimeout(10_000) { vm.isStreaming.first { !it } }
        assertNotNull(vm.error.value)
        assertEquals(first.id, vm.editingMessageId.value)
        assertEquals(before, repository.loadMessages(sid))
        assertEquals(uiBefore, vm.messages.value)
        assertEquals(pause, repository.execution!!.pause(sid))
        assertEquals(pause, vm.contextPause.value)
        assertTrue(vm.canResume.value)
        sql.execSQL("DROP TRIGGER reject_edit")
        withContext(Dispatchers.Main) { vm.sendMessage("Replacement") }
        awaitPaused(vm)
        assertEquals("Replacement", vm.messages.value.single { it.role == "user" }.content)
        assertEquals(1, repository.loadMessages(sid).size)
        assertEquals(null, vm.editingMessageId.value)
        assertEquals(0, model.calls)
    }

    @Test fun preview_failure_rolls_back_send_without_marking_the_previous_answer() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id, title = "Preview test").id
        repository.appendMessage(sid, "user", buildUserPartsJson("First", emptyList()))
        repository.appendMessage(sid, "assistant", buildUserPartsJson("Saved answer", emptyList()))
        val vm = createVm(sid)
        val before = repository.loadMessages(sid)
        val sql = database.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER reject_preview BEFORE UPDATE OF last_message ON sessions BEGIN SELECT RAISE(ABORT, 'preview rejected'); END")
        withContext(Dispatchers.Main) { assertEquals(SendAdmission.STARTED, vm.sendMessage("Second")) }
        withTimeout(10_000) { vm.isStreaming.first { !it } }
        assertNotNull(vm.error.value)
        assertEquals(before, repository.loadMessages(sid))
        assertEquals(null, vm.messages.value.last { it.role == "assistant" }.error)
        sql.execSQL("DROP TRIGGER reject_preview")
        withContext(Dispatchers.Main) { vm.sendMessage("Second") }
        awaitPaused(vm)
        assertEquals(1, repository.loadMessages(sid).count { it.partsJson.contains("Second") })
        assertEquals(0, model.calls)
    }

    private suspend fun rejectNextSend(vm: ChatViewModel) {
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_send BEFORE INSERT ON messages BEGIN SELECT RAISE(ABORT, 'send rejected'); END")
        withContext(Dispatchers.Main) { assertEquals(SendAdmission.STARTED, vm.sendMessage("Next")) }
        withTimeout(10_000) { vm.isStreaming.first { !it } }
        assertNotNull(vm.error.value)
    }

    @Test fun failed_send_preserves_resume_for_an_unanswered_message_without_a_pause_record() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val unanswered = repository.appendMessage(sid, "user", buildUserPartsJson("Interrupted", emptyList()))
        val vm = createVm(sid)
        assertTrue(vm.canResume.value)
        assertEquals(null, vm.contextPause.value)
        rejectNextSend(vm)
        assertEquals(listOf(unanswered), repository.loadMessages(sid))
        assertTrue("Resume must still target the unanswered message", vm.canResume.value)
        assertEquals(0, model.calls)
    }

    @Test fun failed_send_preserves_continue_on_the_previous_provider_failure() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        repository.appendMessage(sid, "user", buildUserPartsJson("Question", emptyList()))
        repository.appendMessage(sid, "assistant", buildUserPartsJson("Partial answer", emptyList()))
        val vm = createVm(sid)
        withContext(Dispatchers.Main) {
            vm.reportAgentLoopError(com.rikkaminis.app.data.model.FallbackExhaustedError("Unavailable", "No routes"))
        }
        val previous = vm.fallbackContinue.value
        assertTrue(previous.available)
        rejectNextSend(vm)
        assertEquals(previous, vm.fallbackContinue.value)
        assertEquals(0, model.calls)
    }

    @Test fun cold_reload_restores_text_pause_and_readable_queued_attachment_without_auto_drain() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("A pure text turn can pause too") }
        awaitPaused(vm)
        val original = File(scratch, "temporary-picker-file.txt").apply { writeText("durable queued attachment") }
        withContext(Dispatchers.Main) {
            vm.addAttachment(InputAttachment(fileName = "note.txt", uri = Uri.fromFile(original), mimeType = "text/plain", kind = InputAttachment.Kind.DOCUMENT))
            vm.sendMessage("Read this after I resolve capacity")
        }
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isEmpty()) delay(10) }
        original.delete()
        withContext(Dispatchers.Main) { stores.first().clear() }
        val reopened = createVm(sid)
        assertNotNull(reopened.contextPause.value)
        assertTrue(reopened.canResume.value)
        assertFalse(reopened.isStreaming.value)
        assertEquals(1, reopened.promptQueue.value.size)
        val restored = reopened.promptQueue.value.single().attachments.single()
        val content = isolated.contentResolver.openInputStream(restored.uri)!!.bufferedReader().use { it.readText() }
        assertEquals("durable queued attachment", content)
        val stagedCopy = File(requireNotNull(restored.uri.path))
        assertTrue(stagedCopy.isFile)
        withContext(Dispatchers.Main) { reopened.removeQueuedPrompt(reopened.promptQueue.value.single().id) }
        withTimeout(10_000) { while (stagedCopy.exists() || repository.execution!!.queued(sid).isNotEmpty()) delay(10) }
        assertFalse(reopened.messages.value.any { it.isQueued })
        assertEquals(0, model.calls)
        assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
    }

    @Test fun first_send_attachment_is_durable_before_waiting_for_existing_summary() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        val original = File(scratch, "first-send-picker.txt").apply { writeText("first send must survive") }
        withContext(Dispatchers.Main) {
            // Stand in for a shared summary that was already started. The
            // production send path must stage its own input before awaiting it.
            vm._isCompacting.value = true
            vm.addAttachment(InputAttachment(fileName = "first.txt", uri = Uri.fromFile(original), mimeType = "text/plain", kind = InputAttachment.Kind.DOCUMENT))
            assertEquals(SendAdmission.STARTED, vm.sendMessage("Retain this first send"))
        }
        withTimeout(10_000) { while (repository.execution!!.pause(sid)?.reason != "preparing_request") delay(10) }
        assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
        assertEquals(0, model.calls)
        withContext(Dispatchers.Main) { stores.first().clear() }
        original.delete()
        val reopened = createVm(sid)
        assertEquals("preparing_request", reopened.contextPause.value?.reason)
        assertTrue(reopened.canResume.value)
        assertFalse(reopened.isStreaming.value)
        val attachment = reopened.messages.value.single { it.role == "user" }.attachmentUris.single()
        assertEquals("first send must survive", isolated.contentResolver.openInputStream(attachment)!!.bufferedReader().use { it.readText() })
        assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
        assertEquals(0, model.calls)
    }

    @Test fun first_send_snapshot_failure_surfaces_error_and_preserves_saved_user_for_resume() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        val blockedDirectory = vm.contextWorkingDirectory(sid).apply {
            parentFile!!.mkdirs()
            writeText("prevents creating the resume snapshot directory")
        }
        withContext(Dispatchers.Main) { assertEquals(SendAdmission.STARTED, vm.sendMessage("Do not lose this saved instruction")) }
        withTimeout(10_000) { vm.isStreaming.first { !it } }
        assertNotNull(vm.error.value)
        assertTrue(vm.canResume.value)
        assertEquals(null, vm.contextPause.value)
        assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
        assertEquals(0, model.calls)
        blockedDirectory.delete()
        withContext(Dispatchers.Main) { vm.resume() }
        awaitPaused(vm)
        assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
        assertEquals(0, vm.messages.value.count { it.role == "assistant" })
        assertEquals(0, model.calls)
    }

    @Test fun stop_after_pending_pause_commit_cannot_restore_preparing_request_on_restart() = runBlocking {
        val generated = database.chatExecutionDao()
        val committed = CompletableDeferred<Unit>()
        val holdPublication = CompletableDeferred<Unit>()
        val gated = object : ChatExecutionDao by generated {
            override suspend fun putPause(pause: ContextPauseEntity) {
                generated.putPause(pause)
                if (pause.reason == "preparing_request") {
                    committed.complete(Unit)
                    holdPublication.await()
                }
            }
        }
        repository = ChatRepository(database.chatDao(), execution = ChatExecutionRepository(gated))
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("Stop in the commit-to-publication window") }
        withTimeout(10_000) { committed.await() }
        assertNotNull(generated.pause(sid))
        assertEquals(null, vm.pendingContextSend)
        withContext(Dispatchers.Main) { vm.cancelStream() }
        withTimeout(10_000) { while (generated.pause(sid) != null) delay(10) }
        holdPublication.complete(Unit)
        withContext(Dispatchers.Main) { stores.first().clear() }
        repository = ChatRepository(database.chatDao(), execution = ChatExecutionRepository(generated))
        val reopened = createVm(sid)
        assertEquals(null, reopened.contextPause.value)
        assertFalse(reopened.isStreaming.value)
        assertEquals(0, model.calls)
        assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
    }

    /** The first request fits; its length-limited answer makes the next
     * projection too large. This reaches pause after first-send intent has
     * already been consumed at a real gateway dispatch boundary. */
    private fun configurePostDispatchCapacityFixture(vm: ChatViewModel) {
        model.model = model.model.copy(contextWindow = 128_000)
        model.instanceContext = ProviderInstance(
            id = "isolated-length-wall-provider", label = "Isolated length wall mailbox",
            providerType = ProviderType.openAI, credentialType = ProviderCredential.apiKey,
        )
        vm.currentModel = model.model
        // A single repeated character stops the loop at the repetition guard.
        // Keep the same CJK token estimate and reach the next request's capacity check.
        val answer = CharArray(200_000) { '一' + (it % 1_024) }.concatToString()
        assertFalse("The fixture must permit a length continuation", isRepetitionDominated(answer))
        mailboxResponder = { directory, request ->
            check(request.getBoolean("streaming"))
            check(workerRequests.size == 1) { "A known oversized continuation must not dispatch" }
            File(directory, ModelExecutionService.STREAM_FILE).appendText(listOf(
                ChatStreamJsonl.encode(LLMStreamChunk.Started),
                ChatStreamJsonl.encode(LLMStreamChunk.Text(answer)),
                ChatStreamJsonl.encode(LLMStreamChunk.Finished(stopReason = "length", truncated = false)),
                ChatStreamJsonl.DONE_LINE,
            ).joinToString("\n", postfix = "\n"))
            check(ModelExecutionRunDir.writeTerminal(directory))
        }
    }

    @Test fun input_accepted_after_pause_queue_snapshot_survives_commit_publication_window_and_reload() = runBlocking {
        val generated = database.chatExecutionDao()
        val committed = CompletableDeferred<Unit>()
        val holdPublication = CompletableDeferred<Unit>()
        val gated = object : ChatExecutionDao by generated {
            override suspend fun putPause(pause: ContextPauseEntity) {
                generated.putPause(pause)
                if (pause.reason == ContextPauseDescriptor.CONTEXT_LIMIT) {
                    committed.complete(Unit)
                    holdPublication.await()
                }
            }
        }
        repository = ChatRepository(database.chatDao(), execution = ChatExecutionRepository(gated))
        val sid = repository.createSession(modelId = model.model.id, title = "Pause queue race fixture").id
        val vm = createVm(sid)
        withContext(Dispatchers.Main) {
            configurePostDispatchCapacityFixture(vm)
            vm.sendMessage("Retain the active task and every later queued input")
        }
        withTimeout(15_000) { committed.await() }
        assertEquals(1L, repository.execution!!.stats(sid).recordedRounds)
        assertEquals(null, vm.contextPause.value)
        assertTrue(vm.isStreaming.value)
        val original = File(scratch, "late-queue-picker.txt").apply { writeText("late durable attachment") }
        try {
            withContext(Dispatchers.Main) {
                vm.addAttachment(InputAttachment(fileName = "late.txt", uri = Uri.fromFile(original),
                    mimeType = "text/plain", kind = InputAttachment.Kind.DOCUMENT))
                // Use the public enqueue entry, which does not preempt the
                // active run as sendMessage intentionally would.
                vm.enqueuePrompt("Accepted after the pause's first queue snapshot")
            }
            withTimeout(10_000) { while (repository.execution!!.queued(sid).isEmpty()) delay(10) }
        } finally { holdPublication.complete(Unit) }
        awaitPaused(vm)
        val queuedId = vm.promptQueue.value.single().id
        assertEquals(1, workerRequests.size)
        assertEquals(0, model.calls)
        original.delete()
        withContext(Dispatchers.Main) { stores.first().clear() }
        val reopened = createVm(sid)
        assertNotNull(reopened.contextPause.value)
        assertFalse(reopened.isStreaming.value)
        val restored = reopened.promptQueue.value.single()
        assertEquals(queuedId, restored.id)
        assertEquals("Accepted after the pause's first queue snapshot", restored.text)
        assertEquals("late durable attachment", isolated.contentResolver.openInputStream(restored.attachments.single().uri)!!
            .bufferedReader().use { it.readText() })
        assertEquals(1, workerRequests.size)
    }

    @Test fun post_dispatch_pause_save_failure_clears_only_its_temporary_pending_intent() = runBlocking {
        val generated = database.chatExecutionDao()
        val injectedFailure = "Injected context-pause save failure"
        val gated = object : ChatExecutionDao by generated {
            override suspend fun putPause(pause: ContextPauseEntity) {
                if (pause.reason == ContextPauseDescriptor.CONTEXT_LIMIT) error(injectedFailure)
                generated.putPause(pause)
            }
        }
        repository = ChatRepository(database.chatDao(), execution = ChatExecutionRepository(gated))
        val sid = repository.createSession(modelId = model.model.id, title = "Pause save failure fixture").id
        val vm = createVm(sid)
        withContext(Dispatchers.Main) {
            configurePostDispatchCapacityFixture(vm)
            vm.sendMessage("Keep the response if pause metadata cannot be saved")
        }
        withTimeout(15_000) { vm.isStreaming.first { !it } }
        // A response already exists, so reportAgentLoopError displays the failure on that row.
        val assistant = vm.messages.value.single { it.role == "assistant" }
        assertEquals(injectedFailure, assistant.error)
        assertEquals(200_000, assistant.content.length)
        assertEquals(null, vm.contextPause.value)
        assertEquals(null, vm.pendingContextSend)
        assertEquals(null, generated.pause(sid))
        assertEquals(1L, repository.execution!!.stats(sid).recordedRounds)
        assertEquals(1, repository.loadMessages(sid).count { it.role == "assistant" })
        assertEquals(1, workerRequests.size)
        assertEquals(0, model.calls)
    }

    @Test fun capacity_fingerprint_changes_with_live_output_capabilities_and_cooldown_eligibility() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        val initialModel = model.model
        try {
            val initial = vm.contextConditionFingerprint()
            withContext(Dispatchers.Main) {
                model.model = initialModel.copy(inputModalities = listOf("text", "image"), maxOutputTokens = 128)
                vm.currentModel = model.model
            }
            val changedModel = vm.contextConditionFingerprint()
            assertNotEquals(initial, changedModel)
            AgentRuntimeLimitsPrefs.save(isolated, autoCompactMinIntervalMin = 5)
            vm.lastAutoCompactAtMs = System.currentTimeMillis()
            val cooling = vm.contextConditionFingerprint()
            assertNotEquals(changedModel, cooling)
            assertEquals(cooling, vm.contextConditionFingerprint())
            vm.lastAutoCompactAtMs = System.currentTimeMillis() - 6 * 60_000L
            assertEquals(changedModel, vm.contextConditionFingerprint())
        } finally { model.model = initialModel }
    }

    @Test fun withdrawing_paused_queue_cannot_reappear_after_reload() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("Pause the active task") }
        awaitPaused(vm)
        withContext(Dispatchers.Main) { vm.sendMessage("Withdraw this queued instruction") }
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isEmpty()) delay(10) }
        val queuedId = vm.promptQueue.value.single().id
        withContext(Dispatchers.Main) { vm.removeQueuedPrompt(queuedId) }
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isNotEmpty()) delay(10) }
        withContext(Dispatchers.Main) { stores.first().clear() }
        val reopened = createVm(sid)
        assertNotNull(reopened.contextPause.value)
        assertTrue(reopened.promptQueue.value.isEmpty())
        assertEquals(0, model.calls)
    }

    @Test fun changed_policy_rechecks_but_unsolved_resume_never_appends_continue_or_placeholder() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("Only one user turn, too little history to trim") }
        awaitPaused(vm)
        val first = requireNotNull(vm.contextPause.value)
        val before = repository.loadMessages(sid).map { it.id }
        AgentRuntimeLimitsPrefs.saveAutoContextTrimEnabled(isolated, true)
        withContext(Dispatchers.Main) { vm.resume() }
        withTimeout(10_000) { vm.isStreaming.first { !it } }
        assertNotNull(vm.contextPause.value)
        assertEquals(first.logicalRoundId, vm.contextPause.value!!.logicalRoundId)
        assertEquals(before, repository.loadMessages(sid).map { it.id })
        assertEquals(0, vm.messages.value.count { it.role == "assistant" })
        assertEquals(0, model.calls)
        withContext(Dispatchers.Main) { vm.cancelStream() }
        withTimeout(10_000) { while (repository.execution!!.pause(sid) != null) delay(10) }
        assertFalse(vm.canResume.value)
    }

    @Test fun larger_window_resume_dispatches_saved_round_then_drains_queue_once_through_real_gateway() = runBlocking {
        checkQueueAfterPause(PauseAction.RESUME)
    }

    @Test fun retry_anchors_the_selected_row_when_an_earlier_attachment_is_missing() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id).id
        val missing = repository.appendMessage(sid, "user",
            """[{"type":"mediaRef","value":{"relativePath":"missing.jpg","mimeType":"image/jpeg"}}]""")
        val earlierAnswer = repository.appendMessage(sid, "assistant", """[{"type":"text","value":"Keep this earlier answer"}]""")
        val selected = repository.appendMessage(sid, "user", """[{"type":"text","value":"Retry this question"}]""")
        val removed = repository.appendMessage(sid, "assistant", """[{"type":"text","value":"Replace this answer"}]""")
        val vm = createVm(sid)
        assertFalse(vm.messages.value.any { it.id == missing.id })
        withContext(Dispatchers.Main) { vm.retryFromMessage(selected.id) }
        awaitPaused(vm)
        assertEquals(listOf(missing.id, earlierAnswer.id, selected.id), repository.loadMessages(sid).map { it.id })
        assertTrue(vm.messages.value.any { it.id == selected.id })
        assertFalse(vm.messages.value.any { it.id == removed.id })
        assertEquals("Retry this question", repository.dao.getSession(sid)!!.lastMessage)
        assertEquals(0, model.calls)
    }

    @Test fun retry_delete_failure_preserves_the_transcript_and_paused_controls() = runBlocking {
        checkRetryRollback("DELETE ON messages")
    }

    @Test fun retry_pause_cleanup_failure_rolls_back_the_entire_rewind() = runBlocking {
        checkRetryRollback("DELETE ON context_pauses")
    }

    @Test fun retry_preview_failure_rolls_back_the_entire_rewind() = runBlocking {
        checkRetryRollback("UPDATE OF last_message ON sessions")
    }

    @Test fun retry_marker_cleanup_failure_rolls_back_the_entire_rewind() = runBlocking {
        checkRetryRollback("DELETE ON compact_markers")
    }

    private suspend fun checkRetryRollback(rejectedWrite: String) {
        val sid = repository.createSession(modelId = model.model.id).id
        val first = repository.appendMessage(sid, "user", """[{"type":"text","value":"First question"}]""")
        val answer = repository.appendMessage(sid, "assistant", """[{"type":"text","value":"First answer"}]""")
        val marker = CompactMarkerEntity(
            id = "summary", sessionId = sid, summary = "Earlier answer", firstKeptSortOrder = 2,
            compactedCount = 2, createdAt = answer.createdAt, lastCompactedMessageId = answer.id, version = 2,
        )
        repository.dao.insertCompactMarker(marker)
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("Pause the second question") }
        awaitPaused(vm)
        val pause = requireNotNull(vm.contextPause.value)
        val rows = repository.loadMessages(sid)
        val visible = vm.messages.value
        val preview = repository.dao.getSession(sid)!!.lastMessage
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_retry BEFORE $rejectedWrite BEGIN SELECT RAISE(ABORT,'retry-write-denied'); END")
        withContext(Dispatchers.Main) { vm.retryFromMessage(first.id) }
        withTimeout(10_000) { vm.isStreaming.first { !it } }
        assertEquals(rows, repository.loadMessages(sid))
        assertEquals(preview, repository.dao.getSession(sid)!!.lastMessage)
        assertEquals(marker, repository.dao.latestCompactMarker(sid))
        assertTrue(vm.error.value.orEmpty().contains("retry-write-denied"))
        assertEquals(visible, vm.messages.value)
        assertEquals(pause, vm.contextPause.value)
        assertEquals(pause, repository.execution!!.pause(sid))
        assertTrue(vm.canResume.value)
        assertEquals(0, model.calls)
    }

    @Test fun retry_of_paused_message_drains_queue_once_after_text_only_completion() = runBlocking {
        checkQueueAfterPause(PauseAction.RETRY_MESSAGE)
    }

    @Test fun rerun_from_tool_block_drains_queue_once_after_text_only_completion() = runBlocking {
        checkQueueAfterPause(PauseAction.RERUN_TOOL)
    }

    private enum class PauseAction { RESUME, RETRY_MESSAGE, RERUN_TOOL }

    private suspend fun checkQueueAfterPause(action: PauseAction) {
        val sid = repository.createSession(modelId = model.model.id, title = "Resume integration fixture").id
        // Rewind to a real, persisted tool boundary. The selected call and
        // everything after it must disappear; no actual tool should run.
        val toolPrompt = if (action == PauseAction.RERUN_TOOL) {
            val user = repository.appendMessage(sid, "user", """[{"type":"text","value":"Keep the original saved task"}]""")
            repository.appendMessage(sid, "assistant",
                """[{"type":"toolUse","value":{"toolUseId":"cut","name":"read","input":"{}"}}]""")
            repository.appendMessage(sid, "user",
                """[{"type":"toolResult","value":{"toolUseId":"cut","name":"read","output":"done","success":true}}]""")
            user
        } else null
        val vm = createVm(sid)
        val prompt = if (toolPrompt != null) "Rewind past this turn" else "Keep the original saved task"
        withContext(Dispatchers.Main) { vm.sendMessage(prompt) }
        awaitPaused(vm)
        val pause = requireNotNull(vm.contextPause.value)
        val originalUserId = toolPrompt?.id ?: repository.loadMessages(sid).single { it.role == "user" }.id
        withContext(Dispatchers.Main) { vm.sendMessage("Run this queued task second") }
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isEmpty()) delay(10) }
        val queuedId = vm.promptQueue.value.single().id

        mailboxResponder = { directory, request ->
            check(request.getBoolean("streaming")) { "Fixture must not generate an internal title/summary" }
            val response = "Capacity resolved response ${workerRequests.size}."
            val frames = listOf(
                ChatStreamJsonl.encode(LLMStreamChunk.Started),
                ChatStreamJsonl.encode(LLMStreamChunk.Text(response)),
                ChatStreamJsonl.encode(LLMStreamChunk.Finished(stopReason = "stop", truncated = false)),
                ChatStreamJsonl.DONE_LINE,
            )
            File(directory, ModelExecutionService.STREAM_FILE).appendText(frames.joinToString("\n", postfix = "\n"))
            check(ModelExecutionRunDir.writeTerminal(directory))
        }
        withContext(Dispatchers.Main) {
            model.model = model.model.copy(contextWindow = 1_000_000)
            model.instanceContext = ProviderInstance(
                id = "isolated-mailbox-provider", label = "Isolated mailbox",
                providerType = ProviderType.openAI, credentialType = ProviderCredential.apiKey,
            )
            vm.currentModel = model.model
        }
        // Configuration alone never resumes the saved task or the frozen queue.
        delay(250)
        assertFalse(vm.isStreaming.value)
        assertEquals(pause, vm.contextPause.value)
        assertTrue(workerRequests.isEmpty())
        withContext(Dispatchers.Main) {
            when (action) {
                PauseAction.RESUME -> vm.resume()
                PauseAction.RETRY_MESSAGE -> vm.retryFromMessage(originalUserId)
                PauseAction.RERUN_TOOL -> {
                    val bubbleId = requireNotNull(vm.assistantMessageIdForToolBlock("cut"))
                    assertTrue(vm.rerunFromToolBlock(bubbleId, "cut"))
                }
            }
        }
        withTimeout(15_000) { vm.isStreaming.first { !it } }

        assertEquals(null, vm.error.value)
        assertEquals(null, vm.contextPause.value)
        assertEquals(null, repository.execution!!.pause(sid))
        assertFalse(vm.canResume.value)
        assertFalse(SessionActivityTracker.isActive(sid))
        assertFalse(sid in SessionConcurrencyManager.runningSessions.value)
        assertTrue(vm.promptQueue.value.isEmpty())
        assertFalse(vm.messages.value.any { it.isQueued })
        assertTrue(repository.execution!!.queued(sid).isEmpty())
        assertEquals(0, model.calls) // The in-process LLMProvider tripwire was never used.
        assertEquals(2, workerRequests.size)
        val rows = repository.loadMessages(sid)
        assertEquals(listOf(originalUserId, "queued-user:$sid:$queuedId"), rows.filter { it.role == "user" }.map { it.id })
        assertEquals(2, rows.count { it.role == "assistant" })
        assertEquals(2L, repository.execution!!.stats(sid).recordedRounds)
        val dispatches = repository.execution!!.exportDispatches(sid, 10)
        // Only Resume continues the saved round. Rewrites abandon it.
        val resumedRounds = dispatches.count { it.logicalRoundId == pause.logicalRoundId }
        assertEquals(if (action == PauseAction.RESUME) 1 else 0, resumedRounds)
        assertEquals(2, dispatches.map { it.logicalRoundId }.distinct().size)
        val firstRequestUsers = workerRequests.first().getJSONArray("messages").let { messages ->
            (0 until messages.length()).map { messages.getJSONObject(it) }.filter { it.getString("role") == "user" }
        }
        assertEquals(listOf("Keep the original saved task"), firstRequestUsers.map { it.getString("content") })
        val secondRequestUsers = workerRequests[1].getJSONArray("messages").let { messages ->
            (0 until messages.length()).map { messages.getJSONObject(it) }.filter { it.getString("role") == "user" }
        }
        assertEquals(listOf("Keep the original saved task", "Run this queued task second"),
            secondRequestUsers.map { it.getString("content") })
        val queuedUserParts = org.json.JSONArray(rows.single { it.id == "queued-user:$sid:$queuedId" }.partsJson)
        assertEquals("Run this queued task second", queuedUserParts.getJSONObject(0).getString("value"))

        withContext(Dispatchers.Main) { stores.first().clear() }
        val reopened = createVm(sid)
        assertEquals(null, reopened.contextPause.value)
        assertFalse(reopened.canResume.value)
        assertTrue(reopened.promptQueue.value.isEmpty())
        assertEquals(rows.map { it.id }, repository.loadMessages(sid).map { it.id })
        assertEquals(2, workerRequests.size)
    }

    @Test fun manual_summary_finishing_while_paused_commits_marker_without_reviving_or_draining() = runBlocking {
        val sid = repository.createSession(modelId = model.model.id, title = "Late summary fixture").id
        // compactAll keeps the unanswered instruction active. Supply an
        // earlier completed turn so the test actually reaches the worker.
        val earlier = repository.appendMessage(sid, "user", """[{"type":"text","value":"First question"}]""")
        repository.appendMessage(sid, "assistant", """[{"type":"text","value":"First answer"}]""")
        val vm = createVm(sid)
        withContext(Dispatchers.Main) { vm.sendMessage("Keep this instruction while the summary is running") }
        awaitPaused(vm)
        val pause = requireNotNull(vm.contextPause.value)
        withContext(Dispatchers.Main) { vm.sendMessage("Leave this queued until explicit Resume") }
        withTimeout(10_000) { while (repository.execution!!.queued(sid).isEmpty()) delay(10) }
        val awaitingSummaryResult = CompletableDeferred<File>()
        mailboxResponder = { directory, request ->
            check(!request.optBoolean("streaming", false)) { "A late summary must not restart main chat" }
            awaitingSummaryResult.complete(directory)
        }
        withContext(Dispatchers.Main) {
            model.model = model.model.copy(contextWindow = 1_000_000)
            model.instanceContext = ProviderInstance(
                id = "isolated-summary-provider", label = "Isolated summary mailbox",
                providerType = ProviderType.openAI, credentialType = ProviderCredential.apiKey,
            )
            vm.currentModel = model.model
            vm.runCompactNow()
        }
        val directory = withTimeout(10_000) { awaitingSummaryResult.await() }
        assertTrue(vm.isCompacting.value)
        assertFalse(vm.isStreaming.value)
        assertEquals(pause, vm.contextPause.value)
        withContext(Dispatchers.Main) {
            vm.retryFromMessage(earlier.id)
            vm.deleteUserTurn(earlier.id)
            assertEquals(null, vm.editMessage(earlier.id))
        }
        assertFalse(vm.isStreaming.value)
        assertEquals(pause, vm.contextPause.value)
        val result = JSONObject().put("text", "The user had asked to retain the original instruction.").put("stop_reason", "stop")
        val temporary = File(directory, ModelExecutionMailbox.FILE_RESULT_TMP).apply { writeText(result.toString()) }
        check(temporary.renameTo(File(directory, ModelExecutionMailbox.FILE_RESULT)))
        check(ModelExecutionRunDir.writeTerminal(directory))
        withTimeout(10_000) { vm.isCompacting.first { !it } }
        vm.compactJob?.join() // Includes the post-finally queue kick decision.
        delay(250)

        assertNotNull(database.chatDao().latestCompactMarker(sid))
        assertFalse(vm.compactSummary.value.isNullOrBlank())
        assertEquals(pause, vm.contextPause.value)
        assertTrue(vm.canResume.value)
        assertFalse(vm.isStreaming.value)
        assertFalse(SessionActivityTracker.isActive(sid))
        assertFalse(sid in SessionConcurrencyManager.runningSessions.value)
        assertEquals(1, vm.promptQueue.value.size)
        assertEquals(1, repository.execution!!.queued(sid).size)
        assertEquals(2, repository.loadMessages(sid).count { it.role == "user" })
        assertEquals(0L, repository.execution!!.stats(sid).recordedRounds)
        assertEquals(1, workerRequests.size)
        assertFalse(AgentRuntimeLimitsPrefs.autoContextOffloadEnabled())
        assertFalse(AgentRuntimeLimitsPrefs.autoCompactEnabled())
        assertFalse(AgentRuntimeLimitsPrefs.autoContextTrimEnabled())
        assertEquals(0, model.calls)
    }

    @Test fun missing_or_corrupt_snapshot_rebuilds_assistant_continuation_from_current_durable_tail() = runBlocking {
        for (missing in listOf(false, true)) {
            model.model = model.model.copy(contextWindow = 512)
            val sid = repository.createSession(modelId = model.model.id, title = "Snapshot fallback fixture").id
            val vm = createVm(sid)
            withContext(Dispatchers.Main) { vm.sendMessage("Continue from the durable answer after repair") }
            awaitPaused(vm)
            val original = requireNotNull(vm.contextPause.value)
            val currentTail = "The current durable answer ends here."
            val assistant = repository.appendMessage(sid, "assistant", """[{"type":"text","value":"$currentTail"}]""")
            repository.execution!!.savePause(original.copy(historyAnchor = assistant.id, continuationTail = "obsolete snapshot tail"))
            val snapshot = vm.contextWorkingDirectory(sid).walkTopDown().single { it.name == "history" }
            if (missing) assertTrue(snapshot.delete()) else snapshot.writeText("corrupt snapshot")
            withContext(Dispatchers.Main) { stores.last().clear() }
            val reopened = createVm(sid)
            assertEquals(currentTail, reopened.contextPause.value?.continuationTail)
            assertEquals("", reopened.contextPause.value?.conditionFingerprint)

            mailboxResponder = { directory, request ->
                check(request.getBoolean("streaming"))
                val messages = request.getJSONArray("messages")
                val last = messages.getJSONObject(messages.length() - 1)
                assertEquals("user", last.getString("role"))
                assertTrue(last.getString("content").contains(currentTail))
                assertFalse(last.getString("content").contains("obsolete snapshot tail"))
                File(directory, ModelExecutionService.STREAM_FILE).appendText(listOf(
                    ChatStreamJsonl.encode(LLMStreamChunk.Text("Resumed using the repaired durable tail.")),
                    ChatStreamJsonl.encode(LLMStreamChunk.Finished(stopReason = "stop", truncated = false)),
                    ChatStreamJsonl.DONE_LINE,
                ).joinToString("\n", postfix = "\n"))
                check(ModelExecutionRunDir.writeTerminal(directory))
            }
            withContext(Dispatchers.Main) {
                model.model = model.model.copy(contextWindow = 1_000_000)
                model.instanceContext = ProviderInstance(
                    id = "isolated-recovery-provider", label = "Isolated recovery mailbox",
                    providerType = ProviderType.openAI, credentialType = ProviderCredential.apiKey,
                )
                reopened.currentModel = model.model
                reopened.resume()
            }
            withTimeout(15_000) { reopened.isStreaming.first { !it } }
            assertEquals(null, reopened.error.value)
            assertEquals(null, reopened.contextPause.value)
            assertEquals(1, repository.loadMessages(sid).count { it.role == "user" })
            assertEquals(1L, repository.execution!!.stats(sid).recordedRounds)
            assertEquals(original.logicalRoundId, repository.execution!!.exportDispatches(sid, 10).single().logicalRoundId)
            withContext(Dispatchers.Main) { stores.last().clear() }
        }
        assertEquals(2, workerRequests.size)
        assertEquals(0, model.calls)
    }

    private class TripwireModel : LLMProvider {
        var calls = 0
        override val name = "Capacity tripwire"
        override var model = LLMModel("context-pause-tripwire", "Capacity tripwire", "test", contextWindow = 512, maxOutputTokens = 64)
        override var instanceContext: ProviderInstance? = null
        override suspend fun sendMessageClamped(messages: List<LLMMessage>, systemPrompt: String?, maxTokens: Int, temperature: Double?, imageParts: List<LLMMessage.ImagePart>, tools: List<AgentToolDefinition>, thinkingLevel: ThinkingLevel): LLMResponse {
            calls++
            error("Oversized request reached model dispatch")
        }
        override fun streamMessageClamped(messages: List<LLMMessage>, systemPrompt: String?, maxTokens: Int, temperature: Double?, imageParts: List<LLMMessage.ImagePart>, tools: List<AgentToolDefinition>, thinkingLevel: ThinkingLevel): Flow<LLMStreamChunk> = flow {
            calls++
            error("Oversized request reached model dispatch")
        }
    }
}
