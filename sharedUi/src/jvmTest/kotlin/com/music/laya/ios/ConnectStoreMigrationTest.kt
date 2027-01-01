package com.music.laya.ios

import com.music.laya.connect.ConnectStorageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectStoreMigrationTest {
    @Test
    fun migratesBothV1EntriesOnceAndLeavesEnabledAlone() {
        val stores = FakeStores()
        stores.legacy[DEVICE] = "fixture-id"
        stores.legacy[PEERS] = "[]"
        stores.legacy["enabled"] = "true"

        repeat(2) {
            stores.store.preflight()
            assertEquals("fixture-id", stores.store.get(DEVICE))
            assertEquals("[]", stores.store.get(PEERS))
        }

        assertEquals(2, stores.writes)
        assertEquals(mapOf("enabled" to "true"), stores.legacy)
        assertFailsWith<IllegalArgumentException> { stores.store.get("enabled") }
        assertFailsWith<IllegalArgumentException> { stores.store.put("enabled", null) }
    }

    @Test
    fun presentPeersWithoutIdentityFailPreflightWithoutWrites() {
        for (peersAreSecure in listOf(false, true)) {
            val stores = FakeStores()
            (if (peersAreSecure) stores.secure else stores.legacy)[PEERS] = "[]"

            assertFailsWith<ConnectStorageException> { stores.store.preflight() }
            assertEquals(0, stores.writes)
            assertFalse(DEVICE in stores.secure)
        }
    }

    @Test
    fun freshInstallPassesPreflightWithoutMintingIdentity() {
        val stores = FakeStores()
        stores.store.preflight()
        assertNull(stores.store.get(DEVICE))
        assertEquals(0, stores.writes)
    }

    @Test
    fun preflightDoesNotMigrateEitherSlotIfOneIsUnreadable() {
        for (lockedKey in listOf(DEVICE, PEERS)) {
            val stores = FakeStores()
            stores.legacy[DEVICE] = "fixture-id"
            stores.legacy[PEERS] = "[]"
            stores.failRead = { it == lockedKey }

            assertFailsWith<ConnectStorageException> { stores.store.preflight() }
            assertEquals(0, stores.writes)
            assertEquals(setOf(DEVICE, PEERS), stores.legacy.keys)
        }
    }

    @Test
    fun secureReadFailureNeverReadsOrWritesLegacyOrSecureValues() {
        for (key in listOf(DEVICE, PEERS)) {
            val stores = FakeStores()
            stores.legacy[key] = "legacy-fixture"
            stores.secure[key] = "secure-fixture"
            stores.failRead = { true }

            assertFailsWith<ConnectStorageException> { stores.store.get(key) }
            assertFailsWith<ConnectStorageException> { stores.store.put(key, "replacement") }
            assertEquals(0, stores.legacyReads)
            assertEquals(0, stores.writes)
            assertTrue(key in stores.legacy)
        }
    }

    @Test
    fun rejectedWritePreservesDefaultsAndCanRetry() {
        val stores = FakeStores()
        stores.legacy[DEVICE] = "fixture-id"
        stores.rejectWrite = true

        assertFailsWith<ConnectStorageException> { stores.store.get(DEVICE) }
        assertTrue(DEVICE in stores.legacy)
        assertFalse(DEVICE in stores.secure)

        stores.rejectWrite = false
        assertEquals("fixture-id", stores.store.get(DEVICE))
        assertFalse(DEVICE in stores.legacy)
    }

    @Test
    fun mismatchedReadbackBlocksReadsAndWritesUntilCopiesAgree() {
        val stores = FakeStores()
        stores.legacy[PEERS] = "[]"
        stores.substituteWrite = "unexpected-fixture"

        assertFailsWith<ConnectStorageException> { stores.store.get(PEERS) }
        val reopened = stores.openStore()
        assertFailsWith<ConnectStorageException> { reopened.get(PEERS) }
        assertFailsWith<ConnectStorageException> { reopened.put(PEERS, "replacement") }
        assertEquals("[]", stores.legacy[PEERS])
        assertEquals("unexpected-fixture", stores.secure[PEERS])
        assertEquals(1, stores.writes)

        stores.secure[PEERS] = "[]"
        assertEquals("[]", reopened.get(PEERS))
        assertFalse(PEERS in stores.legacy)
        assertEquals(1, stores.writes)
    }

    @Test
    fun mismatchedUpdateCannotDiscardLegacyCopyOfPreviouslyMigratedValue() {
        val stores = FakeStores()
        stores.legacy[DEVICE] = "fixture-id"
        stores.secure[DEVICE] = "fixture-id"
        stores.substituteWrite = "unexpected-fixture"

        assertFailsWith<ConnectStorageException> { stores.store.put(DEVICE, "replacement") }
        assertEquals("fixture-id", stores.legacy[DEVICE])
    }

    @Test
    fun interruptedReadbackCleansUpOnlyAfterSecureReadRecovers() {
        val stores = FakeStores()
        stores.legacy[DEVICE] = "fixture-id"
        stores.failRead = { stores.writes > 0 }

        assertFailsWith<ConnectStorageException> { stores.store.get(DEVICE) }
        assertTrue(DEVICE in stores.legacy)

        stores.failRead = { false }
        assertEquals("fixture-id", stores.store.get(DEVICE))
        assertEquals(1, stores.writes)
        assertFalse(DEVICE in stores.legacy)
    }

    @Test
    fun preflightDoesNotMutateEitherSlotWhenOneConflicts() {
        for (conflicted in listOf(DEVICE, PEERS)) {
            val stores = FakeStores()
            val legacy = mapOf(DEVICE to "fixture-id", PEERS to "[]")
            stores.legacy.putAll(legacy)
            stores.secure[conflicted] = "conflicting-fixture"

            assertFailsWith<ConnectStorageException> { stores.store.preflight() }
            assertEquals(0, stores.writes)
            assertEquals(legacy, stores.legacy)
            assertEquals(mapOf(conflicted to "conflicting-fixture"), stores.secure)
        }
    }

    @Test
    fun deletionDoesNotRestoreVerifiedMigrationLeftovers() {
        val stores = FakeStores()
        stores.legacy[DEVICE] = "fixture-id"
        stores.secure[DEVICE] = "fixture-id"

        assertEquals("fixture-id", stores.store.get(DEVICE))
        stores.store.put(DEVICE, null)

        assertFalse(DEVICE in stores.legacy)
        assertNull(stores.store.get(DEVICE))
    }

    @Test
    fun deletionCannotExposeLegacyBeforeVerifiedMigrationCleanup() {
        val stores = FakeStores()
        stores.legacy[DEVICE] = "fixture-id"
        stores.secure[DEVICE] = "fixture-id"
        assertFailsWith<ConnectStorageException> { stores.store.put(DEVICE, null) }
        assertEquals(0, stores.writes)
        assertTrue(DEVICE in stores.secure)
        assertTrue(DEVICE in stores.legacy)
    }

    @Test
    fun blankStoredEntriesAreNotReportedAsMissing() {
        val stores = FakeStores()
        stores.legacy[DEVICE] = ""
        assertFailsWith<ConnectStorageException> { stores.store.get(DEVICE) }
        assertEquals(0, stores.writes)

        stores.legacy.clear()
        stores.secure[DEVICE] = ""
        assertFailsWith<ConnectStorageException> { stores.store.get(DEVICE) }
    }

    private class FakeStores {
        val legacy = mutableMapOf<String, String>()
        val secure = mutableMapOf<String, String>()
        var failRead: (String) -> Boolean = { false }
        var rejectWrite = false
        var substituteWrite: String? = null
        var legacyReads = 0
        var writes = 0

        val store = openStore()

        fun openStore() = ConnectStoreMigration(
            readSecure = { key ->
                if (failRead(key)) Result.failure(IllegalStateException()) else Result.success(secure[key])
            },
            writeSecure = { key, value ->
                writes++
                if (!rejectWrite) {
                    val stored = substituteWrite ?: value
                    if (stored == null) secure.remove(key) else secure[key] = stored
                }
                !rejectWrite
            },
            readLegacy = { key -> legacyReads++; legacy[key] },
            removeLegacy = { key -> legacy.remove(key) },
        )
    }

    private companion object {
        const val DEVICE = "connect_device_id"
        const val PEERS = "connect_paired_peers"
    }
}
