package com.rikkaminis.app.offload

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.rikkaminis.app.logging.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Serializes AlarmManager operations with the persistent ledger and receiver. */
internal class ScheduledNotificationScheduler(
    private val store: ScheduledNotificationStore,
    private val alarms: Alarms,
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal interface Alarms {
        fun register(entry: JSONObject)
        fun cancel(entry: JSONObject)
    }

    constructor(context: Context) : this(ScheduledNotificationStore(context), AndroidAlarms(context))

    fun schedule(entry: JSONObject) = store.transaction {
        val previous = store.loadAll()
        val id = entry.getString("id")
        val old = store.get(id)
        // Generation identifies this appointment even when its id is reused.
        entry.put("generation", UUID.randomUUID().toString())
        store.upsertDurably(entry)
        try {
            alarms.register(entry)
            // Old releases identified PendingIntents only by their hash code.
            // Remove the legacy one after registering the new URI identity.
            if (old != null && !old.has("generation")) alarms.cancel(old)
        } catch (e: Exception) {
            // Preserve an earlier appointment if a replacement was denied.
            runCatching { store.replaceDurably(previous) }.onFailure { e.addSuppressed(it) }
            runCatching { alarms.cancel(entry) }.onFailure { e.addSuppressed(it) }
            if (old != null) runCatching { alarms.register(old) }.onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    fun cancel(id: String, cancelDelivered: () -> Unit): Boolean = store.transaction {
        val entry = store.get(id)
        val remaining = store.loadAll()
        removeAllById(remaining, id)
        // A queued broadcast will find no matching row after this commit.
        store.replaceDurably(remaining)
        if (entry != null) alarms.cancel(entry)
        cancelDelivered()
        entry != null
    }

    fun cancelAll(cancelDelivered: () -> Unit): Int = store.transaction {
        val all = store.loadAll()
        store.replaceDurably(JSONArray())
        for (i in 0 until all.length()) alarms.cancel(all.getJSONObject(i))
        cancelDelivered()
        all.length()
    }

    /** BOOT_COMPLETED is sent after credential storage is available. Past-due
     * entries are registered for immediate delivery, including time spent off. */
    fun restore() = store.transaction {
        val all = store.loadAll()
        val entries = LinkedHashMap<String, JSONObject>()
        for (i in 0 until all.length()) {
            val entry = all.optJSONObject(i) ?: continue
            val id = entry.optString("id")
            if (id.isNotBlank()) entries[id] = entry
        }
        for (entry in entries.values) {
            try {
                alarms.register(entry)
                entry.remove("restore_error")
                entry.remove("delivery_error")
            } catch (e: Exception) {
                // Keep an explicit failure visible in pending, so a denied
                // exact-alarm permission cannot masquerade as a queued alarm.
                entry.put("restore_error", e.message ?: e.javaClass.simpleName)
                AppLogger.error(TAG, "Cannot restore notification ${entry.optString("id")}: ${e.message}")
            }
        }
        store.replaceDurably(JSONArray(entries.values.toList()))
    }

    /** Holds the same lock through notify and removal. Cancel can either remove
     * the row first or clear the delivered notification after notify returns. */
    fun deliver(id: String, generation: String?, post: (JSONObject) -> Unit): Boolean = store.transaction {
        val entry = store.get(id) ?: return@transaction false
        val currentGeneration = entry.optString("generation").takeIf { it.isNotEmpty() }
        if (generation != currentGeneration || entry.optLong("trigger_at_ms", Long.MAX_VALUE) > now()) {
            return@transaction false
        }
        try {
            post(entry)
        } catch (e: SecurityException) {
            // The one-shot alarm has fired. Keep the row for recovery and
            // make it clear that no further delivery is currently queued.
            entry.put("delivery_error", "notification_denied")
            store.upsertDurably(entry)
            throw e
        }
        val remaining = store.loadAll()
        removeAllById(remaining, id)
        store.replaceDurably(remaining)
        true
    }

    fun pending(): JSONArray = store.transaction {
        val all = store.loadAll()
        for (i in 0 until all.length()) {
            val entry = all.getJSONObject(i)
            entry.put("status", when {
                entry.has("restore_error") -> "restore_failed"
                entry.has("delivery_error") -> "delivery_failed"
                entry.optLong("trigger_at_ms", Long.MAX_VALUE) <= now() -> "awaiting_delivery"
                else -> "scheduled"
            })
        }
        all
    }

    private class AndroidAlarms(private val context: Context) : Alarms {
        private val manager get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        private fun pendingIntent(entry: JSONObject, flags: Int): PendingIntent? {
            val id = entry.getString("id")
            val intent = Intent(context, ScheduledNotificationReceiver::class.java).apply {
                // Full id prevents distinct string ids with the same hash from
                // sharing an alarm. Existing rows keep their legacy identity.
                if (entry.has("generation")) {
                    data = Uri.Builder().scheme("minis-notification").authority("schedule").appendPath(id).build()
                }
                putExtra(ScheduledNotificationReceiver.EXTRA_ID, id)
                putExtra(ScheduledNotificationReceiver.EXTRA_GENERATION, entry.optString("generation").takeIf { it.isNotEmpty() })
            }
            return PendingIntent.getBroadcast(context,
                entry.optInt("request_code", id.hashCode() and 0x7fffffff), intent,
                flags or PendingIntent.FLAG_IMMUTABLE)
        }
        override fun register(entry: JSONObject) {
            val pi = checkNotNull(pendingIntent(entry, PendingIntent.FLAG_UPDATE_CURRENT))
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, entry.getLong("trigger_at_ms"), pi)
        }
        override fun cancel(entry: JSONObject) {
            val pi = pendingIntent(entry, PendingIntent.FLAG_NO_CREATE) ?: return
            manager.cancel(pi)
            pi.cancel()
        }
    }

    private companion object { const val TAG = "ScheduledNotifScheduler" }
}
