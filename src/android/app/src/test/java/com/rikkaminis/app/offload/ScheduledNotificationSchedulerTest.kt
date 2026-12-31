package com.rikkaminis.app.offload

import android.app.NotificationManager
import android.content.SharedPreferences
import com.rikkaminis.app.sandbox.offload.NotificationOffloadHandler
import com.rikkaminis.app.util.InMemorySharedPreferences
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real scheduler/store, fresh preferences caches on reboot, and a recording
 * AlarmManager adapter. Test content never leaves this JVM. */
class ScheduledNotificationSchedulerTest {
    private class Disk(var blob: String? = null)
    private class Prefs(private val disk: Disk) : SharedPreferences by InMemorySharedPreferences() {
        private var cached = disk.blob
        var acceptsWrites = true
        override fun getString(key: String, defValue: String?) = cached ?: defValue
        override fun edit(): SharedPreferences.Editor {
            val editor = InMemorySharedPreferences().edit()
            var candidate = cached
            return object : SharedPreferences.Editor by editor {
                override fun putString(key: String, value: String?): SharedPreferences.Editor {
                    assertEquals("scheduled", key)
                    candidate = value
                    return this
                }
                override fun commit(): Boolean {
                    cached = candidate
                    if (acceptsWrites) disk.blob = candidate
                    return acceptsWrites
                }
                override fun apply() { commit() }
            }
        }
    }
    private class Alarms : ScheduledNotificationScheduler.Alarms {
        val registered = LinkedHashMap<String, JSONObject>()
        val calls = ArrayList<String>()
        var failTitle: String? = null
        var entered: CountDownLatch? = null
        var release: CountDownLatch? = null
        private fun key(entry: JSONObject) = entry.getString("id") + if (entry.has("generation")) "/uri" else "/legacy"
        override fun register(entry: JSONObject) {
            entered?.countDown()
            check(release?.await(5, TimeUnit.SECONDS) != false)
            if (entry.optString("title") == failTitle) throw SecurityException("injected exact alarm denial")
            registered[key(entry)] = JSONObject(entry.toString())
            calls.add("register:${entry.getString("id")}")
        }
        override fun cancel(entry: JSONObject) {
            registered.remove(key(entry))
            calls.add("cancel:${entry.getString("id")}")
        }
    }
    private class Fixture(val disk: Disk = Disk(), val alarms: Alarms = Alarms()) {
        var now = 100L
        val prefs = Prefs(disk)
        val store = ScheduledNotificationStore(prefs)
        val scheduler = ScheduledNotificationScheduler(store, alarms) { now }
        fun token(id: String = "n") = store.get(id)!!.optString("generation").takeIf { it.isNotEmpty() }
    }
    private fun entry(id: String = "n", title: String = "synthetic", trigger: Long = 200L) = JSONObject()
        .put("id", id).put("title", title).put("body", "body-$id")
        .put("request_code", id.hashCode() and 0x7fffffff).put("trigger_at_ms", trigger)

    @Test fun rebootRestoresFutureAndOverdueAppointmentsAndDeliversEachOnce() {
        val before = Fixture()
        before.scheduler.schedule(entry("future", trigger = 400))
        before.scheduler.schedule(entry("overdue", trigger = 150))
        val reboot = Fixture(before.disk)
        reboot.now = 300
        reboot.scheduler.restore()
        reboot.scheduler.restore() // Android can start recovery more than once.
        assertEquals(2, reboot.alarms.registered.size)
        val posted = ArrayList<String>()
        assertTrue(reboot.scheduler.deliver("overdue", reboot.token("overdue")) {
            posted.add(it.getString("body"))
        })
        assertFalse(reboot.scheduler.deliver("overdue", before.token("overdue")) { fail("duplicate delivery") })
        assertFalse(reboot.scheduler.deliver("future", reboot.token("future")) { fail("early delivery") })
        reboot.now = 400
        assertTrue(reboot.scheduler.deliver("future", reboot.token("future")) { posted.add(it.getString("body")) })
        assertEquals(listOf("body-overdue", "body-future"), posted)
        assertEquals(0, Fixture(before.disk).scheduler.pending().length())
    }

    @Test fun cancellationBeforeRebootDropsLedgerAndQueuedBroadcast() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry())
        val stale = fixture.token()
        assertTrue(fixture.scheduler.cancel("n") {})
        assertTrue(fixture.alarms.registered.isEmpty())
        val reboot = Fixture(fixture.disk)
        reboot.now = 300
        reboot.scheduler.restore()
        assertTrue(reboot.alarms.registered.isEmpty())
        assertFalse(reboot.scheduler.deliver("n", stale) { fail("cancelled notification") })
    }

    @Test fun cancellationAfterRestorePreventsAnAlreadyQueuedBroadcast() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry())
        val reboot = Fixture(fixture.disk)
        reboot.scheduler.restore()
        val generation = reboot.token()
        reboot.scheduler.cancelAll {}
        reboot.now = 300
        assertFalse(reboot.scheduler.deliver("n", generation) { fail("cancel all lost") })
        assertEquals(0, Fixture(fixture.disk).scheduler.pending().length())
    }

    @Test fun replacedIdRejectsOldGenerationEvenAfterTheNewTimeIsDue() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry(title = "old"))
        val old = fixture.token()
        fixture.scheduler.schedule(entry(title = "new", trigger = 250))
        val latest = fixture.token()
        assertNotEquals(old, latest)
        fixture.now = 300
        assertFalse(fixture.scheduler.deliver("n", old) { fail("old broadcast") })
        assertTrue(fixture.scheduler.deliver("n", latest) { assertEquals("new", it.getString("title")) })
    }

    @Test fun legacyRowsRestoreWithTheirOldIdentityAndDeliverOnce() {
        val legacy = entry()
        val fixture = Fixture(Disk(JSONArray().put(legacy).put(legacy).toString()))
        fixture.scheduler.restore()
        assertEquals(setOf("n/legacy"), fixture.alarms.registered.keys)
        fixture.now = 300
        assertTrue(fixture.scheduler.deliver("n", null) { assertEquals("body-n", it.getString("body")) })
        assertFalse(fixture.scheduler.deliver("n", null) { fail("duplicate legacy delivery") })
    }

    @Test fun replacingLegacyAppointmentCancelsItsOldPendingIntent() {
        val fixture = Fixture(Disk(JSONArray().put(entry(title = "old")).toString()))
        fixture.scheduler.restore()
        fixture.scheduler.schedule(entry(title = "new"))
        assertEquals(setOf("n/uri"), fixture.alarms.registered.keys)
        fixture.now = 300
        assertFalse(fixture.scheduler.deliver("n", null) { fail("stale legacy broadcast") })
    }

    @Test fun deniedRestoreStaysVisibleAndCanBeRetried() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry())
        val reboot = Fixture(fixture.disk, Alarms().apply { failTitle = "synthetic" })
        reboot.now = 300
        reboot.scheduler.restore()
        assertEquals("restore_failed", reboot.scheduler.pending().getJSONObject(0).getString("status"))
        assertTrue(reboot.alarms.registered.isEmpty())
        reboot.alarms.failTitle = null
        reboot.scheduler.restore()
        assertEquals("awaiting_delivery", reboot.scheduler.pending().getJSONObject(0).getString("status"))
        assertTrue(reboot.scheduler.deliver("n", reboot.token()) {})
    }

    @Test fun pendingNeverSilentlyDeletesAnOverdueUndeliveredNotification() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry())
        fixture.now = 300
        repeat(2) {
            val pending = fixture.scheduler.pending()
            assertEquals(1, pending.length())
            assertEquals("awaiting_delivery", pending.getJSONObject(0).getString("status"))
        }
        assertNotNull(Fixture(fixture.disk).store.get("n"))
    }

    @Test fun collidingAppointmentIdsCanBothBeDeliveredAndIndividuallyCancelled() {
        val fixture = Fixture()
        val visible = mutableSetOf<Pair<String, Int>>()
        fun identity(id: String) = AgentNotificationKey(id).let { it.tag to it.number }
        assertEquals(identity("Aa").second, identity("BB").second)
        fixture.scheduler.schedule(entry("Aa"))
        fixture.scheduler.schedule(entry("BB"))
        fixture.now = 300
        for (id in listOf("Aa", "BB")) {
            assertTrue(fixture.scheduler.deliver(id, fixture.token(id)) {
                visible.add(identity(it.getString("id")))
            })
        }
        assertEquals(2, visible.size)
        fixture.scheduler.cancel("Aa") { visible.remove(identity("Aa")) }
        assertEquals(setOf(identity("BB")), visible)
    }

    @Test fun legacyCancellationMatchesOnlyUntaggedPostsOnTheAgentChannel() {
        val key = AgentNotificationKey("Aa")
        val channel = NotificationOffloadHandler.CHANNEL_ID
        val legacy = "Aa".hashCode() and 0x7fffffff
        assertTrue(key.isLegacyPost(null, legacy, channel))
        assertFalse(key.isLegacyPost(null, legacy, "storage"))
        assertFalse(key.isLegacyPost(null, legacy + 1, channel))
        assertFalse(key.isLegacyPost(AgentNotificationKey("BB").tag, legacy, channel))
    }

    @Test fun disabledAppOrChannelRetainsAnExplicitFailedDeliveryUntilRearmed() {
        for ((enabled, importance) in listOf(
            false to NotificationManager.IMPORTANCE_DEFAULT,
            true to NotificationManager.IMPORTANCE_NONE,
            true to null,
        )) {
            val fixture = Fixture()
            fixture.scheduler.schedule(entry())
            fixture.now = 300
            try {
                fixture.scheduler.deliver("n", fixture.token()) {
                    AgentNotificationKey.checkPostAllowed(enabled, importance)
                    fail("A blocked post must not be attempted")
                }
                fail("blocked delivery must not count as successful")
            } catch (_: SecurityException) { }
            assertEquals(listOf("register:n"), fixture.alarms.calls)
            val reboot = Fixture(fixture.disk)
            reboot.now = 300
            val failed = reboot.scheduler.pending().getJSONObject(0)
            assertEquals("delivery_failed", failed.getString("status"))
            assertEquals("notification_denied", failed.getString("delivery_error"))
            reboot.scheduler.restore()
            assertEquals("awaiting_delivery", reboot.scheduler.pending().getJSONObject(0).getString("status"))
            assertTrue(reboot.scheduler.deliver("n", reboot.token()) {
                AgentNotificationKey.checkPostAllowed(true, NotificationManager.IMPORTANCE_LOW)
            })
            assertEquals(0, reboot.scheduler.pending().length())
        }
    }

    @Test fun deniedPostRetainsLedgerForRecovery() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry())
        fixture.now = 300
        try {
            fixture.scheduler.deliver("n", fixture.token()) { throw SecurityException("injected denied post") }
            fail("post failure must escape")
        } catch (_: SecurityException) { }
        val reboot = Fixture(fixture.disk)
        reboot.now = 300
        reboot.scheduler.restore()
        assertTrue(reboot.scheduler.deliver("n", reboot.token()) {})
    }

    @Test fun registrationFailureRestoresPreviousAppointmentAndLedger() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry(title = "old"))
        val old = fixture.token()
        fixture.alarms.failTitle = "new"
        try {
            fixture.scheduler.schedule(entry(title = "new"))
            fail("registration denial must escape")
        } catch (_: SecurityException) { }
        assertEquals(old, fixture.token())
        assertEquals("old", fixture.alarms.registered.values.single().getString("title"))
        assertEquals("old", Fixture(fixture.disk).store.get("n")!!.getString("title"))
    }

    @Test fun failedLedgerWriteCannotReportASuccessfulScheduleOrCancellation() {
        val fixture = Fixture()
        fixture.prefs.acceptsWrites = false
        try {
            fixture.scheduler.schedule(entry())
            fail("write failure must escape")
        } catch (_: IllegalStateException) { }
        assertTrue(fixture.alarms.registered.isEmpty())
        assertEquals(0, fixture.scheduler.pending().length())
        val valid = Fixture()
        valid.scheduler.schedule(entry())
        valid.prefs.acceptsWrites = false
        try {
            valid.scheduler.cancel("n") { fail("cancellation unconfirmed") }
            fail("write failure must escape")
        } catch (_: IllegalStateException) { }
        assertEquals(1, valid.alarms.registered.size)
        assertEquals(1, valid.scheduler.pending().length())
        assertEquals(1, Fixture(valid.disk).scheduler.pending().length())
    }

    @Test fun restoreAndCancelAcrossTwoInstancesCannotRearmACancelledAppointment() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.alarms.entered = entered
        fixture.alarms.release = release
        val other = Fixture(fixture.disk, fixture.alarms)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val restore = pool.submit(Callable { fixture.scheduler.restore() })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val started = CountDownLatch(1)
            val cancel = pool.submit(Callable { started.countDown(); other.scheduler.cancel("n") {} })
            assertTrue(started.await(2, TimeUnit.SECONDS))
            try { cancel.get(100, TimeUnit.MILLISECONDS); fail("cancel passed restoration lock") }
            catch (_: TimeoutException) { }
            release.countDown()
            restore.get(3, TimeUnit.SECONDS)
            assertTrue(cancel.get(3, TimeUnit.SECONDS))
            assertTrue(fixture.alarms.registered.isEmpty())
            assertEquals(0, Fixture(fixture.disk).scheduler.pending().length())
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun cancelWaitsForAnInFlightPostThenClearsItsDeliveredNotification() {
        val fixture = Fixture()
        fixture.scheduler.schedule(entry())
        fixture.now = 300
        // Both instances share the actual preferences handle, as Android does.
        val other = ScheduledNotificationScheduler(ScheduledNotificationStore(fixture.prefs), fixture.alarms) { fixture.now }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var visible = false
        val pool = Executors.newFixedThreadPool(2)
        try {
            val deliver = pool.submit(Callable {
                fixture.scheduler.deliver("n", fixture.token()) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    visible = true
                }
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val started = CountDownLatch(1)
            val cancel = pool.submit(Callable { started.countDown(); other.cancel("n") { visible = false } })
            assertTrue(started.await(2, TimeUnit.SECONDS))
            try { cancel.get(100, TimeUnit.MILLISECONDS); fail("cancel passed notification post") }
            catch (_: TimeoutException) { }
            release.countDown()
            assertTrue(deliver.get(3, TimeUnit.SECONDS))
            assertFalse(cancel.get(3, TimeUnit.SECONDS))
            assertFalse(visible)
            assertEquals(0, fixture.scheduler.pending().length())
        } finally { release.countDown(); pool.shutdownNow() }
    }
}
