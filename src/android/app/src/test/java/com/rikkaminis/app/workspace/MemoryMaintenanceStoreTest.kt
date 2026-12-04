package com.rikkaminis.app.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [memory-maintenance-batch-1203] State persistence contract.
 *
 * The state file is bookkeeping, not user data, so two rules matter:
 *
 *  - a corrupt/absent file must degrade to "re-observe everything" rather than
 *    block maintenance (the scan is idempotent), and
 *  - a decoded state must never invent a model the user did not pick, nor
 *    resurrect a batch whose claim was incomplete.
 */
class MemoryMaintenanceStoreTest {

    private val sample = MemoryMaintenanceModel.State(
        aiEnabled = true,
        primaryEntryId = "entry-primary",
        fallbackEntryIds = listOf("entry-b", "entry-c"),
        sources = listOf(
            MemoryMaintenanceModel.SourceState("2026-09-01.md", publishedHash = "h1"),
            MemoryMaintenanceModel.SourceState("2026-09-02.md", publishedHash = null),
        ),
        generation = 7L,
        claim = MemoryMaintenanceModel.Claim(
            generation = 7L,
            sources = listOf("2026-09-02.md"),
            sourceHashes = mapOf("2026-09-02.md" to "h2"),
            startedAtMs = 1000L,
            leaseUntilMs = 2000L,
            attempt = 1,
            modelEntryId = "entry-primary",
        ),
        nextAttemptAtMs = 500L,
        consecutiveFailures = 2,
        callsToday = 3,
        callsDay = "2026-09-03",
        pendingSinceMs = 900L,
        lastStatus = MemoryMaintenanceModel.STATUS_RUNNING,
        lastError = "429",
        lastPublishAtMs = 800L,
    )

    @Test
    fun encodeThenDecode_roundTripsEveryField() {
        val decoded = MemoryMaintenanceStore.decode(MemoryMaintenanceStore.encode(sample)).state
        assertEquals(sample.aiEnabled, decoded.aiEnabled)
        assertEquals(sample.primaryEntryId, decoded.primaryEntryId)
        assertEquals(sample.fallbackEntryIds, decoded.fallbackEntryIds)
        assertEquals(sample.generation, decoded.generation)
        assertEquals(sample.nextAttemptAtMs, decoded.nextAttemptAtMs)
        assertEquals(sample.consecutiveFailures, decoded.consecutiveFailures)
        assertEquals(sample.callsToday, decoded.callsToday)
        assertEquals(sample.callsDay, decoded.callsDay)
        assertEquals(sample.pendingSinceMs, decoded.pendingSinceMs)
        assertEquals(sample.lastStatus, decoded.lastStatus)
        assertEquals(sample.lastError, decoded.lastError)
        assertEquals(sample.lastPublishAtMs, decoded.lastPublishAtMs)
        assertEquals(sample.sources.map { it.name }, decoded.sources.map { it.name })
        assertEquals(sample.sources.map { it.publishedHash }, decoded.sources.map { it.publishedHash })
        assertEquals(sample.claim, decoded.claim)
    }

    /**
     * [fix after CI run 47047997827] The parked snapshot must survive a
     * restart. It is the ONLY thing standing between "this batch failed for a
     * reason that cannot change by itself" and "one paid provider call per
     * foreground resume", and the loop is re-created on every resume — so a
     * snapshot that did not round-trip would re-enable exactly the bug the
     * snapshot exists to prevent.
     */
    @Test
    fun encodeThenDecode_roundTripsTheParkedSnapshot() {
        val parked = sample.copy(
            parkedHashes = mapOf("2026-09-01.md" to "h1", "2026-09-02.md" to "h2"),
        )
        val decoded = MemoryMaintenanceStore.decode(MemoryMaintenanceStore.encode(parked)).state
        assertEquals(parked.parkedHashes, decoded.parkedHashes)
    }

    @Test
    fun modelChange_releasesAParkedBatch() {
        val parked = MemoryMaintenanceModel.State(
            primaryEntryId = "a",
            fallbackEntryIds = listOf("b"),
            parkedHashes = mapOf("2026-09-01.md" to "h1"),
            parked = listOf(MemoryMaintenanceModel.Parked("2026-09-01.md", "h1", "auth", releaseOnRouteChange = true)),
        )
        // Same configuration (what syncConfig does on every cycle): keep it.
        assertEquals(
            parked.parkedHashes,
            MemoryMaintenanceStore.ModelConfig("a", listOf("b")).toState(parked).parkedHashes,
        )
        // The user picks a different model: the batch is attemptable again.
        assertEquals(
            emptyMap<String, String>(),
            MemoryMaintenanceStore.ModelConfig("c", listOf("b")).toState(parked).parkedHashes,
        )
    }

    @Test
    fun decode_blank_isCorruptNotMissing() {
        val snapshot = MemoryMaintenanceStore.decode("")
        assertEquals(MemoryMaintenanceStore.Health.CORRUPT, snapshot.health)
        assertEquals(MemoryMaintenanceStore.Health.MISSING, MemoryMaintenanceStore.inspect(null).health)
    }

    @Test
    fun decode_corruptJson_neverDegradesToFreshInstall() {
        assertEquals(MemoryMaintenanceStore.Health.CORRUPT, MemoryMaintenanceStore.decode("{ this is not json").health)
    }

    @Test
    fun decode_claimWithoutHashes_isDropped() {
        val raw = """{"schema":1,"claim":{"generation":1,"sources":["2026-09-01.md"],"sourceHashes":{}}}"""
        assertNull(
            "a claim that cannot fence its sources must not be adopted",
            MemoryMaintenanceStore.decode(raw).state.claim,
        )
    }

    @Test
    fun decode_unknownKeys_areIgnored() {
        val raw = """{"schema":1,"aiEnabled":true,"futureField":{"x":1},"primaryEntryId":"e"}"""
        val s = MemoryMaintenanceStore.decode(raw).state
        assertTrue(s.aiEnabled)
        assertEquals("e", s.primaryEntryId)
    }

    @Test
    fun leaseAlive_onlyBeforeExpiry() {
        val claim = sample.claim!!
        assertTrue(MemoryMaintenanceStore.leaseAlive(claim, 1500L))
        assertFalse(MemoryMaintenanceStore.leaseAlive(claim, 2000L))
        assertFalse(MemoryMaintenanceStore.leaseAlive(null, 0L))
    }

    // ── model configuration ──────────────────────────────────────────────

    @Test
    fun modelConfig_removesDuplicateAndSelfFallback() {
        val state = MemoryMaintenanceStore.ModelConfig("a", listOf("a", "b", "b"))
            .toState(MemoryMaintenanceModel.State())
        assertEquals("a", state.primaryEntryId)
        assertEquals(listOf("b"), state.fallbackEntryIds)
    }

    @Test
    fun resolve_reportsStaleIds_insteadOfSubstituting() {
        val resolution = MemoryMaintenanceStore.resolve(
            MemoryMaintenanceStore.ModelConfig("gone", listOf("live", "also-gone")),
            setOf("live", "other"),
        )
        assertNull("a stale primary must NOT be replaced by another model", resolution.primary)
        assertEquals(listOf("live"), resolution.fallbacks)
        assertEquals(listOf("gone", "also-gone"), resolution.missing)
    }

    @Test
    fun resolve_blankPrimary_isWaitingNotBorrowing() {
        val resolution = MemoryMaintenanceStore.resolve(
            MemoryMaintenanceStore.ModelConfig("", emptyList()),
            setOf("session-model"),
        )
        assertNull(resolution.primary)
        assertTrue(resolution.fallbacks.isEmpty())
        assertNotNull(resolution.missing)
        assertTrue(resolution.missing.isEmpty())
    }
}
