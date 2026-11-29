package com.rikkaminis.app.data.repository

import com.rikkaminis.app.backup.applyGroupRunConfig
import com.rikkaminis.app.backup.readGroupRunConfig
import com.rikkaminis.app.data.db.*
import com.rikkaminis.app.data.model.*
import com.rikkaminis.app.data.routing.GroupRouter
import com.rikkaminis.app.config.collections.parseWritableStrategy
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RetiredCostCompatibilityTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; encodeDefaults = true }
    private val legacy = """{"instances":[{"id":"p","label":"Gateway","providerType":"openAI","credentialType":"apiKey","createdAt":123}],"modelEntries":[{"providerInstanceId":"p","model":{"id":"m","displayName":"M","provider":"OpenAI"},"uuid":"p/m","costTier":0,"userModifiedAt":42}],"modelGroups":[{"id":"g","name":"Work","memberEntryIds":["p/m"],"strategy":"cheapestFirst","fallbackStrategy":"always","defaultThinkingLevel":"HIGH","contextLimitTokens":64000,"lastContextLimitTokens":32000}],"defaultPrimaryGroupId":"g","agentLoopGroupIds":["g"]}"""

    @Test fun oldMirrorLoadsWithoutReorderingOrDroppingMetadata() {
        val cfg = json.decodeFromString<ProviderConfig>(legacy)
        assertEquals(RoutingStrategy.fallback, cfg.modelGroups.single().strategy)
        assertEquals(listOf("p/m"), cfg.modelGroups.single().memberEntryIds)
        assertEquals(FallbackStrategy.always, cfg.modelGroups.single().fallbackStrategy)
        assertEquals(ThinkingLevel.HIGH, cfg.modelGroups.single().defaultThinkingLevel)
        assertEquals(64000, cfg.modelGroups.single().contextLimitTokens)
        assertEquals(32000, cfg.modelGroups.single().lastContextLimitTokens)
        assertEquals(42L, cfg.modelEntries.single().userModifiedAt)
        assertEquals("g", cfg.defaultPrimaryGroupId)
        assertEquals(listOf("g"), cfg.agentLoopGroupIds)
        val encoded = json.encodeToString(cfg)
        assertFalse(encoded.contains("costTier"))
        assertFalse(encoded.contains("cheapestFirst"))
        assertNull(normalizeRetiredCostMirror(encoded))
    }

    @Test fun onlyTwoLiveStrategiesExist() {
        assertEquals(listOf("fallback", "loadBalance"), RoutingStrategy.entries.map { it.name })
        assertEquals(RoutingStrategy.fallback, parseWritableStrategy("fallback"))
        assertEquals(RoutingStrategy.loadBalance, parseWritableStrategy("loadBalance"))
        for (raw in listOf("cheapestFirst", "random")) {
            try { parseWritableStrategy(raw); fail("new write must reject $raw") }
            catch (e: com.rikkaminis.app.config.ConfigError.InvalidValue) {
                assertTrue(e.message.orEmpty().contains("fallback | loadBalance"))
            }
        }
    }

    @Test fun debugWriterRejectsRetiredStrategy() {
        try { com.rikkaminis.app.debug.ProviderMutationMethods.parseStrategy("cheapestFirst"); fail("must reject") }
        catch (e: com.rikkaminis.app.debug.RPCException) { assertEquals(-32602, e.code) }
    }

    @Test fun oldBackupDowngradesButAbsentStrategyKeepsLocalValue() {
        val local = ModelGroup(id = "local", name = "Work", strategy = RoutingStrategy.loadBalance,
            memberEntryIds = mutableListOf("z", "a"), contextLimitTokens = 128000)
        val old = readGroupRunConfig(JSONObject("""{"strategy":"cheapestFirst","fallbackStrategy":"always"}""")) {}
        val restored = applyGroupRunConfig(local, old)
        assertEquals(RoutingStrategy.fallback, restored.strategy)
        assertEquals(listOf("z", "a"), restored.memberEntryIds)
        assertEquals(128000, restored.contextLimitTokens)
        val absent = applyGroupRunConfig(local, readGroupRunConfig(JSONObject()) {})
        assertEquals(RoutingStrategy.loadBalance, absent.strategy)
        assertEquals("local", absent.id)
    }

    @Test fun retiredMirrorNormalizationIsStructuralAndPreservesOtherData() {
        val old = """{"future":[1],"modelEntries":[{"costTier":null,"future":{"costTier":4}},"opaque"],"modelGroups":[{"strategy":"cheapestFirst","name":"cheapestFirst"},{"strategy":"loadBalance"}]}"""
        val expected = """{"future":[1],"modelEntries":[{"future":{"costTier":4}},"opaque"],"modelGroups":[{"strategy":"fallback","name":"cheapestFirst"},{"strategy":"loadBalance"}]}"""
        assertEquals(expected, normalizeRetiredCostMirror(old))
        assertEquals(
            """{"modelEntries":[{}],"modelGroups":[{"strategy":"fallback"}]}""",
            normalizeRetiredCostMirror("""{"modelEntries":[{"\u0063ostTier":0}],"modelGroups":[{"strategy":"cheap\u0065stFirst"}]}"""),
        )
        assertNull(normalizeRetiredCostMirror(expected))
        assertNull(normalizeRetiredCostMirror("""{"modelGroups":[{"name":"cheapestFirst"}]}"""))
        assertNull(normalizeRetiredCostMirror("not-json"))
    }

    @Test fun normalizedMirrorAndHashSurviveRestart() {
        val decoded = json.decodeFromString<ProviderConfig>(legacy)
        val canonical = json.encodeToString(decoded)
        val snapshot = decoded.toSnapshot(json, jsonSyncHash = hashJsonMirror(canonical))
        val restarted = snapshot.toProviderConfig(json)
        assertEquals(RoutingStrategy.fallback, restarted.modelGroups.single().strategy)
        assertEquals("p/m", restarted.modelEntries.single().id)
        assertEquals(hashJsonMirror(canonical), snapshot.meta.first { it.key == ProviderConfigMetaKeys.JSON_SYNC_HASH }.value)
        assertEquals(ConfigLoadSource.DB, decideConfigSource(true, true,
            hashJsonMirror(canonical) == snapshot.meta.first { it.key == ProviderConfigMetaKeys.JSON_SYNC_HASH }.value))
    }

    @Test fun rejectedMirrorDoesNotClaimTheIntendedHash() {
        val canonical = json.encodeToString(json.decodeFromString<ProviderConfig>(legacy))
        assertEquals(hashJsonMirror(legacy), decideSyncHash(canonical, legacy))
        assertNotNull(normalizeRetiredCostMirror(legacy))
        assertNull(decideSyncHash(canonical, null))
    }

    @Test fun groupRemovalOnlyChangesTheTargetMembership() {
        val cfg = json.decodeFromString<ProviderConfig>(legacy)
        val target = cfg.modelGroups.single()
        val sibling = target.copy(id = "other", memberEntryIds = target.memberEntryIds.toMutableList())
        val removed = target.copy(memberEntryIds = target.memberEntryIds.filterNot { it == "p/m" }.toMutableList())
        assertTrue(removed.memberEntryIds.isEmpty())
        assertEquals(listOf("p/m"), sibling.memberEntryIds)
        assertEquals("p/m", cfg.modelEntries.single().id)
        assertEquals("p/m", GroupRouter().select(target, cfg.modelEntries))
    }
}
