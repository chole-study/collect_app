package com.lab.ringcollect.core.model

import com.lab.ringcollect.core.ble.GattClient
import kotlinx.coroutines.flow.Flow

/**
 * 戒指适配器（契约 §4）。WP3 实现 XALGO，WP4 的编排层依赖这个接口。
 * Oura 不走这个接口，而是走 [CaptureSource]；`Credentials.Oura` 只用于备用直连方案，当前不实现。
 */
interface RingAdapter {
    val ringType: RingType
    val capabilities: Set<Capability>

    /**
     * 扫描结果是否属于本类戒指。
     * 契约原签名参数为 `android.bluetooth.le.ScanResult`，这里改为平台无关的 [ScanInfo]（见 [ScanInfo] KDoc）。
     */
    fun matches(scan: ScanInfo): Boolean

    /** 首次绑定。Oura：校验导入的密钥；XALGO：发绑定请求。成功后返回待入库的设备。失败抛 [RingException]。 */
    suspend fun bind(gatt: GattClient, credentials: Credentials): BindResult

    /** 建立一次会话：连接 → 订阅 → 认证 → 读设备信息 → 对时。失败抛 [RingException]。 */
    suspend fun openSession(gatt: GattClient, device: BoundDevice, credentials: Credentials): RingSession
}

interface RingSession {
    val info: DeviceInfo

    /**
     * 拉取历史数据。以批次为单位发出 [SyncEvent.Batch]；
     * 编排层把批次落库后，必须调用 [commit]（传 `batch.token`），适配器才会继续下一批或向戒指发确认。
     */
    fun syncHistory(cursors: List<SyncCursor>): Flow<SyncEvent>

    suspend fun commit(token: BatchToken)

    /** 仅 [Capability.REALTIME_STREAM] 能力可用；数据以 [StreamChunk] 形式持续发出，直到取消协程。 */
    fun realtimeStream(config: StreamConfig): Flow<StreamChunk> =
        throw UnsupportedOperationException()

    suspend fun close()
}

sealed interface Credentials {
    /** 备用直连方案，当前不实现。 */
    data class Oura(val authKey: ByteArray /*16B*/) : Credentials {
        override fun equals(other: Any?) = other is Oura && authKey.contentEquals(other.authKey)
        override fun hashCode() = authKey.contentHashCode()
        override fun toString() = "Credentials.Oura(authKey=***)"      // 禁止把密钥打进日志
    }

    /** `authId`：16B，首次绑定时 App 用 SecureRandom 生成。 */
    data class Xalgo(val authId: ByteArray /*16B*/) : Credentials {
        override fun equals(other: Any?) = other is Xalgo && authId.contentEquals(other.authId)
        override fun hashCode() = authId.contentHashCode()
        override fun toString() = "Credentials.Xalgo(authId=***)"      // 禁止把 auth_id 打进日志
    }
}

sealed interface SyncEvent {
    data class Progress(val stage: SyncStage, val done: Long, val total: Long?) : SyncEvent
    data class Batch(
        val token: BatchToken,
        val rawPackets: List<RawPacket>,
        val samples: List<Sample>,
        val rawWaveforms: List<WaveformChunk>,
        val newCursors: List<SyncCursor>,
        /** WP1 增量保存的新采集文件；WP2 解析器消费。 */
        val captureFiles: List<CaptureFileRef> = emptyList(),
        val sessionMarks: List<com.lab.ringcollect.core.model.session.RingSessionMarkRecord> = emptyList(),
    ) : SyncEvent
    data class Completed(val summary: SyncSummary) : SyncEvent
}

@JvmInline
value class BatchToken(val id: Long)
