package com.rikkaminis.app.share

import com.rikkaminis.app.data.db.ChatSessionEntity
import java.io.File
import java.io.IOException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatExporterArchiveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val session = ChatSessionEntity(
        id = "12345678-aaaa", title = "A chat", modelId = "m", createdAt = 1, updatedAt = 1,
    )

    private fun archive(ext: String, text: String, barrier: CyclicBarrier? = null): File =
        ChatExporter.withNewExportZip(tmp.root, session) { file ->
            assertTrue("path must be reserved before writing", file.isFile)
            barrier?.await(10, TimeUnit.SECONDS)
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("messages.$ext"))
                zip.write(text.toByteArray())
            }
            file
        }

    private fun read(file: File, ext: String): String = ZipFile(file).use { zip ->
        zip.getInputStream(zip.getEntry("messages.$ext")).bufferedReader().use { it.readText() }
    }

    @Test fun laterExportsDoNotChangeAnUnopenedShare() {
        val first = archive("txt", "first")
        val second = archive("json", "[]")
        val third = archive("txt", "updated")

        // FileProvider resolves a previously issued URI by path at open time.
        assertEquals(3, setOf(first, second, third).size)
        assertEquals("first", read(first, "txt"))
        assertEquals("[]", read(second, "json"))
        assertEquals("updated", read(third, "txt"))
    }

    @Test fun concurrentExportsReserveIndependentPaths() = runBlocking {
        val barrier = CyclicBarrier(2)
        val files = listOf("one", "two").map { text ->
            async(Dispatchers.IO) { archive("txt", text, barrier) }
        }.awaitAll()
        assertNotEquals(files[0], files[1])
        assertEquals(listOf("one", "two"), files.map { read(it, "txt") })
    }

    @Test fun failedExportRemovesOnlyItsOwnFileAndRethrows() {
        val first = archive("txt", "already shared")
        val failure = IOException("synthetic failure")
        val thrown = assertThrows(IOException::class.java) {
            ChatExporter.withNewExportZip(tmp.root, session) { file ->
                file.writeText("partial")
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertEquals(listOf(first), tmp.root.listFiles()!!.toList())
        assertEquals("already shared", read(first, "txt"))
    }
}
