package com.rikkaminis.app.ui.settings

import com.rikkaminis.app.data.storage.RefreshOutcome
import com.rikkaminis.app.data.storage.RefreshResult
import com.rikkaminis.app.data.storage.StorageDomain
import com.rikkaminis.app.data.storage.StorageDomainReading
import com.rikkaminis.app.data.storage.StorageDomainStatus
import com.rikkaminis.app.data.storage.StorageInventory
import com.rikkaminis.app.data.storage.StorageRefreshGeneration
import com.rikkaminis.app.data.storage.StorageSnapshotCoordinator
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Real coordinator + page publication seam. No Compose, Android IO or host bridge. */
class StorageInventoryWarmReentryTest {
    @Before
    fun resetGeneration() { StorageRefreshGeneration.resetForTest() }

    private fun sample(bytes: Long = 42L) = StorageInventory(
        domains = listOf(StorageDomainReading(StorageDomain.CONTAINER, bytes, StorageDomainStatus.MEASURED)),
        mounts = emptyList(), sampledAt = 1_000L, freeBytes = null, totalBytes = null,
    )

    private suspend fun backfill(
        coordinator: StorageSnapshotCoordinator,
        now: Long,
        scan: suspend (Long) -> StorageInventory,
    ): StorageInventory? {
        var displayed: StorageInventory? = null // a NEW screen instance
        refreshStoragePageInventory(
            refresh = { coordinator.refresh(180_000L, false, now, scan) },
            publish = { displayed = it },
        )
        return displayed
    }

    @Test
    fun freshSampleBackfillsANewInstanceWithZeroWalks() = runBlocking {
        val coordinator = StorageSnapshotCoordinator()
        val cached = sample()
        coordinator.seedForTest(cached, 1_000L)
        var walks = 0
        val shown = backfill(coordinator, 2_000L) { walks++; sample(99L) }
        assertSame(cached, shown)
        assertEquals(0, walks)
    }

    @Test
    fun missingSampleUsesOnlyTheExistingInventoryRefresh() = runBlocking {
        var walks = 0
        val shown = backfill(StorageSnapshotCoordinator(), 2_000L) { walks++; sample() }
        assertEquals(42L, shown!!.domains.single().bytes)
        assertEquals(1, walks)
    }

    @Test
    fun overageSampleIsRefreshedRatherThanBlindlyBackfilled() = runBlocking {
        val coordinator = StorageSnapshotCoordinator()
        coordinator.seedForTest(sample(99L), 1_000L)
        var walks = 0
        val shown = backfill(coordinator, 181_001L) { walks++; sample() }
        assertEquals(42L, shown!!.domains.single().bytes)
        assertEquals(1, walks)
    }

    @Test
    fun invalidatedSampleIsRefreshedDespiteItsYoungAge() = runBlocking {
        val coordinator = StorageSnapshotCoordinator()
        coordinator.seedForTest(sample(99L), 1_000L)
        StorageRefreshGeneration.bump()
        var walks = 0
        val shown = backfill(coordinator, 2_000L) { walks++; sample() }
        assertEquals(42L, shown!!.domains.single().bytes)
        assertEquals(1, walks)
    }

    @Test
    fun supersededOldPayloadIsRejectedEvenWithCurrentGenerationLabel() = runBlocking {
        val coordinator = StorageSnapshotCoordinator()
        coordinator.seedForTest(sample(99L), 1_000L)
        var displayed: StorageInventory? = null
        var walks = 0
        refreshStoragePageInventory(
            refresh = {
                val result = coordinator.refresh(180_000L, true, 2_000L) {
                    walks++; StorageRefreshGeneration.bump(); sample()
                }
                assertEquals(RefreshOutcome.SUPERSEDED, result.outcome)
                assertEquals(StorageRefreshGeneration.current(), result.generation)
                assertEquals(99L, result.inventory!!.domains.single().bytes)
                result
            },
            publish = { displayed = it },
        )
        assertEquals(2, walks)
        assertNull(displayed)
    }

    @Test
    fun cleanupAfterRefreshBeforeBackfillRejectsTheOldGeneration() = runBlocking {
        var displayed: StorageInventory? = null
        refreshStoragePageInventory(
            refresh = {
                val result = RefreshResult(sample(99L), RefreshOutcome.COALESCED, 0L)
                StorageRefreshGeneration.bump() // cleanup lands in the return/backfill window
                result
            },
            publish = { displayed = it },
        )
        assertNull(displayed)
    }

    @Test
    fun cancelledCallerCannotPublishANonCooperativeReturn() = runBlocking {
        var displayed: StorageInventory? = null
        val caller = async {
            refreshStoragePageInventory(
                refresh = {
                    currentCoroutineContext().cancel()
                    RefreshResult(sample(), RefreshOutcome.COALESCED, 0L)
                },
                publish = { displayed = it },
            )
        }
        try { caller.await() } catch (_: kotlinx.coroutines.CancellationException) { }
        assertTrue(caller.isCancelled)
        assertNull(displayed)
    }

    @Test
    fun concurrentReentriesShareOneInventoryWalk() = runBlocking {
        val coordinator = StorageSnapshotCoordinator()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var walks = 0
        val scan: suspend (Long) -> StorageInventory = {
            walks++; started.complete(Unit); finish.await(); sample()
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { backfill(coordinator, 2_000L, scan) }
        started.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { backfill(coordinator, 2_000L, scan) }
        finish.complete(Unit)
        assertEquals(42L, first.await()!!.domains.single().bytes)
        assertEquals(42L, second.await()!!.domains.single().bytes)
        assertEquals(1, walks)
    }

    @Test
    fun cleanupDuringSamplingDropsTheFirstAttemptAndBackfillsTheRetry() = runBlocking {
        var walks = 0
        val shown = backfill(StorageSnapshotCoordinator(), 2_000L) {
            walks++
            if (walks == 1) { StorageRefreshGeneration.bump(); sample(99L) } else sample()
        }
        assertEquals(2, walks)
        assertEquals(42L, shown!!.domains.single().bytes)
    }

    @Test
    fun cleanupAndConcurrentForcedRefreshCannotRestoreTheEarlierResult() = runBlocking {
        val coordinator = StorageSnapshotCoordinator()
        var displayed: StorageInventory? = null
        refreshStoragePageInventory(
            refresh = {
                val old = coordinator.refresh(180_000L, false, 1_000L) { sample(99L) }
                StorageRefreshGeneration.bump()
                coordinator.refresh(180_000L, true, 2_000L) { sample() }
                old
            },
            publish = { displayed = it },
        )
        assertNull(displayed)
        assertEquals(42L, coordinator.published()!!.domains.single().bytes)
    }

    @Test
    fun pageReuseAndLegacyCompletionUseTheSameGuardedBackfill() {
        val relative = "app/src/main/java/com/rikkaminis/app/ui/settings/StorageManagementScreen.kt"
        val source = listOf(File(relative), File("../$relative"), File("src/android/$relative"))
            .firstOrNull { it.exists() }?.readText() ?: error("Storage page source unavailable")
        val start = source.indexOf("StorageScanDecision.Reuse ->")
        val end = source.indexOf("StorageScanDecision.RescanDeferred ->", start)
        assertTrue(start > 0 && end > start)
        val reuse = source.substring(start, end)
        assertTrue(reuse.indexOf("refreshInventory()") in 0 until reuse.indexOf("return@launch"))
        assertTrue(source.contains("refresh = { StorageObservationRuntime.refresh(context = context, force = false) }"))
        assertTrue(source.contains("publish = { inventory = it }"))
        assertEquals(3, Regex("refreshInventory\\(\\)").findAll(source).count()) // declaration + 2 callers
    }
}
