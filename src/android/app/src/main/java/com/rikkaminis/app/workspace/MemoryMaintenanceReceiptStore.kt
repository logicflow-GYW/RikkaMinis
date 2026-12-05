package com.rikkaminis.app.workspace

import java.io.File
import org.json.JSONObject

/** Private sibling receipts: never under memory/, export, prompt or diagnostics. */
class MemoryMaintenanceReceiptStore(
    private val directory: File,
    private val atomicWrite: (File, String) -> Unit = MemoryMaintenanceFileOps::replace,
    private val readText: (File) -> String = File::readText,
) {
    companion object {
        const val DIRECTORY = "memory-maintenance-receipts"
        const val MAX_SINGLE_BYTES = 512 * 1024
        const val MAX_TOTAL_BYTES = 4 * 1024 * 1024
        const val MAX_COUNT = 32
        const val KEEP_TERMINAL = 8
    }

    data class Receipt(
        val claim: MemoryMaintenanceModel.Claim,
        val answer: MemoryMaintenanceRunner.ModelOutcome.Answer,
        val terminal: Boolean = false,
        val policyVersion: Int = MemoryMaintenanceModel.POLICY_VERSION,
    )

    private fun path(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "invalid attempt id" }
        val target = File(directory, "$id.json")
        require(target.canonicalFile.parentFile == directory.canonicalFile) { "receipt outside private directory" }
        return target
    }

    private fun files(): List<File> {
        if (!directory.exists()) return emptyList()
        require(directory.isDirectory) { "receipt store is not a directory" }
        return directory.listFiles()?.filter { it.name.endsWith(".json") }
            ?: throw java.io.IOException("receipt directory unreadable")
    }

    /** Reserve worst-case capacity BEFORE spending; never delete an open receipt. */
    fun ensureCapacity() {
        val all = files()
        require(all.size < MAX_COUNT && all.sumOf { it.length() } + MAX_SINGLE_BYTES <= MAX_TOTAL_BYTES) {
            "private receipt capacity exhausted; no new model call allowed"
        }
    }

    fun save(receipt: Receipt) {
        val file = path(receipt.claim.attemptId)
        val encoded = encode(receipt)
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_SINGLE_BYTES) { "answer exceeds private receipt cap" }
        val all = files()
        val total = all.filter { it != file }.sumOf { it.length() } + encoded.toByteArray(Charsets.UTF_8).size
        require(total <= MAX_TOTAL_BYTES && (file.exists() || all.size < MAX_COUNT)) { "private receipt capacity exhausted" }
        atomicWrite(file, encoded)
    }

    fun load(id: String): Receipt? {
        if (id.isBlank()) return null
        val file = path(id)
        if (!file.exists()) return null
        require(file.length() <= MAX_SINGLE_BYTES) { "oversized receipt" }
        val o = JSONObject(readText(file))
        require(o.getInt("schema") == 1) { "unsupported receipt schema" }
        val state = MemoryMaintenanceStore.decode(o.getJSONObject("state").toString())
        require(state.health == MemoryMaintenanceStore.Health.VALID) { "corrupt receipt claim" }
        val claim = requireNotNull(state.state.claim)
        require(claim.attemptId == id) { "receipt identity mismatch" }
        val a = o.getJSONObject("answer")
        return Receipt(claim, MemoryMaintenanceRunner.ModelOutcome.Answer(
            text = a.getString("text"), truncated = a.optBoolean("truncated"),
            stopReason = a.optString("stopReason"), actualEntryId = a.optString("actualEntryId"),
            actualModelId = a.optString("actualModelId"), usageJson = a.optString("usageJson"),
            usageLedger = a.optString("usageLedger", "unknown"),
        ), o.optBoolean("terminal"), o.optInt("policyVersion", 0))
    }

    /** Retained terminal receipts also witness obsolete, unpublishable truncations during upgrades. */
    fun retainedReceipts(): List<Receipt> = files().map { load(it.name.removeSuffix(".json"))!! }

    /** Any corrupt orphan is a storage problem, never permission to call again. */
    fun openReceipts(): List<Receipt> = retainedReceipts().filterNot { it.terminal }

    fun finish(receipt: Receipt) {
        save(receipt.copy(terminal = true))
        val finished = files().map { it to load(it.name.removeSuffix(".json"))!! }
            .filter { it.second.terminal }.sortedByDescending { it.first.lastModified() }
        // Only committed terminal answers are evicted. Provenance lives in the document.
        finished.drop(KEEP_TERMINAL).forEach { (f, _) ->
            check(f.delete()) { "could not evict committed terminal receipt" }
        }
    }

    private fun encode(r: Receipt): String = JSONObject().apply {
        put("schema", 1); put("policyVersion", r.policyVersion); put("terminal", r.terminal)
        put("state", JSONObject(MemoryMaintenanceStore.encode(MemoryMaintenanceModel.State(claim = r.claim))))
        put("answer", JSONObject().apply {
            put("text", r.answer.text); put("truncated", r.answer.truncated)
            put("stopReason", r.answer.stopReason); put("actualEntryId", r.answer.actualEntryId)
            put("actualModelId", r.answer.actualModelId); put("usageJson", r.answer.usageJson)
            put("usageLedger", r.answer.usageLedger)
        })
    }.toString()
}
