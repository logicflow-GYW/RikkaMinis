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

    private const val SCHEMA = 1

    /** Parsed form of the state file. */
    data class Snapshot(
        val schema: Int = SCHEMA,
        val state: MemoryMaintenanceModel.State = MemoryMaintenanceModel.State(),
    )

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
        if (state.parkedHashes.isNotEmpty()) {
            val parked = org.json.JSONObject()
            for ((k, v) in state.parkedHashes) parked.put(k, v)
            root.put("parkedHashes", parked)
        }
        val src = org.json.JSONArray()
        for (s in state.sources) {
            src.put(
                org.json.JSONObject().apply {
                    put("name", s.name)
                    s.publishedHash?.let { put("publishedHash", it) }
                    s.observedHash?.let { put("observedHash", it) }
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

    /**
     * Decode [raw]. A file that cannot be parsed yields [Snapshot] with the
     * default state — the loop then re-observes every log from scratch
     * (idempotent: unchanged logs simply compare equal to their own hash and
     * the first scan publishes coverage for them). This is deliberately NOT an
     * error state: a corrupt bookkeeping file must not block maintenance, and
     * it holds nothing that cannot be recomputed.
     */
    fun decode(raw: String): Snapshot {
        if (raw.isBlank()) return Snapshot()
        val root = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return Snapshot()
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
        )
        return Snapshot(schema = root.optInt("schema", SCHEMA), state = state)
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
        fun toState(state: MemoryMaintenanceModel.State): MemoryMaintenanceModel.State =
            state.copy(
                primaryEntryId = primaryEntryId,
                fallbackEntryIds = fallbackEntryIds.distinct().filter { it != primaryEntryId },
                // [fix after CI run 47047997827] A parked batch is parked for
                // the model that failed. Changing the model (or the consent
                // switch) is exactly the user action the parking message asks
                // for, so it must also release the parked snapshot — otherwise
                // picking a working model would leave the loop sitting on a
                // batch that can never be attempted again.
                parkedHashes = if (
                    state.primaryEntryId == primaryEntryId &&
                    state.fallbackEntryIds == fallbackEntryIds
                ) {
                    state.parkedHashes
                } else {
                    emptyMap()
                },
            )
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
