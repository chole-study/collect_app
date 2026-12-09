package com.lab.ringcollect.core.model.repo

import com.lab.ringcollect.core.model.BindResult
import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

// 界面层（WP6）只依赖这些接口；数据层（WP4、WP5、WP7）负责实现；:testing:replay 提供内存假实现。

interface ParticipantRepository {
    val participant: Flow<Participant?>

    /** 解析 WP0 §7 二维码（`RINGCOLLECT2:` + base64url(JSON)）并入组。 */
    suspend fun enroll(qrPayload: String): EnrollResult

    /**
     * Prepare local collection without a QR or upload configuration. Existing ownership and
     * credentials must be retained. Implementations without local storage fail explicitly.
     */
    suspend fun ensureLocalEnrollment(): EnrollResult =
        EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "当前版本不支持本机采集初始化")

    /** One-shot current-owner key backup, called only after a separate UI confirmation. */
    suspend fun researchKeyForBackup(expectedEnrollmentId: Long): ByteArray? = null

    /** Only an explicit user confirmation may call this method. A stale dialog cannot consent for a new owner. */
    suspend fun acceptConsent(expectedEnrollmentId: Long?): EnrollResult {
        val current = participant.first()
        if (current?.enrollmentId != expectedEnrollmentId) return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "入组已变化，请重新确认")
        return ensureLocalEnrollment()
    }

    /** Initialize on-device storage without recording a research consent action. */
    suspend fun ensureLocalWorkspace(): EnrollResult =
        EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "当前版本不支持本机采集初始化")

    /**
     * 重新扫码前结束当前入组（D9 第 3 条）。**不删除任何已采集数据**：入组记录转入历史、设备解绑但保留；
     * 若入组以来有尚未导出的数据，返回 [EndEnrollmentResult.ExportRequired]，除非 [skipExportCheck]（研究员确认跳过）。
     * 默认实现（演示/测试用假仓库）直接视为已结束。
     */
    suspend fun endEnrollment(skipExportCheck: Boolean = false): EndEnrollmentResult = EndEnrollmentResult.Ended

    /** 兼容旧调用：等价于 `endEnrollment(skipExportCheck = false)`，结果被忽略（被拦下时什么也不发生）。 */
    suspend fun resetEnrollment() {
        endEnrollment(skipExportCheck = false)
    }
}

/** [ParticipantRepository.endEnrollment] 的结果。 */
sealed interface EndEnrollmentResult {
    /** 入组已结束（记录了结束时间），可以扫新的二维码。 */
    data object Ended : EndEnrollmentResult

    /** 当前没有入组。 */
    data object NotEnrolled : EndEnrollmentResult

    /** 入组以来有尚未导出的数据：请先完成一次导出，或由研究员确认跳过。 */
    data class ExportRequired(val unexportedSinceUtcMs: Long?) : EndEnrollmentResult
}

/**
 * 一键导出前的同步钩子（契约 §4.2 "一键导出前"）：由编排层（WP4）实现，导出控制器（WP5）在打包前调用。
 * 实现必须自己吞掉失败（同步失败不应阻止导出，只记同步日志）。
 */
interface PreExportSync {
    suspend fun syncBeforeExport()
    suspend fun syncBeforeExport(expectedEnrollmentId: Long) = syncBeforeExport()
}

interface DeviceRepository {
    /** 含最近同步时间、电量、连接状态、最近错误。 */
    val devices: Flow<List<DeviceStatus>>

    /** 绑定 XALGO。失败抛 [com.lab.ringcollect.core.model.RingException]（如 `BOUND_BY_OTHER`）。 */
    suspend fun bindXalgo(mac: String): BindResult

    /** 采集版是否安装、签名是否匹配、接口是否就绪、最新数据时间（[CaptureStatus.latestBleEventUtcMs]）。 */
    val ouraCapture: Flow<CaptureStatus>

    /** 打开采集版 Oura 让它同步。 */
    fun launchOura()

    suspend fun unbind(deviceId: Long)

    fun scanXalgo(): Flow<List<ScannedRing>>

    /**
     * 导入采集助手导出的 Oura ZIP（契约 §10，主路径 SAF）。
     * 实现类负责校验与入库；界面只传入 [contentUri] 并展示 [OuraZipImportProgress]。
     */
    fun importOuraZip(contentUri: String): Flow<OuraZipImportProgress>
}

interface SyncController {
    /** deviceId -> 阶段、进度、错误。 */
    val state: StateFlow<Map<Long, DeviceSyncState>>

    /** null = 全部。 */
    fun syncNow(deviceId: Long? = null)

    /** Explicit self-ring sync with a completion result for the initiating UI. */
    suspend fun syncOwnRing(deviceId: Long): String? = "当前版本无法确认自研戒指同步结果。"

    val nightStreamEnabled: StateFlow<Boolean>
    suspend fun setNightStreamEnabled(enabled: Boolean)

    fun recentSessions(limit: Int = 200): Flow<List<SyncSessionRow>>
}

data class CollectionSignal(
    val ringType: RingType,
    val metric: Metric,
    val count: Long,
    val firstUtcMs: Long,
    val lastUtcMs: Long,
)

interface SampleRepository {
    /** Ring-origin sample counts and first/last timestamps in the half-open target window. */
    fun collectionSignals(enrollmentId: Long, start: Long, end: Long): Flow<List<CollectionSignal>>

    fun samples(metric: Metric, fromUtcMs: Long, toUtcMs: Long, deviceId: Long? = null): Flow<List<Sample>>

    /** 每设备每小时有无数据。 */
    fun hourlyCoverage(fromUtcMs: Long, toUtcMs: Long): Flow<List<HourCoverage>>
}

interface LabelRepository {
    suspend fun currentEnrollmentId(): Long = error("Enrollment unavailable")
    fun labels(type: LabelType, fromUtcMs: Long, toUtcMs: Long): Flow<List<UserLabel>>

    /** D13：挂在某个采集会话上的标签（睡眠日记、运动 RPE、干扰事件），不含软删除。 */
    fun forSession(sessionId: Long): Flow<List<UserLabel>>

    /** `label.id == 0` 新建，否则更新。返回标签 id。 */
    suspend fun upsert(label: UserLabel): Long
    suspend fun upsertAll(labels: List<UserLabel>): List<Long> = labels.map { upsert(it) }
    suspend fun softDelete(id: Long)
}

/** WP7 实现。 */
interface MetricsRepository {
    /** 每晚中位数，按设备。 */
    fun nightlyTemperature(days: Int): Flow<List<NightTemp>>

    /** 含 estimated 标记。 */
    fun dailySteps(days: Int): Flow<List<DailySteps>>

    fun cyclePrediction(): Flow<CyclePrediction?>
}

interface ExportController {
    suspend fun hasResearchKey(enrollmentId: Long): Boolean = false
    suspend fun export(mode: ExportMode, upload: Boolean): Flow<ExportProgress>

    suspend fun exportRings(
        selection: RingExportSelection,
        upload: Boolean,
        readReference: (suspend (ReferenceReadRequest) -> ReferenceReadResult)? = null,
    ): Flow<ExportProgress> =
        kotlinx.coroutines.flow.flowOf(ExportProgress.Failed("当前版本不支持此导出方式"))

    /** D10 #2：所有入组（当前 + 已结束），新到旧；研究员在「我的 → 导出记录」按入组选择导出。 */
    suspend fun enrollments(): List<EnrollmentSummary> = emptyList()

    /**
     * D10 #2：单独导出某次入组（全量，范围 = 入组时间 ~ 结束时间；当前入组则到现在）。
     * 用该入组自己的研究密钥加密、自己的上传令牌上传。
     */
    suspend fun exportEnrollment(enrollmentId: Long, upload: Boolean): Flow<ExportProgress> =
        kotlinx.coroutines.flow.flowOf(ExportProgress.Failed("当前版本不支持按入组导出"))
    fun history(): Flow<List<ExportRow>>
    suspend fun retryUpload(exportId: Long)
    suspend fun pingServer(): Boolean
}
