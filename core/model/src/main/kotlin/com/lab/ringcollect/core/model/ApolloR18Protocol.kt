package com.lab.ringcollect.core.model

/** Wire contract pinned to apollo330p_pro/r18_pro c5826745 (firmware 1.00.27).
 * Layout recognition establishes a wire format, never the firmware actually flashed on a device.
 */
object ApolloR18Protocol {
    const val SOURCE_COMMIT = "c5826745"
    const val REFERENCE_VERSION = "1.00.27"
    const val PROFILE = "apollo330p_r18_c5826745"
    const val HISTORY_PPG_BYTES = 658
    const val HISTORY_TEMP_BYTES = 20
    const val STREAM_RAW_BYTES = 695
    data class Point(val offsetMs: Int, val red: Int, val ir: Int, val env: Int, val green: Int, val uv: Int,
        val x: Int, val y: Int, val z: Int)
    data class Temperature(val offsetMs: Int, val skinC: Double, val heatRaw: Int, val heatUv: Double,
        val coreC: Double? = null, val fluxRawCentiC: Int? = null)
    data class Raw(val timestamp: Long, val points: List<Point>, val temperatures: List<Temperature> = emptyList(),
        val session: Int? = null, val seq: Long? = null, val sampleIndex: Long? = null,
        val flags: Int? = null, val dropCount: Int? = null, val wear: Int? = null,
        val mode: Int? = null, val result0: Int? = null, val result1: Int? = null)
    data class Feature(val session: Int, val type: Int, val name: String, val recordBytes: Int, val records: List<ByteArray>)

    // xgd_algo_stream.h static assertions; mode is part of the 8-byte header, not an outer byte.
    val features = mapOf(
        1 to ("IBI" to 10), 2 to ("HR" to 5), 3 to ("HRV" to 6), 4 to ("SPO2" to 5),
        5 to ("ACM" to 10), 6 to ("MOTION" to 14), 7 to ("ANGLEZ" to 10), 8 to ("GAIT" to 26),
        9 to ("MET" to 12), 10 to ("STEP" to 16), 11 to ("CALORIE" to 8), 12 to ("SKIN_TEMP" to 6),
        13 to ("HF_TEMP" to 6), 14 to ("WEAR" to 5), 15 to ("BEDTIME_RESERVED" to 12),
        16 to ("HR_1HZ" to 6), 17 to ("AFE" to 26), 18 to ("PR_EX" to 12),
        19 to ("AFE_APPLY" to 40), 20 to ("MEAS_EVT" to 14), 21 to ("HRV_FULL" to 29),
        22 to ("ACC_INT" to 10), 23 to ("PPG_RIDGE" to 34), 24 to ("ACC_RIDGE" to 34),
        25 to ("MOVE_SPEC" to 44), 26 to ("MOVE_SUM" to 16), 27 to ("SPO2_EX" to 8),
        28 to ("MET_MIN" to 5), 29 to ("ACC_I2" to 16),
        30 to ("HUB_STATE" to 12), 31 to ("HUB_SESSION" to 14),
        32 to ("BEAT" to 12), 33 to ("WIN_HRV" to 20), 34 to ("SPO2_Q" to 14),
        35 to ("TEMP_WIN" to 16), 36 to ("STEP_MIN" to 8), 37 to ("ACM6" to 18),
        38 to ("EX_CAND" to 8), 39 to ("SEG_HDR" to 12), 40 to ("INFO" to 24),
    )
    fun feature(b: ByteArray): Feature? {
        if (b.size < 8 || u8(b, 0) != 1 || u8(b, 1) !in 2..3) return null
        val type = u8(b, 4); val spec = features[type] ?: return null
        val width = u8(b, 5); val count = u16(b, 6)
        if (width != spec.second || b.size.toLong() != 8L + width.toLong() * count) return null
        return Feature(u16(b, 2), type, spec.first, width, List(count) { b.copyOfRange(8 + it * width, 8 + (it + 1) * width) })
    }
    fun historyPpg(b: ByteArray): Raw? {
        if (b.size != HISTORY_PPG_BYTES || u8(b, 7) !in 1..25) return null
        return Raw(u32(b, 0), List(u8(b, 7)) { i ->
            Point(i * 40, i32(b, 8 + i * 4), i32(b, 108 + i * 4), i32(b, 208 + i * 4),
                i32(b, 308 + i * 4), i32(b, 408 + i * 4), i16(b, 508 + i * 2), i16(b, 558 + i * 2), i16(b, 608 + i * 2))
        }, mode = u8(b, 4), result0 = u8(b, 5), result1 = u8(b, 6))
    }
    fun historyTemperature(b: ByteArray): Raw? {
        if (b.size != HISTORY_TEMP_BYTES) return null
        return Raw(u32(b, 0), emptyList(), listOf(Temperature(0, i32(b, 4) / 100.0,
            i32(b, 8), i32(b, 12) / 100.0, coreC = i32(b, 16) / 100.0)))
    }
    fun streamRaw(b: ByteArray): Raw? {
        if (b.size != STREAM_RAW_BYTES || u8(b, 0) != 0 || u8(b, 1) !in 2..3 ||
            u8(b, 17) !in 0..25 || u8(b, 18) !in 0..2 || u8(b, 19) and 0xF0 != 0) return null
        val points = List(u8(b, 17)) { i -> val p = 21 + i * 20; val a = 521 + i * 6
            Point(i * 40, i32(b, p), i32(b, p + 4), i32(b, p + 8), i32(b, p + 12), i32(b, p + 16),
                i16(b, a), i16(b, a + 2), i16(b, a + 4)) }
        val temps = List(u8(b, 18)) { i -> val t = 671 + i * 12
            Temperature(i * 1000, i16(b, t) / 100.0, i32(b, t + 2), i32(b, t + 6) / 100.0,
                fluxRawCentiC = i16(b, t + 10)) }
        return Raw(u32(b, 8), points, temps, u16(b, 2), u32(b, 4), u32(b, 12),
            u8(b, 19), u8(b, 20), u8(b, 16))
    }
    fun u8(b: ByteArray, o: Int) = b[o].toInt() and 255
    fun u16(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8)
    fun i16(b: ByteArray, o: Int) = u16(b, o).toShort().toInt()
    fun i32(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8) or (u8(b, o + 2) shl 16) or (u8(b, o + 3) shl 24)
    fun u32(b: ByteArray, o: Int) = i32(b, o).toLong() and 0xffffffffL
}
