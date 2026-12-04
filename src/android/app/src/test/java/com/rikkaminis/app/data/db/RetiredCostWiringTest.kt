package com.rikkaminis.app.data.db

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** CI source contracts supplement runtime compatibility and Android Room tests. */
class RetiredCostWiringTest {
    private fun source(rel: String): String {
        var d: File? = File(".").absoluteFile
        while (d != null) {
            val p = File(d, "src/android/app/src/main/java/com/rikkaminis/app/$rel")
            if (p.isFile) return p.readText()
            d = d.parentFile
        }
        error("missing production source: $rel")
    }

    @Test fun currentSchemaAndAllMigrationStepsAreWired() {
        val db = source("data/db/ProviderDatabase.kt")
        assertTrue(db.contains("version = 12,"))
        val wired = db.substringAfter(".addMigrations(").substringBefore(")")
        for (n in 1..11) assertTrue("missing migration $n", wired.contains("MIGRATION_${n}_${n + 1}"))
        val migration = db.substringAfter("val MIGRATION_11_12").substringBefore("fun getInstance")
        for (column in listOf("id", "provider_instance_id", "base_model_json", "overrides_json",
            "is_custom", "is_hidden", "sort_order", "user_modified_at")) {
            assertTrue("copy must preserve $column", migration.substringAfter("INSERT INTO").contains(column))
        }
        assertTrue(migration.contains("CREATE INDEX index_provider_model_entries_provider_instance_id"))
        assertTrue(migration.contains("ON DELETE CASCADE"))
        assertTrue(migration.contains("SET strategy = 'fallback' WHERE strategy = 'cheapestFirst'"))
        assertFalse(source("data/db/ProviderModelEntryEntity.kt").contains("cost_tier"))
    }

    @Test fun costControlsCannotReturnAndAddButtonPrecedesDefaults() {
        val ui = source("ui/settings/ModelGroupDetailScreen.kt")
        assertFalse(Regex("CostTier|costTier|cheapestFirst").containsMatchIn(ui))
        assertEquals(1, Regex("onClick = onAddModels").findAll(ui).count())
        assertTrue(ui.indexOf("itemsIndexed(memberIds") < ui.indexOf("onClick = onAddModels"))
        assertTrue(ui.indexOf("onClick = onAddModels") < ui.indexOf("// ── Session Defaults"))
        assertTrue(ui.contains("Icons.Default.MoreVert"))
        assertTrue(ui.contains("MinisMenu("))
        val members = ui.substringAfter("itemsIndexed(memberIds", "")
            .substringBefore("// Add next to the member list")
        val rows = members.split("ListItem(").drop(1)
        assertEquals("unavailable and resolved rows both keep a removal menu", 2, rows.size)
        for (row in rows) {
            assertTrue(row.contains("Icons.Default.MoreVert"))
            assertTrue(row.contains("MinisMenu("))
            assertEquals("only removal belongs in each member menu", 1, Regex("DropdownMenuItem\\(").findAll(row).count())
            assertTrue(row.contains("R.string.model_group_detail_remove_from_group"))
            assertFalse(row.contains("Icons.Default.Delete"))
        }
        assertTrue(ui.contains("entryToRemove = entryId"))
        assertTrue(ui.contains("updateGroup(currentGroup().copy(memberEntryIds = newIds.toMutableList()))"))
        assertTrue(ui.contains("longPressReorder(isDragging)"))
        assertTrue(ui.contains("reorderAccessibilityActions("))
    }

    @Test fun newWriteSchemaAndBothWritePathsRejectRetiredStrategy() {
        val collection = source("config/collections/GroupsCollection.kt")
        assertTrue(collection.contains("ConfigSchema.StrEnum(listOf(\"fallback\", \"loadBalance\"))"))
        assertFalse(collection.contains("cheapestFirst"))
        assertEquals(3, Regex("parseWritableStrategy\\(").findAll(collection).count())
        val debug = source("debug/ProviderMutationMethods.kt")
        assertFalse(debug.contains("cheapestFirst"))
        assertEquals(3, Regex("parseStrategy\\(").findAll(debug).count())
    }

    @Test fun liveRoutingAndExportHaveNoRetiredInputs() {
        for (file in listOf("data/model/ProviderConfig.kt", "data/routing/GroupRouter.kt",
            "data/db/ProviderConfigMapping.kt", "ui/chat/ChatModelRouting.kt")) {
            assertFalse(file, Regex("cheapestFirst|costTier").containsMatchIn(source(file)))
        }
        val repo = source("data/repository/ProviderRepository.kt")
        assertFalse(repo.contains("entry.costTier"))
        assertFalse(repo.contains("prior?.costTier"))
        assertFalse(source("backup/OpenMinisBackupCompat.kt").contains("mo.put(\"costTier\""))
        val start = repo.substringAfter("if (source == ConfigLoadSource.DB) {", "")
            .substringBefore("return dbConfig")
        val hash = start.indexOf("providerDao.upsertMeta(")
        val mirror = start.indexOf("prefs.edit().putString(\"config\", retiredMirror).commit()")
        assertTrue("hash first; a restart recognizes either equivalent mirror", hash >= 0 && mirror > hash)
        assertTrue(start.contains("prefs.getString(\"config\", null) == retiredMirror"))
        assertFalse("matching legacy mirror must never rewrite Room rows", start.contains("persistToDbAndMirror("))
        assertTrue(repo.contains("liveHash == dbHashStored || retiredHash == dbHashStored"))
    }
}
