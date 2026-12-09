package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.StreamChunk
import com.lab.ringcollect.core.model.StreamConfig
import com.lab.ringcollect.core.model.WaveformChunk
import com.lab.ringcollect.core.model.WaveformKind
import com.lab.ringcollect.core.model.ApolloR18Protocol

/** FEATURE 包头解析结果。 */
internal sealed interface FeatureParse {
    class Ok(
        val protoVer: Int,
        val sessionId: Int,
        val featType: Int,
        val recLen: Int,
        val count: Int,
        val headerLen: Int,
        val flags: Int?,
        val records: ByteArray,
    ) : FeatureParse

    /** [otherLayoutValidates]：换另一种包头长度能通过算术校验，提示固件定稿后改 [XalgoAssumptions.FEATURE_HEADER_MODE]。 */
    class Bad(val reason: String, val otherLayoutValidates: Boolean) : FeatureParse
}

/**
 * 实时流解码：RAW（495 B 波形）与 FEATURE（包头 + records）。
 *
 * FEATURE 包头长度**不写死**：由 [FeatureHeaderMode] 决定（D4 第 4 项，固件定稿前不猜），
 * 字段偏移全部集中在 [parseFeature] 一处：
 * `proto_ver u8 @0 | session_id u16 @1 | feat_type u8 @3 | rec_len u8 @4 | count u16 @5 | [flags u8 @7]`。
 * 校验：`长度 == 头长 + rec_len × count` 且 `rec_len` 与 `feat_type` 预期一致，否则整包丢弃解码（原始包仍保留）。
 */
internal object XalgoStreamDecoder {

    private const val SEVEN = 7
    private const val EIGHT = 8

    class LegacyEnvelope(val payload: ByteArray, val sourceFormat: Boolean)
    fun legacyEnvelope(data: ByteArray, sourceProfile: Boolean): LegacyEnvelope {
        // FF32 old transport has an outer mode followed by proto1; source FF32 starts mode/proto2.
        val source = sourceProfile || (data.size >= 2 && data.u8(0) in 0..1 && data.u8(1) in 2..3)
        return LegacyEnvelope(if (source) data else data.copyOfRange(minOf(1,data.size),data.size),source)
    }

    fun parseFeature(data: ByteArray, mode: FeatureHeaderMode): FeatureParse {
        fun tryLayout(headerLen: Int): FeatureParse.Ok? {
            if (data.size < headerLen || data.u8(0) != 1) return null
            val featType = data.u8(3)
            val recLen = data.u8(4)
            val count = data.u16(5)
            if (data.size != headerLen + recLen * count) return null
            if (XalgoHistoryDecoder.featureRecLen(featType) != recLen) return null
            return FeatureParse.Ok(
                protoVer = data.u8(0),
                sessionId = data.u16(1),
                featType = featType,
                recLen = recLen,
                count = count,
                headerLen = headerLen,
                flags = if (headerLen == EIGHT) data.u8(7) else null,
                records = data.copyOfRange(headerLen, data.size),
            )
        }
        return when (mode) {
            FeatureHeaderMode.SEVEN -> tryLayout(SEVEN)
                ?: FeatureParse.Bad("feature layout mismatch (7)", tryLayout(EIGHT) != null)
            FeatureHeaderMode.EIGHT -> tryLayout(EIGHT)
                ?: FeatureParse.Bad("feature layout mismatch (8)", tryLayout(SEVEN) != null)
            FeatureHeaderMode.AUTO -> tryLayout(EIGHT) ?: tryLayout(SEVEN)
                ?: FeatureParse.Bad("feature layout mismatch (auto)", false)
        }
    }

    /**
     * 解一条实时流数据。
     * @param declaredMode `06 02` 的 stream_mode（1=RAW，2=FEATURE）；`FF 32` 的 MODE 定义矛盾（#14），传 null，按包长区分。
     * @param kindPrefix RawPacket.kind 前缀，如 `cmd_06_key_02`、`cmd_ff_key_32`。
     */
    fun decode(
        data: ByteArray,
        declaredMode: Int?,
        kindPrefix: String,
        deviceId: Long,
        hostUtcMs: Long,
        nowMs: Long,
        config: StreamConfig,
        headerMode: FeatureHeaderMode,
        apolloSourceProfile: Boolean = false,
    ): StreamChunk {
        // proto1/session_low=2 overlaps mode1/proto2: prefixes alone are insufficient.
        val sourceRaw = ApolloR18Protocol.streamRaw(data) != null
        val sourceFeature = ApolloR18Protocol.feature(data) != null
        if (!apolloSourceProfile && sourceFeature && parseFeature(data, headerMode) is FeatureParse.Ok)
            return StreamChunk(rawPackets = listOf(unparsed(kindPrefix + "_ambiguous_feature_layout",data,deviceId,hostUtcMs)))
        if (apolloSourceProfile || sourceRaw || sourceFeature) {
            return ApolloR18StreamDecoder.decode(data, kindPrefix, deviceId, hostUtcMs, nowMs, config)
        }
        val isRaw = when (declaredMode) {
            1 -> true
            2 -> false
            else -> data.size == XalgoAssumptions.RAW_STREAM_BYTES
        }
        if (isRaw) {
            if (data.size == XalgoAssumptions.RAW_STREAM_BYTES) {
                return if (config.includeRaw) {
                    StreamChunk(rawWaveforms = listOf(WaveformChunk(deviceId, WaveformKind.XALGO_SLEEP_RAW, hostUtcMs, data.copyOf())))
                } else {
                    StreamChunk()
                }
            }
            return StreamChunk(rawPackets = listOf(unparsed(kindPrefix + "_raw_badlen", data, deviceId, hostUtcMs)))
        }
        if (!config.includeFeature) return StreamChunk()
        return when (val p = parseFeature(data, headerMode)) {
            is FeatureParse.Bad -> {
                timber.log.Timber.w("XALGO FEATURE dropped: %s (other layout validates=%s)", p.reason, p.otherLayoutValidates)
                StreamChunk(rawPackets = listOf(unparsed(kindPrefix + "_feature_unparsed", data, deviceId, hostUtcMs)))
            }
            is FeatureParse.Ok -> {
                val ctx = DecodeContext(deviceId, rawIndex = 0, hostUtcMs = hostUtcMs, nowMs = nowMs)
                val samples = ArrayList<Sample>()
                var firstTs: Long? = null
                var undecoded = 0
                for (i in 0 until p.count) {
                    val rec = p.records.copyOfRange(i * p.recLen, (i + 1) * p.recLen)
                    if (firstTs == null) firstTs = rec.u32(0)
                    val d = XalgoHistoryDecoder.decodeFeature(p.featType, rec, ctx)
                    if (d == null) undecoded++ else samples += d.samples
                }
                val json = jsonOf(
                    "proto_ver" to p.protoVer, "session_id" to p.sessionId, "feat_type" to p.featType,
                    "rec_len" to p.recLen, "count" to p.count, "flags" to p.flags, "samples" to samples.size,
                    "header_len" to p.headerLen,
                )
                val raw = RawPacket(
                    deviceId = deviceId,
                    hostUtcMs = hostUtcMs,
                    kind = "%s_feature_%02x".format(kindPrefix, p.featType),
                    deviceTs = firstTs?.toString(),
                    deviceTsUtcMs = firstTs?.takeIf { it != 0L }?.times(1000L),
                    payload = data.copyOf(),
                    decodedJson = if (undecoded == 0) json else null,
                    decoderVersion = XalgoHistoryDecoder.VERSION_V116,
                )
                StreamChunk(
                    rawPackets = listOf(raw),
                    samples = samples,
                    rawWaveforms = listOf(WaveformChunk(deviceId, WaveformKind.XALGO_SLEEP_FEATURE, hostUtcMs, data.copyOf())),
                )
            }
        }
    }

    private fun unparsed(kind: String, data: ByteArray, deviceId: Long, hostUtcMs: Long) = RawPacket(
        deviceId = deviceId,
        hostUtcMs = hostUtcMs,
        kind = kind,
        payload = data.copyOf(),
        decodedJson = null,
        decoderVersion = XalgoHistoryDecoder.VERSION_V116,
    )
}
