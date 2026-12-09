package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.WaveformChunk
import com.lab.ringcollect.core.model.WaveformKind

/** 解码上下文。 */
internal class DecodeContext(
    val deviceId: Long,
    /** 样本指向的原始包在同批 `rawPackets` 中的下标（D5 第 3 条）。 */
    val rawIndex: Int?,
    val hostUtcMs: Long,
    val nowMs: Long,
    /** 设备时间戳相对 UTC 的偏移秒数：UTC 解释为 0；V1.15 判定为本地时间时为时区偏移。 */
    val tsOffsetSec: Int = 0,
) {
    fun utcSec(ts: Long): Long = ts - tsOffsetSec

    fun plausible(ts: Long): Boolean {
        val u = utcSec(ts)
        return u >= XalgoAssumptions.MIN_PLAUSIBLE_TS_SEC && u <= nowMs / 1000 + XalgoAssumptions.MAX_FUTURE_SKEW_SEC
    }

    fun sample(
        metric: Metric,
        ts: Long,
        slot: Int,
        value: Double?,
        value2: Double? = null,
        quality: Int? = null,
        extra: String? = null,
        endUtcMs: Long? = null,
    ) = Sample(
        deviceId = deviceId,
        metric = metric,
        tsUtcMs = utcSec(ts) * 1000L,
        seq = slot,
        value = value,
        value2 = value2,
        endUtcMs = endUtcMs,
        quality = quality,
        extraJson = extra,
        rawIndex = rawIndex,
    )
}

/** 单条记录的解码结果。[skippedInvalidTs] = 时间戳不合理（含 RTC 无效的 0），只留原始包。 */
internal class RecordDecode(
    val samples: List<Sample> = emptyList(),
    val waveforms: List<WaveformChunk> = emptyList(),
    val skippedInvalidTs: Boolean = false,
    /** 仅设备事件等：不进 `sample` 但有可读的解码内容。 */
    val note: Map<String, Any?>? = null,
)

/**
 * 历史/特征记录解码（纯函数）。一份实现同时服务：
 * - V1.16 历史：`0x40 + feat_type` 与旧类型 0/1/2/3/4/16/17（载荷格式沿用 V1.15，草案 §6.1.1 / §6.2）
 * - 实时 FEATURE 流（[XalgoStreamDecoder]）：同一份记录格式
 *
 * 未知类型、长度不符 → 返回 null（调用方只存原始包，`decoded_json=NULL`）。
 */
internal object XalgoHistoryDecoder {

    const val VERSION_V116 = "1.16-a"
    const val VERSION_V115 = "1.15-a"

    // ------------------------------------------------------------------ 记录长度表

    /** FEATURE 记录长度（V1.15 PDF §2.255.50.2 的 rec_len）。 */
    fun featureRecLen(featType: Int): Int? = when (featType) {
        XalgoFeature.IBI -> 10
        XalgoFeature.HR -> 5
        XalgoFeature.HRV -> 6
        XalgoFeature.SPO2 -> 5
        XalgoFeature.ACM -> 10
        XalgoFeature.MOTION -> 14
        XalgoFeature.ANGLEZ -> 10
        XalgoFeature.GAIT -> 26
        XalgoFeature.MET -> 12
        XalgoFeature.STEP -> 16
        XalgoFeature.CALORIE -> 8
        XalgoFeature.SKIN_TEMP -> 6
        XalgoFeature.HF_TEMP -> 6
        XalgoFeature.WEAR -> 5
        XalgoFeature.BEDTIME -> 12
        XalgoFeature.HR_1HZ -> 6
        else -> null
    }

    /** V1.16 历史记录载荷长度（不含 `record_seq`）。未知类型返回 null。PPG 原始(16)按默认 25 点。 */
    fun v116RecordLen(type: Int): Int? = when {
        type == XalgoHistoryType.HR || type == XalgoHistoryType.SPO2 -> 5
        type == XalgoHistoryType.HRV -> 6
        type == XalgoHistoryType.TEMP -> 8
        type == XalgoHistoryType.STEP -> 16
        type == XalgoHistoryType.PPG_RAW -> ppgRecordLen(XalgoAssumptions.PPG_RAW_POINTS_DEFAULT)
        type == XalgoHistoryType.TEMP_RAW -> 20
        type == XalgoHistoryType.DEVICE_EVENT -> 9
        type == 0x61 -> 18
        XalgoHistoryType.isFeature(type) -> featureRecLen(XalgoHistoryType.featType(type))
        else -> null
    }

    private fun ppgRecordLen(points: Int) = 4 + 1 + 2 + 1 + points * (12 + 6)

    // ------------------------------------------------------------------ 单条记录

    /**
     * 解码一条记录载荷（不含 `record_seq`）。[type] 为历史类型编码。
     * V1.15 不认识的类型（2/4/5）由调用方根据 [XalgoAssumptions.V115_RAW_ONLY_TYPES] 先行排除，不会进到这里。
     */
    fun decodeRecord(type: Int, p: ByteArray, ctx: DecodeContext): RecordDecode? {
        return when {
            type == XalgoHistoryType.HR -> decodeHrLike(p, ctx, Metric.HR, XalgoSeqSlot.HR_TYPE0)
            type == XalgoHistoryType.SPO2 -> decodeHrLike(p, ctx, Metric.SPO2_PCT, XalgoSeqSlot.SPO2_TYPE1)
            type == XalgoHistoryType.HRV -> hrv(p, ctx, XalgoSeqSlot.HRV_TYPE2)
            type == XalgoHistoryType.TEMP -> temp3(p, ctx)
            type == XalgoHistoryType.STEP -> step(p, ctx, XalgoSeqSlot.STEP_TYPE4)
            type == XalgoHistoryType.PPG_RAW -> ppgRaw(p, ctx)
            type == XalgoHistoryType.TEMP_RAW -> tempRaw17(p, ctx)
            type == XalgoHistoryType.DEVICE_EVENT -> deviceEvent(p, ctx)
            XalgoHistoryType.isFeature(type) -> decodeFeature(XalgoHistoryType.featType(type), p, ctx)
            else -> null
        }
    }

    /** FEATURE 记录（历史 `0x40+feat` 与实时流共用）。 */
    fun decodeFeature(featType: Int, p: ByteArray, ctx: DecodeContext): RecordDecode? {
        val expected = featureRecLen(featType) ?: return null
        if (p.size != expected) return null
        return when (featType) {
            XalgoFeature.HR -> decodeHrLike(p, ctx, Metric.HR, XalgoSeqSlot.HR_FEATURE)
            XalgoFeature.HRV -> hrv(p, ctx, XalgoSeqSlot.HRV_FEATURE)
            XalgoFeature.SPO2 -> decodeHrLike(p, ctx, Metric.SPO2_PCT, XalgoSeqSlot.SPO2_FEATURE)
            XalgoFeature.ACM -> acm(p, ctx)
            XalgoFeature.MOTION -> motion(p, ctx)
            XalgoFeature.ANGLEZ -> anglez(p, ctx)
            XalgoFeature.MET -> met(p, ctx)
            XalgoFeature.STEP -> step(p, ctx, XalgoSeqSlot.STEP_FEATURE)
            XalgoFeature.CALORIE -> calorie0b(p, ctx)
            XalgoFeature.SKIN_TEMP -> skinTemp0c(p, ctx)
            XalgoFeature.WEAR -> wear(p, ctx)
            XalgoFeature.BEDTIME -> bedtime(p, ctx)
            XalgoFeature.HR_1HZ -> hr1hz(p, ctx)
            // IBI：时间锚方案未冻结（草案 §6.1）；GAIT / HF_TEMP：契约 §3.1 没有对应指标 → 只存原始包
            else -> null
        }
    }

    private fun invalid() = RecordDecode(skippedInvalidTs = true)

    /** `ts u32 + value u8`：心率（类型 0 / 特征 0x02）、血氧（类型 1 / 特征 0x04）。0 也是源数据，照存。 */
    private fun decodeHrLike(p: ByteArray, ctx: DecodeContext, metric: Metric, slot: Int): RecordDecode? {
        if (p.size != 5) return null
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(listOf(ctx.sample(metric, ts, slot, p.u8(4).toDouble())))
    }

    private fun hrv(p: ByteArray, ctx: DecodeContext, slot: Int): RecordDecode? {
        if (p.size != 6) return null
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(listOf(ctx.sample(Metric.HRV_RMSSD, ts, slot, p.u16(4).toDouble())))
    }

    /** 类型 3 体温：`ts u32, temp i32 (0.01°C)`。 */
    private fun temp3(p: ByteArray, ctx: DecodeContext): RecordDecode? {
        if (p.size != 8) return null
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(listOf(ctx.sample(Metric.SKIN_TEMP, ts, XalgoSeqSlot.SKIN_TEMP_TYPE3, p.i32(4) / 100.0)))
    }

    /** 步数增量：`ts, step u32, distance u32, calorie u32`（类型 4 与特征 0x0A 同格式）。含 0 也写。 */
    private fun step(p: ByteArray, ctx: DecodeContext, slot: Int): RecordDecode? {
        if (p.size != 16) return null
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(
            listOf(
                ctx.sample(Metric.STEPS, ts, slot, p.u32(4).toDouble()),
                ctx.sample(Metric.DISTANCE, ts, slot, p.u32(8).toDouble()),
                ctx.sample(Metric.CALORIE, ts, slot, p.u32(12).toDouble()),
            ),
        )
    }

    /** 类型 17 体温原始：`ts, skin i32, flux_raw i32, flux_volt i32 (0.01µV), body i32`（契约 §11.3）。 */
    private fun tempRaw17(p: ByteArray, ctx: DecodeContext): RecordDecode? {
        if (p.size != 20) return null
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(
            listOf(
                ctx.sample(Metric.SKIN_TEMP, ts, XalgoSeqSlot.SKIN_TEMP_RAW17, p.i32(4) / 100.0),
                ctx.sample(Metric.HEAT_FLUX, ts, 0, p.i32(12) / 100.0, value2 = p.i32(8).toDouble()),
                ctx.sample(Metric.CORE_TEMP, ts, 0, p.i32(16) / 100.0),
            ),
        )
    }

    /**
     * 类型 16 PPG 原始：`ts u32, mode u8, result[2], count u8, red/ir/env int32×count, acc xyz int16×count`。
     * 整条原样进 [WaveformKind.XALGO_PPG_RAW]；`Result[0]` 在合理范围（1..250）时写 `HR`（契约 §11.3）。
     */
    private fun ppgRaw(p: ByteArray, ctx: DecodeContext): RecordDecode? {
        if (p.size < 8) return null
        val count = p.u8(7)
        if (p.size != ppgRecordLen(count)) return null
        val ts = p.u32(0)
        val wave = WaveformChunk(ctx.deviceId, WaveformKind.XALGO_PPG_RAW, ctx.hostUtcMs, p.copyOf())
        if (!ctx.plausible(ts)) return RecordDecode(waveforms = listOf(wave), skippedInvalidTs = true)
        val hr = p.u8(5)
        val samples = if (hr in 1..250) {
            listOf(
                ctx.sample(
                    Metric.HR, ts, XalgoSeqSlot.HR_PPG, hr.toDouble(),
                    extra = jsonOf("from" to "ppg_raw", "mode" to p.u8(4)),
                ),
            )
        } else {
            emptyList()
        }
        return RecordDecode(samples, listOf(wave))
    }

    private fun acm(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(
            listOf(
                ctx.sample(
                    Metric.ACM_MAD, ts, 0, p.u16(4).toDouble(), value2 = p.u16(6).toDouble(),
                    extra = jsonOf("mad_iqr" to p.u16(8)),
                ),
            ),
        )
    }

    /** MOTION：value=ENMO(mg)，value2=加速度标准差（g×1000 = mg）；其余字段进 extra_json。 */
    private fun motion(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        val hrMean = p.u8(12)
        return RecordDecode(
            listOf(
                ctx.sample(
                    Metric.MOTION, ts, 0, p.u16(6).toDouble(), value2 = p.u16(4).toDouble(),
                    extra = jsonOf(
                        "acc_jerk" to p.u16(8),
                        "acc_peak_count" to p.u16(10),
                        "hr_mean" to if (hrMean == 0xFF) null else hrMean,
                        "hr_quality" to p.u8(13),
                    ),
                ),
            ),
        )
    }

    private fun anglez(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(
            listOf(
                ctx.sample(
                    Metric.ANGLEZ, ts, 0, p.i16(4) / 100.0,
                    extra = jsonOf("danglez_max" to p.i16(6) / 100.0, "danglez_iqr" to p.i16(8) / 100.0),
                ),
            ),
        )
    }

    /** MET：记录里只有四档时长，**没有 MET 数值**（协议问题）→ value=null，时长进 extra_json。 */
    private fun met(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(
            listOf(
                ctx.sample(
                    Metric.MET, ts, 0, null,
                    extra = jsonOf(
                        "sec_sedentary" to p.u16(4), "sec_light" to p.u16(6),
                        "sec_moderate" to p.u16(8), "sec_vigorous" to p.u16(10),
                    ),
                ),
            ),
        )
    }

    private fun calorie0b(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(
            listOf(
                ctx.sample(
                    Metric.CALORIE, ts, XalgoSeqSlot.CALORIE_FEATURE_0B, p.u16(4) / 1000.0,
                    extra = jsonOf("intensity_band" to p.u8(6), "hr_quality" to p.u8(7)),
                ),
            ),
        )
    }

    private fun skinTemp0c(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(listOf(ctx.sample(Metric.SKIN_TEMP, ts, XalgoSeqSlot.SKIN_TEMP_FEATURE, p.i16(4) / 100.0)))
    }

    /** WEAR：`wear_status` 枚举含义未定义，原值照存（契约 §3.1：1=佩戴，0=未戴，2=充电）。 */
    private fun wear(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        return RecordDecode(listOf(ctx.sample(Metric.WEAR, ts, 0, p.u8(4).toDouble())))
    }

    private fun bedtime(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val start = p.u32(4)
        val end = p.u32(8)
        if (!ctx.plausible(start) || !ctx.plausible(end)) return invalid()
        return RecordDecode(
            listOf(
                ctx.sample(
                    Metric.BEDTIME, start, 0, null,
                    endUtcMs = ctx.utcSec(end) * 1000L,
                    extra = jsonOf("rec_ts" to p.u32(0)),
                ),
            ),
        )
    }

    /** HR_1HZ：`ts, hr, quality(0=无效 1=有效)`。hr=0 且 quality=0 视为无效不产样本，其余照存（quality 1→100，0→0）。 */
    private fun hr1hz(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        if (!ctx.plausible(ts)) return invalid()
        val hr = p.u8(4)
        val q = p.u8(5)
        if (hr == 0 && q == 0) return RecordDecode()
        return RecordDecode(
            listOf(ctx.sample(Metric.HR, ts, XalgoSeqSlot.HR_1HZ, hr.toDouble(), quality = if (q != 0) 100 else 0)),
        )
    }

    /** 设备事件（0x60，草案 §6.3）：契约没有对应指标，只给 `decoded_json`。 */
    private fun deviceEvent(p: ByteArray, ctx: DecodeContext): RecordDecode {
        val ts = p.u32(0)
        val type = p.u8(4)
        val name = when (type) {
            0x01 -> "WEAR_ON"; 0x02 -> "WEAR_OFF"; 0x03 -> "CHARGE_START"; 0x04 -> "CHARGE_END"
            0x05 -> "REBOOT"; 0x06 -> "TIME_SET"; 0x07 -> "TIME_INVALID"; 0x08 -> "STORAGE_OVERFLOW"
            0x09 -> "LOW_BATTERY_SHUTDOWN"; 0x0A -> "FIRMWARE_UPGRADED"
            else -> "UNKNOWN_$type"
        }
        return RecordDecode(
            note = mapOf(
                "ts_utc" to if (ts == 0L) null else ctx.utcSec(ts),
                "event" to name,
                "value" to p.u32(5),
            ),
        )
    }
}
