package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.WaveformChunk

/** V1.15 一帧历史数据（`04 04` 应答）的解析结果。 */
internal class V115FrameParse(
    val type: Int,
    /** 帧头声明的天数。 */
    val days: Int,
    /** 整帧恰好按声明的天数/点数消费完。false = 截断、跨帧续传或格式不符 → 不允许据此确认。 */
    val layoutOk: Boolean,
    val samples: List<Sample>,
    val waveforms: List<WaveformChunk>,
    /** 解出的记录里最大的设备时间戳（原值）；用作 V1.15 游标；没有则用天时间戳。 */
    val maxTs: Long?,
    val invalidTsRecords: Int,
)

/**
 * V1.15 `04 04` 应答：`type u8 | count(天数) u8 | reserve u16 | day × count`，
 * 每天 `timestamp u32 | n u16 | reserve u16 | n 条记录`（PDF §2.4.4）。
 *
 * HRV(2)、步数(4)、睡眠(5) 无格式（#9）：只数天数、不拆记录，调用方只存原始包。
 */
internal object XalgoV115Decoder {

    private fun itemLen(type: Int): Int? = when (type) {
        XalgoHistoryType.HR, XalgoHistoryType.SPO2 -> 5
        XalgoHistoryType.TEMP -> 8
        XalgoHistoryType.TEMP_RAW -> 20
        else -> null
    }

    fun parse(data: ByteArray, ctx: DecodeContext): V115FrameParse? {
        if (data.size < 4) return null
        val type = data.u8(0)
        val days = data.u8(1)
        if (type in XalgoAssumptions.V115_RAW_ONLY_TYPES) {
            return V115FrameParse(type, days, true, emptyList(), emptyList(), null, 0)
        }
        val fixed = itemLen(type)
        if (fixed == null && type != XalgoHistoryType.PPG_RAW) {
            return V115FrameParse(type, days, false, emptyList(), emptyList(), null, 0)
        }
        val samples = ArrayList<Sample>()
        val waves = ArrayList<WaveformChunk>()
        var maxTs: Long? = null
        var invalid = 0
        var layoutOk = true
        var off = 4
        outer@ for (d in 0 until days) {
            if (off + 8 > data.size) { layoutOk = false; break }
            val dayTs = data.u32(off)
            val n = data.u16(off + 4)
            off += 8
            if (maxTs == null || dayTs > maxTs) maxTs = dayTs
            for (i in 0 until n) {
                val len = fixed ?: run {
                    if (off + 8 > data.size) -1 else 8 + 18 * data.u8(off + 7)
                }
                if (len < 0 || off + len > data.size) { layoutOk = false; break@outer }
                val rec = XalgoHistoryDecoder.decodeRecord(type, data.copyOfRange(off, off + len), ctx)
                off += len
                if (rec == null) { layoutOk = false; break@outer }
                if (rec.skippedInvalidTs) invalid++
                samples += rec.samples
                waves += rec.waveforms
                val ts = data.u32(off - len)
                if (ctx.plausible(ts) && (maxTs == null || ts > maxTs)) maxTs = ts
            }
        }
        if (layoutOk && off != data.size) layoutOk = false
        return V115FrameParse(type, days, layoutOk, samples, waves, maxTs, invalid)
    }
}
