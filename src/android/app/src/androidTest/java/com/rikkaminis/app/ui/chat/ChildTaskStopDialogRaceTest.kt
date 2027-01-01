package com.rikkaminis.app.ui.chat

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.R
import com.rikkaminis.app.data.db.AppDatabase
import com.rikkaminis.app.data.db.ProviderDatabase
import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.repository.ProviderRepository
import com.rikkaminis.app.service.DispatchTask
import com.rikkaminis.app.service.DispatchTasks
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor

/**
 * Real pill -> TaskManager -> confirmation -> resident VM cancellation path.
 *
 * Room and receipts are real. A job-backed BackgroundDispatch occupies the VM's
 * existing stream claim without invoking a provider, worker service or tools.
 * The matching-confirmation control proves that this fixture is cancellable;
 * the race cases must preserve the replacement Job, claim and receipt instead.
 */
@RunWith(AndroidJUnit4::class)
class ChildTaskStopDialogRaceTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private lateinit var isolated: Context
    private lateinit var scratch: File
    private lateinit var database: AppDatabase
    private lateinit var providersDatabase: ProviderDatabase
    private lateinit var repository: ChatRepository
    private lateinit var vm: ChatViewModel
    private lateinit var parentId: String
    private lateinit var childId: String
    private lateinit var original: OwnedClaim
    private val claims = mutableListOf<OwnedClaim>()
    private val admissions = ChildTaskAdmissionFixture()
    private val showEntry = mutableStateOf(true)
    private var contentMounted = false

    private data class OwnedClaim(val receipt: DispatchTask, val dispatch: BackgroundDispatch, val job: CompletableJob)

    @Before fun setup() = runBlocking {
        val namespace = "stop-dialog-${UUID.randomUUID()}"
        scratch = File(target.cacheDir, namespace).apply { mkdirs() }
        isolated = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = scratch
            override fun getCacheDir(): File = File(scratch, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                target.getSharedPreferences("$namespace-$name", mode)
        }
        database = Room.inMemoryDatabaseBuilder(isolated, AppDatabase::class.java).build()
        providersDatabase = Room.inMemoryDatabaseBuilder(isolated, ProviderDatabase::class.java).build()
        repository = ChatRepository(database.chatDao(), execution = ChatExecutionRepository(database.chatExecutionDao()))
        val providers = ProviderRepository(
            isolated, isolated.getSharedPreferences("provider-config", 0), providersDatabase.providerConfigDao(),
            Executor { it.run() }, { isolated.getSharedPreferences("provider-secrets", 0) },
        )
        providers.awaitConfigLoaded()
        parentId = repository.createSession("test", title = "$namespace-parent").id
        childId = repository.createSession("test", title = "$namespace-child").id
        vm = withContext(Dispatchers.Main) {
            ChatViewModel(childId, repository, providers, isolated).also {
                ChatViewModelStore.ownerFor(childId).viewModelStore.put("stop-dialog-test", it)
            }
        }
        withTimeout(10_000) { vm.sessionLoaded.first { it } }
        withContext(Dispatchers.Main) {
            assertSame(vm, ChatViewModelStore.peekViewModel(childId))
            val dispatchId = "$namespace-dispatch"
            assertNull(admissions.begin(isolated, dispatchId, parentId, childId))
            original = installClaim(receipt(dispatchId))
        }
    }

    @After fun cleanup() = runBlocking {
        if (contentMounted) {
            compose.runOnIdle { showEntry.value = false }
            compose.waitForIdle()
        }
        withContext(Dispatchers.Main) {
            claims.forEach { it.job.cancel() }
            admissions.close()
            if (::childId.isInitialized) {
                ChatViewModelStore.release(childId)
                DispatchTasks.removeSession(isolated, childId)
            }
            if (::parentId.isInitialized) DispatchTasks.removeSession(isolated, parentId)
        }
        if (::database.isInitialized) database.close()
        if (::providersDatabase.isInitialized) providersDatabase.close()
        if (::scratch.isInitialized) scratch.deleteRecursively()
    }

    @Test fun confirmationForPreviousGenerationLeavesResumedDispatchRunningAndShowsChanged() {
        openOriginalStopDialog()
        lateinit var resumed: OwnedClaim
        compose.runOnIdle {
            // Production receipt transition, while the dialog still captures generation 0.
            original.dispatch.paused("test-pause")
            assertTrue(original.job.complete())
            val next = requireNotNull(DispatchTasks.resume(isolated, childId, requireNotNull(original.dispatch.runId)))
            assertEquals(original.receipt.generation + 1, next.generation)
            resumed = installClaim(next)
        }
        confirmAndExpectChangedToast()
        assertStillOwned(resumed)
        compose.runOnIdle { assertEquals(1L, receipt(original.receipt.id).generation) }
    }

    @Test fun confirmationForTerminalReceiptLeavesReplacementTaskRunningAndShowsChanged() {
        openOriginalStopDialog()
        lateinit var replacement: OwnedClaim
        compose.runOnIdle {
            original.dispatch.answered(requireNotNull(original.dispatch.runId), "original-answer")
            assertTrue(original.job.complete())
            assertEquals("Completed", receipt(original.receipt.id).status)
            val replacementId = "${original.receipt.id}-replacement"
            assertNull(admissions.begin(isolated, replacementId, parentId, childId))
            replacement = installClaim(receipt(replacementId))
        }
        confirmAndExpectChangedToast()
        assertStillOwned(replacement)
        compose.runOnIdle { assertEquals("Completed", receipt(original.receipt.id).status) }
    }

    @Test fun unchangedConfirmationReallyCancelsItsOwnedJob() {
        openOriginalStopDialog()
        confirmStop()
        compose.runOnIdle {
            assertSame(vm, ChatViewModelStore.peekViewModel(childId))
            assertTrue(original.job.isCancelled)
            assertFalse(vm.isStreaming.value)
            assertEquals("Cancelled", receipt(original.receipt.id).status)
        }
    }

    private fun receipt(id: String): DispatchTask = DispatchTasks.tasks.value.single { it.id == id }

    /** Called on Main, using the same internal claim fields as send/resume. */
    private fun installClaim(receipt: DispatchTask): OwnedClaim {
        val dispatch = BackgroundDispatch(receipt.id, generation = receipt.generation, onFinish = { status ->
            DispatchTasks.finish(isolated, id, status, userMessageId, runId, assistantMessageId, generation)
        }).apply {
            persistedUser("${receipt.id}-user")
            enterRun("${receipt.id}-run-${receipt.generation}")
        }
        val job = Job()
        dispatch.attach(job)
        vm.streamingClaimToken = dispatch
        vm.streamJob = job
        vm._isStreaming.value = true
        return OwnedClaim(receipt, dispatch, job).also { claims += it }
    }

    private fun openOriginalStopDialog() {
        compose.setContent {
            MaterialTheme {
                if (showEntry.value) ChildTaskEntry(repository, parentId, open = { _, _ -> })
            }
        }
        contentMounted = true
        compose.onNodeWithContentDescription(target.getString(R.string.child_task_open)).performClick()
        val stopLabel = target.getString(R.string.task_list_stop)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithContentDescription(stopLabel).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription(stopLabel).performClick()
        // The real dialog shows the full ID; a task row only shows its first 10 characters.
        compose.onNodeWithText(original.receipt.id).assertIsDisplayed()
    }

    private fun confirmStop() {
        compose.onNode(
            hasText(target.getString(R.string.browser_stop)) and hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()
    }

    private fun confirmAndExpectChangedToast() {
        val changed = target.getString(R.string.task_list_changed)
        // Android 11+ text toasts can live in SystemUI, outside Espresso/Compose roots.
        // Observe their public accessibility event instead of matching a fake in-app node.
        val event = instrumentation.uiAutomation.executeAndWaitForEvent(
            { confirmStop() },
            { event ->
                event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                    event.className?.toString() == Toast::class.java.name &&
                    event.text.any { it.toString() == changed }
            },
            5_000,
        )
        try {
            assertTrue(event.text.any { it.toString() == changed })
        } finally {
            event.recycle()
        }
        compose.onNodeWithText(original.receipt.id).assertDoesNotExist()
    }

    private fun assertStillOwned(expected: OwnedClaim) {
        compose.runOnIdle {
            assertSame(vm, ChatViewModelStore.peekViewModel(childId))
            assertSame(expected.dispatch, vm.streamingClaimToken)
            assertSame(expected.job, vm.streamJob)
            assertTrue(expected.job.isActive)
            assertFalse(expected.job.isCancelled)
            assertTrue(vm.isStreaming.value)
            assertTrue(expected.dispatch.owns(vm.streamingClaimToken, vm.isStreaming.value))
            val current = receipt(expected.receipt.id)
            assertEquals("Running", current.status)
            assertEquals(expected.receipt.generation, current.generation)
        }
    }
}
