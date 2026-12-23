from pathlib import Path
root = Path(__file__).resolve().parents[1]
def read(rel): return (root / rel).read_text()
display = read('src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ProcessDisplay.kt')
settings = read('src/android/app/src/main/java/com/rikkaminis/app/ui/settings/AppearanceScreen.kt')
ui = read('src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatAssistantMessageUI.kt')
config = read('src/android/app/src/main/java/com/rikkaminis/app/config/ConfigBuiltins.kt')
screen = read('src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatScreen.kt')
checks = {
    'display_enum': 'enum class ProcessDisplay' in display and 'PANEL' not in display,
    'panel_migration_default': 'if (stored == "panel") return ProcessDisplay.FOLDED' in display,
    'legacy_key_remains_read_only': 'prefs.contains(KEY_TOOL_FOLD_ENABLED)' in settings,
    'planner_live_tail': 'const val LIVE_TAIL_COUNT = 3' in read('src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ToolFoldPlanner.kt'),
    'folded_wiring': 'ToolFoldPlanner.liveFoldedRuns(message.toolBlocks)' in ui,
    'expanded_wiring': 'ProcessDisplay.EXPANDED' in settings,
    'config_enum': 'ConfigSchema.StrEnum(listOf("folded", "expanded"))' in config,
    'drawer_code_removed': all(x not in screen for x in ('processMessageId', 'processSwipe', 'ChatProcessSheet', 'panelMode')),
    'new_key_write': 'putString(KEY_TOOL_PROCESS_DISPLAY' in settings,
}
for name, ok in checks.items():
    print(f'{name}: {"PASS" if ok else "FAIL"}')
raise SystemExit(0 if all(checks.values()) else 1)
