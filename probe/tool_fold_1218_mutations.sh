#!/bin/sh
# L2 变异负控：在本地 JVM 层对 ToolFoldPlanner / resolveProcessDisplay 做
# 精确变异，确认夹具精确翻红后还原（源码不被改动）。
# 用法: sh probe/tool_fold_1218_mutations.sh
set -e
ROOT=/var/minis/shared/work/tool-fold-1218/repo
WORK=/var/minis/shared/work/tool-fold-1218/mut
LIBS=/var/minis/shared/work/jvm-libs
CP="$LIBS/junit-4.13.2.jar:$LIBS/hamcrest-core-1.3.jar:$LIBS/json-20231013.jar"
TESTS="com.rikkaminis.app.ui.chat.ProcessDisplayTest com.rikkaminis.app.ui.chat.ToolFoldPlannerTest com.rikkaminis.app.ui.chat.ToolFoldLiveTest"

compile_and_run() {
  dir="$1"
  kotlinc /var/minis/shared/work/tool-fold-1218/jvm/StubModels.kt \
    "$dir/ToolFoldPlanner.kt" "$dir/ProcessDisplay.kt" \
    "$ROOT/src/android/app/src/test/java/com/rikkaminis/app/ui/chat/ProcessDisplayTest.kt" \
    "$ROOT/src/android/app/src/test/java/com/rikkaminis/app/ui/chat/ToolFoldPlannerTest.kt" \
    "$ROOT/src/android/app/src/test/java/com/rikkaminis/app/ui/chat/ToolFoldLiveTest.kt" \
    -cp "$CP" -d "$dir/classes" >"$dir/compile.txt" 2>&1
  java -cp "$dir/classes:$CP:$LIBS/kotlin-stdlib-2.1.0.jar" \
    org.junit.runner.JUnitCore $TESTS >"$dir/out.txt" 2>&1
}

run_arm() {
  name="$1"; old="$2"; new="$3"
  rm -rf "$WORK/$name"; mkdir -p "$WORK/$name"
  cp "$ROOT/src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ToolFoldPlanner.kt" "$WORK/$name/ToolFoldPlanner.kt"
  cp "$ROOT/src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ProcessDisplay.kt" "$WORK/$name/ProcessDisplay.kt"
  python3 - "$WORK/$name" "$old" "$new" <<'PY'
import sys, pathlib
work = pathlib.Path(sys.argv[1]); old, new = sys.argv[2], sys.argv[3]
for name in ("ToolFoldPlanner.kt", "ProcessDisplay.kt"):
    p = work / name
    s = p.read_text()
    if old in s:
        p.write_text(s.replace(old, new, 1))
        sys.exit(0)
sys.exit(3)
PY
  if compile_and_run "$WORK/$name"; then
    echo "$name: UNEXPECTED GREEN (mutation not detected)"
    exit 1
  fi
  echo "$name: RED as expected"
}

echo "== baseline (must be green) =="
rm -rf "$WORK/base"; mkdir -p "$WORK/base"
cp "$ROOT/src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ToolFoldPlanner.kt" "$WORK/base/ToolFoldPlanner.kt"
cp "$ROOT/src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ProcessDisplay.kt" "$WORK/base/ProcessDisplay.kt"
compile_and_run "$WORK/base" || { echo "BASELINE NOT GREEN"; tail -20 "$WORK/base/out.txt"; exit 1; }
tail -3 "$WORK/base/out.txt"

echo "== mutation arms =="
run_arm "min_tool_count_1" "const val MINIMUM_TOOL_COUNT = 2" "const val MINIMUM_TOOL_COUNT = 1"
run_arm "live_tail_0" "const val LIVE_TAIL_COUNT = 3" "const val LIVE_TAIL_COUNT = 0"
run_arm "cancel_not_terminal" "is Input.Tool -> block.outcome == ToolOutcome.CANCELLED" "is Input.Tool -> false"
run_arm "live_uses_settled_plan" \
  "foldedRuns(blocks, planLive(liveInputs(blocks), enabled = true))" \
  "foldedRuns(blocks, plan(inputs(blocks), enabled = true, turnEnded = true))"
run_arm "migration_getboolean_default" \
  "    legacyPresent && legacyValue -> ProcessDisplay.PANEL
    legacyPresent -> ProcessDisplay.EXPANDED
    else -> ProcessDisplay.FOLDED" \
  "    legacyValue -> ProcessDisplay.PANEL
    else -> ProcessDisplay.EXPANDED"
run_arm "dedupe_as_failed" "ToolBlockStatus.DEDUPLICATED -> Input.Tool(ToolOutcome.SUCCEEDED)" "ToolBlockStatus.DEDUPLICATED -> Input.Tool(ToolOutcome.FAILED)"
run_arm "subagent_not_barrier" '"spawn_agent", "subagent_task", "delegate_task", "user_ask", "ask_user",' '"nothing",'
echo "ALL MUTATION ARMS RED AS EXPECTED"
