package com.rikkaminis.app.data.repository

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Manages MCP (Model Context Protocol) server configs.
 *
 * Mirrors [SkillRepository] in architecture, but the source of truth for the
 * server list is a single Claude-Desktop-compatible JSON file rather than a
 * SQLite table:
 *   - Server configs live in `/var/minis/mcp-servers/servers.json` (host:
 *     `minis-global/mcp-servers/servers.json`) in the `{ "mcpServers": { … } }`
 *     format. This is the SAME file the `minis-mcp-cli` Python tool reads/writes
 *     inside PRoot, and the file browser can edit — so all three surfaces stay
 *     in sync without an Android-side sync layer (matches Android's local-only
 *     skills/provider model; no CloudKit / whole-file sync here).
 *   - Session enable/disable overrides live in `mcp_session_overrides` (SQLite),
 *     exactly mirroring SkillRepository's `session_skill_overrides`.
 *   - Prompt-fragment generation discloses the Top-N enabled servers, reusing
 *     the same description-truncation cap as skills.
 *
 * No usage-count / recent-use tracking is persisted server-side (the CLI owns
 * invocation); "recent" ordering falls back to recent-add (createdAt desc),
 * which is the best signal Android has locally.
 */
/**
 * [dv22-B4] Pure merge core of [MCPRepository.sessionEnablementMap] — mirrors
 * [mergeSessionSkillEnablement] (the twin keeps its own copy because its SQL
 * names differ; the decision itself is this function). Precedence identical
 * to [MCPRepository.isEnabledForSession]: session override row → global
 * `enabled` → absent (false).
 */
internal fun mergeSessionMcpEnablement(
    ids: List<String>,
    overrideRows: Map<String, Boolean>,
    globalEnabled: (id: String) -> Boolean?,
): Map<String, Boolean> = ids.associateWith { id ->
    overrideRows[id] ?: globalEnabled(id) ?: false
}

class MCPRepository private constructor(
    private val context: Context?,
    private val mcpDir: File,
) {
    constructor(context: Context) : this(context, File(context.filesDir, "minis-global/mcp-servers"))

    /** Real file transactions without Android credential/SQLite services (JVM tests). */
    internal constructor(dir: File) : this(null, dir)

    companion object {
        private const val TAG = "MCPRepository"
        private const val DB_NAME = "mcp.db"
        /**
         * On-disk config file name, single-sourced because TWO processes write it
         * (this repository and the in-guest `minis-mcp-cli`); see [ServersJsonIo]
         * for the staging/publish contract they share.
         */
        private const val SERVERS_FILE_NAME = "servers.json"
        private const val DB_VERSION = 1
        private const val MAX_MCPS_IN_PROMPT = 20
        /** [dv22-B4] Ids per batched `IN (…)` SELECT in
         *  [sessionEnablementMap] — same chunking rationale as
         *  [SkillRepository] (SQLITE_MAX_VARIABLE_NUMBER = 999). */
        private const val SESSION_OVERRIDE_QUERY_CHUNK = 400
        // Reuse the skill description cap so MCP notes truncate identically.
        private const val MAX_NOTE_LENGTH = 200

        /**
         * [T-mcp-import-unique-fallback] Deterministic fallback id for a bare
         * entry with no explicit `name`. Tries the STDIO command basename else
         * the URL host else "imported-mcp". Pure (no Android deps) so it is
         * JVM-unit-testable.
         */
        internal fun deriveFallbackName(entry: JSONObject): String {
            (entry.opt("command") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { cmd ->
                val basename = cmd.substringAfterLast('/').substringAfterLast('\\').trim()
                if (basename.isNotEmpty()) return "mcp-$basename"
            }
            (entry.opt("url") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { url ->
                val host = runCatching { java.net.URI(url).host }
                    .getOrNull()?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                if (!host.isNullOrBlank()) return "mcp-$host"
            }
            return "imported-mcp"
        }

        /**
         * [da1024-D] Pure: does [server] get PERSISTED as a URL transport
         * (HTTP / SSE)? Mirrors [entryToJson]'s branch order — a non-blank
         * command wins and the entry is written as STDIO, so an entry carrying
         * both is a STDIO server as far as the guest (and its OAuth
         * credentials) are concerned. A blank-transport entry is not a URL
         * server either. Extracted so the OAuth-reconcile rule is testable
         * without a Context (see MCPOAuthLifecycleTest).
         */
        internal fun persistsAsUrlTransport(server: MCPServerConfig): Boolean =
            !server.isStdio && !server.url.isNullOrBlank()
    }

    /** Truncation cap for MCP notes shown in list rows / prompt fragments.
     *  Exposed so UI rows (SessionMcpsSheet) share one source of truth. */
    val noteTruncationCap: Int get() = MAX_NOTE_LENGTH

    // -- Data Types --

    /**
     * A single MCP server entry. [id] is the server name (the key in the
     * `mcpServers` object). Exactly one transport is populated: HTTP/SSE
     * (url + headers) OR STDIO (command + args + env).
     */
    data class MCPServerConfig(
        val id: String,
        val note: String? = null,
        val enabled: Boolean = true,
        // HTTP / SSE transport
        val url: String? = null,
        val headers: Map<String, String> = emptyMap(),
        // STDIO transport
        val command: String? = null,
        val args: List<String> = emptyList(),
        val env: Map<String, String> = emptyMap(),
        /**
         * Per-server startup/handshake timeout (seconds) for a STDIO server's
         * first MCP `initialize`. Minis config, not MCP protocol; enforcement is
         * entirely in the in-guest `minis-mcp-cli` daemon. Round-tripped verbatim
         * so an edit/import/export never drops it. Null = daemon default (60s).
         * [T-mcp-startup-timeout]
         */
        val startupTimeoutSeconds: Int? = null,
        /**
         * [T-android-mcp-oauth] Non-secret Static-OAuth config for an HTTP/SSE
         * server (client id + endpoints + scopes). Null = no OAuth (static
         * headers only). The client secret and issued tokens are NOT here — they
         * live in [com.rikkaminis.app.mcp.oauth.MCPOAuthStore]. Round-tripped
         * verbatim through servers.json.
         */
        val oauth: com.rikkaminis.app.mcp.oauth.MCPOAuthConfig? = null,
        /** Local-only: when this entry was first written, for recent-add ordering. */
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        val isStdio: Boolean get() = !command.isNullOrBlank()
        /** Short transport descriptor for list rows: the URL or the command line. */
        val transportSummary: String
            get() = if (isStdio) {
                (listOf(command).plus(args)).joinToString(" ").trim()
            } else {
                url ?: ""
            }
    }

    // -- State --

    private val _servers = MutableStateFlow<List<MCPServerConfig>>(emptyList())
    val servers: StateFlow<List<MCPServerConfig>> = _servers.asStateFlow()

    /**
     * [dv22-B4] Bumped by every write to `mcp_session_overrides`
     * ([setSessionOverride] / [clearSessionOverrides] /
     * [renameSessionOverrides]) — the overrides table is not mirrored by
     * [servers], so before this channel a session toggle re-emitted nothing
     * and the slash menu kept a stale server list (B-04). Pure revision
     * number: collectors re-read the table when this moves, no polling.
     * Mirrors [SkillRepository.sessionOverridesRevision].
     */
    private val _sessionOverridesRevision = MutableStateFlow(0L)
    val sessionOverridesRevision: StateFlow<Long> = _sessionOverridesRevision.asStateFlow()

    private val db: SQLiteDatabase by lazy {
        McpDbHelper(requireNotNull(context) { "Session overrides require Android" }).writableDatabase
    }

    private val serversFile: File
        get() = File(mcpDir, SERVERS_FILE_NAME)

    init {
        load()
    }

    // -- Load / Save (servers.json is the source of truth) --

    /**
     * Re-read `servers.json` from disk and re-publish [servers].
     *
     * [F-227] A file that exists but cannot be read or parsed is NOT treated as
     * "zero servers". The old code returned an empty list for every failure mode
     * (`readText` threw, invalid JSON, missing `mcpServers` key) and `load()`
     * published that over the in-memory state — so a single truncated write (or
     * a hand-edit typo) emptied the list, and the next write from any caller
     * wrote the empty list back to disk permanently. Unreadable now means
     * "keep what we have and leave the file alone"; only a genuinely absent or
     * empty file yields an empty list. Compare ProviderRepository, which
     * deliberately keeps its DB rows when the mirror is unreadable.
     */
    fun load() {
        // Includes createdAt back-fill: re-read and persist under ONE lock, not
        // a read followed by a whole-snapshot save that could erase a CLI add.
        transact(change = { false })
    }

    /** Alias matching SkillRepository.reloadFromDisk() so callers read symmetrically. */
    fun reloadFromDisk() = load()

    /**
     * Result of parsing `servers.json`.
     *
     * @param servers parsed servers, newest-first
     * @param needsPersist true when entries lacked `createdAt` and were given
     *   stable stamps that should be written back once
     */
    private data class ReadResult(
        val root: JSONObject,
        val servers: List<MCPServerConfig>,
        val needsPersist: Boolean,
    )

    /**
     * @return the parsed servers, or `null` when the file exists but could not
     *   be read/parsed (the caller must NOT overwrite its state in that case).
     *   An absent or blank file is a legitimate empty list. Pure read — never
     *   writes (see [load] for the createdAt back-fill).
     */
    private fun readServersFile(): ReadResult? {
        val file = serversFile
        if (!file.exists()) return ReadResult(JSONObject().put("mcpServers", JSONObject()), emptyList(), needsPersist = false)
        val text = try { file.readText() } catch (e: Exception) {
            Log.w(TAG, "Failed to read servers.json: ${e.message}")
            return null
        }
        if (text.isBlank()) return ReadResult(JSONObject().put("mcpServers", JSONObject()), emptyList(), needsPersist = false)
        val root = try { JSONObject(text) } catch (e: Exception) {
            Log.w(TAG, "servers.json is not valid JSON: ${e.message}")
            return null
        }
        val obj = root.optJSONObject("mcpServers") ?: run {
            Log.w(TAG, "servers.json has no mcpServers object")
            return null
        }
        val out = mutableListOf<MCPServerConfig>()
        // [T-mcp-review-fixes-android] FIX 2: createdAt must be a STABLE recency
        // signal. Entries written by the CLI / JSON-import have no createdAt; we
        // must NOT mint now() on every read (that churns the createdAt-desc
        // Top-20 sort and floats those servers to the top forever). Assign a
        // stable value once on first sight and persist it back to servers.json.
        // Stagger the assigned timestamps by file order so a batch of
        // createdAt-less entries keeps a deterministic (not all-equal) order.
        var needsPersist = false
        val now = System.currentTimeMillis()
        var idx = 0
        for (name in obj.keys()) {
            val entry = obj.optJSONObject(name) ?: continue
            val parsed = parseEntry(name, entry)
            if (!entry.has("createdAt")) {
                needsPersist = true
                // Older-looking, stable, and order-preserving: earlier keys get
                // slightly smaller stamps so iteration order is the tiebreak.
                out.add(parsed.copy(createdAt = now - (idx + 1)))
            } else {
                out.add(parsed)
            }
            idx++
        }
        val sorted = out.sortedByDescending { it.createdAt }
        return ReadResult(root, sorted, needsPersist)
    }

    /**
     * Re-read the latest document, apply only this operation's delta and publish
     * memory AFTER successful persistence. The shared lock also orders local
     * state publication and credential reconciliation against other UI writers.
     * Unknown root fields and unrelated server fields survive unchanged.
     */
    private fun transact(
        change: (JSONObject) -> Boolean,
        afterCommit: () -> Unit = {},
    ): Boolean = try {
        ServersJsonIo.withTransaction(mcpDir, SERVERS_FILE_NAME) {
            val parsed = readServersFile()
            if (parsed == null) {
                Log.w(TAG, "servers.json unreadable — keeping ${_servers.value.size} in-memory server(s)")
                return@withTransaction false
            }
            val entries = parsed.root.getJSONObject("mcpServers")
            val changed = change(entries)
            if (parsed.needsPersist) {
                for (server in parsed.servers) {
                    entries.optJSONObject(server.id)?.let { entry ->
                        if (!entry.has("createdAt")) entry.put("createdAt", server.createdAt)
                    }
                }
            }
            if (changed || parsed.needsPersist) {
                if (!ServersJsonIo.writeAtomic(mcpDir, SERVERS_FILE_NAME, parsed.root.toString(2))) {
                    Log.e(TAG, "Failed to write $SERVERS_FILE_NAME: no rename path succeeded")
                    return@withTransaction false
                }
            }
            // No writer can interleave between commit, re-read and publication.
            _servers.value = readServersFile()?.servers ?: return@withTransaction false
            if (changed) afterCommit()
            changed
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to transact $SERVERS_FILE_NAME: ${e.message}")
        false
    }

    private fun parseEntry(name: String, entry: JSONObject): MCPServerConfig {
        // `disabled: true` (Cursor variant) maps to enabled=false; `enabled`
        // takes precedence when present. Default enabled=true.
        val enabled = when {
            entry.has("enabled") -> entry.optBoolean("enabled", true)
            entry.has("disabled") -> !entry.optBoolean("disabled", false)
            else -> true
        }
        val headers = entry.optJSONObject("headers")?.let { stringMap(it) } ?: emptyMap()
        val env = entry.optJSONObject("env")?.let { stringMap(it) } ?: emptyMap()
        val args = entry.optJSONArray("args")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        } ?: emptyList()
        val note = entry.optString("note", "").ifBlank { null }
        val createdAt = entry.optLong("createdAt", System.currentTimeMillis())
        return MCPServerConfig(
            id = name,
            note = note,
            enabled = enabled,
            url = (entry.opt("url") as? String)?.ifBlank { null },
            headers = headers,
            command = (entry.opt("command") as? String)?.ifBlank { null },
            args = args,
            env = env,
            startupTimeoutSeconds = parseStartupTimeout(entry),
            oauth = com.rikkaminis.app.mcp.oauth.MCPOAuthConfig.fromJson(entry.optJSONObject("oauth")),
            createdAt = createdAt,
        )
    }

    /**
     * [T-mcp-startup-timeout] Read a STDIO startup timeout, honouring the same
     * primary-field-then-alias priority as the in-guest CLI so a config migrated
     * from another MCP client keeps its value. Validation/enforcement is the
     * daemon's job; here we only preserve an integer if one is present.
     */
    private fun parseStartupTimeout(entry: JSONObject): Int? {
        val keys = listOf(
            "startupTimeoutSeconds", "startup_timeout_sec", "startupTimeout",
            "handshakeTimeout", "initializeTimeout",
        )
        for (key in keys) {
            if (!entry.has(key) || entry.isNull(key)) continue
            // optInt returns 0 for a non-numeric string; distinguish that from a
            // real 0 by re-parsing the raw value.
            val raw = entry.get(key)
            when (raw) {
                is Number -> return raw.toInt()
                is String -> raw.trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun entryToJson(s: MCPServerConfig): JSONObject {
        val o = JSONObject()
        if (s.isStdio) {
            o.put("command", s.command)
            if (s.args.isNotEmpty()) o.put("args", JSONArray(s.args))
            if (s.env.isNotEmpty()) o.put("env", JSONObject(s.env))
            s.startupTimeoutSeconds?.let { o.put("startupTimeoutSeconds", it) }
        } else if (!s.url.isNullOrBlank()) {
            o.put("url", s.url)
            if (s.headers.isNotEmpty()) o.put("headers", JSONObject(s.headers))
            // [T-android-mcp-oauth] Persist the non-secret OAuth config alongside
            // the URL. Secret + tokens live in MCPOAuthStore, never in JSON.
            s.oauth?.takeIf { it.isConfigured }?.let { o.put("oauth", it.toJson()) }
        }
        s.note?.takeIf { it.isNotBlank() }?.let { o.put("note", it) }
        o.put("enabled", s.enabled)
        o.put("createdAt", s.createdAt)
        return o
    }

    private fun stringMap(obj: JSONObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (k in obj.keys()) out[k] = obj.optString(k, "")
        return out
    }

    /**
     * [T-mcp-server-export-android] Serialize a SINGLE server as standard,
     * importable `{ "mcpServers": { "<id>": { … } } }` JSON. Values are exported
     * VERBATIM ($$VAR references and literals as-is). The output is the same
     * shape importJSON reads, so it round-trips. [server] may be built from the
     * live edit-form fields, so the export reflects unsaved edits.
     */
    fun exportServerJSON(server: MCPServerConfig): String {
        val mcpServers = JSONObject().put(server.id, entryToJson(server))
        return JSONObject().put("mcpServers", mcpServers).toString(2)
    }

    // -- CRUD --

    /** Add or overwrite a server (rename/overwrite is last-write-wins by id). */
    fun add(server: MCPServerConfig): Boolean {
        if (server.id.isBlank()) return false
        return transact(change = { entries ->
            entries.put(server.id, entryToJson(server))
            true
        }, afterCommit = {
            reconcileOAuth(server)
            Log.i(TAG, "Added MCP server: ${server.id}")
        })
    }

    fun update(server: MCPServerConfig): Boolean {
        return transact(change = { entries ->
            if (entries.optJSONObject(server.id) == null) false else {
                entries.put(server.id, entryToJson(server))
                true
            }
        }, afterCommit = {
            reconcileOAuth(server)
        })
    }

    /**
     * [da1024-D] Bring [server]'s stored OAuth state (encrypted secret/tokens +
     * the in-guest bridge file) in line with the config that was just
     * persisted. Called from every write path — [add], [update], [importJSON] —
     * so the invariant "credentials exist iff the saved config is a configured
     * URL-transport OAuth server" holds for the form, a pasted JSON import and
     * a backup restore alike, without each caller remembering which partial
     * cleanup verb to run.
     *
     * Ordering: servers.json first, credentials second. If the credential
     * reconcile fails, the saved config is still the truth (so the next save
     * retries) instead of having purged credentials for a config that never
     * landed. Best-effort by design — a credential-store hiccup must not fail
     * the save that already succeeded. Credentials are never logged (the server
     * name is the whole message).
     */
    private fun reconcileOAuth(server: MCPServerConfig) {
        val context = context ?: return
        runCatching {
            com.rikkaminis.app.mcp.oauth.MCPOAuthStore.reconcileForServer(
                context = context,
                server = server.id,
                urlTransport = persistsAsUrlTransport(server),
                oauth = server.oauth,
                serverUrl = server.url,
            )
        }.onFailure {
            Log.w(TAG, "OAuth reconcile failed for '${server.id}': ${it.message}")
        }
    }

    fun delete(id: String) {
        transact(change = { entries ->
            entries.remove(id)
            true
        }, afterCommit = {
            val context = context
            if (context != null) {
                db.execSQL("DELETE FROM mcp_session_overrides WHERE mcp_id=?", arrayOf(id))
                // Only purge after this deletion landed, while still excluding
                // same-name replacement by another transaction.
                runCatching {
                    com.rikkaminis.app.mcp.oauth.MCPOAuthStore.purge(context, id)
                }
            }
            Log.i(TAG, "Deleted MCP server: $id")
        })
    }

    fun setEnabled(id: String, enabled: Boolean) {
        transact(change = { entries ->
            val entry = entries.optJSONObject(id)
            if (entry == null) false else {
                entry.put("enabled", enabled)
                true
            }
        })
    }

    fun toggle(id: String) {
        transact(change = { entries ->
            val entry = entries.optJSONObject(id)
            if (entry == null) false else {
                entry.put("enabled", !parseEntry(id, entry).enabled)
                true
            }
        })
    }

    // -- Session Overrides (mirror SkillRepository) --

    fun isEnabledForSession(mcpId: String, sessionId: String): Boolean {
        val cursor = db.rawQuery(
            "SELECT is_enabled FROM mcp_session_overrides WHERE session_id=? AND mcp_id=?",
            arrayOf(sessionId, mcpId)
        )
        val override = if (cursor.moveToFirst()) cursor.getInt(0) == 1 else null
        cursor.close()
        if (override != null) return override
        return _servers.value.find { it.id == mcpId }?.enabled ?: false
    }

    /**
     * [dv22-B4] Batched twin of [isEnabledForSession]: ONE `IN (…)` SELECT for
     * the whole id list (chunked at [SESSION_OVERRIDE_QUERY_CHUNK]) instead of
     * one rawQuery per server — the slash menu walks the full list on every
     * keystroke, so the per-item shape cost M synchronous queries per producer
     * run (B-04). Precedence identical via the pure [mergeSessionMcpEnablement]
     * core. Mirrors [SkillRepository.sessionEnablementMap].
     */
    fun sessionEnablementMap(sessionId: String, ids: List<String>): Map<String, Boolean> {
        if (ids.isEmpty()) return emptyMap()
        val overrideRows = mutableMapOf<String, Boolean>()
        ids.chunked(SESSION_OVERRIDE_QUERY_CHUNK).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val cursor = db.rawQuery(
                "SELECT mcp_id, is_enabled FROM mcp_session_overrides WHERE session_id=? AND mcp_id IN ($placeholders)",
                arrayOf(sessionId) + chunk.toTypedArray(),
            )
            if (cursor.moveToFirst()) {
                do {
                    overrideRows[cursor.getString(0)] = cursor.getInt(1) == 1
                } while (cursor.moveToNext())
            }
            cursor.close()
        }
        val globals = _servers.value.associate { it.id to it.enabled }
        return mergeSessionMcpEnablement(ids, overrideRows) { id -> globals[id] }
    }

    /**
     * [T-mcp-review-fixes-android] FIX 3: sparse-clear to match iOS. When the
     * chosen [enabled] equals the server's CURRENT global enabled, DELETE the
     * override row instead of pinning it — so a later flip of the global
     * default propagates to this session (a permanently-pinned row would leave
     * the session stuck at the old value). Only store a row when the session
     * value genuinely diverges from the global default. Read precedence
     * (override → global → false) in [isEnabledForSession] is unchanged.
     */
    fun setSessionOverride(sessionId: String, mcpId: String, enabled: Boolean) {
        val globalEnabled = _servers.value.find { it.id == mcpId }?.enabled
        if (globalEnabled != null && enabled == globalEnabled) {
            db.execSQL(
                "DELETE FROM mcp_session_overrides WHERE session_id=? AND mcp_id=?",
                arrayOf(sessionId, mcpId)
            )
        } else {
            db.execSQL(
                "INSERT OR REPLACE INTO mcp_session_overrides (session_id, mcp_id, is_enabled) VALUES (?, ?, ?)",
                arrayOf<Any>(sessionId, mcpId, if (enabled) 1 else 0)
            )
        }
        // [dv22-B4] The table moved — publish the revision so async consumers
        // (the slash menu's producer) re-query without polling.
        _sessionOverridesRevision.value = _sessionOverridesRevision.value + 1L
    }

    fun clearSessionOverrides(sessionId: String) {
        db.execSQL("DELETE FROM mcp_session_overrides WHERE session_id=?", arrayOf(sessionId))
        _sessionOverridesRevision.value = _sessionOverridesRevision.value + 1L
    }

    /**
     * [T-android-session-skill-override-init-timing] Re-point every
     * `mcp_session_overrides` row that was written against the draft session
     * id ([fromDraft], e.g. `__new__<uuid>`) onto the persisted session id
     * ([toReal]) once `ensureSession()` creates the real DB row. Without
     * this hop, a pre-first-message MCP toggle stays bound to the draft key
     * and becomes invisible the next time the chat is opened under its real
     * id. Paired with [SkillRepository.renameSessionOverrides].
     */
    fun renameSessionOverrides(fromDraft: String, toReal: String) {
        if (fromDraft == toReal) return
        db.execSQL(
            "UPDATE OR REPLACE mcp_session_overrides SET session_id=? WHERE session_id=?",
            arrayOf<Any>(toReal, fromDraft),
        )
        _sessionOverridesRevision.value = _sessionOverridesRevision.value + 1L
    }

    // -- JSON Import (4 format variants, last-write-wins on name) --

    /**
     * Parse pasted JSON and import any server entries. Returns the imported
     * configs (already merged into state + written to disk), empty on no-op.
     *
     * Accepted formats (probed in priority order):
     *   1. `{ "mcpServers": { "name": { … } } }` — standard Claude Desktop.
     *   2. `{ "name": { "command"|"url": … } }` — name-keyed object.
     *   3. `{ "command": "npx", … }` / `{ "url": … }` — single bare entry
     *      (name derived from a `name` field or "imported-mcp").
     *   4. Any of the above with `disabled: true` → enabled=false.
     * Rename/overwrite is last-write-wins by name.
     */
    fun importJSON(text: String): List<MCPServerConfig> {
        val root = try { JSONObject(text.trim()) } catch (e: Exception) {
            Log.w(TAG, "importJSON: not valid JSON: ${e.message}")
            return emptyList()
        }
        val parsed = parseImportRoot(root)
        if (parsed.isEmpty()) return emptyList()
        // Same-name last-write-wins, independent names merge into the latest
        // file rather than the snapshot this repository last loaded.
        val committed = transact(change = { entries ->
            for (server in parsed) entries.put(server.id, entryToJson(server))
            true
        }, afterCommit = {
            for (s in parsed) reconcileOAuth(s)
        })
        if (!committed) return emptyList()
        Log.i(TAG, "Imported ${parsed.size} MCP server(s)")
        return parsed
    }

    /**
     * Preview-only parse: how many servers a paste would import, without
     * mutating state. Powers the import sheet's "found N servers" hint.
     */
    fun previewImport(text: String): Int {
        val root = try { JSONObject(text.trim()) } catch (_: Exception) { return 0 }
        return parseImportRoot(root).size
    }

    private fun parseImportRoot(root: JSONObject): List<MCPServerConfig> {
        // Preview and commit must reject the same entries before any same-name
        // replacement or OAuth cleanup. optString would coerce JSON null, numbers
        // and objects to non-blank strings on Android.
        fun candidate(name: String, entry: JSONObject): MCPServerConfig? =
            parseEntry(name, entry).takeIf { it.isStdio || !it.url.isNullOrBlank() }

        fun namedEntries(entries: JSONObject) = entries.keys().asSequence().mapNotNull { name ->
            entries.optJSONObject(name)?.let { candidate(name, it) }
        }.toList()

        // Variant 1: { "mcpServers": { … } }
        root.optJSONObject("mcpServers")?.let { return namedEntries(it) }
        // Variant 3: single bare entry { "command"|"url": … }
        if (root.has("command") || root.has("url")) {
            // [T-mcp-import-unique-fallback] Derive a fallback name from the
            // entry's identifying transport detail rather than a single generic
            // "imported-mcp", so two distinct bare entries (pasted in separate
            // imports) don't silently collapse onto the same id and overwrite
            // each other. Explicit `name` still wins.
            val name = root.optString("name", "").ifBlank {
                deriveFallbackName(root)
            }
            return listOfNotNull(candidate(name, root))
        }
        // Variant 2: name-keyed object { "name": { "command"|"url": … } }
        return namedEntries(root)
    }

    // -- Prompt Fragment (Top 20) --

    /**
     * Build the system-prompt fragment disclosing enabled MCP servers, Top
     * [MAX_MCPS_IN_PROMPT] sorted by recent-add (createdAt desc — Android has
     * no server-side use tracking; the CLI owns invocation). Notes are
     * truncated at [MAX_NOTE_LENGTH] to match the skill description cap.
     * Returns null when the session has no enabled servers. Format per the
     * feature design doc §6a.
     */
    fun mcpPromptFragment(sessionId: String): String? {
        val enabled = _servers.value
            .filter { isEnabledForSession(it.id, sessionId) }
            .sortedByDescending { it.createdAt }
        if (enabled.isEmpty()) return null

        val selected = enabled.take(MAX_MCPS_IN_PROMPT)

        return buildString {
            append("Available MCP Servers (use minis-mcp-cli to discover and call):\n")
            for (s in selected) {
                var note = s.note ?: ""
                if (note.length > MAX_NOTE_LENGTH) note = note.substring(0, MAX_NOTE_LENGTH) + "…"
                append("- ").append(s.id)
                if (note.isNotBlank()) append(": ").append(note)
                append("\n")
            }
            append("\n")
            append("To use: run `minis-mcp-cli tools <server>` to see available tools,\n")
            append("then `minis-mcp-cli call <server> <tool> [args]` to invoke.\n")
            // [T-mcp-dollar-var-systemprompt-android] Document the $$VAR runtime
            // env placeholder (mirrors iOS 5fa9e6a9). Agent-facing English — not
            // localized; wording must match iOS verbatim.
            append("When adding or modifying an MCP server config (via minis-mcp-cli add / the UI), use \$\$VARNAME in env/headers/url values as a placeholder resolved at runtime from the system/App environment variables — do not hardcode secrets; reference an existing App environment variable as \$\$NAME.")
        }
    }

    // -- Database Helper (session overrides only) --

    private class McpDbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE mcp_session_overrides (
                    session_id TEXT NOT NULL,
                    mcp_id TEXT NOT NULL,
                    is_enabled INTEGER NOT NULL,
                    PRIMARY KEY (session_id, mcp_id)
                )
            """)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // v1 only — no migrations yet.
        }
    }
}
