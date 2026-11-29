import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// Build-time customization values that must NOT ship in the public
// open-source mirror. `provider-customization.properties` is tracked in the PRIVATE
// MinisApp repo (with real values) and listed under `private:` in
// PUBLISH_MANIFEST.yml so it is never synced; the public repo ships only
// `provider-customization.properties.example` (empty values). A build without a
// configured value compiles fine but fails at runtime the first time the
// value is required (see ClaudeOAuthManager). See docs/PUBLISH_POLICY.md.
val appCustomization = Properties().apply {
    val f = rootProject.file("app/provider-customization.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun customizationValue(key: String): String =
    (appCustomization.getProperty(key) ?: "").replace("\"", "\\\"")

// CI-injected build version (see .github/workflows/build-apk.yml):
//   MINIS_VERSION_CODE       — monotonically increasing int (base + run number),
//                              so every published build is upgrade-installable
//                              and distinguishable by versionCode.
//   MINIS_VERSION_NAME_SUFFIX — per-build build metadata, e.g. "+42", so
//                                sideloaders can tell builds apart from the
//                                version shown in the app's About page without
//                                turning 1.0.0 into a prerelease version
//                                (semver ignores build metadata for precedence)
// Local builds fall back to the base values (22 / "1.0.0").
val ciVersionCode: Int? = System.getenv("MINIS_VERSION_CODE")?.toIntOrNull()
val ciVersionSuffix: String? = System.getenv("MINIS_VERSION_NAME_SUFFIX")

// [dual-appid] Co-existence switch (experiment-first via the alt account).
// The big/main account ships applicationId "com.rikkaminis.app" (stable).
// The alt account can build an install-co-existing variant by setting
//   MINIS_APP_ID_OVERRIDE=com.rikkaminis.app.lab   (e.g. in CI or local env)
// which re-points applicationId (the install identity that guarantees two
// builds do NOT overwrite each other on the same device), the derived
// sub-process names (<appId>:modelservice etc.) and the Shizuku provider
// (<appId>.shizuku), and overrides the default app_name so the two installs
// are distinguishable on the launcher. When unset, behavior is byte-for-byte
// identical to the stable build (namespace stays com.rikkaminis.app).
val minisAppIdOverride: String? = System.getenv("MINIS_APP_ID_OVERRIDE")?.takeIf { it.isNotBlank() }
val minisFinalAppId: String = minisAppIdOverride ?: "com.rikkaminis.app"
val minisAppLabel: String =
    if (minisAppIdOverride != null) "RikkaMinis (Lab)" else "RikkaMinis"

android {
    namespace = "com.rikkaminis.app"
    // compileSdk 36 (Android 16) — retained for the current framework version
    // even though the Live Updates / "dynamic island" feature was removed
    // (2026-08-17). targetSdk stays 35 to avoid pulling in Android 16
    // behavior changes.
    compileSdk = 36

    defaultConfig {
        applicationId = minisFinalAppId
        minSdk = 26
        targetSdk = 35
        versionCode = ciVersionCode ?: 22
        versionName =
            if (ciVersionSuffix.isNullOrBlank()) "1.0.0" else "1.0.0$ciVersionSuffix"

        // [dual-appid] Override the default-res app_name so the lab build shows
        // "RikkaMinis (Lab)" alongside the stable "RikkaMinis" on the launcher.
        // Locale-specific values (values-zh etc.) still read "RikkaMinis"; the
        // applicationId is what truly guarantees co-existence.
        resValue("string", "app_name", minisAppLabel)

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // System prompt prefix required by Anthropic for Claude Code OAuth
        // credentials. Empty in the public mirror (see provider-customization.properties).
        buildConfigField(
            "String",
            "ANTHROPIC_OAUTH_IDENTIFIER_PROMPT",
            "\"${customizationValue("ANTHROPIC_OAUTH_IDENTIFIER_PROMPT")}\""
        )

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // NOTE: externalNativeBuild (CMake) is intentionally DISABLED in this fork.
    //
    // The sandbox engine (libproot.so) is built FROM SOURCE in CI via
    // deps/build_proot.sh (deps/proot submodule + vendored deps/talloc), which
    // carries upstream's Android 10+ W^X bypass patches. Building it through
    // AGP's CMake block instead would produce a binary that fails at runtime
    // with execve("/bin/sh"): Permission denied — so the supported source path
    // is build_proot.sh, not CMake. It regenerates jniLibs/arm64-v8a/libproot.so
    // (and its loaders) on every CI run — that is the only copy shipped; the
    // former assets/proot-aarch64 duplicate was retired on 2026-11-29.
    //
    // Leaving the CMake block enabled would also make AGP compile pty_bridge.c,
    // crash_handler.cpp and jieba_jni.cpp and then OVERWRITE the vendored
    // libpty_bridge.so / libminis_crash_handler.so / libjieba_jni.so with
    // locally built copies — silently defeating the point of vendoring them.
    //
    // [pkg-rename] As of the com.openminis.app -> com.rikkaminis.app rename,
    // crash_handler and jieba are REBUILT FROM SOURCE in CI
    // (deps/build_crash_handler.sh, deps/build_jieba.sh) because their JNI
    // symbol names embed the package: the vendored binaries still exported
    // Java_com_openminis_app_* and would throw UnsatisfiedLinkError. Only
    // pty_bridge remains purely vendored (it is dead code — no Kotlin caller).
    //
    // Consequence: edits under src/main/cpp/ are NOT compiled by this build.
    // To change native code, restore this block (and install the NDK in CI),
    // or rebuild the .so files with the deps/build_*.sh scripts and re-commit.

    // [signing-rotate 2026-10-27] Release builds are signed with a dedicated,
    // private release keystore whose material lives ONLY in GitHub Actions
    // secrets (RELEASE_KEYSTORE_B64 / RELEASE_STORE_PASSWORD /
    // RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD) — never in this public repo.
    // CI restores it to $RUNNER_TEMP and exports MINIS_RELEASE_* below.
    //
    // The previous setup pointed the `debug` signingConfig at the AOSP debug
    // identity (public, well-known constants) for RELEASE builds: anyone could
    // forge an "upgrade" APK with the same certificate. See backlog §43-11.
    //
    // Local builds without these env vars keep AGP's default debug signing and
    // a release build falls back to the debug config so `assembleRelease` still
    // works offline. CI hard-fails earlier when the secrets are missing, so a
    // published APK can never silently fall back to the debug identity.
    val releaseKeystorePath = System.getenv("MINIS_RELEASE_KEYSTORE_PATH")
    val releaseStorePassword = System.getenv("MINIS_RELEASE_STORE_PASSWORD")
    val releaseKeyAlias = System.getenv("MINIS_RELEASE_KEY_ALIAS")
    val releaseKeyPassword = System.getenv("MINIS_RELEASE_KEY_PASSWORD")
    val hasReleaseSigning = !releaseKeystorePath.isNullOrBlank() &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank()

    // CI signing escape hatch for the legacy debug keystore: still honoured
    // when MINIS_KEYSTORE_PATH is set, so an older workflow keeps working.
    //
    // Without this, AGP looks for $HOME/.android/debug.keystore — but
    // actions/checkout temporarily overrides HOME on the runner, so the
    // keystore restored from a secret would not be found and AGP would
    // silently generate a fresh throwaway key. The published APK then fails
    // to install over a previous one with INSTALL_FAILED_UPDATE_INCOMPATIBLE.
    signingConfigs {
        getByName("debug") {
            val keystoreFromEnv = System.getenv("MINIS_KEYSTORE_PATH")
            if (!keystoreFromEnv.isNullOrBlank()) {
                storeFile = file(keystoreFromEnv)
                storePassword = System.getenv("MINIS_DEBUG_STORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("MINIS_DEBUG_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword = System.getenv("MINIS_DEBUG_KEY_PASSWORD") ?: "android"
            }
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            // [apk-size 2026-11-29] Resource shrinking was never enabled: the
            // release build only had code shrinking, so every resource reachable
            // from *any* remaining code (including library code) stayed in the
            // APK. Measured over 2026-08-31..11-29 the package grew 1,404,571 B,
            // of which 345,437 B was Android resources (99% of that in
            // resources.arsc: the global string pool plus per-language string
            // index tables, incl. dependency locales the app never ships
            // translations for). isShrinkResources needs isMinifyEnabled, which
            // is already true, so this is the only build-config change.
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseSigning) {
                // CI (and any build with the release env vars) uses the private
                // release identity.
                signingConfigs.getByName("release")
            } else {
                // Local fallback only: no keystore available. CI fails earlier
                // (Restore release signing keystore) when secrets are missing,
                // so a *published* APK can never be signed with this identity.
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        // [apk-size 2026-11-29] "proot-aarch64" used to be listed here to keep a
        // second, byte-identical copy of libproot.so stored uncompressed in
        // assets/ (~322 KB of dead weight — the runtime only executes
        // nativeLibraryDir/libproot.so). The asset is retired; leaving the name
        // here would keep the next stray copy uncompressed.
        noCompress += listOf("tar.gz")
    }

    packaging {
        jniLibs {
            // The committed .so files come from the official release and are
            // already stripped/aligned. AGP would otherwise run the NDK's
            // strip tool over them (the CI image ships an NDK even though we
            // no longer build native code), which fails or mangles them.
            keepDebugSymbols += "**/*.so"
            // Must stay TRUE so libs are extracted to nativeLibraryDir at
            // install time: RootfsManager executes libproot.so as a BINARY
            // from that directory, which is the whole W^X bypass mechanism.
            // (false would page-align them inside the APK and load them
            // directly, leaving no executable file on disk.) Matches
            // extractNativeLibs="true" in AndroidManifest.xml.
            useLegacyPackaging = true
        }
        // Termux terminal-view brings its own libtermux.so;
        // pickFirst avoids conflict with any other native lib.
        jniLibs.pickFirsts += "lib/*/libtermux.so"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.testLogging {
                events("failed", "passed", "skipped")
                showExceptions = true
                showStackTraces = true
                showStandardStreams = true
                showCauses = true
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }

    lint {
        // ── History (read this before touching the lines below) ──────────────
        // The comment that used to live here claimed:
        //   "checkReleaseBuilds=false skips lintVitalAnalyzeRelease entirely;
        //    debug-build lint coverage is unaffected."
        // That claim was FALSE and had never been tested. Measured 2026-11-13
        // (three CI probe rounds, runs 43406670614 / 43408220558 / 43409353597):
        //   * plain `:app:lintDebug` crashes exactly like lintVital did — all
        //     three analyze tasks (Debug / DebugUnitTest / DebugAndroidTest)
        //     abort with IncompatibleClassChangeError.
        //   * `disable += "NonNullableMutableLiveData"` never helped: the crash
        //     trace shows that detector still executing, so it is not the cause.
        //   * the real cause is a VERSION MISMATCH: compose-runtime-lint 1.9.x
        //     emits detectors that call the Kotlin K2 Analysis API
        //     (KaPropertyGetterSymbol), which AGP 8.7.3's bundled lint 31.7.3
        //     does not implement. A classpath audit proved only ONE artifact
        //     carries that class, so it is not duplicate-class pollution.
        //   * override with an AGP-STYLE version runs clean: `8.9.0` => lint
        //     31.9.0. (The property adds 23 to the major; passing `31.9.0`
        //     resolves lint-gradle:54.9.0 and fails to resolve at all.)
        //
        // Release path is still unlinted on purpose: checkReleaseBuilds stays
        // false until lintVital is verified on this tree, so a release build
        // cannot be broken by an analyzer crash. Debug lint is the channel
        // that now actually runs (see .github/workflows/build-apk.yml).
        checkReleaseBuilds = false
        // NonNullableMutableLiveData no longer exists in lint 31.9.0 (the
        // version this project now runs): keeping the disable entry made lint
        // emit `UnknownIssueId` for it. Removed rather than kept "just in
        // case" — an id that no longer exists cannot crash anything.

        // Baseline: the tree had 522 issues when lint was first run
        // (15 Error / 415 Warning / 92 Information). Gating on all of them
        // would be a permanently red check that nobody reads, so: record them
        // once, then fail ONLY on new findings.
        baseline = file("lint-baseline.xml")
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = false

        // Style-only families with zero correctness value on this codebase.
        // 183 UseKtx + 92 AutoboxingStateCreation + 51 PluralsCandidate were
        // the three biggest warning buckets; rewriting `apply{}` into `use{}`
        // or moving Int state into mutableIntStateOf() changes nothing a user
        // can observe. Correctness / security / performance / i18n stay on.
        disable += listOf(
            "UseKtx",
            "AutoboxingStateCreation",
            "PluralsCandidate",
            // Purely cosmetic typography preferences (dashes / fractions /
            // ellipsis glyphs) — 21 + 7 + 2 hits, all in UI copy.
            "TypographyDashes",
            "TypographyFractions",
            "TypographyEllipsis",
        )
    }
}

// [T-bash-on-demand] Keep the shared bashism rule table / test vectors as a
// SINGLE source of truth (src/shared/bashism) — copy into assets at build
// time instead of committing duplicate JSON. iOS references the same files as
// bundle resources. Runs before every asset merge so debug/release stay fresh.
val copyBashismRules by tasks.registering(Copy::class) {
    from(rootProject.file("../shared/bashism")) {
        include("bashism_rules.json", "bashism_test_vectors.json")
    }
    into(layout.projectDirectory.dir("src/main/assets/bashism"))
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }
    .configureEach { dependsOn(copyBashismRules) }
tasks.named("preBuild") { dependsOn(copyBashismRules) }

// [T-android-debugserver-skill] Stage the debug-server skill + an Android
// reference client into the DEBUG-ONLY asset source set, so the debug server
// can serve them over GET /skill (mirrors the iOS "Generate Debug Skill" build
// phase). Single source of truth stays .claude/skills/debug-server/.
//
// Wired to DEBUG asset merges only: src/debug/assets never reaches a release
// APK, so the tooling docs can't ship to users. `assets` is also declared as an
// output so Gradle re-runs this when the skill changes but skips it otherwise.
val stageDebugSkillAssets by tasks.registering(Exec::class) {
    val script = rootProject.file("../../scripts/gen_debug_skill_android.sh")
    val skillDir = rootProject.file("../../.claude/skills/debug-server")
    onlyIf { script.exists() }
    inputs.dir(skillDir).optional()
    inputs.file(script).optional()
    outputs.dir(layout.projectDirectory.dir("src/debug/assets/debug-skill"))
    commandLine("bash", script.absolutePath)
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") && it.name.contains("Debug") }
    .configureEach { dependsOn(stageDebugSkillAssets) }

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2025.09.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // [composer-glass-1115] Haze = background blur / frosted glass for the
    // composer card, i.e. the rikkahub input-bar effect. Pinned to the 1.6.x
    // line on purpose: 1.6.10 is built against Compose 1.8 / Kotlin 2.1, which
    // is what this app compiles with (BOM 2025.09.00, Kotlin 2.1.0). Haze 2.x
    // is built against Compose 1.12 / Kotlin 2.4 and would drag both past our
    // compiler version. Upgrade trigger: a Compose BOM + Kotlin bump.
    implementation("dev.chrisbanes.haze:haze:1.6.10")

    // Core
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    // ProcessLifecycleOwner — used by XAIOAuthManager to detect Custom
    // Tab dismissal (T-xai-oauth-stop-resume port iOS d1dbdd5d).
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // Room
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // DataStore

    // Security (EncryptedSharedPreferences)
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // OkHttp
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Kotlinx Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Coil (image loading)
    implementation("io.coil-kt:coil-compose:2.7.0")


    // Chrome Custom Tabs (in-app browser for OAuth)
    implementation("androidx.browser:browser:1.8.0")

    // T-pwa-1: WebViewAssetLoader serves pinned PWA HTML under
    // https://appassets.androidplatform.net/ inside PwaActivity, so
    // sibling CSS/JS resolve against the file's parent dir without
    // granting WebView raw file:// access.
    implementation("androidx.webkit:webkit:1.12.1")

    // Drag-to-reorder for LazyColumn
    implementation("sh.calvin.reorderable:reorderable:2.4.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // T283: ACRA — local crash report capture. acra-core only (no http
    // sender, no network permission). CrashFileSender writes reports to
    // filesDir/logs/ where LogManagementScreen surfaces them.
    implementation("ch.acra:acra-core:5.12.0")

    // Terminal emulation — Termux engine replaces the hand-rolled emulator
    // for full ANSI/CSI/OSC support, TUI compatibility, and mature text
    // selection / keyboard handling.
    implementation("com.termux.termux-app:terminal-view:0.118.0")

    // T322: Shizuku SDK — offloads privileged Android system APIs (PackageManager,
    // PermissionManager, ActivityManager, AppOps, IInputManager, …) through a
    // user-installed Shizuku app running as adb shell (uid=2000) or root. The CLI
    // surface `android-shizuku-cli` is a NativeOffloadHandler that forwards argv into
    // these hidden APIs via Shizuku's binder. `api` provides the manager binder
    // proxy + permission flow, `provider` registers the in-process content
    // provider that hosts the user-app side of the binder.
    //
    // [T-android-privileged-backend] AXManager (Axeron) needs NO extra
    // dependency: its server is a drop-in Shizuku-protocol implementation that
    // `sendBinder`s into the standard `<applicationId>.shizuku` ShizukuProvider
    // (verified against the installed APK). AxeronBackend therefore rides the
    // same `rikka.shizuku.Shizuku` client + provider declared above. The
    // earlier Axeron-API SDK route was dropped — it duplicated the
    // `moe.shizuku.*` classes (AGP checkDuplicateClasses failure) and pulled an
    // incompatible androidx.core / minSdk for zero added capability.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // Testing — JVM unit tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20231013")
    // [T-backup-strict-json] Strict JSON parser for backup-emission tests:
    // org.json (and kotlinx Json.parseToJsonElement!) accept bare-word values,
    // so they can never catch malformed emission — Jackson rejects them and
    // matches what python json / jq do to a real backup file.
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.17.2")
    // XmlPullParser implementation for JVM unit tests only; on Android the
    // framework provides org.xmlpull.v1 via android.util.Xml.
    testImplementation("net.sf.kxml:kxml2:2.3.0")

    // Testing — Instrumented (on-device) tests
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("junit:junit:4.13.2")

    // Compose UI testing (on-device render tests). Version comes from the
    // same BOM as main — no explicit versions here.
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Host activity needed by createComposeRule; debugImplementation only so
    // it never ships in release builds.
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// Retirement evidence runs on the CI build's resolved release graph, not a
// source grep: dependencyInsight also sees accidentally reintroduced transitives.
val retiredChatDependencyInsight by tasks.registering(org.gradle.api.tasks.diagnostics.DependencyInsightReportTask::class) {
    showingAllVariants.set(false)
    configuration = configurations.getByName("releaseRuntimeClasspath")
    setDependencySpec(org.gradle.api.specs.Spec<org.gradle.api.artifacts.result.DependencyResult> {
        val requested = it.requested.displayName
        requested.startsWith("com.mikepenz:") ||
            requested.startsWith("org.jetbrains:markdown") ||
            requested.startsWith("com.squareup.okhttp3:okhttp-sse:")
    })
    doLast {
        val forbidden = configurations.getByName("releaseRuntimeClasspath")
            .incoming.resolutionResult.allComponents.mapNotNull { it.moduleVersion }
            .filter { it.group == "com.mikepenz" ||
                (it.group == "org.jetbrains" && it.name.startsWith("markdown")) ||
                (it.group == "com.squareup.okhttp3" && it.name == "okhttp-sse") }
        check(forbidden.isEmpty()) { "Retired chat runtime dependencies returned: $forbidden" }
        println("RETIRED_CHAT_RUNTIME_DEPENDENCIES=ABSENT (releaseRuntimeClasspath)")
    }
}
// Do not resolve release dependencies when building only a debug variant.
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(retiredChatDependencyInsight)
}
