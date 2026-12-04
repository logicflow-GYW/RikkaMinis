#!/usr/bin/env python3
"""Settings consistency source wiring. Does not execute Compose or alter user data."""
from pathlib import Path
import argparse
import re
import sys


def run(root):
    sys.path.insert(0, str(root / 'scripts/scan'))
    from _kotlin_lexer import mask_code
    ui = root / 'src/android/app/src/main/java/com/rikkaminis/app/ui'
    errors = []
    count = 0

    def check(label, value):
        nonlocal count
        count += 1
        if not value:
            errors.append(label)

    def code(rel):
        p = ui / rel
        if not p.is_file():
            raise ValueError(f'missing source: {rel}')
        return mask_code(p.read_text())

    def balanced(s, pos, left='(', right=')'):
        depth = 0
        for i in range(pos, len(s)):
            if s[i] == left:
                depth += 1
            elif s[i] == right:
                depth -= 1
                if not depth:
                    return i + 1
        raise ValueError('unbalanced source')

    def function(rel, name):
        s = code(rel)
        m = re.search(r'fun\s+(?:Modifier\.)?' + re.escape(name) + r'\s*\(', s)
        if m is None:
            raise ValueError(f'missing function: {name}')
        end = balanced(s, s.index('(', m.start()))
        body = s.index('{', end)
        return s[m.start():balanced(s, body, '{', '}')]

    def row(rel, anchor):
        s = code(rel)
        pos = s.index(anchor)
        start = s.rindex('SettingsRow(', 0, pos)
        return s[start:balanced(s, s.index('(', start))]

    base = code('settings/SettingsComponents.kt')
    check('row-default', 'showChevron: Boolean = false' in base)
    check('value-null-default', 'showChevron = showChevron ?: false' in base)
    check('shared-click', 'Modifier.clickable(onClick = onClick)' in base)
    for rel, anchor in [
        ('AppearanceScreen.kt', 'onClick = onChatMenuClick'),
        ('ProviderDetailScreen.kt', 'onClick = onConnectionClick'),
        ('ProviderDetailScreen.kt', 'title = entry.model.displayName'),
        ('OffloadPermissionScreen.kt', 'onClick = onStatusRowClick'),
    ]:
        check('override-' + anchor, 'showChevron = false' in row('settings/' + rel, anchor))
    model = function('settings/ProviderDetailScreen.kt', 'ProviderModelRow')
    check('provider-gestures', all(t in model for t in ['.combinedClickable(', 'onClick = onClick', 'onLongClick = onLongClick', 'onClick = null']))
    for rel, name, click in [
        ('settings/SettingsScreen.kt', 'SettingsItem', '.clickable(onClick = onClick)'),
        ('settings/ModelGroupsScreen.kt', 'AgentLoopEntryRow', '.clickable(onClick = onClick)'),
        ('settings/StorageManagementScreen.kt', 'StorageOverviewRow', 'Modifier.clickable(onClick = onClick)'),
        ('sandbox/MirrorSettingsScreen.kt', 'MirrorCategoryRow', '.clickable(onClick = onClick)'),
        ('settings/SkillRowItem.kt', 'SkillRowItem', 'Modifier.clickable(onClick = onClick)'),
    ]:
        f = function(rel, name)
        check(name + '-arrow-free-click', 'KeyboardArrowRight' not in f and click in f)
    skill = code('settings/SkillsManagementScreen.kt')
    check('skill-files', 'KeyboardArrowRight' not in skill and 'onFileClick(skill.id, relativePath)' in skill)
    rootfs = code('sandbox/RootfsManagementScreen.kt')
    check('rootfs-browser', 'KeyboardArrowRight' not in rootfs and 'clickableListItem(onClick = onBrowseFiles)' in rootfs)
    pair = function('settings/SettingsComponents.kt', 'SettingsExpansionIndicator')
    check('expansion-pair', 'if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore' in pair)
    state = function('settings/SettingsComponents.kt', 'settingsExpansionState')
    check('expansion-state', 'stateDescription = description' in state and 'if (expanded) R.string.settings_state_expanded else R.string.settings_state_collapsed' in state)
    check('modifier-on-clickable-row', 'modifier = modifier' in function('settings/SettingsComponents.kt', 'SettingsRow'))
    for name in ['autoBackupsExpanded', 'snapshotsExpanded']:
        r = row('settings/BackupSettingsScreen.kt', f'onClick = {{ {name} = !{name} }}')
        check(name, f'settingsExpansionState({name})' in r and f'SettingsExpansionIndicator(expanded = {name})' in r)
    usage = function('settings/UsageStatsScreen.kt', 'ExpandableModelRow')
    check('usage-expansion', all(t in usage for t in ['.settingsExpansionState(expanded)', '.clickable { expanded = !expanded }', 'SettingsExpansionIndicator(expanded = expanded)', 'AnimatedVisibility(visible = expanded)']))
    for rel, name, action in [
        ('AgentLoopModelsScreen.kt', 'AgentLoopRow', 'onRemove()'),
        ('EnvironmentVariablesScreen.kt', 'EnvVarListRow', 'onDelete()'),
        ('ThinkingRulesSection.kt', 'ThinkingRuleRow', 'onDelete()'),
    ]:
        f = function('settings/' + rel, name)
        check(name + '-menu', all(t in f for t in ['Icons.Default.MoreVert', 'MinisMenu(', 'onClick = { showMenu = true }', 'onDismissRequest = { showMenu = false }']))
        check(name + '-ordered-action', bool(re.search(r'onClick\s*=\s*\{\s*showMenu = false\s*' + re.escape(action), f)))
    loop = function('settings/AgentLoopModelsScreen.kt', 'AgentLoopRow')
    check('loop-no-direct-remove', 'Icons.Default.Close' not in loop and 'onClick = onRemove' not in loop)
    check('loop-drag-a11y', '.then(reorderModifier)' in loop and '.then(accessibilityModifier)' in loop)
    check('built-in-delete-guard', 'if (!locked && onDelete != null)' in function('settings/ThinkingRulesSection.kt', 'ThinkingRuleRow'))
    env = function('settings/EnvironmentVariablesScreen.kt', 'EnvVarListRow')
    check('env-reveal-copy', 'IconButton(onClick = onToggleVisible)' in env and 'IconButton(onClick = onCopy)' in env)
    check('env-confirmation', 'onDismissRequest = { deleteEntryId = null }' in code('settings/EnvironmentVariablesScreen.kt'))
    group = code('settings/ModelGroupDetailScreen.kt')
    stale = group.split('if (entry == null) {', 1)[1].split('} else {', 1)[0]
    check('stale-member-menu', 'MinisMenu(' in stale and 'Icons.Default.Delete' not in stale and 'memberIds = newIds' in stale)
    check('direction-controls', 'Icons.AutoMirrored.Filled.ArrowBack' in code('browser/BrowserSheet.kt') and 'Icons.AutoMirrored.Filled.KeyboardArrowRight' in code('sandbox/FileBrowserScreen.kt') and 'Icons.AutoMirrored.Filled.ArrowForward' in code('settings/ConfigConfirmDialog.kt'))
    for error in errors:
        print('FAIL:', error)
    print(f'SETTINGS_CONSISTENCY_WIRING: {count-len(errors)}/{count} PASS; {len(errors)} FAIL')
    return 1 if errors else 0


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', nargs='?', type=Path, default=Path(__file__).resolve().parents[1])
    args = parser.parse_args()
    try:
        sys.exit(run(args.root.resolve()))
    except (ValueError, OSError, IndexError) as exc:
        print('SETTINGS_CONSISTENCY_WIRING: ERROR', exc)
        sys.exit(1)
