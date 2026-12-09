package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.StreamConfig
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.WaveformKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun ctx(offset: Int = 0) = DecodeContext(deviceId = 7, rawIndex = 3, hostUtcMs = 1_000, nowMs = NOW_MS, tsOffsetSec = offset)

class ProtocolSelectorTest {

    @Test
    fun `no extension means V1_15`() {
        val reply = XalgoProtocolSelector.parse(FakeRing(RingProtocol.V115).deviceInfoBytes())
        assertNull(reply.extension)
        assertEquals(RingProtocol.V115, XalgoProtocolSelector.select(reply))
        assertEquals("SN0123456789ABCD", reply.serial)
        assertEquals("1.0.3", reply.softVersion)
    }

    @Test
    fun `extension 1_16 selects V1_16 and parses 22 byte entries`() {
        val ring = FakeRing(RingProtocol.V116)
        ring.supportedTypes = listOf(0, 0x42, 17)
        ring.v116Records[0] = listOf(101L to hrRec(T0, 60), 102L to hrRec(T0 + 1, 61))
        val reply = XalgoProtocolSelector.parse(ring.deviceInfoBytes())
        assertEquals(RingProtocol.V116, XalgoProtocolSelector.select(reply))
        val ext = reply.extension!!
        assertEquals(1, ext.major)
        assertEquals(16, ext.minor)
        assertEquals("HW-A", ext.hardwareVersion)
        val e = ext.entries!!
        assertEquals(listOf(0, 0x42, 17), e.map { it.type })
        assertTrue(e[0].supported && e[0].enabled && e[0].timeValid)
        assertEquals(2L, e[0].unsyncedCount)
        assertEquals(101L, e[0].oldestUnsyncedSeq)
        assertEquals(102L, e[0].newestSeq)
    }

    @Test
    fun `extension below 1_16 stays on V1_15 and major other than 1 is an error`() {
        val base = FakeRing(RingProtocol.V116).deviceInfoBytes()
        val minor15 = base.copyOf().also { it[24 + 2] = 15 }
        assertEquals(RingProtocol.V115, XalgoProtocolSelector.select(XalgoProtocolSelector.parse(minor15)))
        val major2 = base.copyOf().also { it[24 + 1] = 2 }
        val ex = assertThrows(RingException::class.java) {
            XalgoProtocolSelector.select(XalgoProtocolSelector.parse(major2))
        }
        assertEquals(SyncError.PROTOCOL_ERROR, ex.error)
    }

    @Test
    fun `entry size mismatch keeps version but drops entries`() {
        val ring = FakeRing(RingProtocol.V116)
        val full = ring.deviceInfoBytes()
        // 把 2 个条目从 22 字节改成 14 字节（PDF 与草案的歧义）：长度对不上 → entries=null，不猜
        val shortened = full.copyOf(full.size - 16)
        val reply = XalgoProtocolSelector.parse(shortened)
        assertEquals(RingProtocol.V116, XalgoProtocolSelector.select(reply))
        assertNull(reply.extension!!.entries)
    }

    @Test
    fun `non ascii serial falls back to hex and short data is rejected`() {
        val b = FakeRing(RingProtocol.V115).deviceInfoBytes()
        for (i in 1..16) b[i] = 0xFE.toByte()
        assertEquals("fe".repeat(16), XalgoProtocolSelector.parse(b).serial)
        val ex = assertThrows(RingException::class.java) { XalgoProtocolSelector.parse(ByteArray(10)) }
        assertEquals(SyncError.PROTOCOL_ERROR, ex.error)
    }
}

class HistoryDecoderTest {

    private fun dec(type: Int, p: ByteArray, c: DecodeContext = ctx()) = XalgoHistoryDecoder.decodeRecord(type, p, c)

    @Test
    fun `type 0 heart rate keeps zero and maps time and raw index`() {
        val r = dec(0, hrRec(T0, 62))!!
        val s = r.samples.single()
        assertEquals(Metric.HR, s.metric)
        assertEquals(T0 * 1000, s.tsUtcMs)
        assertEquals(62.0, s.value)
        assertEquals(XalgoSeqSlot.HR_TYPE0, s.seq)
        assertEquals(3, s.rawIndex)
        assertEquals(7L, s.deviceId)
        assertEquals(0.0, dec(0, hrRec(T0, 0))!!.samples.single().value)
    }

    @Test
    fun `invalid timestamps are skipped but flagged`() {
        for (ts in listOf(0L, 1000L, NOW_MS / 1000 + 10 * 86_400L)) {
            val r = dec(0, hrRec(ts, 60))!!
            assertTrue(r.samples.isEmpty(), "ts=$ts")
            assertTrue(r.skippedInvalidTs, "ts=$ts")
        }
    }

    @Test
    fun `type 1 spo2 and type 2 hrv`() {
        assertEquals(Metric.SPO2_PCT, dec(1, hrRec(T0, 97))!!.samples.single().metric)
        val hrv = dec(2, LeWriter(6).u32(T0).u16(48).toByteArray())!!.samples.single()
        assertEquals(Metric.HRV_RMSSD, hrv.metric)
        assertEquals(48.0, hrv.value)
    }

    @Test
    fun `type 3 temperature supports negative values`() {
        assertEquals(36.89, dec(3, tempRec(T0, 3689))!!.samples.single().value!!, 1e-9)
        assertEquals(-1.5, dec(3, tempRec(T0, -150))!!.samples.single().value!!, 1e-9)
    }

    @Test
    fun `type 4 step delta writes steps distance calorie even when zero`() {
        val r = dec(4, stepRec(T0, 0, 0, 0))!!
        assertEquals(listOf(Metric.STEPS, Metric.DISTANCE, Metric.CALORIE), r.samples.map { it.metric })
        assertTrue(r.samples.all { it.value == 0.0 })
        val r2 = dec(4, stepRec(T0, 12, 800, 3000))!!
        assertEquals(listOf(12.0, 800.0, 3000.0), r2.samples.map { it.value })
    }

    @Test
    fun `type 17 skin temperature and heat flux`() {
        val r = dec(17, tempRaw17Rec(T0, skin = 3089, fluxRaw = 1234, fluxVolt = 437650, body = 3650))!!
        val skin = r.samples.single { it.metric == Metric.SKIN_TEMP }
        val flux = r.samples.single { it.metric == Metric.HEAT_FLUX }
        val core = r.samples.single { it.metric == Metric.CORE_TEMP }
        assertEquals(30.89, skin.value!!, 1e-9)
        assertEquals(XalgoSeqSlot.SKIN_TEMP_RAW17, skin.seq)
        assertEquals(4376.5, flux.value!!, 1e-9)
        assertEquals(1234.0, flux.value2)
        assertEquals(36.5, core.value!!, 1e-9)
    }

    private fun ppg(ts: Long, mode: Int, hr: Int, count: Int): ByteArray {
        val w = LeWriter(500).u32(ts).u8(mode).u8(hr).u8(0).u8(count)
        w.bytes(ByteArray(count * 18))
        return w.toByteArray()
    }

    @Test
    fun `type 16 ppg keeps waveform and only plausible hr`() {
        val ok = dec(16, ppg(T0, 1, 72, 25))!!
        assertEquals(1, ok.waveforms.size)
        assertEquals(WaveformKind.XALGO_PPG_RAW, ok.waveforms[0].kind)
        assertEquals(458, ok.waveforms[0].payload.size)
        val hr = ok.samples.single()
        assertEquals(Metric.HR, hr.metric)
        assertEquals(XalgoSeqSlot.HR_PPG, hr.seq)
        assertEquals(72.0, hr.value)
        assertTrue(dec(16, ppg(T0, 1, 0, 25))!!.samples.isEmpty())
        assertTrue(dec(16, ppg(T0, 1, 255, 25))!!.samples.isEmpty())
        // 点数声明与长度不符 → 无法解码
        assertNull(dec(16, ppg(T0, 1, 72, 25).copyOf(100)))
    }

    @Test
    fun `feature 0x42 hr shares slot with realtime feature`() {
        val s = dec(0x42, hrRec(T0, 70))!!.samples.single()
        assertEquals(Metric.HR, s.metric)
        assertEquals(XalgoSeqSlot.HR_FEATURE, s.seq)
    }

    @Test
    fun `feature step 0x4A is a 30 second increment and zeros are stored`() {
        val vals = listOf(5L, 0L, 3L)
        val samples = vals.withIndex().flatMap { (i, v) ->
            dec(0x4A, stepRec(T0 + 30L * i, v, 0, 0))!!.samples.filter { it.metric == Metric.STEPS }
        }
        assertEquals(listOf(5.0, 0.0, 3.0), samples.map { it.value })
        assertEquals(listOf(0L, 30_000L, 60_000L), samples.map { it.tsUtcMs - T0 * 1000 })
        assertTrue(samples.all { it.seq == XalgoSeqSlot.STEP_FEATURE })
    }

    @Test
    fun `feature acm motion anglez met`() {
        val acm = dec(0x45, LeWriter(10).u32(T0).u16(11).u16(22).u16(33).toByteArray())!!.samples.single()
        assertEquals(Metric.ACM_MAD, acm.metric)
        assertEquals(11.0, acm.value)
        assertEquals(22.0, acm.value2)
        assertTrue(acm.extraJson!!.contains("\"mad_iqr\":33"))

        val motion = dec(0x46, LeWriter(14).u32(T0).u16(100).u16(200).u16(5).u16(6).u8(0xFF).u8(1).toByteArray())!!.samples.single()
        assertEquals(Metric.MOTION, motion.metric)
        assertEquals(200.0, motion.value) // enmo
        assertEquals(100.0, motion.value2) // std
        assertTrue(motion.extraJson!!.contains("\"hr_mean\":null"))

        val ang = dec(0x47, LeWriter(10).u32(T0).u16(-1234).u16(55).u16(66).toByteArray())!!.samples.single()
        assertEquals(Metric.ANGLEZ, ang.metric)
        assertEquals(-12.34, ang.value!!, 1e-9)

        val met = dec(0x49, LeWriter(12).u32(T0).u16(1).u16(2).u16(3).u16(4).toByteArray())!!.samples.single()
        assertEquals(Metric.MET, met.metric)
        assertNull(met.value) // 记录里没有 MET 数值（协议问题）
        assertTrue(met.extraJson!!.contains("\"sec_vigorous\":4"))
    }

    @Test
    fun `feature calorie skin temp wear bedtime`() {
        val cal = dec(0x4B, LeWriter(8).u32(T0).u16(1500).u8(2).u8(1).toByteArray())!!.samples.single()
        assertEquals(Metric.CALORIE, cal.metric)
        assertEquals(1.5, cal.value!!, 1e-9)
        assertEquals(XalgoSeqSlot.CALORIE_FEATURE_0B, cal.seq)

        val skin = dec(0x4C, LeWriter(6).u32(T0).u16(3100).toByteArray())!!.samples.single()
        assertEquals(31.0, skin.value!!, 1e-9)
        assertEquals(XalgoSeqSlot.SKIN_TEMP_FEATURE, skin.seq)

        assertEquals(Metric.WEAR, dec(0x4E, LeWriter(5).u32(T0).u8(1).toByteArray())!!.samples.single().metric)

        val bed = dec(0x4F, LeWriter(12).u32(T0).u32(T0 + 10).u32(T0 + 28_800).toByteArray())!!.samples.single()
        assertEquals(Metric.BEDTIME, bed.metric)
        assertEquals((T0 + 10) * 1000, bed.tsUtcMs)
        assertEquals((T0 + 28_800) * 1000, bed.endUtcMs)
    }

    @Test
    fun `feature hr 1hz drops only hr 0 with quality 0`() {
        assertTrue(dec(0x50, LeWriter(6).u32(T0).u8(0).u8(0).toByteArray())!!.samples.isEmpty())
        val good = dec(0x50, LeWriter(6).u32(T0).u8(70).u8(1).toByteArray())!!.samples.single()
        assertEquals(70.0, good.value)
        assertEquals(100, good.quality)
        assertEquals(XalgoSeqSlot.HR_1HZ, good.seq)
        val lowQ = dec(0x50, LeWriter(6).u32(T0).u8(66).u8(0).toByteArray())!!.samples.single()
        assertEquals(0, lowQ.quality)
        assertEquals(66.0, lowQ.value)
    }

    @Test
    fun `device event 0x60 has a note and no samples`() {
        val r = dec(0x60, LeWriter(9).u32(T0).u8(0x08).u32(3).toByteArray())!!
        assertTrue(r.samples.isEmpty())
        assertEquals("STORAGE_OVERFLOW", r.note!!["event"])
        assertEquals(T0, r.note!!["ts_utc"])
        val rtcInvalid = dec(0x60, LeWriter(9).u32(0).u8(0x07).u32(0).toByteArray())!!
        assertNull(rtcInvalid.note!!["ts_utc"])
    }

    @Test
    fun `raw only types, wrong length and unknown types return null`() {
        assertNull(dec(0x41, ByteArray(10))) // IBI
        assertNull(dec(0x48, ByteArray(26))) // GAIT
        assertNull(dec(0x4D, ByteArray(6))) // HF_TEMP
        assertNull(dec(0, ByteArray(6)))
        assertNull(dec(0x30, ByteArray(5)))
        assertNull(dec(0x4B, ByteArray(7)))
    }

    @Test
    fun `record length table`() {
        assertEquals(5, XalgoHistoryDecoder.v116RecordLen(0))
        assertEquals(8, XalgoHistoryDecoder.v116RecordLen(3))
        assertEquals(20, XalgoHistoryDecoder.v116RecordLen(17))
        assertEquals(458, XalgoHistoryDecoder.v116RecordLen(16))
        assertEquals(5, XalgoHistoryDecoder.v116RecordLen(0x42))
        assertEquals(6, XalgoHistoryDecoder.v116RecordLen(0x50))
        assertEquals(9, XalgoHistoryDecoder.v116RecordLen(0x60))
        assertNull(XalgoHistoryDecoder.v116RecordLen(0x30))
    }

    @Test
    fun `local time stamps are shifted back to utc`() {
        val s = dec(0, hrRec(T0 + 8 * 3600, 60), ctx(8 * 3600))!!.samples.single()
        assertEquals(T0 * 1000, s.tsUtcMs)
    }
}

class V115DecoderTest {
    private val dayTs = T0 - T0 % 86_400

    @Test
    fun `hr frame with two days parses completely`() {
        val frame = v115Frame(
            0,
            listOf(
                dayTs to listOf(hrRec(T0, 60), hrRec(T0 + 60, 61)),
                dayTs + 86_400 to listOf(hrRec(T0 + 86_400, 62)),
            ),
        )
        val p = XalgoV115Decoder.parse(frame, ctx())!!
        assertTrue(p.layoutOk)
        assertEquals(2, p.days)
        assertEquals(3, p.samples.size)
        assertEquals(T0 + 86_400, p.maxTs)
    }

    @Test
    fun `temperature and raw temperature frames`() {
        val t3 = XalgoV115Decoder.parse(v115Frame(3, listOf(dayTs to listOf(tempRec(T0, 3650)))), ctx())!!
        assertTrue(t3.layoutOk)
        assertEquals(36.5, t3.samples.single().value!!, 1e-9)
        val t17 = XalgoV115Decoder.parse(
            v115Frame(17, listOf(dayTs to listOf(tempRaw17Rec(T0, 3000, 1, 2, 3600)))), ctx(),
        )!!
        assertTrue(t17.layoutOk)
        assertEquals(3, t17.samples.size)
    }

    @Test
    fun `ppg frame uses 8 plus 18n bytes per item`() {
        val item = LeWriter(64).u32(T0).u8(1).u8(70).u8(0).u8(2).bytes(ByteArray(36)).toByteArray()
        val p = XalgoV115Decoder.parse(v115Frame(16, listOf(dayTs to listOf(item))), ctx())!!
        assertTrue(p.layoutOk)
        assertEquals(1, p.waveforms.size)
        assertEquals(70.0, p.samples.single().value)
    }

    @Test
    fun `truncated or trailing bytes make layout not ok`() {
        val frame = v115Frame(0, listOf(dayTs to listOf(hrRec(T0, 60), hrRec(T0 + 1, 61))))
        assertFalse(XalgoV115Decoder.parse(frame.copyOf(frame.size - 2), ctx())!!.layoutOk)
        assertFalse(XalgoV115Decoder.parse(frame + byteArrayOf(0), ctx())!!.layoutOk)
        // 声明 2 天，只有 1 天
        val oneDay = v115Frame(0, listOf(dayTs to listOf(hrRec(T0, 60)))).also { it[1] = 2 }
        assertFalse(XalgoV115Decoder.parse(oneDay, ctx())!!.layoutOk)
    }

    @Test
    fun `raw only types are accepted without decoding and unknown types are not ok`() {
        val raw = byteArrayOf(4, 1, 0, 0, 9, 9, 9)
        val p = XalgoV115Decoder.parse(raw, ctx())!!
        assertTrue(p.layoutOk)
        assertTrue(p.samples.isEmpty())
        assertFalse(XalgoV115Decoder.parse(byteArrayOf(9, 1, 0, 0), ctx())!!.layoutOk)
        assertNull(XalgoV115Decoder.parse(byteArrayOf(0, 1), ctx()))
    }

    @Test
    fun `local time stamps in the frame are shifted back`() {
        val frame = v115Frame(0, listOf(dayTs to listOf(hrRec(T0 + 8 * 3600, 60))))
        val p = XalgoV115Decoder.parse(frame, ctx(8 * 3600))!!
        assertEquals(T0 * 1000, p.samples.single().tsUtcMs)
    }
}

class StreamDecoderTest {
    private fun feature(featType: Int, recLen: Int, recs: List<ByteArray>, eight: Boolean): ByteArray {
        val w = LeWriter(64).u8(1).u16(5).u8(featType).u8(recLen).u16(recs.size)
        if (eight) w.u8(0)
        recs.forEach { w.bytes(it) }
        return w.toByteArray()
    }

    private val hrs = listOf(hrRec(T0, 60), hrRec(T0 + 1, 61))

    @Test
    fun `header 7 and 8 byte layouts are selected by the configured mode`() {
        val d8 = feature(0x02, 5, hrs, eight = true)
        val d7 = feature(0x02, 5, hrs, eight = false)
        assertTrue(XalgoStreamDecoder.parseFeature(d8, FeatureHeaderMode.EIGHT) is FeatureParse.Ok)
        assertTrue(XalgoStreamDecoder.parseFeature(d7, FeatureHeaderMode.SEVEN) is FeatureParse.Ok)
        val bad = XalgoStreamDecoder.parseFeature(d8, FeatureHeaderMode.SEVEN) as FeatureParse.Bad
        assertTrue(bad.otherLayoutValidates)
        assertTrue(XalgoStreamDecoder.parseFeature(d7, FeatureHeaderMode.EIGHT) is FeatureParse.Bad)
        assertEquals(8, (XalgoStreamDecoder.parseFeature(d8, FeatureHeaderMode.AUTO) as FeatureParse.Ok).headerLen)
        assertEquals(7, (XalgoStreamDecoder.parseFeature(d7, FeatureHeaderMode.AUTO) as FeatureParse.Ok).headerLen)
    }

    private fun decode(data: ByteArray, mode: Int?, cfg: StreamConfig = StreamConfig(), hm: FeatureHeaderMode = FeatureHeaderMode.EIGHT) =
        XalgoStreamDecoder.decode(data, mode, "cmd_06_key_02", 7, 1_000, NOW_MS, cfg, hm)

    @Test
    fun `feature chunk yields raw packet samples and waveform`() {
        val chunk = decode(feature(0x02, 5, hrs, true), 2)
        assertEquals(1, chunk.rawPackets.size)
        assertEquals("cmd_06_key_02_feature_02", chunk.rawPackets[0].kind)
        assertNotNull(chunk.rawPackets[0].decodedJson)
        assertEquals(2, chunk.samples.size)
        assertTrue(chunk.samples.all { it.metric == Metric.HR && it.rawIndex == 0 && it.seq == XalgoSeqSlot.HR_FEATURE })
        assertEquals(WaveformKind.XALGO_SLEEP_FEATURE, chunk.rawWaveforms.single().kind)
    }

    @Test
    fun `layout that does not validate keeps only the raw packet`() {
        val chunk = decode(feature(0x02, 5, hrs, false), 2) // 默认 EIGHT，实际 SEVEN
        assertTrue(chunk.samples.isEmpty())
        assertTrue(chunk.rawPackets.single().kind.endsWith("_feature_unparsed"))
        assertNull(chunk.rawPackets.single().decodedJson)
    }

    @Test
    fun `raw stream is a waveform only`() {
        val raw = ByteArray(495) { it.toByte() }
        val c1 = decode(raw, 1)
        assertEquals(WaveformKind.XALGO_SLEEP_RAW, c1.rawWaveforms.single().kind)
        assertTrue(c1.samples.isEmpty())
        assertTrue(c1.rawPackets.isEmpty())
        // 旧 FF 32 的 MODE 定义矛盾：不依赖 declaredMode，按长度区分
        assertEquals(WaveformKind.XALGO_SLEEP_RAW, decode(raw, null).rawWaveforms.single().kind)
        val bad = decode(ByteArray(494), 1)
        assertTrue(bad.rawPackets.single().kind.endsWith("_raw_badlen"))
        assertTrue(decode(raw, 1, StreamConfig(includeRaw = false)).rawWaveforms.isEmpty())
        assertFalse(decode(feature(0x02, 5, hrs, true), 2, StreamConfig(includeFeature = false)).rawPackets.isNotEmpty())
    }
}
