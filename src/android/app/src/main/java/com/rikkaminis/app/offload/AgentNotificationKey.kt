package com.rikkaminis.app.offload

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.rikkaminis.app.sandbox.offload.NotificationOffloadHandler.Companion.CHANNEL_ID

/** Both immediate and scheduled android-notification posts use this namespace.
 * Android replaces a delivered notification by (tag, id). The integer alone
 * is ambiguous even for short user-supplied ids such as "Aa" and "BB". */
internal class AgentNotificationKey(id: String) {
    val tag = "minis-notification:$id"
    val number = id.hashCode() and 0x7fffffff

    @Throws(SecurityException::class)
    fun post(context: Context, manager: NotificationManager, notification: Notification) {
        // Android may silently drop a blocked post without throwing. Check at
        // delivery time, since permission can change after an alarm was set.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) throw SecurityException("Notification permission was revoked")
        checkPostAllowed(manager.areNotificationsEnabled(), manager.getNotificationChannel(CHANNEL_ID)?.importance)
        manager.notify(tag, number, notification)
    }

    fun cancel(manager: NotificationManager) {
        manager.cancel(tag, number)
        // Pre-tag releases kept only the integer hash. Limit this compatibility
        // fallback to their channel so we never cancel a task or storage alert
        // just because it happens to use that same untagged integer.
        if (manager.activeNotifications.any { isLegacyPost(it.tag, it.id, it.notification.channelId) }) {
            manager.cancel(number)
        }
    }

    internal fun isLegacyPost(activeTag: String?, activeId: Int, channelId: String?): Boolean =
        activeTag == null && activeId == number && channelId == CHANNEL_ID

    companion object {
        internal fun channelEnabled(importance: Int?): Boolean =
            importance != null && importance != NotificationManager.IMPORTANCE_NONE

        internal fun checkPostAllowed(appEnabled: Boolean, importance: Int?) {
            if (!appEnabled) throw SecurityException("Notifications are disabled for RikkaMinis")
            if (!channelEnabled(importance)) throw SecurityException("Agent Notifications channel is disabled or missing")
        }
    }
}
