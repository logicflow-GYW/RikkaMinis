package com.rikkaminis.app.data.storage

import com.rikkaminis.app.data.MountedFoldersStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [storage-reclaim-observation-1201 B] The mount row: it must appear, and it must
 * never contribute bytes.
 *
 * The first version of this branch wrote the mapping but required every caller
 * to pass the list in — none did, so the row was permanently empty while the
 * unit tests stayed green (they called the pure mapping directly). These cases
 * pin the mapping's shape, which is the part a caller cannot get wrong silently
 * any more because `refresh()` reads the mounts itself when not given them.
 */
class StorageMountReadingTest {

    private fun entry(
        id: String,
        name: String,
        hostPath: String?,
        writable: Boolean = true,
        allowWrite: Boolean = true,
    ) = MountedFoldersStore.Entry(
        id = id,
        name = name,
        resolvedHostPath = hostPath,
        isWritable = writable,
        userAllowWrite = allowWrite,
    )

    @Test
    fun aResolvedMountIsListedAsExternalAndNeverMeasured() {
        val readings = mountReadings(
            listOf(entry("m1", "Vault", "/storage/emulated/0/Vault")),
        )
        assertEquals(1, readings.size)
        assertEquals("Vault", readings[0].name)
        assertEquals("/storage/emulated/0/Vault", readings[0].hostPath)
        assertEquals("external", readings[0].notMeasuredReason)
        assertTrue(readings[0].writable)
    }

    @Test
    fun anUnresolvedMountSaysWhyItHasNoNumber() {
        val readings = mountReadings(listOf(entry("m2", "Broken", null)))
        assertEquals("unresolved", readings[0].notMeasuredReason)
        assertNull(readings[0].hostPath)
    }

    @Test
    fun writabilityNeedsBothThePlatformAndTheUser() {
        val platformReadOnly = mountReadings(listOf(entry("m3", "A", "/a", writable = false)))
        assertFalse(platformReadOnly[0].writable)
        val userDenied = mountReadings(listOf(entry("m4", "B", "/b", allowWrite = false)))
        assertFalse(userDenied[0].writable)
    }

    @Test
    fun aMountNeverAddsBytesToTheAppTotal() {
        // The inventory takes readings, not files — this asserts the shape that
        // makes "sum the app's own bytes" impossible to get wrong.
        val inv = StorageInventory(
            domains = listOf(
                StorageDomainReading(StorageDomain.CONTAINER, 1_000L, StorageDomainStatus.MEASURED),
            ),
            mounts = mountReadings(listOf(entry("m1", "Vault", "/storage/Vault"))),
            sampledAt = 1L,
            freeBytes = 1L,
            totalBytes = 2L,
        )
        assertEquals(1_000L, inv.measuredBytes)
    }
}
