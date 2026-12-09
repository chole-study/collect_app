package com.lab.ringcollect.core.model

import com.lab.ringcollect.core.model.repo.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReferenceReadBoundaryTest {
    private fun event(t: Long) = ReferenceEvent(t, 0x41, byteArrayOf(7))
    @Test fun dropsBeforeBindingAndIncludesExactBoundaryWithoutInventingUtc() {
        val result = validateReferenceBatch(ReferenceReadScope(2, 100), listOf(event(99), event(100), event(101)))
        assertEquals(listOf(100L, 101L), result.events.map { it.deviceTimestamp })
        assertEquals(2L, result.enrollmentId)
        assertEquals("unverified", result.utcAlignment)
        assertNull(ReferenceClockAligner.Unverified.utcMillis(100))
    }
    @Test fun factoryBindingExplicitlyAnchoredAtZeroCanReadNewEvents() {
        assertEquals(0L, validateReferenceBatch(ReferenceReadScope(1, 0), listOf(event(0))).lastCursor)
    }
    @Test fun missingAnchorResetBackwardCounterAndOverflowAreUnavailable() {
        for ((scope, events) in listOf(
            ReferenceReadScope(1, null) to listOf(event(1)),
            ReferenceReadScope(1, 10, 50) to listOf(event(20), event(30)),
            ReferenceReadScope(1, 10) to listOf(event(30), event(20)),
            ReferenceReadScope(1, 10) to listOf(event(0x100000000L)),
        )) {
            val error = assertThrows(ReferenceUnavailableException::class.java) { validateReferenceBatch(scope, events) }
            assertEquals(ReferenceUnavailableReason.RING_BUFFER_UNALIGNED_OR_RESET, error.reason)
        }
    }
    @Test fun noUsableEventsCannotProduceAnEmptySuccess() {
        assertThrows(ReferenceUnavailableException::class.java) { validateReferenceBatch(ReferenceReadScope(1, 100), listOf(event(99))) }
    }
}
