package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** V1.16 统一错误帧 `00 EE`（草案 §2）。 */
internal class XalgoErrorFrameException(
    val origCmd: Int,
    val origKey: Int,
    val code: Int,
    val detail: Int,
) : Exception("xalgo error frame cmd=%02x key=%02x code=%02x".format(origCmd, origKey, code)) {

    fun toRingException(): RingException = RingException(
        when (code) {
            XalgoProtocol.Err.BUSY -> SyncError.DEVICE_BUSY
            else -> SyncError.PROTOCOL_ERROR
        },
        this,
    )
}

/**
 * 一条 GATT 连接上的 XALGO 帧链路：把 Notify 字节流重组成帧，分流到"应答"与"实时流"两个队列，
 * 提供串行的"请求 → 应答"。所有读写由单个协议协程顺序驱动（协议要求同一 `(cmd,key)` 不并发）。
 *
 * 收到但没被任何等待者消费的帧（迟到的应答、CRC 错误帧、无法成帧的字节）不会被丢弃，
 * 而是转成 [RawPacket] 暂存，随下一个 `Batch` 交给编排层落库（契约 §2 原则 1）。
 */
internal class XalgoLink(
    private val gatt: GattClient,
    private val scope: CoroutineScope,
    private val config: XalgoConfig,
    val deviceId: Long,
) {
    val assembler = FrameAssembler()

    @Volatile
    var decoderVersion: String = XalgoHistoryDecoder.VERSION_V116

    @Volatile
    var maxWrite: Int = 20

    private val responses = Channel<FrameEvent.Frame>(Channel.UNLIMITED)
    private val streamChannel = Channel<FrameEvent.Frame>(Channel.UNLIMITED)

    @Volatile
    private var streamActive = false
    private val stray = ArrayList<RawPacket>()
    private var strayDropped = 0
    private var seqCounter = 0

    /** 在发送任何请求之前调用：用 UNDISPATCHED 保证先订阅再写，避免丢开头的 Notify。 */
    fun start() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gatt.notifications.collect { n ->
                if (n.characteristic != XalgoProtocol.NOTIFY_UUID) return@collect
                for (ev in assembler.feed(n.data, n.hostUtcMs)) route(ev)
            }
        }
    }

    fun close() {
        scope.cancel()
        responses.close()
        streamChannel.close()
    }

    private fun route(ev: FrameEvent) {
        when (ev) {
            is FrameEvent.Frame -> {
                val f = ev.frame
                val isStream = (f.cmd == XalgoProtocol.CMD_RESEARCH && f.key == XalgoProtocol.KEY_RESEARCH_DATA) ||
                    (f.cmd == XalgoProtocol.CMD_FACTORY && f.key == XalgoProtocol.KEY_LEGACY_STREAM)
                if (isStream) {
                    if (streamActive) streamChannel.trySend(ev)
                    // 没有消费者时到达的流数据只计数（避免 1 Hz 数据无限堆积）；日志不含内容
                    else Timber.d("XALGO stream frame dropped (no active stream)")
                } else {
                    responses.trySend(ev)
                }
            }
            is FrameEvent.CrcError -> {
                Timber.w("XALGO crc error frame: %s", ev.bytes.hex(32))
                addStray(rawBytes("crc_error", ev.bytes, ev.hostUtcMs))
            }
            is FrameEvent.Skipped -> {
                Timber.w("XALGO unframed bytes: %s", ev.bytes.hex(32))
                addStray(rawBytes("unframed", ev.bytes, ev.hostUtcMs))
            }
        }
    }

    // ------------------------------------------------------------------ 发送

    /** 发一帧，返回 `seq`。大于 `MTU-3` 的帧按字节流切开，戒指按 `len` 重组（协议 §1.3）。 */
    suspend fun send(cmd: Int, key: Int, data: ByteArray = ByteArray(0)): Int {
        seqCounter = (seqCounter + 1) and 0xFFFF
        val seq = seqCounter
        val bytes = XalgoFrameCodec.encode(seq, cmd, key, data)
        // 注意：日志只写 cmd/key/长度，绝不写 data（可能含 auth_id）
        Timber.d("XALGO TX cmd=%02x key=%02x len=%d seq=%d", cmd, key, data.size, seq)
        var off = 0
        while (off < bytes.size) {
            val end = minOf(bytes.size, off + maxWrite)
            gatt.write(XalgoProtocol.SERVICE_UUID, XalgoProtocol.WRITE_UUID, bytes.copyOfRange(off, end), false)
            off = end
        }
        return seq
    }

    // ------------------------------------------------------------------ 接收

    /**
     * 等待满足 [match] 的帧。不满足的应答帧转为 stray 原始包。超时返回 null。
     * 通道关闭（会话已 close）视为超时。
     */
    suspend fun awaitFrame(timeoutMs: Long, match: (XalgoFrame) -> Boolean): FrameEvent.Frame? =
        withTimeoutOrNull(timeoutMs) {
            var found: FrameEvent.Frame? = null
            while (found == null) {
                val ev = responses.receiveCatching().getOrNull() ?: break
                if (match(ev.frame)) found = ev
                else addStray(rawFromFrame(ev, kind = kindOf(ev.frame.cmd, ev.frame.key)))
            }
            found
        }

    /** 应答匹配：V1.16 严格按 `seq` 回显；V1.15 [lenient]（#5/#12）可退化为按 `(cmd,key)`。 */
    fun matcher(seq: Int, cmd: Int, key: Int, lenient: Boolean, alts: List<Pair<Int, Int>> = emptyList()): (XalgoFrame) -> Boolean =
        { f ->
            if (!lenient) {
                f.seq == seq
            } else {
                f.seq == seq ||
                    (f.cmd == cmd && f.key == key) ||
                    alts.any { it.first == f.cmd && it.second == f.key } ||
                    (f.isErrorFrame && f.data.size >= 2 && f.data.u8(0) == cmd && f.data.u8(1) == key)
            }
        }

    /**
     * 串行"请求 → 应答"。应答帧本身也记为原始包（控制类，随下一批落库）。
     * @throws XalgoErrorFrameException 戒指回了统一错误帧
     * @throws RingException TIMEOUT / PROTOCOL_ERROR
     */
    suspend fun request(
        cmd: Int,
        key: Int,
        data: ByteArray = ByteArray(0),
        lenient: Boolean,
        alts: List<Pair<Int, Int>> = emptyList(),
        timeoutMs: Long = config.timeouts.commandMs,
    ): XalgoFrame {
        val seq = send(cmd, key, data)
        val ev = awaitFrame(timeoutMs, matcher(seq, cmd, key, lenient, alts))
            ?: throw RingException(SyncError.TIMEOUT)
        addStray(rawFromFrame(ev, kindOf(ev.frame.cmd, ev.frame.key)))
        val f = ev.frame
        if (f.isErrorFrame) {
            if (f.data.size < 5) throw RingException(SyncError.PROTOCOL_ERROR)
            throw XalgoErrorFrameException(f.data.u8(0), f.data.u8(1), f.data.u8(2), if (f.data.size >= 5) f.data.u16(3) else 0)
        }
        if (f.remoteCrcError) throw RingException(SyncError.PROTOCOL_ERROR)
        return f
    }

    // ------------------------------------------------------------------ 实时流队列

    fun streamFrames(): Flow<FrameEvent.Frame> = streamChannel.receiveAsFlow()

    fun setStreamActive(active: Boolean) {
        streamActive = active
    }

    // ------------------------------------------------------------------ stray 原始包

    fun addStray(p: RawPacket) {
        synchronized(stray) {
            if (stray.size >= MAX_STRAY) strayDropped++ else stray.add(p)
        }
    }

    /** 取走暂存的原始包（随下一个 Batch 交给编排层）。 */
    fun drainStray(): List<RawPacket> = synchronized(stray) {
        if (strayDropped > 0) Timber.w("XALGO stray raw overflow, dropped=%d", strayDropped)
        strayDropped = 0
        val out = ArrayList(stray)
        stray.clear()
        out
    }

    fun hasStray(): Boolean = synchronized(stray) { stray.isNotEmpty() }

    fun rawFromFrame(ev: FrameEvent.Frame, kind: String, deviceTs: String? = null, decodedJson: String? = null) = RawPacket(
        deviceId = deviceId,
        hostUtcMs = ev.hostUtcMs,
        kind = kind,
        deviceTs = deviceTs,
        payload = ev.frame.data.copyOf(),
        decodedJson = decodedJson,
        decoderVersion = decoderVersion,
    )

    private fun rawBytes(kind: String, bytes: ByteArray, hostUtcMs: Long) = RawPacket(
        deviceId = deviceId,
        hostUtcMs = hostUtcMs,
        kind = kind,
        payload = bytes.copyOf(),
        decoderVersion = decoderVersion,
    )

    companion object {
        const val MAX_STRAY = 1_000

        fun kindOf(cmd: Int, key: Int) = "cmd_%02x_key_%02x".format(cmd, key)
    }
}
