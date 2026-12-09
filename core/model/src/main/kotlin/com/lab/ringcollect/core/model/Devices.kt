package com.lab.ringcollect.core.model

/** 戒指种类。契约 §3。 */
enum class RingType { OURA, XALGO }

/**
 * 已绑定的设备，对应 `device` 表（契约 §5）。
 * 尚未入库的新设备（例如 [BindResult.device]）`deviceId = 0`，由数据层入库时分配主键。
 */
data class BoundDevice(
    val deviceId: Long,            // 本地主键
    val ringType: RingType,
    val mac: String,               // "AA:BB:CC:DD:EE:FF"
    val serial: String?,           // Oura 12 位 hex / XALGO 16 字节 SN
    val model: String?,            // "COR_08" / "XALGO_RING"
    val firmware: String?,
    val adNamePrefix: String?,     // Oura 广播名前缀，扫描兜底用
)

/** 一次会话里从戒指读到的设备信息。 */
data class DeviceInfo(
    val serial: String?, val model: String?, val firmware: String?,
    val mac: String?, val batteryPct: Int?, val charging: Boolean?,
    val extra: Map<String, String> = emptyMap(),
)

/**
 * 每种戒指自己定义游标的含义，编排层只负责原样持久化。对应 `sync_cursor` 表。
 *
 * - OURA : stream="events"，value=设备时间 decisecond（十进制字符串）；[ackedValue] 不用，恒为 null。
 * - XALGO: stream="history_<type>"（`<type>` 为十进制历史类型）。
 *   - [value] = **persisted_seq**：已落库的最大 `record_seq`（u64 十进制）。**这是下次续传的起点**（V1.16 请求的 `since_seq`）。
 *     它随 `SyncEvent.Batch.newCursors` 交出，编排层必须在写入该批数据的**同一个数据库事务**里更新。
 *   - [ackedValue] = **acked_seq**：已向戒指确认（V1.16 `04 06`）的最大序号；从未确认过为 null。
 *     确认发生在落库之后，所以任何时候都有 `acked_seq <= persisted_seq`；它只用于诊断（确认丢失、戒指端回收了多少），不参与续传。
 *     每批 `newCursors` 里携带的是发出该批时已知的值；本次同步最终的值在 `SyncSummary.ackedCursors`。
 *   - V1.15 无序号：[value] 为该类型最近已落库记录的设备时间戳原值，[ackedValue] 为最近一次已发送删除确认的对应值（默认不发送，恒为 null）。
 */
data class SyncCursor(
    val deviceId: Long,
    val stream: String,
    val value: String,
    val ackedValue: String? = null,
)

/** 戒指能力。 */
enum class Capability {
    HISTORY_SYNC,      // 两种戒指都有
    REALTIME_STREAM,   // XALGO 0xFF/0x32 睡眠原始流
    STEPS_NATIVE,      // XALGO 有计步；Oura 只能估算
    RAW_PPG,           // Oura CVA 突发 / XALGO PPG 原始
}

/**
 * 蓝牙广播的平台无关视图，供 [RingAdapter.matches] 使用。
 *
 * 契约原签名 `matches(scan: android.bluetooth.le.ScanResult)` 引用了 Android 类，
 * 与验收项"`:core:model` 不依赖任何 Android 类"冲突；这里用本类代替（见交付说明"契约问题"）。
 * WP4 的扫描器负责把 `ScanResult` 转成 [ScanInfo]。
 */
data class ScanInfo(
    val mac: String,
    /** 广播名（`ScanRecord.deviceName`），可能为 null。 */
    val name: String?,
    /** 厂商数据：company id → 数据字节（不含 company id）。XALGO 的 `'XR' + MAC` 由实现自行解释。 */
    val manufacturerData: Map<Int, ByteArray> = emptyMap(),
    val rssi: Int = 0,
) {
    override fun equals(other: Any?): Boolean =
        other is ScanInfo && mac == other.mac && name == other.name && rssi == other.rssi &&
            manufacturerData.keys == other.manufacturerData.keys &&
            manufacturerData.all { (k, v) -> v.contentEquals(other.manufacturerData[k]) }

    override fun hashCode(): Int =
        31 * (31 * (31 * mac.hashCode() + (name?.hashCode() ?: 0)) + rssi) +
            manufacturerData.entries.sumOf { it.key * 31 + it.value.contentHashCode() }
}
