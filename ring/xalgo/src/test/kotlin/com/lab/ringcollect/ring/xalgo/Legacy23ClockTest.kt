package com.lab.ringcollect.ring.xalgo

import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Legacy23ClockTest {
    private val midnightCrossing = Instant.parse("2026-11-18T20:12:34Z").toEpochMilli()

    @Test fun `exact23 sends UTC fields while typed24 and V116 retain local fields`() {
        val legacy = XalgoTimeCommand.encode(midnightCrossing, 28800, RingProtocol.V115, true)
        assertEquals(listOf(2026, 11, 18, 20, 12, 34, 3, 8), fields(legacy))
        val typed = XalgoTimeCommand.encode(midnightCrossing, 28800, RingProtocol.V115, false)
        assertEquals(listOf(2026, 11, 19, 4, 12, 34, 4, 8), fields(typed))
        val v116 = XalgoTimeCommand.encode(midnightCrossing, 28800, RingProtocol.V116, false)
        assertEquals(listOf(2026, 11, 19, 4, 12, 34, 4, 32), fields(v116))
    }

    @Test fun `real adapter applies UTC encoding only for exact23`() = runTest {
        for (exact23 in listOf(true, false)) {
            val ring = FakeRing(RingProtocol.V115).also { it.legacyFirmwareInfo = exact23 }
            val session = XalgoAdapter(testConfig(this) { it.copy(nowMs = { midnightCrossing }) })
                .openSession(FakeGattClient(ring), DEVICE, CREDENTIALS)
            val command = ring.frames(2, 1).single()
            assertEquals(if (exact23) 20 else 4, command.data.u8(4))
            assertEquals(if (exact23) "UTC_FIELDS_ZONE_HOURS" else "LOCAL_FIELDS_LEGACY_FORMAT", session.info.extra["time_command_format"])
            assertTrue(ring.received.none { it.cmd == 5 || it.cmd == 0xFF })
            session.close()
        }
    }

    @Test fun `current snapshot requires clock agreement within two minutes inclusive`() {
        fun decode(delta: Long) = CurrentStepsSnapshot.decode(
            LeWriter(16).u32(NOW_MS / 1000 + delta).u32(123).u32(0).u32(0).toByteArray(), 7, NOW_MS, 0)
        assertNotNull(decode(-120)); assertNotNull(decode(120))
        assertNull(decode(-121)); assertNull(decode(121))
        assertNull(decode(28800)); assertNull(decode(-28800))
    }

    private fun fields(data: ByteArray) = listOf(data.u16(0)) + (2..8).map { data.u8(it) }
}
