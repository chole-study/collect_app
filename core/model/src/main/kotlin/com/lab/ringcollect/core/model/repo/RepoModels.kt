package com.lab.ringcollect.core.model.repo

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncStage

// 界面层（WP6）与数据层（WP4/5/7）之间的辅助数据类。字段要够界面显示用。
// 时间一律 UTC 毫秒（契约原则 4），按天的数据用本地日期字符串 "yyyy-MM-dd"。

/** 被试，对应 `participant` 表（契约 §5）。一台手机只有一名被试。 */
data class Participant(
    val code: String,                 // "P023"
    val consentAtUtcMs: Long,
    val serverUrl: String?,
    val enrolledAtUtcMs: Long,
    /** 女性 Tab 是否向被试显示周期预测（D2/D6）；默认 false。 */
    val showCyclePrediction: Boolean = false,
    /** 入组序号（D10 #2），重新入组后加一；令牌与研究密钥按它分开存。 */
    val enrollmentId: Long = 0,
    val consentVersion: String = "",
)

/** 一次入组（当前或已结束）的摘要，供研究员在「我的 → 导出记录」按入组选择导出（D10 #2）。 */
data class EnrollmentSummary(
    val enrollmentId: Long,
    val participantCode: String,
    val enrolledAtUtcMs: Long,
    /** null = 当前入组。 */
    val endedAtUtcMs: Long?,
    /** 这次入组的导出记录条数。 */
    val exportCount: Int,
) {
    val isCurrent: Boolean get() = endedAtUtcMs == null
}

/** 入组二维码解析结果（契约 §7）。 */
sealed interface EnrollResult {
    /**
     * 入组成功。二维码里可选的设备信息一并带回，供"我的"页预选设备。
     * `upload_token` / `research_key` 不在此返回，只存 Keystore（不得写日志、不得进导出包）。
     */
    data class Success(
        val participant: Participant,
        val ouraSerial: String? = null,
        val ouraDeviceCode: String? = null,
        val xalgoMac: String? = null,
        val xalgoDeviceCode: String? = null,
        val showCyclePrediction: Boolean = false,
    ) : EnrollResult

    /** 入组失败，[reason] 为可直接给被试看的中文提示。 */
    data class Failure(val reason: EnrollFailure, val message: String) : EnrollResult
}

enum class EnrollFailure {
    /** 不是 `RINGCOLLECT2:` 前缀 / base64url 解不开 / JSON 不合法。 */
    INVALID_FORMAT,

    /** 二维码版本 `v` 不是 2。 */
    UNSUPPORTED_VERSION,

    /** 缺少必填字段（participant、server、upload_token）。 */
    MISSING_FIELD,

    /** 这台手机已经入组过。 */
    ALREADY_ENROLLED,
}

/** 连接状态（界面用，来自编排层）。 */
enum class DeviceConnection { CONNECTED, CONNECTING, DISCONNECTED }

/**
 * 设备状态卡片所需数据。Oura 与 XALGO 共用。
 *
 * @property lastSyncUtcMs 最近一次成功同步/导入的时间。
 * @property latestDataUtcMs 设备上最新数据的时间（Oura：最新 BLE 事件时间；XALGO：最新样本时间）。
 * @property lastError 最近一次同步的错误，成功为 null。
 */
data class DeviceStatus(
    val device: BoundDevice,
    val deviceCode: String?,          // 研究员设置的两位设备编号，如 "01"
    val connection: DeviceConnection,
    val batteryPct: Int?,
    val charging: Boolean?,
    val lastSyncUtcMs: Long?,
    val latestDataUtcMs: Long?,
    val lastError: SyncError?,
)

/**
 * 扫描到的 XALGO 戒指（"绑定自研戒指"列表）。
 *
 * @property matchesEnrolledMac 二维码里的 MAC 与本条一致时为 true，界面自动选中。
 */
data class ScannedRing(
    val mac: String,
    val name: String?,
    val rssi: Int,
    val matchesEnrolledMac: Boolean = false,
)

/**
 * 某台设备当前的同步状态。
 *
 * @property running 正在同步/导入。
 * @property stage 当前阶段，空闲时为 null。
 * @property done 已完成量（字节/天数/批次，单位由适配器决定，仅用于进度条）。
 * @property total 总量，未知为 null（进度条显示不确定态）。
 * @property error 最近一次失败的错误码，成功或未开始为 null。
 * @property lastCompleteUtcMs 最近一次完整完成的时间。
 */
data class DeviceSyncState(
    val deviceId: Long,
    val running: Boolean = false,
    val stage: SyncStage? = null,
    val done: Long = 0,
    val total: Long? = null,
    val error: SyncError? = null,
    val lastCompleteUtcMs: Long? = null,
)

/** 同步日志一行，对应 `sync_session` 表（契约 §5）。"我的"页展示最近 200 条。 */
data class SyncSessionRow(
    val id: Long,
    val deviceId: Long,
    val ringType: RingType,
    val trigger: SyncTrigger,
    val startedUtcMs: Long,
    val endedUtcMs: Long?,
    val stageReached: SyncStage?,
    val error: SyncError?,
    val complete: Boolean,
    val rawCount: Int,
    val sampleCount: Int,
    val batteryPct: Int?,
    val firmware: String?,
)

/** `sync_session.trigger`。 */
enum class SyncTrigger { MANUAL, SCHEDULED, WAKE, STREAM }

/**
 * 数据完整度的一格：某设备某小时有没有数据（有 `HR` 或 `SKIN_TEMP` 样本 = 有数据）。
 *
 * @property hourStartUtcMs 该小时起点（本地时区整点对应的 UTC 毫秒）。
 */
data class HourCoverage(
    val deviceId: Long,
    val ringType: RingType,
    val hourStartUtcMs: Long,
    val hasData: Boolean,
    /** 无数据时的说明；[hasData]=true 时为 null。 */
    val missingReason: String? = null,
)

/** 用户标签，对应 `user_label` 表（契约 §5、§5.2）。`id = 0` 表示新建，`upsert` 返回真实 id。 */
data class UserLabel(
    val id: Long = 0,
    val type: LabelType,
    val startUtcMs: Long,
    val endUtcMs: Long? = null,
    /** "2026-11-10"，按天的标签必填。 */
    val localDate: String? = null,
    /** 格式见 [LabelType] 的 KDoc。 */
    val valueJson: String,
    val createdUtcMs: Long,
    val updatedUtcMs: Long,
    /** 软删除标记；导出时一并导出。 */
    val deleted: Boolean = false,
    /** 挂在某个采集会话上的标签（睡眠日记、运动 RPE、干扰事件）；女性模块的标签为 null。 */
    val sessionId: Long? = null,
    val source: com.lab.ringcollect.core.model.LabelSource = com.lab.ringcollect.core.model.LabelSource.USER,
    /** 录入时的时区偏移（分钟）；跨时区的周期靠它识别。 */
    val tzOffsetMin: Int? = null,
    val enrollmentId: Long = 0,
)

/**
 * 某设备某晚的夜间皮温中位数（WP7 产出，女性页"体温趋势"用）。
 *
 * @property localDate 这一晚的归属日期（起床那天的本地日期），"2026-11-10"。
 * @property medianC 夜间 `SKIN_TEMP` 中位数 °C。
 * @property sampleCount 参与计算的样本数，界面可据此灰显样本太少的夜晚。
 */
data class NightTemp(
    val deviceId: Long,
    val ringType: RingType,
    val localDate: String,
    val medianC: Double,
    val sampleCount: Int,
    /** 样本数不足等原因导致不可信时为 false。 */
    val valid: Boolean = true,
    val missingReason: String? = null,
)

/**
 * 某天的步数（运动页"今日步数"）。
 *
 * @property estimated 主计数恒为 `source=RING`（Oura 官方 stepcount / XALGO 原生），应为 false；DERIVED 见 [DailyStepsDerivedComparison]。
 */
data class DailySteps(
    val deviceId: Long,
    val ringType: RingType,
    val localDate: String,
    val steps: Int,
    val estimated: Boolean,
    val complete: Boolean = true,
    val missingReason: String? = null,
)

/**
 * 经期预测（日历法 + 体温升高检测，WP7 产出）。所有日期为本地日期 "yyyy-MM-dd"。
 *
 * @property nextPeriodStart 预测的下次经期开始日。
 * @property fertileWindowStart 预测的易孕窗开始日，未知为 null。
 * @property fertileWindowEnd 预测的易孕窗结束日。
 * @property ovulationDetected 体温升高检测是否已确认排卵（双相体温）。
 * @property averageCycleDays 平均周期天数。
 * @property basedOnCycles 参与预测的完整周期数；少于 2 个时界面应提示"数据不足"。
 */
data class CyclePrediction(
    val nextPeriodStart: String,
    val fertileWindowStart: String?,
    val fertileWindowEnd: String?,
    val ovulationDetected: Boolean,
    val averageCycleDays: Double,
    val basedOnCycles: Int,
    /** 日历法 ± 区间下界（本地日期）。 */
    val nextPeriodStartEarliest: String? = null,
    /** 日历法 ± 区间上界（本地日期）。 */
    val nextPeriodStartLatest: String? = null,
    val ovulationWindowStart: String? = null,
    val ovulationWindowEnd: String? = null,
    val predictionBasis: CyclePredictionBasis = CyclePredictionBasis.CALENDAR,
    val confidence: MetricConfidence = MetricConfidence.LOW,
    val insufficientData: Boolean = false,
    /** 仅供参考，不能替代医疗判断。 */
    val disclaimerZh: String = CYCLE_PREDICTION_DISCLAIMER,
)

/** 经期预测依据（日历 / 体温 / 二者）。 */
enum class CyclePredictionBasis { CALENDAR, TEMPERATURE, BOTH }

/** 派生指标置信度标签。 */
enum class MetricConfidence { LOW, MEDIUM, HIGH }

const val CYCLE_PREDICTION_DISCLAIMER =
    "仅供参考，不能替代医疗诊断；预测默认不对被试展示，仅供研究员与导出使用。"

/** 导出模式（契约 §8.3）。 */
enum class ExportMode {
    /** 上次成功导出的 `range_end` 到现在。 */
    INCREMENTAL,

    /** 绑定以来的全部数据。 */
    FULL,
}

/** Explicit choices for device data in the current enrollment's encrypted export. */
enum class RingExportSelection { BOTH, OWN_ONLY, REFERENCE_ONLY }

const val OWN_RING_EXPORT_SUFFIX = "_own_ring.rce"
const val REFERENCE_RING_EXPORT_SUFFIX = "_reference_ring.rce"

/** 导出阶段。 */
enum class ExportStage { SYNCING, COLLECTING, PACKING, SAVING, UPLOADING, VERIFYING }

/** 导出与上传进度（[ExportController.export] 发出的事件流）。 */
sealed interface ExportProgress {
    /**
     * @property fraction 0..1，未知为 null。
     * @property message 给被试看的一句话，如"正在打包 oura/capture …"。
     */
    data class Running(val stage: ExportStage, val fraction: Float?, val message: String? = null) : ExportProgress

    /** 导出文件已保存（上传可能还在进行）。 */
    data class Saved(val row: ExportRow) : ExportProgress

    /** 全部完成（含 `upload=true` 时的上传校验通过）。 */
    data class Done(val row: ExportRow) : ExportProgress

    /** 失败。[exportId] 已创建记录时给出，便于重试上传。 */
    data class Failed(val message: String, val exportId: Long? = null, val reasonCode: String? = null) : ExportProgress
}

/** `export_record.upload_status`。 */
enum class UploadStatus { NONE, PENDING, UPLOADING, VERIFIED, FAILED, NEEDS_REEXPORT }

/** 导出历史一行，对应 `export_record` 表（契约 §5）。 */
data class ExportRow(
    val id: Long,
    val createdUtcMs: Long,
    val rangeStartUtcMs: Long,
    val rangeEndUtcMs: Long,
    val fileName: String,
    val bytes: Long,
    val sha256: String,
    /** Download 下的 URI（字符串形式）。 */
    val savedPath: String?,
    val uploadId: String?,
    val uploadedUtcMs: Long?,
    val uploadStatus: UploadStatus,
    val enrollmentId: Long = 0,
)
