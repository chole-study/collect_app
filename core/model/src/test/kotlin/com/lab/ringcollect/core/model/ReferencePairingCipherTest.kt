package com.lab.ringcollect.core.model

import com.lab.ringcollect.core.model.repo.*
import javax.crypto.spec.SecretKeySpec
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReferencePairingCipherTest {
    private val cipher = ReferencePairingCipher(SecretKeySpec(ByteArray(32) { 8 }, "AES"))
    @Test fun envelopeRoundTripsAnchorAndRejectsAnotherEnrollmentOrSlot() {
        val pair = ReferencePairing(ByteArray(16) { 5 }, 123, 234)
        val sealed = cipher.seal(1, "identity:123", pair)
        val opened = cipher.open(1, "identity:123", sealed)
        assertArrayEquals(pair.key, opened.key)
        assertEquals(123L, opened.startCursor)
        assertEquals(234L, opened.lastSeenCursor)
        assertTrue(runCatching { cipher.open(2, "identity:123", sealed) }.isFailure)
        assertTrue(runCatching { cipher.open(1, "identity:456", sealed) }.isFailure)
    }
    @Test fun pendingAnchorIsNotConvertedIntoZeroAndCiphertextTamperingFails() {
        val sealed = cipher.seal(1, "slot", ReferencePairing(ByteArray(16) { 6 }, null))
        assertNull(cipher.open(1, "slot", sealed).startCursor)
        sealed[sealed.lastIndex] = (sealed.last().toInt() xor 1).toByte()
        assertTrue(runCatching { cipher.open(1, "slot", sealed) }.isFailure)
    }
}
