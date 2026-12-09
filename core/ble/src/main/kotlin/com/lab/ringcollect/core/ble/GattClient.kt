package com.lab.ringcollect.core.ble

import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * 对一个 BLE 外设的 GATT 连接的封装（契约 §1 "自封装一层 GattClient（串行化读写队列）"）。
 * 接口在 WP-S 定义，实现由 WP4 负责；适配器（WP3）和假戒指（WP8）都只依赖本接口。
 *
 * 实现约定：
 * - 所有读写在内部串行化（Android GATT 同一时刻只能有一个未完成操作）。
 * - 挂起函数失败时抛异常；超时抛 [kotlinx.coroutines.TimeoutCancellationException] 或由实现包装成
 *   `RingException(TIMEOUT)`，调用方（适配器）负责转换成契约 §4.1 的错误码。
 */
interface GattClient {
    /** 目标设备 MAC，"AA:BB:CC:DD:EE:FF"。 */
    val mac: String

    /** 建立连接并发现服务。 */
    suspend fun connect(timeoutMs: Long = 10_000)

    /** 请求 MTU，返回协商后的实际 MTU。 */
    suspend fun requestMtu(mtu: Int): Int

    /** 订阅通知（写 CCCD）。 */
    suspend fun enableNotify(service: UUID, characteristic: UUID)

    /** 所有已订阅特征的通知流，按到达顺序。 */
    val notifications: Flow<Notification>

    /** @param withResponse true = Write Request；false = Write Without Response（XALGO 写特征用后者）。 */
    suspend fun write(service: UUID, characteristic: UUID, data: ByteArray, withResponse: Boolean)

    suspend fun disconnect()

    val connectionState: StateFlow<ConnectionState>
}

/**
 * 一条 GATT 通知。
 *
 * @property characteristic 通知来自的特征 UUID。
 * @property data 原始字节（一条通知可能只是半帧或拼着多帧，由适配器按帧长重组）。
 * @property hostUtcMs 手机收到的时刻（UTC 毫秒）。
 */
class Notification(
    val characteristic: UUID,
    val data: ByteArray,
    val hostUtcMs: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is Notification && characteristic == other.characteristic &&
            data.contentEquals(other.data) && hostUtcMs == other.hostUtcMs

    override fun hashCode(): Int =
        31 * (31 * characteristic.hashCode() + data.contentHashCode()) + hostUtcMs.hashCode()

    override fun toString(): String =
        "Notification(characteristic=$characteristic, size=${data.size}, hostUtcMs=$hostUtcMs)"
}

/** GATT 连接状态。 */
enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING }
