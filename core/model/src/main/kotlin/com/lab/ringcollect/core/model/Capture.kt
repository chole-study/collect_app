package com.lab.ringcollect.core.model

import kotlinx.coroutines.flow.Flow

/** 采集版 Oura 数据源（契约 §4.3，WP1 实现）。 */
interface CaptureSource {
    /** 采集版是否安装、签名是否匹配、接口是否就绪，以及 /status 返回的原始内容。 */
    suspend fun probe(): CaptureStatus

    /**
     * 取一次累计快照并增量入库：校验 → 只保存新增或变化的文件 → 交给解析器（WP2）产出样本。
     * 和 [RingSession] 一样以 [SyncEvent] 汇报进度，并对每个 Batch 等待 [commit]。
     */
    fun import(): Flow<SyncEvent>
    fun import(enrollmentId: Long): Flow<SyncEvent> = error("Enrollment context required")

    suspend fun commit(token: BatchToken)

    /**
     * 导入用户已选好的 ZIP（`content://` Uri 字符串，界面手动选择文件后交给编排层）。
     * 与 [import] 的区别：不再唤起文件选择器，一次只处理这一个文件；同样对每个 Batch 等待 [commit]。
     * 损坏或不完整的 ZIP **不抛异常**，而是以 `Completed(complete=false, error=…)` 结束（D6 WP1 第 8 条，逐文件上报）。
     * 默认实现不支持（provider 路径用不到）。
     */
    fun importZip(contentUri: String): Flow<SyncEvent> = throw UnsupportedOperationException()
    fun importZip(contentUri: String, enrollmentId: Long): Flow<SyncEvent> = error("Enrollment context required")

    /**
     * 打开采集版 Oura（契约 §10.4），用于引导用户同步。
     * 契约原签名 `launchOura(context: android.content.Context)`；为避免 `:core:model` 依赖 Android 类，
     * 去掉了参数，实现类通过构造函数（Hilt `@ApplicationContext`）拿 Context。
     */
    fun launchOura()
}

/**
 * 采集版状态。
 *
 * @property latestBleEventUtcMs 导入数据中最新的 BLE 事件时间（契约 §4.2、§10.4："Oura 有没有新数据"以此为准）。
 *   契约原 `CaptureStatus` 没有这个字段，但 §5 `DeviceRepository.ouraCapture` 要求"最新数据时间"，
 *   所以加了这个带默认值的可选字段（见交付说明"契约问题"）。
 */
data class CaptureStatus(
    val installed: Boolean,
    val versionName: String?,          // 期望 "7.18.1"
    val signatureMatches: Boolean,
    val providerReady: Boolean,
    val rawStatus: Map<String, String>, // /status 游标的全部列，原样保留
    val latestBleEventUtcMs: Long? = null,
)

/**
 * 解析器（WP2 实现）：输入一个采集文件，输出原始包与标准样本。
 */
interface CaptureParser {
    val version: String
    fun accepts(relativePath: String): Boolean

    /** @param previous 追加型文件的上一个版本，只解析新增部分；非追加型或首次为 null。 */
    fun parse(file: CaptureFileRef, previous: CaptureFileRef?): ParsedCapture
}

/**
 * 一个已保存到本地的采集文件，对应 `capture_file` 表（契约 §5）的一行。
 *
 * @property deviceId 样本归属的 Oura 设备（解析器产出的 [Sample]/[RawPacket] 要填它）；契约未列出，为让解析器能产出样本而加。
 * @property relativePath 归档内路径，如 "device/codex_ble/events.tsv"（`capture_file.rel_path`）。
 * @property version 同一路径内容变化一次 +1。
 * @property localPath 本地绝对路径（对应 `filesDir/oura_capture/<rel_path>@v<version>`）。
 * @property appendOfVersion 若新内容以旧版本为前缀（追加型文件），记录旧版本号。
 */
data class CaptureFileRef(
    val deviceId: Long,
    val relativePath: String,
    val version: Int,
    val localPath: String,
    val bytes: Long,
    val sha256: String,
    val appendOfVersion: Int? = null,
    val enrollmentId: Long = 0,
    val exportEligible: Boolean = false,
)

/** [CaptureParser.parse] 的输出。 */
data class ParsedCapture(
    val rawPackets: List<RawPacket> = emptyList(),
    val samples: List<Sample> = emptyList(),
    val rawWaveforms: List<WaveformChunk> = emptyList(),
    /** 解析中的非致命问题（未知块、字段缺失等），写进同步日志。 */
    val warnings: List<String> = emptyList(),
)
