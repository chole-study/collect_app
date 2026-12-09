package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.ble.ConnectionState
import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.ble.Notification
import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.Credentials
import com.lab.ringcollect.core.model.RingType
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

/** 测试用"当前时间"与记录时间基准。 */
val NOW_MS: Long = Instant.parse("2026-11-11T12:00:00Z").toEpochMilli()
val T0: Long = Instant.parse("2026-11-10T20:00:00Z").epochSecond

val AUTH_ID = ByteArray(16) { (0xA0 + it).toByte() }
val CREDENTIALS = Credentials.Xalgo(AUTH_ID)
val DEVICE = BoundDevice(7, RingType.XALGO, "AA:BB:CC:DD:EE:FF", "SN", "XALGO_RING", "1.0.0", "XALGO_RING")

@OptIn(ExperimentalCoroutinesApi::class)
internal fun testConfig(scope: TestScope, build: (XalgoConfig) -> XalgoConfig = { it }): XalgoConfig = build(
    XalgoConfig(
        nowMs = { NOW_MS },
        zoneOffsetSeconds = { 8 * 3600 },
        sessionContext = StandardTestDispatcher(scope.testScheduler),
        timeouts = XalgoTimeouts(commandMs = 3_000, transferPacketMs = 8_000, commitWaitMs = 60_000),
    ),
)

// ---------------------------------------------------------------------------------------------
// 假 GATT：app 写入的字节重组成帧，交给 FakeRing 产生应答，再按 notifyChunk 切成 Notify 发回。
// ---------------------------------------------------------------------------------------------

internal class FakeGattClient(
    val ring: FakeRing,
    override val mac: String = "AA:BB:CC:DD:EE:FF",
    /** 每条 Notify 的最大字节数；<=0 表示一个 write 的全部应答合并成一条 Notify。 */
    var notifyChunk: Int = 20,
) : GattClient {
    private val notif = MutableSharedFlow<Notification>(extraBufferCapacity = 4096)
    private val state = MutableStateFlow(ConnectionState.CONNECTED)
    private val txAssembler = FrameAssembler()

    val writes = ArrayList<ByteArray>()
    val notifyEnabled = ArrayList<UUID>()
    var mtuRequested = 0

    override suspend fun connect(timeoutMs: Long) {
        state.value = ConnectionState.CONNECTED
    }

    override suspend fun requestMtu(mtu: Int): Int {
        mtuRequested = mtu
        return mtu
    }

    override suspend fun enableNotify(service: UUID, characteristic: UUID) {
        notifyEnabled += characteristic
    }

    override val notifications get() = notif.asSharedFlow()

    override suspend fun write(service: UUID, characteristic: UUID, data: ByteArray, withResponse: Boolean) {
        check(service == XalgoProtocol.SERVICE_UUID && characteristic == XalgoProtocol.WRITE_UUID)
        check(!withResponse) { "XALGO write must be Write Without Response" }
        check(data.size <= 244) { "write exceeds MTU-3" }
        writes += data.copyOf()
        val out = java.io.ByteArrayOutputStream()
        for (ev in txAssembler.feed(data, 0)) {
            if (ev is FrameEvent.Frame) {
                ring.received += ev.frame
                for (r in ring.onFrame(ev.frame)) out.write(r)
            }
        }
        emitFromRing(out.toByteArray())
    }

    /** 戒指主动发（或应答）字节，按 [notifyChunk] 切分。 */
    fun emitFromRing(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val step = if (notifyChunk <= 0) bytes.size else notifyChunk
        var off = 0
        while (off < bytes.size) {
            val end = minOf(bytes.size, off + step)
            check(notif.tryEmit(Notification(XalgoProtocol.NOTIFY_UUID, bytes.copyOfRange(off, end), 1_000L + off)))
            off = end
        }
    }

    override suspend fun disconnect() {
        state.value = ConnectionState.DISCONNECTED
    }

    override val connectionState: StateFlow<ConnectionState> get() = state
}

// ---------------------------------------------------------------------------------------------
// 假戒指：脚本化应答。
// ---------------------------------------------------------------------------------------------

internal class FakeRing(val protocol: RingProtocol) {
    val received = ArrayList<XalgoFrame>()

    /** V1.16：完整信息（类型清单）是否要先鉴权；未鉴权时 `03 21` 回 NOT_AUTHENTICATED。 */
    var infoNeedsAuth = true
    var authenticated = false
    var legacyFirmwareInfo = false
    var bindResult = 1
    var v116AuthResult = 0

    /** 戒指内部的 u64 记录：type → (record_seq, payload)。 */
    val v116Records = LinkedHashMap<Int, List<Pair<Long, ByteArray>>>()
    var packetRecords = 2
    var dropPacketIndex: Int? = null
    var rejectCursorAbove: Long? = null
    var ackResult = 0

    /** 对某个 (cmd,key) 回统一错误帧。 */
    val errors = HashMap<Pair<Int, Int>, Int>()

    /** 对某个 (cmd,key) 保持沉默。 */
    val silent = HashSet<Pair<Int, Int>>()

    val acks = ArrayList<Pair<Int, Long>>()
    val historyRequests = ArrayList<Pair<Int, Long>>()
    var streamControl = ArrayList<ByteArray>()
    /** 开启 FEATURE 流（06 01 mode=2）时回 UNKNOWN_KEY，用来测"部分开启后失败"。 */
    var rejectFeatureStream = false

    // V1.15
    /** (type, today) → 该请求的应答帧载荷（`04 04` data）。 */
    val v115Data = HashMap<Pair<Int, Int>, List<ByteArray>>()
    var v115DayCounts: Map<Int, Int> = emptyMap()
    val v115Acks = ArrayList<Int>()
    var v115TimestampOffset = 0

    var supportedTypes: List<Int> = listOf(0, 17)
    var sn = "SN0123456789ABCD"

    fun ackCount() = acks.size + v115Acks.size

    fun frames(cmd: Int, key: Int) = received.filter { it.cmd == cmd && it.key == key }

    private fun reply(f: XalgoFrame, data: ByteArray = ByteArray(0)): ByteArray =
        XalgoFrameCodec.encodeFromRing(f.seq, f.cmd, f.key, data)

    private fun errorFrame(f: XalgoFrame, code: Int): ByteArray =
        XalgoFrameCodec.encodeFromRing(
            f.seq, XalgoProtocol.CMD_SYSTEM, XalgoProtocol.KEY_ERROR,
            LeWriter(5).u8(f.cmd).u8(f.key).u8(code).u16(0).toByteArray(),
        )

    fun deviceInfoBytes(): ByteArray {
        if (legacyFirmwareInfo) return sn.toByteArray(Charsets.US_ASCII).copyOf(16) + "1.00.20".toByteArray(Charsets.US_ASCII)
        val w = LeWriter(64)
        w.u8(1)
        val snb = sn.toByteArray(Charsets.US_ASCII).copyOf(16)
        w.bytes(snb)
        w.bytes("1.0.3".toByteArray(Charsets.US_ASCII).copyOf(7))
        if (protocol == RingProtocol.V116) {
            w.u8(1).u8(1).u8(16).u8(0)
            w.bytes("HW-A".toByteArray(Charsets.US_ASCII).copyOf(8))
            w.u32(1_000_000).u32(1234).u32(0)
            w.u8(supportedTypes.size)
            for (t in supportedTypes) {
                val recs = v116Records[t].orEmpty()
                w.u8(t).u8(0x07).u32(recs.size.toLong())
                w.u64(recs.firstOrNull()?.first ?: 0).u64(recs.lastOrNull()?.first ?: 0)
            }
        }
        return w.toByteArray()
    }

    fun onFrame(f: XalgoFrame): List<ByteArray> {
        val id = f.cmd to f.key
        if (id in silent) return emptyList()
        errors[id]?.let { return listOf(errorFrame(f, it)) }
        return when {
            f.cmd == 1 && f.key == 1 -> {
                // 01 01 绑定（V1.16 下不等于会话鉴权，用来覆盖"绑定后仍要 01 03"的路径）
                if (protocol == RingProtocol.V115 && bindResult == 1) authenticated = true
                listOf(reply(f, LeWriter(32).u8(bindResult).bytes(ByteArray(30)).toByteArray()))
            }
            f.cmd == 1 && f.key == 3 -> {
                if (v116AuthResult == 0) authenticated = true
                listOf(reply(f, byteArrayOf(v116AuthResult.toByte())))
            }
            f.cmd == 3 && f.key == 0x21 ->
                if (protocol == RingProtocol.V116 && infoNeedsAuth && !authenticated) {
                    listOf(errorFrame(f, XalgoProtocol.Err.NOT_AUTHENTICATED))
                } else {
                    listOf(reply(f, deviceInfoBytes()))
                }
            f.cmd == 3 && f.key == 0x20 -> listOf(reply(f, LeWriter(4).u16(4000).u8(77).u8(0).toByteArray()))
            f.cmd == 3 && f.key == 0x24 ->
                listOf(reply(f, LeWriter(16).u32(NOW_MS / 1000 + v115TimestampOffset).u32(0).u32(0).u32(0).toByteArray()))
            f.cmd == 2 -> listOf(reply(f, byteArrayOf(1)))
            f.cmd == 4 && f.key == 2 -> {
                val w = LeWriter(40)
                for (t in XalgoAssumptions.V115_TYPES.sorted()) w.u8(v115DayCounts[t] ?: 0).u32(0)
                listOf(reply(f, w.toByteArray()))
            }
            f.cmd == 4 && f.key == 3 -> listOf(reply(f))
            f.cmd == 4 && f.key == 4 ->
                if (protocol == RingProtocol.V116) v116History(f) else v115History(f)
            f.cmd == 4 && f.key == 6 -> {
                val type = f.data.u8(0)
                val upTo = f.data.u64(1)
                acks += type to upTo
                listOf(reply(f, LeWriter(10).u8(type).u8(ackResult).u64(upTo).toByteArray()))
            }
            f.cmd == 6 && f.key == 1 -> {
                streamControl += f.data
                if (rejectFeatureStream && f.data.u8(0) == 1 && f.data.u8(1) == 2) {
                    listOf(errorFrame(f, XalgoProtocol.Err.UNKNOWN_KEY))
                } else {
                    listOf(reply(f, byteArrayOf(0)))
                }
            }
            else -> listOf(errorFrame(f, XalgoProtocol.Err.UNKNOWN_KEY))
        }
    }

    private fun v116History(f: XalgoFrame): List<ByteArray> {
        val type = f.data.u8(0)
        val since = f.data.u64(1)
        historyRequests += type to since
        val limit = rejectCursorAbove
        if (limit != null && u64Compare(since, limit) > 0) return listOf(errorFrame(f, XalgoProtocol.Err.CURSOR_OUT_OF_RANGE))
        val recs = v116Records[type].orEmpty().filter { u64Compare(it.first, since) > 0 }
        val chunks = if (recs.isEmpty()) listOf(emptyList()) else recs.chunked(packetRecords)
        val out = ArrayList<ByteArray>()
        for ((idx, chunk) in chunks.withIndex()) {
            if (idx == dropPacketIndex) continue
            val w = LeWriter(256)
            w.u8(type).u16(1).u16(idx).u8(if (idx == chunks.lastIndex) 1 else 0).u16(chunk.size)
            w.u64(chunk.firstOrNull()?.first ?: 0).u64(chunk.lastOrNull()?.first ?: 0)
            for ((s, p) in chunk) w.u64(s).bytes(p)
            out += reply(f, w.toByteArray())
        }
        return out
    }

    private fun v115History(f: XalgoFrame): List<ByteArray> {
        val type = f.data.u32(0).toInt()
        val status = f.data.u8(4)
        val today = f.data.u8(5)
        if (status == 2) {
            if (today == 1) v115Acks += type
            return listOf(reply(f, byteArrayOf(type.toByte(), 1)))
        }
        return v115Data[type to today].orEmpty().map { reply(f, it) }
    }
}

// ---------------------------------------------------------------------------------------------
// 记录构造器（载荷不含 record_seq）
// ---------------------------------------------------------------------------------------------

internal fun hrRec(ts: Long, hr: Int) = LeWriter(5).u32(ts).u8(hr).toByteArray()
internal fun tempRec(ts: Long, centi: Int) = LeWriter(8).u32(ts).u32(centi.toLong() and 0xFFFFFFFFL).toByteArray()
internal fun tempRaw17Rec(ts: Long, skin: Int, fluxRaw: Int, fluxVolt: Int, body: Int) =
    LeWriter(20).u32(ts).u32(skin.toLong() and 0xFFFFFFFFL).u32(fluxRaw.toLong() and 0xFFFFFFFFL)
        .u32(fluxVolt.toLong() and 0xFFFFFFFFL).u32(body.toLong() and 0xFFFFFFFFL).toByteArray()
internal fun stepRec(ts: Long, steps: Long, dist: Long, cal: Long) =
    LeWriter(16).u32(ts).u32(steps).u32(dist).u32(cal).toByteArray()

/** V1.15 一帧 `04 04` 应答载荷：`type | days | rsv2 | day×{ts u32, n u16, rsv2, items}`。 */
internal fun v115Frame(type: Int, days: List<Pair<Long, List<ByteArray>>>): ByteArray {
    val w = LeWriter(256).u8(type).u8(days.size).u16(0)
    for ((ts, items) in days) {
        w.u32(ts).u16(items.size).u16(0)
        for (i in items) w.bytes(i)
    }
    return w.toByteArray()
}

internal fun String.hexToBytes(): ByteArray {
    val s = replace(" ", "")
    return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** �������е��ù������� assertThrows�� */
internal inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T {
    try {
        block()
    } catch (e: Throwable) {
        if (e is T) return e
        throw e
    }
    throw AssertionError("expected ${T::class.simpleName} but nothing was thrown")
}
