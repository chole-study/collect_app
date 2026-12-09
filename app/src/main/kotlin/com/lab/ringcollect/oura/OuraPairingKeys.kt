package com.lab.ringcollect.oura

import com.lab.ringcollect.core.model.repo.ReferencePairing
import com.lab.ringcollect.core.model.repo.ReferencePairingStore

/** All accesses carry an immutable enrollment. The store also checks the live owner. */
internal class OuraPairingKeys(private val store: ReferencePairingStore, val enrollmentId: Long) {
    init { require(enrollmentId > 0) }
    companion object { fun identitySlot(identity: String): String = "identity:$identity" }
    suspend fun load(slot: String): ReferencePairing? = store.load(enrollmentId, slot)
    suspend fun loadForRead(slot: String): ReferencePairing? {
        val pair = load(slot) ?: return null
        if (pair.startCursor == null) {
            pair.clear()
            throw com.lab.ringcollect.core.model.repo.ReferenceUnavailableException(
                com.lab.ringcollect.core.model.repo.ReferenceUnavailableReason.RING_BUFFER_UNALIGNED_OR_RESET,
            )
        }
        return pair
    }
    suspend fun has(slot: String): Boolean {
        val pair = load(slot) ?: return false
        return try { pair.startCursor != null } finally { pair.clear() }
    }
    suspend fun save(slot: String, value: ReferencePairing) = store.save(enrollmentId, slot, value)
    suspend fun remove(slot: String) = store.remove(enrollmentId, slot)
}
