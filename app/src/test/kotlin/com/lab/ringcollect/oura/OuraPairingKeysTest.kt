package com.lab.ringcollect.oura

import com.lab.ringcollect.core.model.repo.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class OuraPairingKeysTest {
    @Test fun sameSlotIsScopedAndMissingAnchorDoesNotBecomeBoundOrReadLegacy() = runTest {
        val stored = mutableMapOf<Pair<Long, String>, ReferencePairing>()
        var legacyReads = 0
        val store = object : ReferencePairingStore by ReferencePairingStore.Unavailable {
            override suspend fun load(enrollmentId: Long, slot: String) = stored[enrollmentId to slot]?.let { ReferencePairing(it.key.copyOf(), it.startCursor, it.lastSeenCursor) }
            override suspend fun save(enrollmentId: Long, slot: String, value: ReferencePairing) { stored[enrollmentId to slot] = ReferencePairing(value.key.copyOf(), value.startCursor, value.lastSeenCursor) }
            override suspend fun remove(enrollmentId: Long, slot: String) { stored.remove(enrollmentId to slot)?.clear() }
            override suspend fun legacyForAssociation(enrollmentId: Long, slots: List<String>): ByteArray { legacyReads++; return ByteArray(16) }
        }
        val a = OuraPairingKeys(store, 1); val b = OuraPairingKeys(store, 2)
        a.save("slot", ReferencePairing(ByteArray(16) { 1 }, null))
        assertFalse(a.has("slot")); assertNull(b.load("slot"))
        assertNull(b.loadForRead("slot"))
        val pending = runCatching { a.loadForRead("slot") }.exceptionOrNull() as ReferenceUnavailableException
        assertEquals(ReferenceUnavailableReason.RING_BUFFER_UNALIGNED_OR_RESET, pending.reason)
        a.save("slot", ReferencePairing(ByteArray(16) { 1 }, 10))
        b.save("slot", ReferencePairing(ByteArray(16) { 2 }, 100))
        assertTrue(a.has("slot")); assertEquals(10L, a.load("slot")!!.startCursor)
        assertEquals(100L, b.load("slot")!!.startCursor)
        a.remove("slot")
        assertFalse(a.has("slot")); assertTrue(b.has("slot")); assertEquals(0, legacyReads)
    }
}
