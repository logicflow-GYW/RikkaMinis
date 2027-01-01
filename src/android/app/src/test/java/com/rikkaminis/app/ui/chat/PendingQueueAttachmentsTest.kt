package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.DurableQueuedInputEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class PendingQueueAttachmentsTest {
    @get:Rule val temp = TemporaryFolder()
    private fun files() = PendingQueueAttachments(temp.root, "s")
    private fun PendingQueueAttachments.copy(id: String, attachment: String = "a") =
        stage(id, attachment, "doc") { it.write("contents".toByteArray()) }

    private fun row(id: String, file: File, attachment: String = "a"): DurableQueuedInputEntity {
        val item = JSONObject().put("id", attachment).put("uri", "file://${file.absolutePath}")
        val payload = JSONObject().put("attachments", JSONArray().put(item))
        return DurableQueuedInputEntity("s", id, payload.toString(), 1L)
    }

    @Test fun `consumption after restart removes only the committed input's own copy`() = runBlocking {
        val batch = files()
        val sent = batch.copy("sent")
        val pending = batch.copy("pending")
        val unknown = batch.copy("unknown")
        val original = temp.newFile("original")
        val upload = temp.newFile("upload")
        val rows = listOf(row("sent", sent), row("pending", pending), row("forged", unknown),
            row("picker", original), row("upload", upload))
        files().remove(listOf("sent", "forged", "picker", "upload"), { rows }, {
            assertTrue("No unlink before the Room commit", sent.isFile)
        }, { emptySequence() })
        assertFalse(sent.exists())
        assertEquals("contents", pending.readText())
        assertTrue(unknown.isFile && original.isFile && upload.isFile)
    }

    @Test fun `shared durable and live draft paths outlast withdrawal`() = runBlocking {
        val batch = files()
        val shared = batch.copy("one")
        val draft = batch.copy("two")
        val withdrawn = batch.copy("three")
        val rows = listOf(row("one", shared), row("other", shared), row("two", draft), row("three", withdrawn))
        batch.remove(listOf("one", "two", "three"), { rows }, {}, { sequenceOf(draft.path) })
        assertTrue(shared.isFile && draft.isFile)
        assertFalse(withdrawn.exists())
    }

    @Test fun `failed later copy rolls back only this operation's uncommitted files`() = runBlocking {
        val old = files().copy("old")
        val batch = files()
        batch.stage("old", "a", "old") { error("must reuse an existing copy") }
        val committed = batch.copy("committed")
        val partial = batch.copy("partial")
        assertThrows(IOException::class.java) {
            batch.stage("partial", "b", "bad") { out ->
                out.write(123)
                throw IOException("picker revoked")
            }
        }
        // The first Room write may already have succeeded even if its caller saw cancellation.
        batch.rollback({ listOf(row("committed", committed)) }, { emptySequence() })
        assertTrue(old.isFile && committed.isFile)
        assertFalse(partial.exists())
        assertTrue(partial.parentFile!!.listFiles()!!.none { it.extension == "tmp" })
    }

    @Test fun `uncertain metadata and cleanup failures never suppress row deletion or unlink data`() = runBlocking {
        val batch = files()
        val copy = batch.copy("input")
        var deletes = 0
        batch.rollback({ error("Room unavailable") }, { emptySequence() })
        batch.remove(listOf("input"), { error("cannot read Room") }, { deletes++ }, { emptySequence() })
        batch.remove(listOf("input"), { listOf(row("input", copy), row("other", copy).copy(payloadJson = "?")) },
            { deletes++ }, { emptySequence() })
        batch.remove(listOf("input"), { listOf(row("input", copy)) }, { deletes++ }, { error("draft unavailable") })
        assertEquals(3, deletes)
        assertTrue(copy.isFile)
    }

    @Test fun `failed or cancelled deletion must preserve recovery bytes`() {
        val batch = files()
        val copy = batch.copy("input")
        for (failure in listOf(IOException(), CancellationException())) {
            assertThrows(failure.javaClass) {
                runBlocking { batch.remove(listOf("input"), { listOf(row("input", copy)) },
                    { throw failure }, { emptySequence() }) }
            }
            assertTrue(copy.isFile)
        }
    }

    @Test fun `pending directory symlink cannot redirect cleanup into another session`() = runBlocking {
        val batch = files()
        val first = batch.copy("input")
        val directory = first.parentFile!!
        val elsewhere = temp.newFolder("other")
        val target = File(elsewhere, first.name)
        Files.move(first.toPath(), target.toPath())
        Files.delete(directory.toPath())
        Files.createSymbolicLink(directory.toPath(), elsewhere.toPath())
        batch.remove(listOf("input"), { listOf(row("input", first)) }, {}, { emptySequence() })
        assertTrue(target.isFile)
    }
}
