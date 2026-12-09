package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.StreamConfig
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Replay frozen six-byte HR_1HZ records, without a physical ring or an invented window TLV. */
class HighRateReplayIdentityTest {
    @Test fun historyAndRealtimeReplayHaveSamePersistedIdentityAndSourceQuality() {
        val record = LeWriter(6).u32(T0).u8(72).u8(1).toByteArray()
        val history = XalgoHistoryDecoder.decodeRecord(0x50, record, DecodeContext(7, 0, NOW_MS, NOW_MS))!!.samples.single()
        val frame = LeWriter(14).u8(1).u16(4).u8(0x10).u8(6).u16(1).u8(0).bytes(record).toByteArray()
        val realtime = XalgoStreamDecoder.decode(frame, 2, "cmd_06_key_02", 7, NOW_MS, NOW_MS, StreamConfig(), FeatureHeaderMode.EIGHT).samples.single()
        assertEquals(Metric.HR, history.metric)
        assertEquals(2, history.seq, "frozen historical identity used by persisted data and export")
        assertEquals(history, realtime)
        assertEquals(T0 * 1000, history.tsUtcMs)
        assertEquals(100, history.quality)
        assertEquals(72.0, history.value)
    }

    @Test fun unconfiguredWindowEncoderStillSendsNoUndocumentedCommand() {
        assertNull(XalgoConfig().hr1HzEncoder.encode(XalgoDefaults.HR1HZ_WINDOW, 32))
    }
}
