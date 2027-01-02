package com.rikkaminis.app.crash

import java.io.File
import java.io.InputStream
import java.util.Base64

/** App-owned metadata only; the platform trace remains an opaque tombstone protobuf. */
internal data class NativeExitTrace(
    val processName: String?,
    val pid: Int,
    val timestampMs: Long,
    val isNativeCrash: Boolean,
    val openTrace: () -> InputStream?,
)

/** Bounded disk persistence, separate from Android so ownership and failed copies are testable. */
internal class NativeTombstoneStore(
    private val logsDir: File,
    private val packageName: String,
    private val maxEntries: Int = 3,
    private val maxTraceBytes: Long = 2L * 1024 * 1024,
    private val maxAgeMs: Long = 7L * 24 * 60 * 60 * 1000,
) {
    init {
        require(maxEntries > 0 && maxTraceBytes > 0 && maxAgeMs > 0)
    }

    fun collect(exits: List<NativeExitTrace>, nowMs: Long) {
        if (!logsDir.isDirectory && !logsDir.mkdirs()) return
        prune(nowMs)
        exits.asSequence()
            .filter { it.processName == packageName && it.isNativeCrash && it.pid > 0 }
            .filter { it.timestampMs > 0 && it.timestampMs <= nowMs && nowMs - it.timestampMs <= maxAgeMs }
            .distinctBy { it.timestampMs to it.pid }
            .sortedByDescending { it.timestampMs }
            .take(maxEntries)
            .forEach { exit ->
                // One unreadable/expired platform trace must not hide the other recent crashes.
                runCatching { save(exit) }
            }
        prune(nowMs)
    }

    private fun save(exit: NativeExitTrace) {
        val stem = "native-crash-exit-${exit.timestampMs}-${exit.pid}"
        val raw = File(logsDir, "$stem.pb")
        val report = File(logsDir, "$stem.log")
        if (!raw.isFile || raw.length() !in 1..maxTraceBytes) {
            val partial = File(logsDir, "$stem.pb.part")
            try {
                val trace = exit.openTrace() ?: return
                val complete = trace.use { input ->
                    partial.outputStream().use outputBlock@ { output ->
                        val buffer = ByteArray(8192)
                        var bytes = 0L
                        while (true) {
                            // Read one byte beyond the limit to reject, rather than publish, a truncated protobuf.
                            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), maxTraceBytes - bytes + 1).toInt())
                            if (read < 0) break
                            if (read == 0) throw java.io.IOException("Trace stream made no progress")
                            bytes += read
                            if (bytes > maxTraceBytes) return@outputBlock false
                            output.write(buffer, 0, read)
                        }
                        bytes > 0
                    }
                }
                if (!complete || !partial.renameTo(raw)) return
                raw.setLastModified(exit.timestampMs)
            } finally {
                partial.delete()
            }
        }
        // The existing Logs screen exports .log files only. Preserve raw .pb for tooling and
        // expose its exact bytes as Base64 in a normal shareable crash report, without decoding it.
        if (!report.isFile || report.length() == 0L) {
            val partial = File(logsDir, "$stem.log.part")
            try {
                partial.outputStream().use { output ->
                    output.write((
                        "=== Android native tombstone (diagnostic evidence) ===\n" +
                            "Process: $packageName\nPID: ${exit.pid}\nExit timestamp ms: ${exit.timestampMs}\n" +
                            "Raw protobuf: ${raw.name}\nBytes: ${raw.length()}\n" +
                            "This report captures a past crash; it does not indicate that the cause is fixed.\n" +
                            "Use Share File for the complete report. A text-only share fallback may truncate it.\n" +
                            "Decode the Base64 section below to recover the raw .pb tombstone.\n" +
                            "Verify the decoded byte count above and the END marker before using it.\n" +
                            "\nBASE64_TOMBSTONE_PROTOBUF\n"
                        ).toByteArray(Charsets.UTF_8))
                    Base64.getMimeEncoder(76, byteArrayOf(10)).wrap(output).use { encoded ->
                        raw.inputStream().use { it.copyTo(encoded) }
                    }
                }
                partial.appendText("\nEND_BASE64_TOMBSTONE_PROTOBUF\n", Charsets.UTF_8)
                if (partial.renameTo(report)) report.setLastModified(exit.timestampMs)
            } finally {
                partial.delete()
            }
        }
    }

    private fun prune(nowMs: Long) {
        val owned = logsDir.listFiles()?.mapNotNull { file ->
            val match = FILE_NAME.matchEntire(file.name) ?: return@mapNotNull null
            val time = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            Triple(file, time, "${match.groupValues[1]}-${match.groupValues[2]}")
        }.orEmpty()
        val keep = owned.asSequence()
            .filter { (_, time, _) -> time > 0 && time <= nowMs && nowMs - time <= maxAgeMs }
            .sortedByDescending { it.second }
            .map { it.third }.distinct().take(maxEntries).toSet()
        owned.filter { it.third !in keep || it.first.name.endsWith(".part") }
            .forEach { it.first.delete() }
    }

    private companion object {
        val FILE_NAME = Regex("native-crash-exit-([0-9]+)-([0-9]+)\\.(?:pb|log)(?:\\.part)?")
    }
}
