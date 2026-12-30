package com.rikkaminis.app.backup

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.rikkaminis.app.config.ConfigRegistry
import com.rikkaminis.app.config.FakeSharedPreferences
import com.rikkaminis.app.config.runtimeContextManagementFields
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs as Limits
import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.repository.ChatRepositoryCreateSessionTest
import com.rikkaminis.app.data.repository.FakeChatExecutionDao
import com.rikkaminis.app.data.repository.ProviderRepository
import java.io.File
import java.io.StringWriter
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real backup entry points and registered policy fields, with storage adapters in memory. */
class RuntimeContextManagementBackupTest {
    private class PrefsContext(private val prefs: SharedPreferences) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    }

    @Test fun stringAndStreamingBackupsRestoreAllFalseAndOldBackupsPreserveThem() = runBlocking {
        val store = RestoreTestStore()
        store.repo.awaitConfigLoaded()
        val loadScope = ProviderRepository::class.java.getDeclaredField("loadScope").apply { isAccessible = true }
            .get(store.repo) as CoroutineScope
        loadScope.coroutineContext[Job]!!.children.forEach { it.join() }
        try {
            val source = FakeSharedPreferences()
            val sourceContext = PrefsContext(source)
            Limits.prime(sourceContext)
            Limits.save(sourceContext,
                autoContextOffloadEnabled = false, autoCompactEnabled = false, autoContextTrimEnabled = false,
            )
            val documents = withRegistry(source) {
                val text = ConfigBackup.export(store.repo, includeSecrets = false)
                val writer = StringWriter()
                assertEquals(0, ConfigBackup.exportToWriter(store.repo, includeSecrets = false, writer = writer).readFailures)
                listOf(text, writer.toString())
            }
            for (document in documents) {
                val fields = JSONObject(document).getJSONObject("fields")
                assertEquals(3, fields.length())
                fields.keys().forEach { assertEquals("false", fields.getString(it)) }
                val restored = FakeSharedPreferences()
                val restoredContext = PrefsContext(restored)
                Limits.prime(restoredContext)
                assertTrue(Limits.autoContextOffloadEnabled())
                assertTrue(Limits.autoCompactEnabled())
                assertTrue(Limits.autoContextTrimEnabled())
                withRegistry(restored) {
                    val report = ConfigBackup.import(store.repo, document)
                    assertNull(report.fatal)
                    assertEquals(3, report.fieldsApplied)
                    assertTrue(report.skipped.toString(), report.skipped.isEmpty())
                    assertFalse(Limits.autoContextOffloadEnabled())
                    assertFalse(Limits.autoCompactEnabled())
                    assertFalse(Limits.autoContextTrimEnabled())
                    val oldReport = ConfigBackup.import(store.repo, restoreDocument())
                    assertNull(oldReport.fatal)
                    assertEquals(0, oldReport.fieldsApplied)
                }
                Limits.prime(PrefsContext(restored.cloneHandle()))
                assertFalse(Limits.autoContextOffloadEnabled())
                assertFalse(Limits.autoCompactEnabled())
                assertFalse(Limits.autoContextTrimEnabled())
            }
        } finally {
            store.flush()
            Limits.prime(PrefsContext(FakeSharedPreferences()))
        }
    }

    @Test fun manualBackupAttributesThe201stOmissionAndRestoresTheOtherSessionInFull() = runBlocking {
        val store = RestoreTestStore()
        store.repo.awaitConfigLoaded()
        val sourceEvents = ChatExecutionRepository(FakeChatExecutionDao())
        val counts = mapOf("A" to 201, "B" to 2)
        counts.keys.forEach { id ->
            sourceEvents.initializeSession(id)
            sourceEvents.recordDispatch(id, "r", "a", "run", "m")
        }
        val sourceDao = object : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
            override suspend fun sessionsUpdatedSince(cutoff: Long) =
                counts.keys.map { ChatSessionEntity(it, it, "m", cutoff, cutoff) }
            override suspend fun messageCountForSession(sessionId: String) = counts.getValue(sessionId)
            override suspend fun messagesLast(sessionId: String, limit: Int) =
                (counts.getValue(sessionId) downTo 1).take(limit).map { order ->
                    MessageEntity("$sessionId-$order", sessionId, "user",
                        """[{"type":"text","value":"hello"}]""", 1, sortOrder = order)
                }
        }
        val source = ChatRepository(sourceDao, execution = sourceEvents)
        try {
            withRegistry(FakeSharedPreferences()) {
                val writer = StringWriter()
                val result = ConfigBackup.exportToWriter(store.repo, includeSecrets = false,
                    chatRepo = source, writer = writer)
                assertEquals(202, result.messageCount)
                assertEquals(2, result.sessionCount)
                assertEquals("A", result.issues.single().sessionId)
                assertEquals(1, result.issues.single().overMessageLimit)
                val payload = JSONObject(writer.toString())
                val summary = payload.getJSONObject("chatTruncated")
                assertEquals(1, summary.getInt("messagesLimitDropped"))
                suspend fun restore(): ChatExecutionRepository {
                    val events = ChatExecutionRepository(FakeChatExecutionDao())
                    val target = ChatRepository(ChatRepositoryCreateSessionTest.RecordingDao(), execution = events)
                    val imported = ConfigBackup.import(store.repo, payload.toString(), chatRepo = target)
                    assertNull(imported.fatal)
                    assertEquals(202, imported.chatMessagesImported)
                    return events
                }
                val current = restore()
                assertFalse(current.stats("A").complete)
                assertTrue(current.stats("B").complete)
                assertEquals(1L, current.stats("B").recordedRounds)
                summary.remove("coverageScope")
                assertFalse(restore().stats("B").complete)
            }
        } finally {
            store.flush()
        }
    }

    @Test fun disablingDuringAForcedMirrorStopsBeforeTheNextMutation() = runBlocking {
        // Two archives, one overwrite, one removal, one rotation, then the manifest.
        // Flip the switch at each boundary based on disk state, without timer races.
        for (stopAfter in 0..5) {
            val root = Files.createTempDirectory("mirror-switch").toFile()
            try {
                fun seed(file: File, text: String) = file.apply {
                    parentFile!!.mkdirs()
                    writeText(text)
                }
                val source = File(root, "source")
                seed(File(source, "minis-global/memory/a.md"), "updated")
                val external = File(root, "external")
                val mirror = File(external, "RikkaMinis/backup/${MirrorStore.MIRROR_REL}")
                val changed = seed(File(mirror, "current/memory/a.md"), "old")
                val removed = seed(File(mirror, "current/memory/b.md"), "old")
                val points = listOf("20010101-120000", "20010102-120000", "20010103-120000")
                val previous = File(mirror, "previous")
                val victim = seed(File(previous, "${points.first()}/memory/v.md"), "keep")
                val entries = listOf("memory/a.md", "memory/b.md").map { MirrorPlan.Entry(it, 3, 1) }
                val original = MirrorPlan.encodeManifest(MirrorPlan.Manifest(1, entries, points))
                val manifest = seed(File(mirror, MirrorPlan.MANIFEST_NAME), original)
                fun mutations(): Int {
                    var count = previous.walkTopDown().count { it.isFile && it != victim }
                    if (changed.readText() == "updated") count++
                    if (!removed.exists()) count++
                    if (!victim.exists()) count++
                    return count
                }
                var selecting = false
                val prefs = object : SharedPreferences by FakeSharedPreferences() {
                    override fun getBoolean(key: String, defValue: Boolean) =
                        !selecting || mutations() < stopAfter
                }
                // The JVM Android stub has SDK_INT 0. A denied legacy grant
                // selects the app-specific fallback under this temporary root.
                val ctx = object : ContextWrapper(null) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
                    override fun checkSelfPermission(permission: String) = android.content.pm.PackageManager.PERMISSION_DENIED
                    override fun getExternalFilesDir(type: String?): File = external
                    override fun getFilesDir(): File = source.also { selecting = true }
                }
                val result = MirrorStore.syncNow(ctx, force = true)
                assertEquals("stop after $stopAfter", MirrorStore.Outcome.Disabled, result)
                assertEquals(stopAfter, mutations())
                assertEquals(original, manifest.readText())
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test fun disabledSnapshotMirrorSkipsEvenTheFileProbe() {
        val ctx = PrefsContext(FakeSharedPreferences())
        MirrorStore.setEnabled(ctx, false)
        val file = object : java.io.File("unused") {
            override fun isFile(): Boolean = error("Disabled mirror must not inspect the source or open a target")
        }
        assertTrue(MirrorStore.mirrorAutoSnapshot(ctx, file))
    }

    private suspend fun <T> withRegistry(prefs: SharedPreferences, block: suspend () -> T): T {
        val constructor = ConfigRegistry::class.java.getDeclaredConstructor().apply { isAccessible = true }
        val registry = constructor.newInstance().also { r -> runtimeContextManagementFields(prefs).forEach(r::register) }
        val singleton = ConfigRegistry::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
        val previous = singleton.get(null)
        singleton.set(null, registry)
        return try { block() } finally { singleton.set(null, previous) }
    }
}
