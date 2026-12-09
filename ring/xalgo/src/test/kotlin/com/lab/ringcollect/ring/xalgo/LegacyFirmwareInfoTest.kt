package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.RingException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LegacyFirmwareInfoTest {
    private fun payload(version: String = "1.00.20") =
        "SN0123456789ABCD".toByteArray(Charsets.US_ASCII).copyOf(16) + version.toByteArray(Charsets.US_ASCII)

    @Test fun `real firmware SN16 plus software7 selects V115 without invented type`() {
        val reply = XalgoProtocolSelector.parse(payload())
        assertEquals("SN0123456789ABCD", reply.serial)
        assertEquals("1.00.20", reply.softVersion)
        assertNull(reply.deviceType)
        assertNull(reply.extension)
        assertEquals(RingProtocol.V115, XalgoProtocolSelector.select(reply))
    }

    @Test fun `real firmware bind completes after accepted result and legacy device info`() = runTest {
        val ring = FakeRing(RingProtocol.V115).also { it.legacyFirmwareInfo = true }
        val result = XalgoAdapter(testConfig(this)).bind(FakeGattClient(ring), CREDENTIALS)
        assertEquals("SN0123456789ABCD", result.device.serial)
        assertEquals("1.00.20", result.device.firmware)
        assertEquals("V115", result.info.extra["protocol"])
        assertEquals(77, result.info.batteryPct)
        assertTrue(ring.received.none { it.cmd == 2 || it.cmd == 4 || it.cmd == 0xFF })
    }

    @Test fun `truncated typed reply is not accepted as legacy firmware`() {
        val typed = byteArrayOf(1) + payload()
        assertThrows(RingException::class.java) { XalgoProtocolSelector.parse(typed.copyOf(23)) }
        assertThrows(RingException::class.java) { XalgoProtocolSelector.parse(payload("BADVERS")) }
        assertThrows(RingException::class.java) { XalgoProtocolSelector.parse(payload().copyOf(22)) }
    }
}
