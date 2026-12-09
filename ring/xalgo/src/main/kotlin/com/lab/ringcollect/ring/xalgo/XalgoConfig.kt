package com.lab.ringcollect.ring.xalgo

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers

/** 各类等待时间（毫秒）。 */
data class XalgoTimeouts(
    /** 一次"请求 → 应答"。 */
    val commandMs: Long = 3_000,
    /** V1.16 历史分包：请求后等待首包 / 相邻两包之间的最长间隔。 */
    val transferPacketMs: Long = 8_000,
    /** 编排层在收到 [com.lab.ringcollect.core.model.SyncEvent.Batch] 后等待 `commit()` 的最长时间；超时本次同步以"不完整"结束，不确认。 */
    val commitWaitMs: Long = 300_000,
)

/**
 * 适配器配置。生产环境用默认值即可；测试里注入时钟、调度器和超时。
 *
 * @property nowMs 手机当前 UTC 毫秒（对时、时间戳合理性判断）。
 * @property zoneOffsetSeconds 手机当前时区相对 UTC 的偏移秒数（东八区 = 28800）。
 * @property sessionContext 会话内部读通知协程的上下文（默认 [Dispatchers.Default]）。
 * @property maxRecordsPerBatch V1.16 一次传输内每个 `Batch` 最多带的记录数；到达后先落库再继续收（避免整晚 1 Hz 数据全压内存）。
 *   只有一次传输的**最后一批**提交后才会向戒指发 `04 06`。
 */
data class XalgoConfig(
    val nowMs: () -> Long = { System.currentTimeMillis() },
    val zoneOffsetSeconds: () -> Int = { java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000 },
    val sessionContext: CoroutineContext = EmptyCoroutineContext,
    val timeouts: XalgoTimeouts = XalgoTimeouts(),
    val featureHeaderMode: FeatureHeaderMode = XalgoAssumptions.FEATURE_HEADER_MODE,
    val v115TimestampMode: V115TimestampMode = XalgoAssumptions.V115_TIMESTAMP_MODE,
    /** V1.15 是否真的发送 `status=2` 删除确认，见 [XalgoAssumptions.V115_SEND_DELETE_ACK]。 */
    val v115SendDeleteAck: Boolean = XalgoAssumptions.V115_SEND_DELETE_ACK,
    /** 是否允许 **V1.15** 戒指用 `FF 32` 开实时流。V1.16 戒指永不使用 `FF 32`（D7 第 4 条），与本开关无关。 */
    val allowLegacyStream: Boolean = XalgoAssumptions.LEGACY_STREAM_ENABLED,
    /** Exact 23-byte legacy profile: request current-day buffer only. */
    val v115TodayOnly: Boolean = false,
    val monitoring: List<MonitorSetting> = XalgoDefaults.MONITORING,
    val hr1HzWindow: Hr1HzWindow = XalgoDefaults.HR1HZ_WINDOW,
    val hr1HzEncoder: Hr1HzWindowEncoder = Hr1HzWindowEncoder.PendingFirmware,
    val maxRecordsPerBatch: Int = 2_000,
    /** 研究员日志可用的诊断事件出口（FEATURE 包头识别结果等）。编排层（WP4）注入真正写日志的实现；默认只打 Timber。 */
    val diagnostics: XalgoDiagnostics = XalgoDiagnostics.Logging,
    /** 单调毫秒时钟，用于握手与首帧耗时统计（不参与数据时间戳）。 */
    val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    internal val workContext: CoroutineContext
        get() = if (sessionContext == EmptyCoroutineContext) Dispatchers.Default else sessionContext
}
