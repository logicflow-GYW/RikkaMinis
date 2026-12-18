from pathlib import Path
p = Path('/var/minis/shared/work/tool-fold-1218/repo/probe/tool_fold_1218_wiring.py')
root = p.parents[1]
def read(rel): return (root / rel).read_text()
checks = {
    'display_enum': 'enum class ProcessDisplay' in read('src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ProcessDisplay.kt'),
    'migration_contains': 'prefs.contains(KEY_TOOL_FOLD_ENABLED)' in read('src/android/app/src/main/java/com/rikkaminis/app/ui/settings/AppearanceScreen.kt'),
    'planner_live_tail': 'const val LIVE_TAIL_COUNT = 3' in read('src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ToolFoldPlanner.kt'),
    'panel_wiring': 'val compactProcess = processDisplay == ProcessDisplay.PANEL' in read('src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatAssistantMessageUI.kt'),
    'folded_wiring': 'ToolFoldPlanner.liveFoldedRuns(message.toolBlocks)' in read('src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatAssistantMessageUI.kt'),
    'expanded_wiring': 'processDisplay == com.rikkaminis.app.ui.chat.ProcessDisplay.EXPANDED' in read('src/android/app/src/main/java/com/rikkaminis/app/ui/settings/AppearanceScreen.kt'),
    'config_enum': 'ConfigSchema.StrEnum(listOf("panel", "folded", "expanded"))' in read('src/android/app/src/main/java/com/rikkaminis/app/config/ConfigBuiltins.kt'),
    'new_key_write': 'putString(KEY_TOOL_PROCESS_DISPLAY' in read('src/android/app/src/main/java/com/rikkaminis/app/ui/settings/AppearanceScreen.kt'),
}
for name, ok in checks.items():
    print(f'{name}: {"PASS" if ok else "FAIL"}')
raise SystemExit(0 if all(checks.values()) else 1)
