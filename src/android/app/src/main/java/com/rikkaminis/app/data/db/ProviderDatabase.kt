package com.rikkaminis.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Standalone Room database for provider config. Lives in `provider.db`,
 * separate from `minis.db` (sessions/messages/etc), so that downgrading
 * to a version that doesn't know about these tables does NOT crash on
 * `minis.db`. Old builds simply ignore provider.db and continue to read
 * provider config from the legacy SharedPreferences JSON mirror — which
 * we keep writing on every save so it's never stale.
 *
 * On re-upgrade, ProviderRepository compares a stored hash of the JSON
 * mirror against the live mirror to detect "old build wrote JSON behind
 * our back during the downgrade window" and re-imports if needed; that
 * way provider.db can never become authoritative-but-stale relative to
 * what the user did while downgraded.
 *
 * Schema starts at version 1; future column adds use Migration like
 * AppDatabase does. We deliberately do NOT enable
 * fallbackToDestructiveMigration: provider.db is the only copy of
 * structured provider state, and the JSON mirror is the safety net, not
 * a substitute for proper migrations.
 */
@Database(
    entities = [
        ProviderInstanceEntity::class,
        ProviderModelEntryEntity::class,
        ProviderModelGroupEntity::class,
        ProviderAgentLoopIdEntity::class,
        ProviderConfigMetaEntity::class,
        ProviderThinkingRuleEntity::class,
    ],
    version = 12,
    exportSchema = false,
)
abstract class ProviderDatabase : RoomDatabase() {
    abstract fun providerConfigDao(): ProviderConfigDao

    companion object {
        @Volatile
        private var INSTANCE: ProviderDatabase? = null

        /**
         * [T-android-azure-openai] Add the Azure OpenAI mode column. Pure
         * additive ALTER with NOT NULL DEFAULT 0 so every existing provider row
         * backfills to "off" — no data rewrite, no provider drop. This is the
         * first migration on provider.db (introduced at v1 with all columns
         * inline); older builds that don't know the column keep reading the JSON
         * mirror, and re-upgrade re-imports if they wrote behind our back.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE provider_instances ADD COLUMN azure_mode INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * [GH#68 T-android-image-endpoint-persist] Add the image-endpoint
         * picker columns that the Room migration of the provider store
         * (4dd24ecf) missed — the JSON model carried them but every Room
         * round-trip dropped the value, snapping the picker back to Auto.
         * Pure additive nullable TEXT ALTERs; existing rows read as null →
         * auto / no cached probe, no data rewrite, no provider drop.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE provider_instances ADD COLUMN image_endpoint_mode TEXT")
                db.execSQL("ALTER TABLE provider_instances ADD COLUMN image_endpoint_resolved TEXT")
            }
        }

        /**
         * [P0-pinned-providers] Add the pinned favorite column. Pure additive
         * ALTER with NOT NULL DEFAULT 0 so every existing provider row
         * backfills to "not pinned" — no data rewrite, no provider drop. This
         * mirrors the [GH#68] image-endpoint bug exactly: the JSON model
         * carried the field but ProviderInstanceEntity had no column, so every
         * Room round-trip dropped the value and the "pin to Favorites" toggle
         * silently did nothing.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE provider_instances ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * [T-recovery] Add the recovery column to provider_model_groups so
         * the user can choose between continueLast (existing — stay on the
         * fallback member) / honorFirst (always try the first member first,
         * skip rate-limited members) / cooldown (skip rate-limited members
         * only). Pure additive ALTER with NOT NULL DEFAULT 'continueLast'
         * so existing rows backfill to the current behaviour — no data
         * rewrite, no group drop.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE provider_model_groups ADD COLUMN recovery TEXT NOT NULL DEFAULT 'continueLast'")
            }
        }

        /**
         * [T-four-way-sync-gate] recovery column was removed from the
         * Entity (fff19a2) but MIGRATION_4_5 already added it to the
         * database, so a schema hash mismatch appeared. An empty migration
         * is NOT enough — Room re-validates the schema after migration and
         * fails with "Migration didn't properly handle: provider_model_groups"
         * because the DB still has the orphaned recovery column. This
         * migration DROPs the recovery column so the DB schema exactly
         * matches the current Entity.
         *
         * ALTER TABLE DROP COLUMN preserves every other column's type/NULL/
         * default exactly as Room created it — safer than a manual table
         * rebuild, which risks column-definition drift and re-triggering
         * "Migration didn't properly handle". Requires SQLite >= 3.35
         * (Android 12+ = 3.32, Android 15 = 3.38+), all supported.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Drop the orphaned recovery column left behind by MIGRATION_4_5
                // (fff19a2 removed it from the Entity). ALTER TABLE DROP COLUMN
                // requires SQLite >= 3.35 (Android 12+ = 3.32, Android 15 = 3.38+),
                // which is NOT available on our minSdk=26. Use the standard
                // CREATE → INSERT → DROP → RENAME pattern instead.
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS provider_model_groups_new (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        strategy TEXT NOT NULL,
                        fallback_strategy TEXT NOT NULL,
                        default_thinking_level TEXT,
                        context_limit_tokens INTEGER,
                        last_context_limit_tokens INTEGER,
                        member_entry_ids_json TEXT NOT NULL,
                        sort_order INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT INTO provider_model_groups_new (
                        id, name, strategy, fallback_strategy, default_thinking_level,
                        context_limit_tokens, last_context_limit_tokens, member_entry_ids_json, sort_order
                    )
                    SELECT id, name, strategy, fallback_strategy, default_thinking_level,
                        context_limit_tokens, last_context_limit_tokens, member_entry_ids_json, sort_order
                    FROM provider_model_groups
                """.trimIndent())
                db.execSQL("DROP TABLE IF EXISTS provider_model_groups")
                db.execSQL("ALTER TABLE provider_model_groups_new RENAME TO provider_model_groups")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // [T-recovery] Cost tier for cheapestFirst group strategy.
                // Nullable — existing rows are unannotated (sort last).
                db.execSQL("ALTER TABLE provider_model_entries ADD COLUMN cost_tier INTEGER")
            }
        }

        /**
         * [T-android-thinking-rules-phase2] Create the user-authored custom
         * thinking-rules table (parity with upstream iOS 4d7fb9b4). Pure additive
         * CREATE — no existing row is touched. Custom rules are per-provider-instance
         * user data, orthogonal to the config-snapshot round-trip; built-in vendor
         * rules are never stored.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS provider_thinking_rules (
                        id TEXT NOT NULL PRIMARY KEY,
                        provider_instance_id TEXT NOT NULL,
                        label TEXT NOT NULL,
                        scope_kind TEXT NOT NULL,
                        scope_pattern TEXT,
                        wire_format_json TEXT,
                        reasoning_echo_json TEXT,
                        sort_order INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_provider_thinking_rules_provider_instance_id " +
                        "ON provider_thinking_rules(provider_instance_id)",
                )
            }
        }

        // [T-provider-extra-headers] 8→9 added the per-instance custom header /
        // body JSON columns (removed feature). 9→10 drops them so the schema
        // converges back to "no knobs" — user rows that carried them are
        // discarded together with the feature.
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE provider_instances ADD COLUMN custom_headers_json TEXT")
                db.execSQL("ALTER TABLE provider_instances ADD COLUMN custom_body_json TEXT")
            }
        }

        /**
         * [audit-0909 T4-H1] 9→10 must NOT use `ALTER TABLE DROP COLUMN`.
         * That syntax was added in SQLite 3.35.0 (2021-03-12), while our
         * minSdk=26 devices ship 3.18–3.32 (API 26–33; only API 34+ has
         * 3.39+). Room 2.6.1 here uses the framework SQLite (no
         * openHelperFactory anywhere in the repo), so on any API ≤ 33 the
         * statement throws `syntax error` mid-migration and provider.db
         * never opens again — there is no fallbackToDestructiveMigration,
         * so every later provider-config save silently degrades to
         * in-memory-only (saveConfig catches) and the thinking-rule DAO
         * calls crash uncaught. MIGRATION_5_6 below already documented this
         * exact constraint and used CREATE → INSERT → DROP → RENAME; this
         * migration now follows the same pattern (see its KDoc).
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS provider_instances_new (
                        id TEXT NOT NULL PRIMARY KEY,
                        label TEXT NOT NULL,
                        provider_type TEXT NOT NULL,
                        credential_type TEXT NOT NULL,
                        custom_base_url TEXT,
                        append_v1_suffix INTEGER NOT NULL,
                        use_responses_api INTEGER NOT NULL,
                        azure_mode INTEGER NOT NULL,
                        image_endpoint_mode TEXT,
                        image_endpoint_resolved TEXT,
                        custom_user_agent TEXT,
                        is_enabled INTEGER NOT NULL,
                        sort_order INTEGER NOT NULL,
                        created_at INTEGER NOT NULL,
                        pinned INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT INTO provider_instances_new (
                        id, label, provider_type, credential_type, custom_base_url,
                        append_v1_suffix, use_responses_api, azure_mode,
                        image_endpoint_mode, image_endpoint_resolved, custom_user_agent,
                        is_enabled, sort_order, created_at, pinned
                    )
                    SELECT
                        id, label, provider_type, credential_type, custom_base_url,
                        append_v1_suffix, use_responses_api, azure_mode,
                        image_endpoint_mode, image_endpoint_resolved, custom_user_agent,
                        is_enabled, sort_order, created_at, pinned
                    FROM provider_instances
                """.trimIndent())
                db.execSQL("DROP TABLE IF EXISTS provider_instances")
                db.execSQL("ALTER TABLE provider_instances_new RENAME TO provider_instances")
            }
        }

        // [retained-schema:multi-api-key] Kept even though the multi-key
        // feature it was written for has been removed, and
        // [ProviderInstanceEntity.credentialsJson] is kept with it. Two reasons,
        // both hit at upgrade time:
        //   1. every device that ran the feature already has provider.db at
        //      version 11, and the database version is a high-water mark —
        //      declaring 10 here makes Room throw on the next open ("a
        //      migration from 11 to 10 was required but not found").
        //   2. dropping the column instead would need a v11 → v12 table rebuild
        //      of the provider table, i.e. a data-migration risk traded for one
        //      unused nullable TEXT column.
        // Pure additive nullable TEXT: existing rows read as null, no row is
        // rewritten and no provider is dropped, so the round-trip is lossless.
        // (ALTER TABLE shape verified in sqlite3 before landing: the existing
        // row keeps its values and the new column is NULL.)
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE provider_instances ADD COLUMN credentials_json TEXT")
            }
        }

        /** Retire cost metadata without decoding or rewriting any surviving row blob. */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE provider_model_entries_new (
                        id TEXT NOT NULL PRIMARY KEY,
                        provider_instance_id TEXT NOT NULL,
                        base_model_json TEXT NOT NULL,
                        overrides_json TEXT,
                        is_custom INTEGER NOT NULL,
                        is_hidden INTEGER NOT NULL,
                        sort_order INTEGER NOT NULL,
                        user_modified_at INTEGER,
                        FOREIGN KEY(provider_instance_id) REFERENCES provider_instances(id)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT INTO provider_model_entries_new (
                        id, provider_instance_id, base_model_json, overrides_json,
                        is_custom, is_hidden, sort_order, user_modified_at
                    )
                    SELECT id, provider_instance_id, base_model_json, overrides_json,
                        is_custom, is_hidden, sort_order, user_modified_at
                    FROM provider_model_entries
                """.trimIndent())
                db.execSQL("DROP TABLE provider_model_entries")
                db.execSQL("ALTER TABLE provider_model_entries_new RENAME TO provider_model_entries")
                db.execSQL("CREATE INDEX index_provider_model_entries_provider_instance_id ON provider_model_entries(provider_instance_id)")
                // Preserve the visible member order and every other group default.
                db.execSQL("UPDATE provider_model_groups SET strategy = 'fallback' WHERE strategy = 'cheapestFirst'")
            }
        }

        fun getInstance(context: Context): ProviderDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    ProviderDatabase::class.java,
                    "provider.db",
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
