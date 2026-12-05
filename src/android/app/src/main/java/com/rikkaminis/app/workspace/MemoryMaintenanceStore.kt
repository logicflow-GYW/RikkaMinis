package com.rikkaminis.app.workspace

/**
 * [memory-maintenance-batch-1203] Persistence for the automatic maintenance
 * loop's state.
 *
 * Why not Room: this is a handful of scalar fields plus a small source table,
 * read and written by exactly one owner (the runner) and by one screen (the
 * settings status row). A Room entity + DAO + migration would add a schema
 * version to a table with no queries, and the four-way sync rule (model /
 * entity / toSnapshot / toProviderConfig) exists for data that is also exported
 * — this state must NOT be exported (it carries no user content, only hashes
 * and counters, and a restored stale batch would re-publish rules for logs the
 * user has since edited).
 *
 * Format: one small JSON file, written atomically (temp + rename). JSON is
 * deliberate — the file is also the debugging surface ("why is it waiting?"),
 * and it must survive a downgrade of the app (unknown keys are ignored, missing
 * keys fall back to defaults).
 */
object MemoryMaintenanceStore {

    const val FILE_NAME = "memory-maintenance.json"

    private const val SCHEMA = 2

    enum class Health { MISSING, VALID, CORRUPT, UNSUPPORTED }
    data class Snapshot(
        val schema: Int = SCHEMA,
        val state: MemoryMaintenanceModel.State = MemoryMaintenanceModel.State(),
        val health: Health = Health.VALID,
        val reason: String = "",
        val migrated: Boolean = false,
    )

    fun inspect(raw: String?): Snapshot = if (raw == null) Snapshot(health = Health.MISSING) else decode(raw)

    fun encode(state: MemoryMaintenanceModel.State): String {
        val root = org.json.JSONObject()
        root.put("schema", SCHEMA)
        root.put("aiEnabled", state.aiEnabled)
        root.put("primaryEntryId", state.primaryEntryId)
        root.put("fallbackEntryIds", org.json.JSONArray(state.fallbackEntryIds))
        root.put("generation", state.generation)
        root.put("nextAttemptAtMs", state.nextAttemptAtMs)
        root.put("consecutiveFailures", state.consecutiveFailures)
        root.put("callsToday", state.callsToday)
        root.put("callsDay", state.callsDay)
        root.put("pendingSinceMs", state.pendingSinceMs)
        root.put("lastStatus", state.lastStatus)
        root.put("lastError", state.lastError)
        root.put("lastPublishAtMs", state.lastPublishAtMs)
        root.put("consentRevision", state.consentRevision)
        root.put("routeRevision", state.routeRevision)
        root.put("phase", state.phase)
        root.put("storageHealth", state.storageHealth)
        root.put("lastActualEntryId", state.lastActualEntryId)
        root.put("lastCheckedAtMs", state.lastCheckedAtMs)
        root.put("parked", org.json.JSONArray().apply {
            state.parked.forEach { p -> put(org.json.JSONObject().apply {
                put("sourceName", p.sourceName); put("sourceHash", p.sourceHash); put("reason", p.reason)
                put("policyVersion", p.policyVersion); put("routeRevision", p.routeRevision)
                put("releaseOnRouteChange", p.releaseOnRouteChange)
            }) }
        })
        if (state.parkedHashes.isNotEmpty()) {
            val parked = org.json.JSONObject()
            for ((k, v) in state.parkedHashes) parked.put(k, v)
            root.put("parkedHashes", parked)
        }
        // [maint-shard-1205] Shard progress must survive a restart: the loop is
        // rebuilt on every resume, so an in-memory offset would restart the
        // source from shard 0 and pay for the same entries again.
        if (state.shards.isNotEmpty()) {
            root.put("shards", org.json.JSONObject().apply {
                for ((name, p) in state.shards) put(name, org.json.JSONObject().apply {
                    put("sourceHash", p.sourceHash); put("nextEntry", p.nextEntry)
                    put("totalEntries", p.totalEntries); put("perShard", p.perShard)
                })
            })
        }
        val src = org.json.JSONArray()
        for (s in state.sources) {
            src.put(
                org.json.JSONObject().apply {
                    put("name", s.name)
                    s.publishedHash?.let { put("publishedHash", it) }
                    s.observedHash?.let { put("observedHash", it) }
                    s.versionHash?.let { put("versionHash", it) }
                    put("disposition", s.disposition)
                    s.attemptId?.let { put("attemptId", it) }
                    put("acceptedCount", s.acceptedCount); put("rejectedCount", s.rejectedCount)
                    put("reasons", org.json.JSONArray(s.reasons))
                },
            )
        }
        root.put("sources", src)
        state.claim?.let { c ->
            val obj = org.json.JSONObject().apply {
                put("generation", c.generation)
                put("sources", org.json.JSONArray(c.sources))
                put("startedAtMs", c.startedAtMs)
                put("leaseUntilMs", c.leaseUntilMs)
                put("attempt", c.attempt)
                put("modelEntryId", c.modelEntryId)
                put("attemptId", c.attemptId)
                put("consentRevision", c.consentRevision); put("routeRevision", c.routeRevision)
                put("attemptedEntryIds", org.json.JSONArray(c.attemptedEntryIds))
                // [maint-shard-1205] A shard claim resumed by a new process must
                // still know which slice of the source it is paying for.
                if (c.shardSource.isNotEmpty()) {
                    put("shardSource", c.shardSource); put("shardFrom", c.shardFrom)
                    put("shardTo", c.shardTo); put("shardTotal", c.shardTotal)
                }
                // [premerge-1203-c] The claim's configuration snapshot has to
                // survive a restart: the batch may be resumed by a new process
                // (the loop is re-created on every resume), and a fence that
                // only worked in-process would fail open exactly then.
                if (c.primaryEntryId.isNotEmpty()) {
                    put("primaryEntryId", c.primaryEntryId)
                    put("fallbackEntryIds", org.json.JSONArray(c.fallbackEntryIds))
                }
            }
            val hashes = org.json.JSONObject()
            for ((k, v) in c.sourceHashes) hashes.put(k, v)
            obj.put("sourceHashes", hashes)
            root.put("claim", obj)
        }
        return root.toString()
    }

    /** Bad/unknown ledgers are not fresh installs and may not spend. */
    fun decode(raw: String): Snapshot {
        if (raw.isBlank()) return Snapshot(health = Health.CORRUPT, reason = "empty state file")
        val root = runCatching { org.json.JSONObject(raw) }.getOrNull()
            ?: return Snapshot(health = Health.CORRUPT, reason = "invalid state JSON")
        val schema = root.optInt("schema", -1)
        if (schema !in 1..SCHEMA) return Snapshot(schema = schema, health = Health.UNSUPPORTED, reason = "unsupported state schema")
        if ((root.has("callsToday") && root.opt("callsToday") !is Number) ||
            (root.has("callsDay") && root.opt("callsDay") !is String) ||
            root.optInt("callsToday") < 0 || root.optLong("generation") < 0 ||
            (schema == SCHEMA && (!root.has("callsToday") || !root.has("callsDay") || !root.has("sources")))
        ) return Snapshot(schema = schema, health = Health.CORRUPT, reason = "invalid budget/state fields")
        val fallbacks = root.optJSONArray("fallbackEntryIds")?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
        }.orEmpty()
        val sources = root.optJSONArray("sources")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name")
                if (name.isBlank()) return@mapNotNull null
                MemoryMaintenanceModel.SourceState(
                    name = name,
                    publishedHash = o.optString("publishedHash").takeIf { it.isNotBlank() },
                    observedHash = o.optString("observedHash").takeIf { it.isNotBlank() },
                    versionHash = o.optString("versionHash").takeIf { it.isNotBlank() },
                    disposition = o.optString("disposition").ifBlank {
                        if (o.optString("publishedHash").isNotBlank()) "legacy_covered" else "pending"
                    },
                    attemptId = o.optString("attemptId").takeIf { it.isNotBlank() },
                    acceptedCount = o.optInt("acceptedCount"), rejectedCount = o.optInt("rejectedCount"),
                    reasons = o.optJSONArray("reasons")?.let { r -> (0 until r.length()).map { r.optString(it) } }.orEmpty(),
                )
            }
        }.orEmpty()
        val claim = root.optJSONObject("claim")?.let { o ->
            val names = o.optJSONArray("sources")?.let { a ->
                (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
            }.orEmpty()
            val hashesObj = o.optJSONObject("sourceHashes")
            val hashes = buildMap {
                hashesObj?.keys()?.forEach { k ->
                    val v = hashesObj.optString(k)
                    if (v.isNotBlank()) put(k, v)
                }
            }
            if (names.isEmpty() || hashes.isEmpty()) {
                null
            } else {
                MemoryMaintenanceModel.Claim(
                    generation = o.optLong("generation"),
                    sources = names,
                    sourceHashes = hashes,
                    startedAtMs = o.optLong("startedAtMs"),
                    leaseUntilMs = o.optLong("leaseUntilMs"),
                    attempt = o.optInt("attempt", 1),
                    modelEntryId = o.optString("modelEntryId"),
                    attemptId = o.optString("attemptId"),
                    consentRevision = o.optLong("consentRevision"), routeRevision = o.optLong("routeRevision"),
                    shardSource = o.optString("shardSource"),
                    shardFrom = o.optInt("shardFrom", 0),
                    shardTo = o.optInt("shardTo", 0),
                    shardTotal = o.optInt("shardTotal", 0),
                    attemptedEntryIds = o.optJSONArray("attemptedEntryIds")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }
                    } ?: if (schema == 1) {
                        // Schema 1 persisted a claim BEFORE both debit and send,
                        // but never recorded which phase it reached. Absence of
                        // the new field cannot prove "not called", even after
                        // the lease expires or the daily counter rolls over.
                        listOf(o.optString("modelEntryId").ifBlank { "legacy_unknown" })
                    } else emptyList(),
                    primaryEntryId = o.optString("primaryEntryId"),
                    fallbackEntryIds = o.optJSONArray("fallbackEntryIds")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
                    }.orEmpty(),
                )
            }
        }
        val parkedHashes = root.optJSONObject("parkedHashes")?.let { o ->
            buildMap {
                o.keys()?.forEach { k ->
                    val v = o.optString(k)
                    if (v.isNotBlank()) put(k, v)
                }
            }
        }.orEmpty()
        val state = MemoryMaintenanceModel.State(
            aiEnabled = root.optBoolean("aiEnabled", false),
            primaryEntryId = root.optString("primaryEntryId"),
            fallbackEntryIds = fallbacks,
            sources = sources,
            generation = root.optLong("generation"),
            claim = claim,
            nextAttemptAtMs = root.optLong("nextAttemptAtMs"),
            consecutiveFailures = root.optInt("consecutiveFailures"),
            callsToday = root.optInt("callsToday"),
            callsDay = root.optString("callsDay"),
            pendingSinceMs = root.optLong("pendingSinceMs"),
            lastStatus = root.optString("lastStatus").ifBlank { MemoryMaintenanceModel.STATUS_NEVER },
            lastError = root.optString("lastError"),
            lastPublishAtMs = root.optLong("lastPublishAtMs"),
            parkedHashes = parkedHashes,
            parked = root.optJSONArray("parked")?.let { a ->
                (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { p ->
                    MemoryMaintenanceModel.Parked(
                        p.optString("sourceName"), p.optString("sourceHash"), p.optString("reason"),
                        p.optInt("policyVersion", 0), p.optLong("routeRevision"), p.optBoolean("releaseOnRouteChange"),
                    )
                } }
            } ?: parkedHashes.map { (name, hash) ->
                MemoryMaintenanceModel.Parked(name, hash, "legacy reason unknown", policyVersion = 0)
            },
            consentRevision = root.optLong("consentRevision"), routeRevision = root.optLong("routeRevision"),
            shards = root.optJSONObject("shards")?.let { o ->
                buildMap {
                    o.keys()?.forEach { name ->
                        val v = o.optJSONObject(name) ?: return@forEach
                        val hash = v.optString("sourceHash")
                        val total = v.optInt("totalEntries", 0)
                        if (hash.isBlank() || total <= 0) return@forEach
                        put(name, MemoryMaintenanceModel.ShardProgress(
                            sourceName = name, sourceHash = hash,
                            nextEntry = v.optInt("nextEntry", 0).coerceIn(0, total),
                            totalEntries = total,
                            perShard = v.optInt("perShard", MemoryShardPlan.ENTRIES_PER_SHARD)
                                .coerceAtLeast(MemoryShardPlan.MIN_ENTRIES_PER_SHARD),
                        ))
                    }
                }
            }.orEmpty(),
            phase = root.optString("phase").ifBlank { if (claim != null) "outcome_unknown" else "idle" },
            // Persisted, not recomputed: "corrupt" is a statement about the
            // ROLLUP document, which the state file cannot re-derive. Writing a
            // constant here silently healed the flag on the next read and
            // reopened the spend gate the corrupt cycle had closed (F-B1).
            storageHealth = root.optString("storageHealth").ifBlank { "valid" },
            lastActualEntryId = root.optString("lastActualEntryId"),
            lastCheckedAtMs = root.optLong("lastCheckedAtMs"),
        )
        if (root.has("claim") && claim == null) return Snapshot(schema = schema, health = Health.CORRUPT, reason = "invalid in-flight claim")
        return Snapshot(schema = SCHEMA, state = state, migrated = schema == 1)
    }

    /**
     * Whether a claim's lease is still live. A dead process leaves its claim
     * behind; once the lease expires the next trigger may take the batch over
     * (the publish path still re-checks the source hashes, so a takeover can
     * never publish rules for a version that moved).
     */
    fun leaseAlive(claim: MemoryMaintenanceModel.Claim?, nowMs: Long): Boolean =
        claim != null && claim.leaseUntilMs > nowMs

    /**
     * The state's model configuration as the settings screen edits it.
     * Kept here (not in the screen) so the round-trip is testable without
     * Compose.
     */
    data class ModelConfig(val primaryEntryId: String, val fallbackEntryIds: List<String>) {
        fun toState(state: MemoryMaintenanceModel.State): MemoryMaintenanceModel.State {
            val fallbacks = fallbackEntryIds.distinct().filter { it != primaryEntryId }
            val changed = state.primaryEntryId != primaryEntryId || state.fallbackEntryIds != fallbacks
            val released = state.parked.filter { changed && it.releaseOnRouteChange }.map { it.sourceName }.toSet()
            return state.copy(
                primaryEntryId = primaryEntryId, fallbackEntryIds = fallbacks,
                routeRevision = state.routeRevision + if (changed) 1 else 0,
                parkedHashes = state.parkedHashes - released,
                parked = state.parked.filterNot { it.sourceName in released },
            )
        }
    }

    /**
     * Resolve the configured ids against the live model entries.
     *
     * A stale id (entry deleted / provider removed) is reported, never
     * silently replaced: the caller turns a missing primary into
     * `waiting-model`, which is the honest state — the user picked a model
     * that no longer exists and must pick again. Falling back to "some other
     * model" would send the user's memory to a provider they did not choose.
     */
    data class Resolution(
        val primary: String?,
        val fallbacks: List<String>,
        val missing: List<String>,
    )

    fun resolve(
        config: ModelConfig,
        availableEntryIds: Set<String>,
    ): Resolution {
        val primary = config.primaryEntryId.takeIf { it in availableEntryIds }
        val fallbacks = config.fallbackEntryIds.filter { it in availableEntryIds }
        val missing = (listOf(config.primaryEntryId) + config.fallbackEntryIds)
            .filter { it.isNotBlank() && it !in availableEntryIds }
        return Resolution(primary, fallbacks, missing)
    }
}
