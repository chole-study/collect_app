package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.*

/** Source-defined proto 2 only. Old proto 1 must keep its separate decoder. */
internal object ApolloR18StreamDecoder {
    fun decode(data: ByteArray, kind: String, deviceId: Long, host: Long, now: Long, config: StreamConfig): StreamChunk {
        val raw = ApolloR18Protocol.streamRaw(data)
        val feature = ApolloR18Protocol.feature(data)
        if ((raw != null && !config.includeRaw) || (feature != null && !config.includeFeature)) return StreamChunk()
        val protoVer = data.getOrNull(1)?.let { it.toInt() and 255 }
        val json = jsonOf("profile" to ApolloR18Protocol.PROFILE, "proto_ver" to protoVer,
            "expected_proto_ver" to (protoVer?.takeIf { it in 2..3 } ?: 2),
            "layout_valid" to (raw != null || feature != null), "session_id" to (raw?.session ?: feature?.session),
            "feat_type" to feature?.type, "rec_len" to feature?.recordBytes, "count" to feature?.records?.size,
            "seq" to raw?.seq, "sample_index" to raw?.sampleIndex, "flags" to raw?.flags,
            "drop_count" to raw?.dropCount)
        val packet = RawPacket(deviceId = deviceId, hostUtcMs = host, kind = kind + "_apollo_r18_v2",
            deviceTs = raw?.timestamp?.toString(), deviceTsUtcMs = raw?.timestamp?.times(1000),
            payload = data.copyOf(), decodedJson = json, decoderVersion = ApolloR18Protocol.PROFILE)
        // All features, including sample-index IBI and not-yet-normalized diagnostic records, remain in raw storage/export.
        val samples = ArrayList<Sample>()
        val ctx = DecodeContext(deviceId, 0, host, now)
        if (raw != null && config.includeFeature && ctx.plausible(raw.timestamp)) {
            val rawExtra = jsonOf("profile" to ApolloR18Protocol.PROFILE, "session_id" to raw.session, "source" to "stream_raw_temp")
            for (t in raw.temperatures) {
                if (t.skinC > 0.0 && t.skinC != Short.MIN_VALUE / 100.0) {
                    val tsSec = raw.timestamp + (t.offsetMs / 1000)
                    samples += ctx.sample(Metric.SKIN_TEMP, tsSec, XalgoSeqSlot.SKIN_TEMP_RAW17, t.skinC, extra = rawExtra)
                }
            }
        }
        if (feature != null && config.includeFeature) {
            val records = feature.records
            // IBI's first u32 is peak_sample_index, never a Unix timestamp.
            if (feature.type != 1 && records.all { ctx.plausible(it.u32(0)) }) {
                for (r in records) {
                    val t = r.u32(0)
                    val slot = when(feature.type) { 2 -> XalgoSeqSlot.HR_FEATURE; 3 -> XalgoSeqSlot.HRV_FEATURE
                        4 -> XalgoSeqSlot.SPO2_FEATURE; 10 -> XalgoSeqSlot.STEP_FEATURE
                        11 -> XalgoSeqSlot.CALORIE_FEATURE_0B; 12 -> XalgoSeqSlot.SKIN_TEMP_FEATURE
                        16 -> XalgoSeqSlot.HR_1HZ; else -> 100+feature.type }
                    val extra = jsonOf("profile" to ApolloR18Protocol.PROFILE, "session_id" to feature.session,
                        "feat_type" to feature.type, "source" to "stream_feature_v2",
                        "quality_source_raw" to (if(feature.type==27) r.u16(6) else null),
                        "quality_scale_divisor" to (if(feature.type==27) 10 else null))
                    fun add(m: Metric, v: Double, v2: Double? = null, q: Int? = null) {
                        samples += ctx.sample(m, t, slot, v, v2, q?.takeIf { it in 0..100 }, extra)
                    }
                    when (feature.type) {
                        2 -> if (r.u8(4) > 0) add(Metric.HR, r.u8(4).toDouble())
                        3 -> add(Metric.HRV_RMSSD, r.u16(4).toDouble())
                        4 -> if (r.u8(4) in 1..100) add(Metric.SPO2_PCT, r.u8(4).toDouble())
                        10 -> { add(Metric.STEPS, r.u32(4).toDouble()) }
                        11 -> add(Metric.CALORIE, r.u16(4) / 1000.0, q = r.u8(7))
                        12 -> ApolloR18Protocol.i16(r,4).takeUnless { it == 0 || it == Short.MIN_VALUE.toInt() }
                            ?.let { add(Metric.SKIN_TEMP, it / 100.0) }
                        16 -> if (r.u8(4) > 0 && r.u8(5) == 1) add(Metric.HR, r.u8(4).toDouble(), q = 100)
                        18 -> if (r.u8(4) > 0 && r.u8(5) in 1..2 && r.u8(11) == 2)
                            add(Metric.HR, r.u8(4).toDouble(), q = r.u8(6))
                        21 -> if (r.u16(4) > 0) add(Metric.HRV_RMSSD, r.u16(4).toDouble())
                        27 -> if (r.u8(4) in 1..100) add(Metric.SPO2_PCT, r.u8(4).toDouble(),
                            q = r.u16(6).takeIf { it in 0..1000 }?.div(10))
                        28 -> if (r.u8(4) > 0) add(Metric.MET, r.u8(4) / 10.0)
                    }
                }
            }
        }
        return StreamChunk(rawPackets = listOf(packet), samples = samples,
            rawWaveforms = if (raw != null && config.includeRaw) listOf(WaveformChunk(deviceId, WaveformKind.XALGO_SLEEP_RAW, host, data.copyOf())) else emptyList())
    }
}
