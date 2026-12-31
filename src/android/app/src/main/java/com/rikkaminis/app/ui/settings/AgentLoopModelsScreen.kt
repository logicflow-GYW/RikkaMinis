package com.rikkaminis.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.rikkaminis.app.R
import com.rikkaminis.app.data.model.ProviderConfig
import com.rikkaminis.app.data.model.SystemVoiceEntries
import com.rikkaminis.app.data.repository.ProviderRepository
import com.rikkaminis.app.ui.components.MinisMenu
import com.rikkaminis.app.ui.components.MinisOutlinedButton
import com.rikkaminis.app.ui.components.SectionDesign
import com.rikkaminis.app.ui.components.SectionFooter
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.ReorderableLazyListState
import sh.calvin.reorderable.rememberReorderableLazyListState

/**
 * [model-groups-simplify] Standalone Agent Loop Models screen.
 *
 * This used to be an inline section pinned to the bottom of
 * ModelGroupsScreen (T182/T185/T186). It was extracted back into its own
 * screen so the model-group list page stays a compact single list; the
 * entry point is now a one-line row on ModelGroupsScreen that navigates
 * to Routes.AGENT_LOOP_MODELS.
 *
 * Behaviour is otherwise unchanged: the curated agent-loop set is shown as
 * pinned model entries followed by pinned groups, both drag-reorderable,
 * with remove buttons and "Add Models" / "Add Groups" actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentLoopModelsScreen(
    providerRepository: ProviderRepository,
    onBack: () -> Unit,
    onAddModelsTap: () -> Unit = {},
    onAddGroupsTap: () -> Unit = {},
) {
    val config by providerRepository.config.collectAsState()

    // Parent LazyListState shared with rememberReorderableLazyListState so
    // each pinned row (its own LazyColumn item) can carry a
    // Modifier.draggableHandle and reorder live. The reorder callback
    // resolves the dragged row by its key, permutes a local copy, then
    // commits via ProviderRepository.
    val lazyListState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(lazyListState) { from, to ->
        val fromKey = from.key as? String ?: return@rememberReorderableLazyListState
        val toKey = to.key as? String ?: return@rememberReorderableLazyListState
        // Two reorder zones share the same lazyListState — entries
        // (key prefix "agent_entry:") and groups ("agent_group:").
        // Refuse cross-zone drags so a user can't accidentally drop an
        // entry into the groups zone (the data shape would reject it
        // anyway, but a no-op is friendlier than a snap-back).
        when {
            fromKey.startsWith("agent_entry:") && toKey.startsWith("agent_entry:") -> {
                val fromId = fromKey.removePrefix("agent_entry:")
                val toId = toKey.removePrefix("agent_entry:")
                val cur = providerRepository.config.value.agentLoopModelEntryIds.toList()
                val fromIdx = cur.indexOf(fromId)
                val toIdx = cur.indexOf(toId)
                if (fromIdx < 0 || toIdx < 0) return@rememberReorderableLazyListState
                val newOrder = cur.toMutableList().apply { add(toIdx, removeAt(fromIdx)) }
                providerRepository.reorderAgentLoopEntries(newOrder)
            }
            fromKey.startsWith("agent_group:") && toKey.startsWith("agent_group:") -> {
                val fromId = fromKey.removePrefix("agent_group:")
                val toId = toKey.removePrefix("agent_group:")
                val cur = providerRepository.config.value.agentLoopGroupIds.toList()
                val fromIdx = cur.indexOf(fromId)
                val toIdx = cur.indexOf(toId)
                if (fromIdx < 0 || toIdx < 0) return@rememberReorderableLazyListState
                val newOrder = cur.toMutableList().apply { add(toIdx, removeAt(fromIdx)) }
                providerRepository.reorderAgentLoopGroups(newOrder)
            }
        }
    }

    /** Accessibility / two-finger reorder for one pinned entry. */
    fun moveAgentLoopEntryBy(entryId: String, delta: Int): Boolean {
        val cur = providerRepository.config.value.agentLoopModelEntryIds.toList()
        val moved = moveEntryByDelta(cur, entryId, delta) ?: return false
        providerRepository.reorderAgentLoopEntries(moved)
        return true
    }

    /** Accessibility / two-finger reorder for one pinned group. */
    fun moveAgentLoopGroupBy(groupId: String, delta: Int): Boolean {
        val cur = providerRepository.config.value.agentLoopGroupIds.toList()
        val moved = moveEntryByDelta(cur, groupId, delta) ?: return false
        providerRepository.reorderAgentLoopGroups(moved)
        return true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { SettingsTopBarTitle(stringResource(R.string.agent_loop_section_title)) },
            )
        },
    ) { padding ->
        LazyColumn(
            state = lazyListState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item("top_gap") { Spacer(modifier = Modifier.height(SectionDesign.FirstSectionTopGap)) }

            agentLoopModelsSectionItems(
                providerRepository = providerRepository,
                config = config,
                reorderState = reorderState,
                onAddModelsTap = onAddModelsTap,
                onAddGroupsTap = onAddGroupsTap,
                onMoveEntry = ::moveAgentLoopEntryBy,
                onMoveGroup = ::moveAgentLoopGroupBy,
            )
        }
    }
}

/**
 * [model-groups-simplify] Extracted from ModelGroupsScreen into its own
 * standalone screen (Routes.AGENT_LOOP_MODELS).
 * Mirrors iOS `AgentLoopModelsSection` from
 * `src/ios/Views/Providers/AgentLoopModelsView.swift` L1-72. Renders
 * the user's curated agent-loop usable set: pinned groups (rendered
 * first, since picking a group implicitly pins all its members) then
 * pinned individual entries. Each row offers an overflow menu to remove the
 * pin; the section footer hosts two add-sheet trigger buttons.
 *
 * The picker layouts behind those triggers live in
 * `AgentLoopAddSheets.kt` and use `LazyColumn` so a user with a 369-
 * entry OpenRouter instance doesn't freeze Compose the way the pre-
 * T182 `AgentLoopModelsScreen` did when it materialised every entry
 * in a single `Column`.
 */
@OptIn(ExperimentalMaterial3Api::class)
private fun LazyListScope.agentLoopModelsSectionItems(
    providerRepository: ProviderRepository,
    config: com.rikkaminis.app.data.model.ProviderConfig,
    reorderState: ReorderableLazyListState,
    onAddModelsTap: () -> Unit,
    onAddGroupsTap: () -> Unit,
    onMoveEntry: (String, Int) -> Boolean,
    onMoveGroup: (String, Int) -> Boolean,
) {
    // [T-android-agentloop-dup-key-crash] distinctBy id (belt-and-suspenders
    // alongside the data-layer sink dedup). A config that's ALREADY corrupted
    // with a duplicate id (persisted before the sink fix) would otherwise yield
    // two rows sharing the same LazyColumn/Reorderable key and crash on scroll
    // (IllegalArgumentException: Key "..." was already used). Deduping here
    // makes the screen render so the user can even reach a state where the
    // persisted list gets rewritten clean. totalRows / absIndex below derive
    // from these deduped lists, so the row math stays consistent.
    val pinnedGroups = config.agentLoopGroupIds
        .mapNotNull { gid -> config.modelGroups.find { it.id == gid } }
        .distinctBy { it.id }
    val pinnedEntries = config.agentLoopModelEntryIds
        .mapNotNull { eid -> config.modelEntries.find { it.id == eid } }
        .distinctBy { it.id }
    val isEmpty = pinnedGroups.isEmpty() && pinnedEntries.isEmpty()

    // T313 — agent-loop section. Reorder rows MUST stay as top-level
    // LazyColumn items (ReorderableLazyListState only sees direct child
    // items), so the card visual is built per-row via SectionDesign
    // tokens: every row is wrapped with cardRow(isFirst, isLast) which
    // applies horizontal insets, surface fill, and rounded corners only
    // on the first/last row. SectionDivider is emitted as its own item
    // between rows so the inner card reads as one continuous panel.
    if (isEmpty) {
        item("agent_loop_section_empty") {
            Box(modifier = Modifier.cardRow(isFirst = true, isLast = true)) {
                Text(
                    text = stringResource(R.string.agent_loop_section_empty_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                )
            }
        }
    } else {
        val totalRows = pinnedGroups.size + pinnedEntries.size
        itemsIndexed(pinnedGroups, key = { _, g -> "agent_group:${g.id}" }) { index, group ->
            ReorderableItem(
                state = reorderState,
                key = "agent_group:${group.id}",
            ) { isDragging ->
                // [deep-audit-1043 B-06] Resolve through the System single
                // source, or a group of system voice entries reports "0 models".
                val resolvedCount = group.memberEntryIds.count { mid ->
                    SystemVoiceEntries.resolveIn(config.modelEntries, mid) != null
                }
                val subtitle = if (resolvedCount == 1) {
                    stringResource(R.string.agent_loop_models_model_count_singular)
                } else {
                    stringResource(R.string.agent_loop_models_model_count_plural, resolvedCount)
                }
                Column {
                    if (index != 0) SectionDividerInsetCard()
                    Box(
                        modifier = Modifier.cardRow(
                            isFirst = index == 0,
                            isLast = index == totalRows - 1,
                        ),
                    ) {
                        AgentLoopRow(
                            title = group.name,
                            subtitle = subtitle,
                            badge = stringResource(R.string.agent_loop_section_group_badge),
                            onRemove = { providerRepository.removeAgentLoopGroup(group.id) },
                            reorderModifier = with(this@ReorderableItem) {
                                longPressReorder(isDragging)
                            },
                            accessibilityModifier = Modifier.reorderAccessibilityActions(
                                moveUpLabel = stringResource(R.string.thinking_rules_move_up),
                                onMoveUp = if (index > 0) {
                                    { onMoveGroup(group.id, -1) }
                                } else null,
                                moveDownLabel = stringResource(R.string.thinking_rules_move_down),
                                onMoveDown = if (index < pinnedGroups.lastIndex) {
                                    { onMoveGroup(group.id, 1) }
                                } else null,
                            ),
                        )
                    }
                }
            }
        }

        itemsIndexed(pinnedEntries, key = { _, e -> "agent_entry:${e.id}" }) { index, entry ->
            ReorderableItem(
                state = reorderState,
                key = "agent_entry:${entry.id}",
            ) { isDragging ->
                val instance = config.instances
                    .find { it.id == entry.providerInstanceId }
                // [agentloop-member-id] This list is the drag-reorder surface for
                // the agent-loop usable set, so each row has to name the exact
                // model being moved — the same `provider · model id` line the
                // model-group detail page and the chat picker show. Without the
                // id, two entries that share a display name under one provider
                // are indistinguishable while reordering.
                //
                // Same single source as ModelGroupDetailScreen:
                // SystemVoiceEntries.isSystemEntryId + memberSubtitle resolves
                // "a System voice entry's provider is the device", and
                // ModelGroupMemberRowText owns the degrade rules (missing
                // provider / missing id / both). No new decision logic here.
                val instanceLabel = SystemVoiceMemberPresentation.memberSubtitle(
                    instanceLabel = instance?.label,
                    isSystemEntry = SystemVoiceEntries.isSystemEntryId(entry.id),
                    systemLabel = stringResource(R.string.voice_provider_system),
                )
                val secondaryLine = ModelGroupMemberRowText.secondaryLine(
                    providerLabel = instanceLabel,
                    modelId = entry.model.id,
                )
                val absIndex = pinnedGroups.size + index
                Column {
                    if (absIndex != 0) SectionDividerInsetCard()
                    Box(
                        modifier = Modifier.cardRow(
                            isFirst = absIndex == 0,
                            isLast = absIndex == totalRows - 1,
                        ),
                    ) {
                        AgentLoopRow(
                            title = entry.model.displayName,
                            subtitle = secondaryLine,
                            badge = null,
                            onRemove = { providerRepository.removeAgentLoopEntry(entry.id) },
                            reorderModifier = with(this@ReorderableItem) {
                                longPressReorder(isDragging)
                            },
                            accessibilityModifier = Modifier.reorderAccessibilityActions(
                                moveUpLabel = stringResource(R.string.thinking_rules_move_up),
                                onMoveUp = if (absIndex > pinnedGroups.size) {
                                    { onMoveEntry(entry.id, -1) }
                                } else null,
                                moveDownLabel = stringResource(R.string.thinking_rules_move_down),
                                onMoveDown = if (index < pinnedEntries.lastIndex) {
                                    { onMoveEntry(entry.id, 1) }
                                } else null,
                            ),
                        )
                    }
                }
            }
        }
    }

    item("agent_loop_section_add_buttons") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MinisOutlinedButton(
                onClick = onAddModelsTap,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(stringResource(R.string.agent_loop_section_add_models))
            }
            MinisOutlinedButton(
                onClick = onAddGroupsTap,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(stringResource(R.string.agent_loop_section_add_groups))
            }
        }
    }

    item("agent_loop_section_footer") {
        SectionFooter(text = stringResource(R.string.agent_loop_section_footer))
    }

    item("bottom_gap") { Spacer(modifier = Modifier.height(SectionDesign.SectionTopGap)) }
}

/** Single row inside the agent-loop section. Whole-row long press
 *  reorders; the menu unpins. Both modifiers are threaded from the parent
 *  because the reorder scope is bound to the ReorderableItem. */
@Composable
private fun AgentLoopRow(
    title: String,
    subtitle: String?,
    badge: String?,
    onRemove: () -> Unit,
    reorderModifier: Modifier = Modifier,
    accessibilityModifier: Modifier = Modifier,
) {
    var showMenu by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(reorderModifier)
            .then(accessibilityModifier)
            .padding(horizontal = SectionDesign.RowHorizontalPadding, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Medium,
                )
                if (badge != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    BadgeLabel(badge, MaterialTheme.colorScheme.primary)
                }
            }
            if (!subtitle.isNullOrEmpty()) {
                // [agentloop-member-id] The secondary line now carries
                // `provider · model id`, and provider ids are long
                // (`custom_model_tokenpony_deepseek_v4_1_flash`). One line with
                // an ellipsis keeps every row the same height — the row is a
                // drag target, so a two-line wrap would make the list jump
                // around while reordering. Same treatment as
                // ModelGroupDetailScreen's member row.
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        Box {
            IconButton(
                onClick = { showMenu = true },
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = stringResource(R.string.settings_action_more_options),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            MinisMenu(
                expanded = showMenu,
                onDismissRequest = { showMenu = false },
            ) {
                DropdownMenuItem(
                    text = {
                        Text(stringResource(R.string.agent_loop_section_remove), color = MaterialTheme.colorScheme.error)
                    },
                    onClick = {
                        showMenu = false
                        onRemove()
                    },
                )
            }
        }
    }
}
