package com.rikkaminis.app.config.collections

import com.rikkaminis.app.config.ConfigCollection
import com.rikkaminis.app.config.ConfigError
import com.rikkaminis.app.config.ConfigField
import com.rikkaminis.app.config.ConfigRisk
import com.rikkaminis.app.config.ConfigSchema
import com.rikkaminis.app.config.ConfigValue
import com.rikkaminis.app.config.fields.ClosureField
import com.rikkaminis.app.data.model.FallbackStrategy
import com.rikkaminis.app.data.model.ModelGroup
import com.rikkaminis.app.data.model.RoutingStrategy
import com.rikkaminis.app.data.model.SystemVoiceEntries
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.data.repository.ProviderRepository

internal fun parseWritableStrategy(raw: String): RoutingStrategy =
    runCatching { RoutingStrategy.valueOf(raw) }.getOrNull()
        ?: throw ConfigError.InvalidValue("strategy must be fallback | loadBalance (got '$raw')")

/**
 * Exposes ModelGroup fields under `groups.<id>.…`. Mirrors iOS
 * `GroupsCollection`. Add/remove fully supported — users frequently
 * want to spin up named bundles for fallback.
 */
class GroupsCollection(
    private val repo: ProviderRepository,
) : ConfigCollection {
    override val basePath: String get() = "groups"
    override val displayName: String get() = "Model groups"
    override val description: String get() =
        "Named bundles of models with fallback / load-balance routing."
    override val addable: Boolean get() = true
    override val removable: Boolean get() = true
    override val risk: ConfigRisk get() = ConfigRisk.SENSITIVE
    override val addPayloadSchema: ConfigSchema get() = ConfigSchema.Json

    override fun childIds(): List<String> = repo.config.value.modelGroups.map { it.id }

    override fun fields(forId: String): List<ConfigField> {
        if (group(forId) == null) return emptyList()
        return listOf(
            nameField(forId),
            strategyField(forId),
            fallbackStrategyField(forId),
            defaultThinkingLevelField(forId),
            contextLimitField(forId),
            entriesField(forId),
        )
    }

    override fun add(payload: ConfigValue): String {
        val obj = (payload as? ConfigValue.Obj)?.value
            ?: throw ConfigError.InvalidValue("Expected JSON object")
        val name = (obj["name"] as? ConfigValue.Str)?.value
            ?: throw ConfigError.InvalidValue("`name` required")
        if (name.isEmpty()) throw ConfigError.InvalidValue("`name` required")

        // Accept either `entries` (matches the group's display field + the
        // aggregate `groups` summary key) or the legacy `members` alias.
        val entryArr = (obj["entries"] as? ConfigValue.Arr)?.value
            ?: (obj["members"] as? ConfigValue.Arr)?.value
        // [fix/da1023-D] shared decode: strict on element type, rejects empty
        // ids, collapses duplicates (see parseMemberEntryIds).
        val members = entryArr?.let { parseMemberEntryIds(it).toMutableList() }
            ?: mutableListOf()
        // [fix/dv16-a A-06] Same entry-id existence check as the entries
        // writer ([requireKnownEntryIds]) — `add` used to accept groups whose
        // members referenced nonexistent entry ids, a shape the write face
        // rejected. The only caller of `add` is the bridge's collection
        // add/remove route (interactive minis-config writes); the backup
        // restore adds groups via repo.addGroup with members it has just
        // remapped onto existing entries, so no legal forward-reference path
        // goes through here.
        requireKnownEntryIds(members)

        val strategy = obj["strategy"]?.let { value ->
            val raw = (value as? ConfigValue.Str)?.value
                ?: throw ConfigError.TypeMismatch("string")
            parseWritableStrategy(raw)
        } ?: RoutingStrategy.fallback

        val fallback = (obj["fallback_strategy"] as? ConfigValue.Str)?.value?.let {
            runCatching { FallbackStrategy.valueOf(it) }.getOrNull()
        } ?: FallbackStrategy.default

        // Wire token is lowercase (`off`/`low`/…) to match iOS; empty / absent
        // means "no override" (null). An unrecognised token is ignored (null).
        val defaultThinking = (obj["default_thinking_level"] as? ConfigValue.Str)?.value
            ?.takeIf { it.isNotEmpty() }
            ?.let { thinkingLevelFromToken(it) }

        // 0 (or absent / non-positive) means "no limit" (null).
        val contextLimit = (obj["context_limit_tokens"] as? ConfigValue.Int)?.value
            ?.takeIf { it > 0 }

        val g = ModelGroup(
            name = name,
            memberEntryIds = members,
            strategy = strategy,
            fallbackStrategy = fallback,
            defaultThinkingLevel = defaultThinking,
            contextLimitTokens = contextLimit,
        )
        // [fix/da1026-H] Same write semantics as the contextLimitField writer
        // (:230): a positive CLI limit must also refresh the "last selected"
        // memory the UI restores on an OFF→ON toggle — without this, a group
        // created here kept lastContextLimitTokens at the null default, so the
        // first limit-clearing write (CLI 0 or the UI switch) left nothing to
        // restore and the toggle snapped back to the 128K default instead of
        // the value the user set at creation.
        applyContextLimitWrite(g, contextLimit ?: 0)
        repo.addGroup(g)
        return g.id
    }

    override fun remove(id: String) {
        if (group(id) == null) throw ConfigError.UnknownPath("groups.$id")
        repo.removeGroup(id)
    }

    // -- Field factories --

    private fun group(id: String): ModelGroup? =
        repo.config.value.modelGroups.firstOrNull { it.id == id }

    private fun mutate(id: String, apply: (ModelGroup) -> Unit) {
        val g = group(id) ?: throw ConfigError.UnknownPath("groups.$id")
        // [fix/da1023-D / ISSUE-04] Copy-on-mutate. `group(id)` hands back the
        // LIVE object inside `_config.value.modelGroups`, and every field
        // written here is a `var` — so the previous in-place `apply(g)` let a
        // concurrent reader (group detail screen, model picker, the
        // `groupsList` / `groups.update` RPCs) observe a half-applied edit —
        // members cleared but not yet refilled — and a throw after `apply`
        // left memory changed while the disk stayed old. Both sibling
        // collections persist a NEW object instead (ProvidersCollection.mutate,
        // ModelsCollection.mutate), as do the two entries converted by
        // [fix/audit-b18 / T9-L2] (ProviderRepository.updateGroup,
        // ProviderMutationMethods.groupsUpdate); this was the third entry of
        // that family, left behind. The copy/re-materialise core lives in
        // GroupWriteRules.mutatedGroupCopy (pure, JVM-testable) — this is its
        // only production caller, wired by the copy-on-mutate scan gate.
        repo.updateGroup(mutatedGroupCopy(g, apply))
    }

    // [fix/da1023-D] member-entry-id decode moved to GroupWriteRules.
    // parseMemberEntryIds (pure, shared by `add` and `entries` — the
    // top-level function in the same package binds at both call sites).

    // [fix/dv16-a A-06] Single entry-id existence check shared by `add` and
    // the entries writer (the writer's inline loop moved here so the two
    // write faces cannot drift; same error wording). The check lives on the
    // collection (not the mutation RPC) because the `add` payload's only
    // caller is the bridge's collection add/remove route — the backup restore
    // adds groups via repo.addGroup directly with members it has just
    // remapped, so no legal forward-reference path is blocked.
    private fun requireKnownEntryIds(ids: List<String>) {
        val valid = repo.config.value.modelEntries.map { it.id }.toSet()
        for (eid in ids) {
            // [dv20-a1 A-02] The System voice sentinels are legitimate group
            // members even though they are never persisted (see
            // SystemVoiceEntries) — judging "known" from `modelEntries` alone
            // refused every voice group written by the harness. The judgement
            // is the shared predicate, not a second copy of it, so a truly
            // unknown id is still refused fail-closed.
            if (!SystemVoiceEntries.isKnownGroupMemberId(eid, valid)) {
                throw ConfigError.InvalidValue("Unknown model entry uuid: $eid")
            }
        }
    }

    private fun nameField(id: String): ConfigField =
        ClosureField(
            path = "groups.$id.name",
            displayName = "Name",
            description = "User-visible label.",
            valueSchema = ConfigSchema.Str(maxLength = 200),
            risk = ConfigRisk.NORMAL,
            revertable = true,
            reader = {
                val g = group(id) ?: return@ClosureField ConfigValue.Null
                ConfigValue.Str(g.name)
            },
            writer = { v ->
                val s = (v as? ConfigValue.Str)?.value ?: throw ConfigError.TypeMismatch("string")
                mutate(id) { it.name = s }
            },
        )

    private fun strategyField(id: String): ConfigField =
        ClosureField(
            path = "groups.$id.strategy",
            displayName = "Routing strategy",
            description = "fallback (try in order) / loadBalance (distribute).",
            valueSchema = ConfigSchema.StrEnum(listOf("fallback", "loadBalance")),
            risk = ConfigRisk.SENSITIVE,
            revertable = true,
            reader = {
                val g = group(id) ?: return@ClosureField ConfigValue.Null
                ConfigValue.Str(g.strategy.name)
            },
            writer = { v ->
                val s = (v as? ConfigValue.Str)?.value ?: throw ConfigError.TypeMismatch("string")
                val parsed = parseWritableStrategy(s)
                mutate(id) { it.strategy = parsed }
            },
        )

    private fun fallbackStrategyField(id: String): ConfigField =
        ClosureField(
            path = "groups.$id.fallbackStrategy",
            displayName = "Fallback policy",
            description = "default (only on rate limiting / 5xx) / always (also on transient errors).",
            valueSchema = ConfigSchema.StrEnum(listOf("default", "always")),
            risk = ConfigRisk.SENSITIVE,
            revertable = true,
            reader = {
                val g = group(id) ?: return@ClosureField ConfigValue.Null
                ConfigValue.Str(g.fallbackStrategy.name)
            },
            writer = { v ->
                val s = (v as? ConfigValue.Str)?.value ?: throw ConfigError.TypeMismatch("string")
                val parsed = runCatching { FallbackStrategy.valueOf(s) }.getOrNull()
                    ?: throw ConfigError.InvalidValue("Unknown fallback strategy")
                mutate(id) { it.fallbackStrategy = parsed }
            },
        )

    private fun defaultThinkingLevelField(id: String): ConfigField =
        ClosureField(
            path = "groups.$id.defaultThinkingLevel",
            displayName = "Default thinking level",
            // [audit-0909 T6-M2] "auto" was missing: the UI's intensity picker
            // offers AUTO for a group and persists it, the reader returns
            // "auto", but this StrEnum rejected the agent's write. Also note
            // the empty string CLEARS the override (null), it does not mean
            // "off" — corrected the description accordingly.
            description = "Applied to new sessions bound to this group. Empty = clear the group override.",
            valueSchema = ConfigSchema.StrEnum(
                listOf("", "off", "low", "medium", "high", "xhigh", "max", "ultra", "auto")
            ),
            risk = ConfigRisk.NORMAL,
            revertable = true,
            reader = {
                val g = group(id) ?: return@ClosureField ConfigValue.Null
                // Wire token is lowercase to match iOS; null → empty string.
                ConfigValue.Str(g.defaultThinkingLevel?.let { thinkingLevelToToken(it) } ?: "")
            },
            writer = { v ->
                val s = (v as? ConfigValue.Str)?.value ?: throw ConfigError.TypeMismatch("string")
                mutate(id) {
                    it.defaultThinkingLevel = if (s.isEmpty()) null else thinkingLevelFromToken(s)
                }
            },
        )

    private fun contextLimitField(id: String): ConfigField =
        ClosureField(
            path = "groups.$id.contextLimitTokens",
            displayName = "Context limit (tokens)",
            description = "0 = no limit (use model's native context window).",
            valueSchema = ConfigSchema.Int(min = 0, max = 4_000_000),
            risk = ConfigRisk.SENSITIVE,
            revertable = true,
            reader = {
                val g = group(id) ?: return@ClosureField ConfigValue.Null
                ConfigValue.Int(g.contextLimitTokens ?: 0)
            },
            writer = { v ->
                val i = (v as? ConfigValue.Int)?.value ?: throw ConfigError.TypeMismatch("int")
                // [fix/da1023-D] context-limit write semantics (a positive
                // value also refreshes the "last selected" memory the UI
                // restores on an OFF→ON toggle; clearing keeps the memory)
                // live in GroupWriteRules.applyContextLimitWrite.
                mutate(id) { applyContextLimitWrite(it, i) }
            },
        )

    /** iOS uses lowercase tokens (`off`/`low`/…); Android `ThinkingLevel.name`
     *  is uppercase. Round-trip identical strings to keep the CLI contract
     *  cross-platform. */
    private fun thinkingLevelToToken(level: ThinkingLevel): String = when (level) {
        ThinkingLevel.OFF -> "off"
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "medium"
        ThinkingLevel.HIGH -> "high"
        ThinkingLevel.XHIGH -> "xhigh"
        // [T-android-thinking-level-arch] GPT-5.6 higher tiers.
        ThinkingLevel.MAX -> "max"
        ThinkingLevel.ULTRA -> "ultra"
        ThinkingLevel.AUTO -> "auto"
    }

    private fun thinkingLevelFromToken(token: String): ThinkingLevel? = when (token) {
        "off" -> ThinkingLevel.OFF
        "low" -> ThinkingLevel.LOW
        "medium" -> ThinkingLevel.MEDIUM
        "high" -> ThinkingLevel.HIGH
        "xhigh" -> ThinkingLevel.XHIGH
        "max" -> ThinkingLevel.MAX
        "ultra" -> ThinkingLevel.ULTRA
        "auto" -> ThinkingLevel.AUTO
        else -> null
    }

    /**
     * Entries live as a JSON array of model entry UUIDs. Writing
     * replaces the whole list — the same path covers add / remove /
     * reorder in one operation. Use `groups.<id>.entries.append`
     * or `.remove` (handled by the bridge) for single-element ops.
     */
    private fun entriesField(id: String): ConfigField =
        ClosureField(
            path = "groups.$id.entries",
            displayName = "Entries",
            description = "Ordered list of model entry UUIDs.",
            valueSchema = ConfigSchema.Array(ConfigSchema.Str()),
            risk = ConfigRisk.SENSITIVE,
            revertable = true,
            reader = {
                val g = group(id) ?: return@ClosureField ConfigValue.Null
                ConfigValue.Arr(g.memberEntryIds.map { ConfigValue.Str(it) })
            },
            writer = { v ->
                val arr = (v as? ConfigValue.Arr)?.value ?: throw ConfigError.TypeMismatch("array")
                // [fix/da1023-D] strict decode + dedup (see parseMemberEntryIds).
                val ids = parseMemberEntryIds(arr)
                // [fix/dv16-a A-06] The existence check moved to the shared
                // [requireKnownEntryIds] so `add` enforces the same rule.
                requireKnownEntryIds(ids)
                mutate(id) {
                    it.memberEntryIds.clear()
                    it.memberEntryIds.addAll(ids)
                }
            },
        )
}
