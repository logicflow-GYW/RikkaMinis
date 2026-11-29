package com.rikkaminis.app.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Real framework SQLite + generated Room schema validation, never the user's provider.db.
 * CI compiles this suite; device execution must be reported separately.
 */
@RunWith(AndroidJUnit4::class)
class RetiredCostMigrationInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun open(name: String) = Room.databaseBuilder(context, ProviderDatabase::class.java, name)
        .allowMainThreadQueries()
        .addMigrations(
            ProviderDatabase.MIGRATION_1_2, ProviderDatabase.MIGRATION_2_3,
            ProviderDatabase.MIGRATION_3_4, ProviderDatabase.MIGRATION_4_5,
            ProviderDatabase.MIGRATION_5_6, ProviderDatabase.MIGRATION_6_7,
            ProviderDatabase.MIGRATION_7_8, ProviderDatabase.MIGRATION_8_9,
            ProviderDatabase.MIGRATION_9_10, ProviderDatabase.MIGRATION_10_11,
            ProviderDatabase.MIGRATION_11_12,
        ).build()

    @Test fun freshRoomSchemaHasNoCostColumn() {
        val name = "retired-cost-fresh-${UUID.randomUUID()}.db"
        val room = open(name)
        try {
            val db = room.openHelper.writableDatabase
            db.query("PRAGMA table_info(provider_model_entries)").use { c ->
                val names = mutableListOf<String>()
                while (c.moveToNext()) names.add(c.getString(1))
                assertEquals(listOf("id", "provider_instance_id", "base_model_json", "overrides_json",
                    "is_custom", "is_hidden", "sort_order", "user_modified_at"), names)
            }
        } finally { room.close(); context.deleteDatabase(name) }
    }

    @Test fun versionElevenUpgradeValidatesAndPreservesRawRows() {
        val name = "retired-cost-upgrade-${UUID.randomUUID()}.db"
        // Generate all real current tables via Room, then reconstruct precisely
        // the previous entry shape and version. No minimal fake parent table.
        var room = open(name)
        try {
            val old = room.openHelper.writableDatabase
            old.execSQL("ALTER TABLE provider_model_entries ADD COLUMN cost_tier INTEGER")
            old.execSQL("INSERT INTO provider_instances(id,label,provider_type,credential_type,append_v1_suffix,use_responses_api,azure_mode,is_enabled,sort_order,created_at,pinned) VALUES('p','Gateway','openAI','apiKey',1,0,0,1,2,123,1)")
            old.execSQL("INSERT INTO provider_model_entries(id,provider_instance_id,base_model_json,overrides_json,is_custom,is_hidden,sort_order,user_modified_at,cost_tier) VALUES('p/m','p','broken-model-json','broken-overrides-json',1,0,7,42,0)")
            old.execSQL("INSERT INTO provider_model_groups(id,name,strategy,fallback_strategy,default_thinking_level,context_limit_tokens,last_context_limit_tokens,member_entry_ids_json,sort_order) VALUES('g','Work','cheapestFirst','always','HIGH',64000,32000,'[\"p/m\"]',4)")
            old.execSQL("INSERT INTO provider_config_meta(`key`,value) VALUES('default_primary_group_id','g')")
            old.execSQL("PRAGMA user_version=11")
            room.close()
            room = open(name)
            val db = room.openHelper.writableDatabase // onUpgrade + Room schema validation
            assertEquals(12, db.version)
            db.query("SELECT * FROM provider_model_entries").use { c ->
                assertTrue(c.moveToFirst()); assertEquals(-1, c.getColumnIndex("cost_tier"))
                assertEquals("p/m", c.getString(c.getColumnIndexOrThrow("id")))
                assertEquals("broken-model-json", c.getString(c.getColumnIndexOrThrow("base_model_json")))
                assertEquals("broken-overrides-json", c.getString(c.getColumnIndexOrThrow("overrides_json")))
                assertEquals(42L, c.getLong(c.getColumnIndexOrThrow("user_modified_at")))
                assertEquals(7, c.getInt(c.getColumnIndexOrThrow("sort_order")))
            }
            db.query("SELECT strategy,member_entry_ids_json,context_limit_tokens FROM provider_model_groups").use { c ->
                assertTrue(c.moveToFirst()); assertEquals("fallback", c.getString(0))
                assertEquals("[\"p/m\"]", c.getString(1)); assertEquals(64000, c.getInt(2))
            }
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            db.query("PRAGMA foreign_key_list(provider_model_entries)").use { c ->
                assertTrue(c.moveToFirst()); assertEquals("CASCADE", c.getString(6))
            }
            db.query("PRAGMA index_info(index_provider_model_entries_provider_instance_id)").use { c ->
                assertTrue(c.moveToFirst()); assertEquals("provider_instance_id", c.getString(2))
            }
            db.execSQL("DELETE FROM provider_instances WHERE id='p'")
            db.query("SELECT COUNT(*) FROM provider_model_entries").use { c ->
                assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0))
            }
        } finally { room.close(); context.deleteDatabase(name) }
    }
}
