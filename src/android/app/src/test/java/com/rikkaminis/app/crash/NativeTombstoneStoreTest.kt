package com.rikkaminis.app.crash

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeTombstoneStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val packageName = "com.rikkaminis.app"
    private val now = 1_800_000_000_000L

    private fun trace(
        timestamp: Long = now - 1,
        pid: Int = 123,
        process: String? = packageName,
        nativeCrash: Boolean = true,
        open: () -> InputStream? = { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
    ) = NativeExitTrace(process, pid, timestamp, nativeCrash, open)

    @Test
    fun collectsOnlyRecentMainProcessNativeCrashes() {
        val dir = temp.newFolder()
        var acceptedOpens = 0
        var excludedOpens = 0
        val excludedOpen = { excludedOpens++; ByteArrayInputStream(byteArrayOf(99)) }
        NativeTombstoneStore(dir, packageName, maxAgeMs = 100).collect(listOf(
            trace(open = { acceptedOpens++; ByteArrayInputStream(byteArrayOf(42)) }),
            trace(process = "$packageName:modelservice", open = excludedOpen),
            trace(process = "other.package", open = excludedOpen),
            trace(process = null, open = excludedOpen),
            trace(nativeCrash = false, open = excludedOpen),
            trace(timestamp = now + 1, open = excludedOpen),
            trace(timestamp = now - 101, open = excludedOpen),
            trace(pid = 0, open = excludedOpen),
        ), now)
        assertEquals(1, acceptedOpens)
        assertEquals(0, excludedOpens)
        assertEquals(1, dir.listFiles()!!.count { it.extension == "pb" })
    }

    @Test
    fun keepsExactOpaqueBytesAndShareableBase64WithoutReopeningSavedTrace() {
        val dir = temp.newFolder()
        val bytes = ByteArray(20_000) { (it % 251).toByte() }
        var opens = 0
        val exit = trace(open = { opens++; ByteArrayInputStream(bytes) })
        val store = NativeTombstoneStore(dir, packageName)
        store.collect(listOf(exit, exit), now)
        store.collect(listOf(exit), now)
        assertEquals(1, opens)
        val raw = dir.listFiles()!!.single { it.extension == "pb" }
        val report = dir.listFiles()!!.single { it.extension == "log" }
        assertArrayEquals(bytes, raw.readBytes())
        val encoded = report.readText().substringAfter("\nBASE64_TOMBSTONE_PROTOBUF\n")
            .substringBefore("\nEND_BASE64_TOMBSTONE_PROTOBUF")
        assertArrayEquals(bytes, Base64.getMimeDecoder().decode(encoded))
        assertTrue(report.readText().endsWith("END_BASE64_TOMBSTONE_PROTOBUF\n"))
        // If only the visible companion was deleted/interrupted, recover it from the
        // already saved raw trace without asking the system for the trace again.
        assertTrue(report.delete())
        store.collect(listOf(exit), now)
        assertEquals(1, opens)
        assertTrue(report.isFile)
    }

    @Test
    fun refusesEmptyOversizedAndBrokenStreamsWithoutPublishingPartialEvidence() {
        val dir = temp.newFolder()
        var closed = false
        val broken = object : InputStream() {
            override fun read(): Int = throw java.io.IOException("unavailable")
            override fun close() { closed = true }
        }
        NativeTombstoneStore(dir, packageName, maxTraceBytes = 8).collect(listOf(
            trace(pid = 1, open = { ByteArrayInputStream(ByteArray(9)) }),
            trace(pid = 2, open = { ByteArrayInputStream(ByteArray(0)) }),
            trace(pid = 3, open = { broken }),
        ), now)
        assertTrue(closed)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun retentionBoundsOnlyCollectorFilesAndReadsOnlyNewestEntries() {
        val dir = temp.newFolder()
        val unrelated = File(dir, "native-crash-2027-01-01T00-00-00Z.log").apply { writeText("user evidence") }
        val malformed = File(dir, "native-crash-exit-other.log").apply { writeText("keep") }
        val oldStem = "native-crash-exit-${now - 101}-1"
        File(dir, "$oldStem.pb").writeBytes(byteArrayOf(1))
        File(dir, "$oldStem.log").writeText("old")
        File(dir, "native-crash-exit-${now - 2}-2.pb.part").writeBytes(byteArrayOf(1))
        val opened = mutableListOf<Int>()
        NativeTombstoneStore(dir, packageName, maxEntries = 2, maxAgeMs = 100).collect(
            (1..4).map { pid -> trace(timestamp = now - pid, pid = pid, open = {
                opened += pid
                ByteArrayInputStream(byteArrayOf(pid.toByte()))
            }) }, now,
        )
        assertEquals(listOf(1, 2), opened)
        assertEquals(2, dir.listFiles()!!.count { it.extension == "pb" })
        assertEquals(3, dir.listFiles()!!.count { it.extension == "log" && it.name.startsWith("native-crash-exit-") })
        assertTrue(unrelated.isFile)
        assertTrue(malformed.isFile)
        assertFalse(File(dir, "$oldStem.pb").exists())
        assertFalse(File(dir, "$oldStem.log").exists())
        assertFalse(dir.listFiles()!!.any { it.name.endsWith(".part") })
    }

    @Test
    fun acceptsExactLimitAndDoesNotReadBeyondOneExtraByte() {
        val dir = temp.newFolder()
        var readBytes = 0
        val infinite = object : InputStream() {
            override fun read(): Int { readBytes++; return 7 }
        }
        NativeTombstoneStore(dir, packageName, maxTraceBytes = 8).collect(listOf(
            trace(pid = 1, open = { infinite }),
            trace(pid = 2, open = { ByteArrayInputStream(ByteArray(8)) }),
        ), now)
        assertEquals(9, readBytes)
        assertEquals(8L, dir.listFiles()!!.single { it.extension == "pb" }.length())
    }
}
