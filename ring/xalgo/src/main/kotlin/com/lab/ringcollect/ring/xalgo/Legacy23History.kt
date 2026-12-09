package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.ApolloR18Protocol

/** One firmware day: seq 0 is a header; seq 1.. are an unaligned record byte stream. */
internal object Legacy23History {
    val TYPES = listOf(0, 1, 3, 16, 17)
    const val MAX_PACKETS = 2048
    const val MAX_BYTES = 2 * 1024 * 1024
    data class Part(val seq: Int, val payload: ByteArray, val hostMs: Long)
    data class Result(val error: SyncError? = null, val samples: List<Sample> = emptyList(), val maxTs: Long? = null,
        val diagnostic: String? = null)

    fun decode(type: Int, parts: List<Part>, deviceId: Long, nowMs: Long, offsetSec: Int): Result {
        if (parts.isEmpty()) return Result(SyncError.TIMEOUT)
        if (parts.size > MAX_PACKETS || parts.sumOf { it.payload.size.toLong() } > MAX_BYTES) return Result(SyncError.PROTOCOL_ERROR)
        val h = parts[0].payload
        if (parts[0].seq != 0 || h.size !in listOf(4, 12) || h.u8(0) != type) return Result(SyncError.PROTOCOL_ERROR)
        if (h.size == 4) return if (h.u8(1) == 0 && parts.size == 1) Result() else Result(SyncError.PROTOCOL_ERROR)
        if (h.u8(1) != 1) return Result(SyncError.PROTOCOL_ERROR)
        parts.forEachIndexed { i, p ->
            if (p.seq != i || (i > 0 && (p.payload.isEmpty() || p.payload.size > 1024))) return Result(SyncError.PROTOCOL_ERROR)
        }
        val count = h.u16(8)
        val bytes = parts.drop(1).flatMap { it.payload.asIterable() }.toByteArray()
        val sizes = when (type) { 0 -> listOf(5, 6); 1 -> listOf(5); 3 -> listOf(6)
            16 -> listOf(ApolloR18Protocol.HISTORY_PPG_BYTES); 17 -> listOf(ApolloR18Protocol.HISTORY_TEMP_BYTES)
            else -> emptyList() }
        // Legacy raw layouts are pinned to firmware source, never borrowed from typed24.
        if (sizes.isEmpty()) return Result(SyncError.PROTOCOL_ERROR)
        if (count == 0) return if (bytes.isEmpty()) Result() else Result(SyncError.PROTOCOL_ERROR)
        val candidates = sizes.filter { count.toLong() * it == bytes.size.toLong() }
        if (candidates.size != 1) return Result(if (bytes.size < count * sizes.min()) SyncError.BATCH_INCOMPLETE else SyncError.PROTOCOL_ERROR)
        val wireSize = candidates.single()
        val timestampContext = DecodeContext(deviceId, 0, parts.first().hostMs, nowMs, offsetSec)
        val dayStart = h.u32(4)
        val size = if (type == 0 && wireSize == 6 &&
            (count * 5 until bytes.size).all { bytes.u8(it) == 0xff } &&
            (0 until count).any { !timestampContext.plausible(bytes.u32(it * 6)) } &&
            (0 until count).all {
                val timestamp = bytes.u32(it * 5)
                timestamp in dayStart until dayStart + 86_400 && timestampContext.plausible(timestamp)
            }
        ) {
            // 9.99.32 can report six bytes per slot while packing five-byte HR records
            // contiguously. The unused tail contains erased flash bytes.
            5
        } else {
            wireSize
        }
        val starts = ArrayList<Int>(); var end = 0
        parts.drop(1).forEach { starts += end; end += it.payload.size }
        val samples = ArrayList<Sample>(); var maxTs: Long? = null
        repeat(count) { record ->
            val start = record * size; val finish = start + size - 1
            val first = starts.indexOfLast { it <= start } + 1
            val last = starts.indexOfLast { it <= finish } + 1
            val ctx = DecodeContext(deviceId, first, parts[first].hostMs, nowMs, offsetSec)
            val ts = bytes.u32(start)
            // Width agreement alone cannot establish an unknown firmware's field order.
            // One invalid timestamp invalidates the complete day; never publish a plausible subset.
            if (!ctx.plausible(ts)) return Result(SyncError.PROTOCOL_ERROR, diagnostic = "record_layout_or_timestamp_unverified")
            val rawRecord = when (type) {
                16 -> ApolloR18Protocol.historyPpg(bytes.copyOfRange(start, start + size))
                17 -> ApolloR18Protocol.historyTemperature(bytes.copyOfRange(start, start + size))
                else -> null
            }
            if (type in listOf(16,17) && rawRecord == null)
                return Result(SyncError.PROTOCOL_ERROR, diagnostic = "apollo_r18_raw_layout_invalid")
            if (maxTs == null || ts > maxTs!!) maxTs = ts
            val extra = "{\"legacy23\":true,\"raw_frame_start\":$first,\"raw_frame_end\":$last" +
                ",\"source_type\":$type,\"recordLayout\":\"legacy23_type${type}_${size}byte\"" +
                (if (type == 0 && size == 6) ",\"duration_s\":${bytes.u8(start + 5)}" else "") +
                (if (type == 3) ",\"unit\":\"degC\",\"physicalMeaning\":\"estimated_core_temp\"" else "") + "}"
            when (type) {
                0 -> samples += ctx.sample(Metric.HR, ts, XalgoSeqSlot.HR_TYPE0, bytes.u8(start + 4).toDouble(), extra = extra)
                1 -> samples += ctx.sample(Metric.SPO2_PCT, ts, XalgoSeqSlot.SPO2_TYPE1, bytes.u8(start + 4).toDouble(), extra = extra)
                3 -> samples += ctx.sample(Metric.CORE_TEMP, ts, 0, bytes.u16(start + 4) / 100.0, extra = extra)
                17 -> {
                    val t = requireNotNull(rawRecord).temperatures.single()
                    val metadata = extra.dropLast(1) + ",\"profile\":\"${ApolloR18Protocol.PROFILE}\"}"
                    samples += ctx.sample(Metric.SKIN_TEMP, ts, 1, t.skinC, extra = metadata)
                    samples += ctx.sample(Metric.HEAT_FLUX, ts, 1, t.heatUv, t.heatRaw.toDouble(), extra = metadata)
                    samples += ctx.sample(Metric.CORE_TEMP, ts, 1, t.coreC, extra = metadata)
                }
            }
        }
        return Result(samples = samples, maxTs = maxTs)
    }
}
