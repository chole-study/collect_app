package com.lab.ringcollect.ring.xalgo

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Legacy23MonitoringSnapshotTest {
    @Test fun `legacy defaults add oxygen without changing other profiles`() {
        assertEquals(listOf(MonitorKind.HEART_RATE, MonitorKind.SKIN_TEMP), XalgoDefaults.MONITORING.map { it.kind })
        assertEquals(5, XalgoDefaults.LEGACY23_MONITORING.single { it.kind == MonitorKind.SPO2 }.intervalMinutes)
    }

    @Test fun `legacy adapter enables all three and reports unsupported readback without failing session`() = runTest {
        val ring = FakeRing(RingProtocol.V115).also { it.legacyFirmwareInfo = true }
        val session = XalgoAdapter(testConfig(this)).openSession(FakeGattClient(ring), DEVICE, CREDENTIALS)
        val info = session.info
        for (kind in listOf(MonitorKind.HEART_RATE, MonitorKind.SKIN_TEMP, MonitorKind.SPO2)) {
            assertEquals(1, ring.frames(2, kind.key).size)
            assertEquals(1, ring.frames(3, kind.key).size)
            assertEquals("UNSUPPORTED_COMMAND", info.extra["monitor_${kind.name.lowercase()}"])
        }
        session.close()
    }

    @Test fun `minutes and optional clock fields reject byte wrapping`() {
        for (minutes in listOf(0, -1, 256)) assertThrows(IllegalArgumentException::class.java) { MonitorSetting(MonitorKind.SPO2, minutes) }
        assertEquals(255, MonitorSetting(MonitorKind.SPO2, 255).encode().u8(1))
        assertThrows(IllegalArgumentException::class.java) { MonitorSetting(MonitorKind.SPO2, 5, (24 to 0) to (1 to 0)) }
        assertThrows(IllegalArgumentException::class.java) { MonitorSetting(MonitorKind.SPO2, 5, (0 to 60) to (1 to 0)) }
    }

    @Test fun `ack and exact readback are both required`() = runTest {
        val setting = MonitorSetting(MonitorKind.SPO2, 5)
        var reads = 0
        suspend fun verify(ack: ByteArray, data: ByteArray) = Legacy23Monitoring.verify(setting, ack) { reads++; data }
        assertEquals("REJECTED", verify(byteArrayOf(0), ByteArray(8)))
        assertEquals("UNVERIFIED_INVALID_ACK", verify(byteArrayOf(1, 0), ByteArray(8)))
        assertEquals(0, reads)
        assertEquals("UNVERIFIED_INVALID_READBACK", verify(byteArrayOf(1), setting.encode()))
        assertEquals("CONFIRMED", verify(byteArrayOf(1), setting.encode() + byteArrayOf(99)))
        val mismatch = setting.encode() + byteArrayOf(0)
        mismatch[1] = 10
        assertEquals("READBACK_MISMATCH", verify(byteArrayOf(1), mismatch))
    }

    @Test fun `only explicit unknown command is unsupported`() {
        assertEquals("UNSUPPORTED_COMMAND", Legacy23Monitoring.failure(XalgoErrorFrameException(3, 17, XalgoProtocol.Err.UNKNOWN_KEY, 0)))
        assertEquals("UNVERIFIED_REQUEST_FAILED", Legacy23Monitoring.failure(IllegalStateException()))
    }

    @Test fun `single byte legacy battery has unknown charge state and validates range`() {
        for (pct in listOf(0, 100)) {
            val battery = XalgoBattery.decode(byteArrayOf(pct.toByte()), true)!!
            assertEquals(pct, battery.pct)
            assertNull(battery.charging)
        }
        assertNull(XalgoBattery.decode(byteArrayOf(101), true))
        assertNull(XalgoBattery.decode(byteArrayOf(50), false))
        assertEquals(XalgoBattery(77, true), XalgoBattery.decode(byteArrayOf(0, 0, 77, 1), false))
    }

    @Test fun `snapshot preserves unsigned counters UTC and same batch raw linkage`() {
        val payload = LeWriter(16).u32(NOW_MS / 1000).u32(4000000000L).u32(17).u32(19).toByteArray()
        val sample = CurrentStepsSnapshot.decode(payload, 7, NOW_MS, 2)!!
        assertEquals(NOW_MS, sample.tsUtcMs)
        assertEquals(4000000000.0, sample.value)
        assertEquals(2, sample.rawIndex)
        assertEquals(3, sample.seq)
        assertTrue(sample.extraJson!!.contains("\"cumulative\":true"))
        assertTrue(sample.extraJson!!.contains("current_steps_snapshot"))
        assertNull(CurrentStepsSnapshot.decode(payload.copyOf(15), 7, NOW_MS, 0))
        assertNull(CurrentStepsSnapshot.decode(ByteArray(16), 7, NOW_MS, 0))
        assertNull(CurrentStepsSnapshot.decode(payload, 7, NOW_MS, -1))
    }
}
