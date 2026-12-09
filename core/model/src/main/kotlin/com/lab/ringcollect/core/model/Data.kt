package com.lab.ringcollect.core.model

/** 样本来源，对应 `sample.source`（契约 §5）。 */
enum class SampleSource {
    /** 由戒指（或采集版 Oura 的解析输出）直接给出。 */
    RING,

    /** 本 App 派生（例如 WP7 估算的 Oura 步数）。 */
    DERIVED,
}

/**
 * 标准化样本，对应 `sample` 表（契约 §5）。唯一键 `(deviceId, metric, tsUtcMs, seq)`，
 * `seq` 必须由解码器确定性地生成（同一输入永远得到同一 seq）。
 *
 * @property seq 同一时刻多条时的序号（如同一事件内多拍）。
 * @property endUtcMs 区间型指标用（如 [Metric.BEDTIME]）。
 * @property quality 0–100，未知为 null。
 * @property rawPacketId `raw_packet.id`。适配器产出时通常为 null，由编排层入库时回填（见交付说明"契约问题"）。
 * @property extraJson 表里装不下的字段放这里，不要新增列。
 * @property rawIndex 决策 D5 第 3 条：本样本来源原始包在**同一批次** `rawPackets` 列表中的下标（没有则 null）。
 *   适配器产出批次时填写；编排层在同一个数据库事务里先插 `raw_packet`、再按下标回填 [rawPacketId] 并插入样本，
 *   事务提交成功后才允许确认戒指（确认前先落库）。入库时不存这一列。
 */
data class Sample(
    val deviceId: Long,
    val metric: Metric,
    val tsUtcMs: Long,
    val seq: Int = 0,
    val value: Double? = null,
    val value2: Double? = null,
    val endUtcMs: Long? = null,
    val quality: Int? = null,
    val source: SampleSource = SampleSource.RING,
    val rawPacketId: Long? = null,
    val extraJson: String? = null,
    val rawIndex: Int? = null,
    val enrollmentId: Long = 0,
)

/**
 * 原始帧（解帧后、解码前），对应 `raw_packet` 表（契约 §5）。原则 1：先落盘再解码。
 * 去重键 `(deviceId, kind, deviceTs, payload)`。`raw_packet.id` 由数据库分配，不在此类里。
 *
 * @property sessionId `raw_packet.session_id`；适配器不知道本次会话的数据库 id，产出时填 0，由编排层入库前回填。
 * @property hostUtcMs 手机收到的时刻。
 * @property kind Oura：事件名或 "tag_0xNN"，采集版导入为 direction（如 "RX_NOTIFY"）；XALGO："cmd_04_key_04_type_00"、"crc_error" 等。
 * @property deviceTs 设备原始时间戳（Oura decisecond / XALGO 原值），原样保存。
 * @property deviceTsUtcMs 对齐到墙钟后的时间，无法对齐则 null。
 * @property decodedJson 解码结果；未知类型为 null。
 */
data class RawPacket(
    val deviceId: Long,
    val sessionId: Long = 0,
    val hostUtcMs: Long,
    val kind: String,
    val deviceTs: String? = null,
    val deviceTsUtcMs: Long? = null,
    val payload: ByteArray,
    val decodedJson: String? = null,
    val decoderVersion: String,
    val enrollmentId: Long = 0,
) {
    override fun equals(other: Any?): Boolean =
        other is RawPacket && deviceId == other.deviceId && sessionId == other.sessionId &&
            hostUtcMs == other.hostUtcMs && kind == other.kind && deviceTs == other.deviceTs &&
            deviceTsUtcMs == other.deviceTsUtcMs && payload.contentEquals(other.payload) &&
            decodedJson == other.decodedJson && decoderVersion == other.decoderVersion

    override fun hashCode(): Int {
        var h = deviceId.hashCode()
        h = 31 * h + sessionId.hashCode()
        h = 31 * h + hostUtcMs.hashCode()
        h = 31 * h + kind.hashCode()
        h = 31 * h + (deviceTs?.hashCode() ?: 0)
        h = 31 * h + (deviceTsUtcMs?.hashCode() ?: 0)
        h = 31 * h + payload.contentHashCode()
        h = 31 * h + (decodedJson?.hashCode() ?: 0)
        h = 31 * h + decoderVersion.hashCode()
        return h
    }
}

/** 高频波形文件的种类，对应 `waveform_file.kind`（契约 §5）。 */
enum class WaveformKind { OURA_CVA_PPG, XALGO_PPG_RAW, XALGO_SLEEP_RAW, XALGO_SLEEP_FEATURE }

/**
 * 一条高频波形记录（契约 §5.3）。写入波形文件时的记录格式：
 * `u64 host_utc_ms (LE) | u32 len (LE) | len 字节原始 payload`。不进 `sample` 表。
 * 文件级元数据对应 `waveform_file` 表，由存储层按小时滚动时生成。
 */
data class WaveformChunk(
    val deviceId: Long,
    val kind: WaveformKind,
    val hostUtcMs: Long,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is WaveformChunk && deviceId == other.deviceId && kind == other.kind &&
            hostUtcMs == other.hostUtcMs && payload.contentEquals(other.payload)

    override fun hashCode(): Int =
        31 * (31 * (31 * deviceId.hashCode() + kind.hashCode()) + hostUtcMs.hashCode()) + payload.contentHashCode()
}

/**
 * 实时流（[RingSession.realtimeStream]）持续发出的一段数据。
 * 与 [SyncEvent.Batch] 同样遵循原则 1：原始包、波形、解码样本一起给出，由编排层落库。
 * 实时流没有"确认删除戒指数据"的语义，所以不需要 token。
 */
data class StreamChunk(
    val rawPackets: List<RawPacket> = emptyList(),
    val samples: List<Sample> = emptyList(),
    val rawWaveforms: List<WaveformChunk> = emptyList(),
)

/**
 * 实时流配置（XALGO `FF 32 01 <type 位图>`，契约 §11.2 第 7 条）。
 *
 * @property typeBitmap 传给戒指的"类型位图"，0 表示由适配器用默认值。
 * @property includeRaw 是否开启 RAW 波形（495 B/s，约 16 MB/晚）。
 * @property includeFeature 是否开启 FEATURE（同时解码进 `sample`）。
 */
data class StreamConfig(
    val typeBitmap: Int = 0,
    val includeRaw: Boolean = true,
    val includeFeature: Boolean = true,
)

/**
 * 一次同步（或导入）的汇总，字段对应 `sync_session` 表（契约 §5）。
 *
 * @property complete 对应 `sync_session.complete`。
 * @property error 对应 `sync_session.error`；成功为 null。
 * @property stageReached 对应 `sync_session.stage_reached`。
 * @property ackedCursors 本次同步中向戒指确认过的游标（含最终的 [SyncCursor.ackedValue]）；只有 XALGO 会给出。
 *   在 `Completed` 事件里读取，编排层据此更新 `sync_cursor` 的 acked 值。
 */
data class SyncSummary(
    val deviceId: Long,
    val complete: Boolean,
    val rawCount: Int = 0,
    val sampleCount: Int = 0,
    val batteryPct: Int? = null,
    val firmware: String? = null,
    val stageReached: SyncStage? = null,
    val error: SyncError? = null,
    val ackedCursors: List<SyncCursor> = emptyList(),
    /** 坏包的结构化原因（D10 #4，如 HASH_MISMATCH）；只有被拒绝的 ZIP 才有。 */
    val reasonCode: String? = null,
    /** 被拒绝 ZIP 的文件名（不含目录）。 */
    val reasonFile: String? = null,
)

/**
 * 绑定成功的结果。失败（如 `BOUND_BY_OTHER`）通过抛 [RingException] 表达。
 *
 * @property device 待入库的设备，`deviceId = 0`，由数据层入库后分配主键（对应 `device` 表）。
 * @property info 绑定过程中读到的设备信息。
 */
data class BindResult(
    val device: BoundDevice,
    val info: DeviceInfo,
)

/** Stable sample identity shared by XALGO decoding, Room persistence and export.
 * Changing this slot would break deduplication of previously collected 0x50/FEATURE 0x10 data.
 */
object XalgoSampleIdentity {
    const val HR_1HZ_SEQ: Int = 2
}
