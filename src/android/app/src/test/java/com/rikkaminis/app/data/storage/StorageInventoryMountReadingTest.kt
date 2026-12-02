package com.rikkaminis.app.data.storage

import com.rikkaminis.app.data.MountedFoldersStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [storage-reclaim-observation-1201 B] The mount row: it must appear, and it must
 * never contribute bytes to the app's own total.
 *
 * The first version of this branch wrote the mapping but required every caller
 * to pass the list in — none did, so the row was permanently empty while the
 * unit tests stayed green (they call the pure mapping directly). The fix makes
 * `refresh()` read the mounts itself and adds wiring arm W6d, which fails if
 * that default lookup disappears.
 *
 * Note on the constructor: [MountedFoldersStore.Entry] requires `name`,
 * `sourceDisplayName` and `treeUri`. The JVM stub used to declare defaults for
 * all three, so a test that omitted them compiled locally and broke CI's
 * `compileReleaseUnitTestKotlin` (run #3661). The stub now mirrors the real
 * signature exactly.
 */
class StorageInventoryMountReadingTest {

    private fun entry(
        id: String,
        name: String,
        hostPath: String?,
        writable: Boolean = true,
        allowWrite: Boolean = true,
    ) = MountedFoldersStore.Entry(
        id = id,
        name = name,
        sourceDisplayName = "Tree: $name",
        treeUri = "content://com.android.externalstorage.documents/tree/$id",
        isWritable = writable,
        userAllowWrite = allowWrite,
        resolvedHostPath = hostPath,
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
        val bothAllowed = mountReadings(listOf(entry("m5", "C", "/c")))
        assertTrue(bothAllowed[0].writable)
    }

    @Test
    fun aMountNeverAddsBytesToTheAppTotal() {
        // A mount carries no reading at all — `StorageMountReading` has no byte
        // field by design, so "forgot to exclude it from the sum" is not a
        // mistake the model allows.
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
        assertEquals(1, inv.mounts.size)
    }
}