package com.lab.ringcollect.source.ouracapture.parse.ble

import com.lab.ringcollect.source.ouracapture.parse.TestCaptureFileReader
import com.lab.ringcollect.source.ouracapture.parse.ref
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BleEventsParserTest {
    @Test
    fun `parses new rows only when previous version exists`() {
        val payloads = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
        val header = "direction\tlen\tpayload_offset\tepoch_ms\n"
        val row1 = "RX_NOTIFY\t2\t0\t1700000000000\n"
        val row2 = "TX_WRITE_REQ\t2\t2\t1700000001000\n"
        val eventsV1 = (header + row1).toByteArray()
        val eventsV2 = (header + row1 + row2).toByteArray()
        val reader = TestCaptureFileReader(mutableMapOf())
        reader.registerLatest(BleEventsParser.PAYLOADS_PATH, ref(BleEventsParser.PAYLOADS_PATH), payloads)
        val prev = ref(BleEventsParser.EVENTS_PATH, 1)
        val cur = ref(BleEventsParser.EVENTS_PATH, 2)
        reader.put(prev, eventsV1)
        reader.registerLatest(BleEventsParser.EVENTS_PATH, cur, eventsV2)
        reader.registerLatest(BleEventsParser.PAYLOADS_PATH, ref(BleEventsParser.PAYLOADS_PATH), payloads)

        val parser = BleEventsParser(reader)
        val first = parser.parse(cur, prev)
        assertEquals(1, first.rawPackets.size)
        assertEquals("TX_WRITE_REQ", first.rawPackets.single().kind)
        assertEquals(2, first.rawPackets.single().payload.size)

        val full = parser.parse(cur, null)
        assertEquals(2, full.rawPackets.size)
        val second = parser.parse(cur, prev)
        assertEquals(first.rawPackets, second.rawPackets, "repeat parse must be deterministic")
    }

    @Test
    fun `missing payload range yields warning not throw`() {
        val events = "direction\tlen\tpayload_offset\tepoch_ms\nRX_NOTIFY\t10\t0\t1700000000000\n"
        val reader = TestCaptureFileReader(mutableMapOf())
        val r = ref(BleEventsParser.EVENTS_PATH)
        reader.registerLatest(BleEventsParser.EVENTS_PATH, r, events.toByteArray())
        reader.registerLatest(BleEventsParser.PAYLOADS_PATH, ref(BleEventsParser.PAYLOADS_PATH), byteArrayOf(0x01))
        val parsed = BleEventsParser(reader).parse(r, null)
        assertTrue(parsed.rawPackets.isEmpty())
        assertTrue(parsed.warnings.any { it.contains("out of range") })
    }
    @Test fun oldPendingEventsReadTheirPayloadVersionNotTheLatest() {
        val reader=TestCaptureFileReader(mutableMapOf())
        val event=ref(BleEventsParser.EVENTS_PATH,1)
        val text="direction\tlen\tpayload_offset\tepoch_ms\nRX_NOTIFY\t1\t0\t1700000000000\n"
        reader.seed(event,text.toByteArray())
        reader.seed(ref(BleEventsParser.PAYLOADS_PATH,1),byteArrayOf(7))
        reader.seed(ref(BleEventsParser.PAYLOADS_PATH,2),byteArrayOf(99))
        val parsed=BleEventsParser(reader).parse(event,null)
        assertEquals(7,parsed.rawPackets.single().payload.single().toInt())
    }

}
