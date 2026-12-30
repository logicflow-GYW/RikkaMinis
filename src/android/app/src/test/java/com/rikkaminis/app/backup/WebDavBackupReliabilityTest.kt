package com.rikkaminis.app.backup

import java.io.File
import java.nio.file.Files
import java.time.Instant
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class WebDavBackupReliabilityTest {
    private lateinit var server: MockWebServer
    private lateinit var config: WebDavConfig
    private val client = WebDavClient.defaultClient()
    private val payload = """{"format":"openminis.config.backup","version":1,"fields":{}}"""
    private val name = "rikkaminis-backup-auto-20261201-080000.json"
    private val root = "/dav/backups/"
    private fun xml(body: String = "") = """<d:multistatus xmlns:d="DAV:">$body</d:multistatus>"""
    private fun resource(href: String, name: String, collection: Boolean = false) = """
        <d:response><d:href>$href</d:href><d:propstat><d:prop>
        <d:displayname>$name</d:displayname><d:resourcetype>${if (collection) "<d:collection/>" else ""}</d:resourcetype>
        </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
    private fun enqueueXml(body: String) {
        server.enqueue(MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml").setBody(body))
    }
    @Before fun setup() {
        server = MockWebServer().apply { start() }
        config = WebDavConfig(server.url("/dav/").toString().trimEnd('/'), "alice", "secret", "backups")
    }
    @After fun teardown() { server.shutdown() }
    private fun entry() = WebDavSync.AutoBackupEntry(
        WebDavBackupItem(root + "auto/" + name, name, 100, Instant.EPOCH), "auto")

    @Test fun invalidDownloadsNeverOverwriteSameNameOrRotateExistingCopies() {
        val dir = Files.createTempDirectory("fetch-backup").toFile()
        try {
            val target = File(dir, "rikkaminis-auto-20261201-080000.json")
            target.writeText(payload)
            File(dir, "rikkaminis-auto-20261202-080000.json").writeText(payload + " ")
            File(dir, "rikkaminis-auto-20261203-080000.json").writeText(payload + "  ")
            val original = dir.listFiles()!!.associate { it.name to it.readText() }
            for (bad in listOf("{}", payload.dropLast(1), payload.replace("\"version\":1", "\"version\":2"))) {
                server.enqueue(MockResponse().setResponseCode(200).setBody(bad))
                try {
                    val downloaded = WebDavSync.restoreAuto(config, entry(), client)
                    com.rikkaminis.app.tools.AtomicFileWrite.write(target, downloaded)
                    fail("invalid download admitted to local backups")
                } catch (_: IllegalArgumentException) { }
                assertEquals(original, dir.listFiles()!!.associate { it.name to it.readText() })
            }
            server.enqueue(MockResponse().setResponseCode(200).setBody(payload))
            assertEquals(payload, WebDavSync.restoreAuto(config, entry(), client))
        } finally { dir.deleteRecursively() }
    }

    private fun uploadResponses(putCode: Int = 201) {
        enqueueXml(xml(resource(root, "backups", true)))
        enqueueXml(xml(resource(root + "auto/", "auto", true)))
        server.enqueue(MockResponse().setResponseCode(putCode))
    }
    private fun listingResponses() {
        val files = (1..5).joinToString("") {
            val leaf = "rikkaminis-backup-auto-2026110$it-080000.json"
            resource(root + "auto/" + leaf, leaf)
        }
        enqueueXml(xml(resource(root + "auto/", "auto", true) + files))
        enqueueXml(xml(resource(root, "backups", true)))
    }
    private fun push(): WebDavSync.AutoPushOutcome {
        val file = File.createTempFile("push-backup", ".json").apply { writeText(payload) }
        return try { WebDavSync.pushAutoAndPrune(config, file, client) } finally { file.delete() }
    }
    private fun assertRequests(total: Int, deletes: Int) {
        assertEquals(total, server.requestCount)
        val requests = (1..total).map { server.takeRequest() }
        assertEquals(1, requests.count { it.method == "PUT" })
        assertEquals(payload, requests.single { it.method == "PUT" }.body.readUtf8())
        assertEquals(deletes, requests.count { it.method == "DELETE" })
    }
    @Test fun failedPutDoesNotAttemptCleanup() {
        uploadResponses(503)
        assertEquals(WebDavSync.AutoPushOutcome(true, false), push())
        assertRequests(3, 0)
    }
    @Test fun uploadedButListingFailedKeepsUploadSuccess() {
        uploadResponses()
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(WebDavSync.AutoPushOutcome(false, true), push())
        assertRequests(4, 0)
    }
    @Test fun uploadedButOneDeleteFailedReportsCleanupFailure() {
        uploadResponses()
        listingResponses()
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(WebDavSync.AutoPushOutcome(false, true), push())
        assertRequests(7, 2)
    }
    @Test fun uploadedAndAllDeletesSucceededReportsSuccess() {
        uploadResponses()
        listingResponses()
        repeat(2) { server.enqueue(MockResponse().setResponseCode(204)) }
        assertEquals(WebDavSync.AutoPushOutcome(false, false), push())
        assertRequests(7, 2)
    }
    @Test fun cleanupFailureMakesTheOverallBackupPartialWithoutCallingUploadFailed() {
        val outcome = AutoBackupRunOutcomePolicy.classify(0, false, false, remoteCleanupFailed = true)
        assertTrue(outcome is AutoBackupRunOutcome.Partial)
        outcome as AutoBackupRunOutcome.Partial
        assertFalse(outcome.remotePushFailed)
        assertTrue(outcome.remoteCleanupFailed)
    }
}
