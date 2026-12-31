package com.rikkaminis.app.offload

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.rikkaminis.app.logging.AppLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Listens for active status-bar notifications so the agent can read them.
 *
 * Requires the user to manually grant "Notification access" in system
 * settings (Android enforces this — it can't be requested via the normal
 * runtime permission flow). [isEnabled] / [openSettings] help the caller
 * guide the user through that one-time grant.
 */
class MinisNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        connected = true
    }

    override fun onListenerDisconnected() {
        instance = null
        connected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // The system fans posts to bound listeners on its own thread, so a
        // notification we just sent via `NotificationManager.notify` won't
        // appear in `getActiveNotifications()` synchronously. `handleSend`
        // registers a latch keyed by (package, id, tag) here so it can block
        // until the listener has actually observed its own post.
        val key = PostKey(sbn.packageName, sbn.id, sbn.tag)
        // [fix/audit0917-b8] Signal, don't evict: the holder is removed by the
        // last waiter leaving (see awaitPosted). Evicting here used to drop a
        // latch that a *second* concurrent waiter was still blocked on, so a
        // post landing after that eviction left the second waiter to time out
        // even though the notification had arrived.
        postedLatches[key]?.latch?.countDown()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {}

    companion object {
        private const val TAG = "NotifListener"

        @Volatile private var connected: Boolean = false
        @Volatile private var instance: MinisNotificationListenerService? = null

        /** Latches awaiting a specific (package, id, tag) post.
         *  [fix/audit0917-b8] Value is a holder with a waiter count so
         *  concurrent waiters for the same key share one latch and only the
         *  last one leaving removes the entry — the old code removed on post
         *  and on first exit, stranding the other waiters. */
        private class PostWaiter(val latch: CountDownLatch) {
            val waiters = java.util.concurrent.atomic.AtomicInteger(0)
        }

        private val postedLatches = ConcurrentHashMap<PostKey, PostWaiter>()

        private data class PostKey(val pkg: String, val id: Int, val tag: String?)

        /** True once the system has bound our listener (implies access granted). */
        fun isConnected(): Boolean = connected

        /**
         * Block (up to [timeoutMs]) until [onNotificationPosted] fires for
         * `(pkg, id, tag)`. Returns true if observed, false on timeout. If the
         * post has *already* arrived (visible in `activeNotifications`),
         * returns true immediately. Used by `android-notification send` so
         * a follow-up `list` always sees the freshly-posted notification.
         */
        fun awaitPosted(pkg: String, id: Int, timeoutMs: Long = 2_000L, tag: String? = null): Boolean {
            val svc = instance ?: run {
                AppLogger.warning(TAG, "awaitPosted($pkg#$id) called but listener not connected")
                return false
            }
            // Already there? `activeNotifications` is a snapshot of what the
            // system has fanned out to us, so a hit here means the post has
            // already propagated and no waiting is needed.
            if (hasPosted(svc, pkg, id, tag)) return true
            val key = PostKey(pkg, id, tag)
            val waiter = postedLatches.computeIfAbsent(key) { PostWaiter(CountDownLatch(1)) }
            waiter.waiters.incrementAndGet()
            try {
                // Re-check after registering the latch — closes the race where
                // the post lands between our snapshot read and the insertion.
                if (hasPosted(svc, pkg, id, tag)) return true
                val ok = waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                if (!ok) AppLogger.warning(TAG, "awaitPosted($pkg#$id) timed out after ${timeoutMs}ms")
                return ok
            } finally {
                // Only the last waiter leaving retires the entry; an already
                // signalled latch stays visible to a waiter that arrives late
                // within the same window (it will observe `activeNotifications`
                // or the counted-down latch instead of timing out).
                if (waiter.waiters.decrementAndGet() == 0) {
                    postedLatches.remove(key, waiter)
                }
            }
        }

        /** `activeNotifications` guarded against the not-yet-authorized case. */
        private fun hasPosted(
            svc: MinisNotificationListenerService,
            pkg: String,
            id: Int,
            tag: String?,
        ): Boolean = try {
            svc.activeNotifications.any { it.packageName == pkg && it.id == id && it.tag == tag }
        } catch (_: SecurityException) {
            // Listener bound but not yet authorized — fall through to wait.
            false
        }

        /**
         * Returns the live list of active status-bar notifications across all
         * apps, or null if the listener isn't bound yet. Unlike
         * `NotificationManager.activeNotifications` (which only returns this
         * app's own notifications), this reads via `NotificationListenerService`
         * which has access to everyone else's.
         */
        fun getActiveNotifications(): Array<StatusBarNotification>? {
            return try {
                instance?.activeNotifications
            } catch (_: SecurityException) {
                null
            }
        }

        /** True if the user has granted Notification Access for this app. */
        fun isEnabled(context: Context): Boolean {
            val pkg = context.packageName
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            return flat.split(':').any { entry ->
                val cn = ComponentName.unflattenFromString(entry) ?: return@any false
                cn.packageName == pkg
            }
        }

        /** Intent action for opening the Notification Access settings page. */
        const val SETTINGS_ACTION: String = Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
    }
}
