package com.rikkaminis.app.ui.components

/** UI-only identity shared by the compaction and maintenance single-choice pickers. */
data class SettingsModelChoice(
    val entryId: String,
    val displayName: String,
    val providerLabel: String,
    val modelId: String,
) {
    // A display name and provider can both collide (e.g. two gateway channels).
    // Keep the complete API model id visible and searchable; never dedupe by name.
    val sourceLabel: String get() = listOf(providerLabel.trim(), modelId)
        .filter { it.isNotBlank() }.joinToString(" · ")

    val identityLabel: String get() = "$displayName\n$sourceLabel"

    fun matches(query: String): Boolean = query.trim().let { q ->
        q.isBlank() || displayName.contains(q, ignoreCase = true) ||
            providerLabel.contains(q, ignoreCase = true) || modelId.contains(q, ignoreCase = true)
    }
}

/** Unknown entries keep their selection, but do not put provider UUIDs on screen. */
fun settingsModelIdentity(
    entryId: String?,
    choices: List<SettingsModelChoice>,
    notSelected: String,
    unavailable: String,
): String = when {
    entryId == null -> unavailable
    entryId.isBlank() -> notSelected
    else -> choices.firstOrNull { it.entryId == entryId }?.identityLabel
        ?: entryId.substringAfter('/', "").takeIf { it.isNotBlank() }
            ?.let { "$unavailable · $it" }
        ?: unavailable
}
