#!/usr/bin/env bash
# After :app:testReleaseUnitTest, run from the repo root. Pass a saved
# release runtime classes.jar to measure an older revision with the same harness.
set -euo pipefail

app=${1:-src/android/app/build/intermediates/runtime_app_classes_jar/release/bundleReleaseClassesToRuntimeJar/classes.jar}
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
if [[ ! -f "$app" || ! -d "$cache" ]]; then
    echo "Build :app:testReleaseUnitTest first and check GRADLE_USER_HOME." >&2
    exit 1
fi
app="$(realpath "$app")"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
deps=(
    "$cache"/org.jetbrains.kotlin/kotlin-stdlib/2.1.0/*/kotlin-stdlib-2.1.0.jar
    "$cache"/org.json/json/20231013/*/json-20231013.jar
    "$cache"/org.jetbrains.kotlinx/kotlinx-serialization-{core,json}-jvm/1.7.3/*/*.jar
)
classpath="$app"
for jar in "${deps[@]}"; do
    [[ -f "$jar" ]] || { echo "Missing dependency: $jar" >&2; exit 1; }
    classpath="$classpath:$jar"
done

# Kotlin 2.1 and JDK 17, as used by the Android module.
compileClasspath="$classpath"
# ChatMessage's optional attachment fields reference Uri. Keep the SDK stubs
# off the runtime classpath so the benchmark uses the real JVM JSON library.
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -f "$sdk/platforms/android-36/android.jar" ]]; then
    compileClasspath="$compileClasspath:$sdk/platforms/android-36/android.jar"
fi
kotlinc -jvm-target 17 -classpath "$compileClasspath" -Xfriend-paths="$app" \
    scripts/diag/ChatRestoreBenchmark.kt -no-stdlib -no-reflect -d "$tmp/benchmark.jar"
java -XX:ActiveProcessorCount=2 -Xmx512m -cp "$tmp/benchmark.jar:$classpath" \
    com.rikkaminis.app.ui.chat.ChatRestoreBenchmarkKt
