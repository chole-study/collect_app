package com.lab.ringcollect.testing.replay.xalgo

import com.lab.ringcollect.core.ble.BleException
import com.lab.ringcollect.core.ble.ConnectionState
import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.ble.Notification
import com.lab.ringcollect.ring.xalgo.FrameAssembler
import com.lab.ringcollect.ring.xalgo.FrameEvent
import com.lab.ringcollect.ring.xalgo.XalgoFrame
import com.lab.ringcollect.ring.xalgo.XalgoFrameCodec
import com.lab.ringcollect.ring.xalgo.XalgoProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.ByteArrayOutputStream
import java.util.UUID

/** 小端字节构造器（假戒指用，和 `:ring:xalgo` 的内部 `LeWriter` 等价）。 */
class LeBytes {
    private val out = ByteArrayOutputStream()
    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
    fun u32(v: Long) = apply { for (k in 0 until 4) out.write(((v shr (8 * k)) and 0xFF).toInt()) }
    fun u64(v: Long) = apply { for (k in 0 until 8) out.write(((v shr (8 * k)) and 0xFF).toInt()) }
    fun bytes(b: ByteArray) = apply { out.write(b) }
    fun toByteArray(): ByteArray = out.toByteArray()
}

private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
private fun ByteArray.u64(i: Int): Long {
    var v = 0L
    for (k in 7 downTo 0) v = (v shl 8) or u8(i + k).toLong()
    return v
}

/**
 * 假 XALGO 戒指（V1.16 协议，只实现同步所需的命令）：脚本化应答，记录收到的确认。
 * 契约 §13 WP8 的"假 XALGO 戒指"雏形；WP4 用它做"连接 → 落库 → 确认"的端到端测试。
 *
 * 行为要点：
 * - `04 04`（历史请求）只返回 `record_seq > since_seq` 的记录；
 * - `04 06`（确认）只记录到 [acks]，**记录不会因确认而消失**（"删除"语义由戒指固件决定，测试只关心确认是否发出、何时发出）；
 * - 未鉴权时 `03 21` 回 `NOT_AUTHENTICATED`，和真机行为一致，覆盖适配器的鉴权路径。
 */
class FakeXalgoRing {
    val received = java.util.concurrent.CopyOnWriteArrayList<XalgoFrame>()
    var sessionCommands = false
    var extensionVersionOverride: Int? = null
    var supportedProfileMask = 1
    var nowSec = 1_800_000_000L
    var batteryPct = 77
    var rejectNextStart: Int? = null
    private var activeId = 0L
    private var activeKind = 0
    private var activeStart = 0L
    private var activeMax = 0
    private var markSeq = 0L
    private val commandResults = HashMap<String, ByteArray>()
    private val backfills = HashMap<String, Pair<ByteArray,ByteArray>>()
    var authenticated = false
    var sn = "SN0123456789ABCD"

    /** type → (record_seq, 载荷)。 */
    val records = LinkedHashMap<Int, List<Pair<Long, ByteArray>>>()
    var packetRecords = 50

    /** `(type, up_to_seq)`：戒指收到的确认。 */
    val acks = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Long>>()

    /** `(type, since_seq)`：戒指收到的历史请求。 */
    val historyRequests = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Long>>()

    val supportedTypes: List<Int> get() = records.keys.toList()

    fun ackCount() = acks.size

    private fun reply(f: XalgoFrame, data: ByteArray = ByteArray(0)): ByteArray =
        XalgoFrameCodec.encodeFromRing(f.seq, f.cmd, f.key, data)

    private fun errorFrame(f: XalgoFrame, code: Int): ByteArray =
        XalgoFrameCodec.encodeFromRing(
            f.seq, XalgoProtocol.CMD_SYSTEM, XalgoProtocol.KEY_ERROR,
            LeBytes().u8(f.cmd).u8(f.key).u8(code).u16(0).toByteArray(),
        )

    private fun deviceInfoBytes(): ByteArray {
        val w = LeBytes()
        w.u8(1)
        w.bytes(sn.toByteArray(Charsets.US_ASCII).copyOf(16))
        w.bytes("1.0.3".toByteArray(Charsets.US_ASCII).copyOf(7))
        w.u8(extensionVersionOverride ?: if(sessionCommands) 2 else 1).u8(1).u8(16).u8(0)
        w.bytes("HW-A".toByteArray(Charsets.US_ASCII).copyOf(8))
        w.u32(1_000_000).u32(1234).u32(0)
        if(sessionCommands) w.u16(supportedProfileMask).u8(if(activeId!=0L) 1 else 0).u32(activeId).u8(activeKind).u8(0).u16(activeMax)
        w.u8(supportedTypes.size)
        for (t in supportedTypes) {
            val recs = records[t].orEmpty()
            w.u8(t).u8(0x07).u32(recs.size.toLong())
            w.u64(recs.firstOrNull()?.first ?: 0).u64(recs.lastOrNull()?.first ?: 0)
        }
        return w.toByteArray()
    }

    /** 收到一帧，返回要发回的字节（可能是多帧）。 */
    fun onFrame(f: XalgoFrame): List<ByteArray> {
        expireSession()
        received += f
        return when {
            f.cmd == 1 && f.key == 1 -> {
                authenticated = true
                listOf(reply(f, LeBytes().u8(1).bytes(ByteArray(30)).toByteArray()))
            }
            f.cmd == 1 && f.key == 3 -> {
                authenticated = true
                listOf(reply(f, byteArrayOf(0)))
            }
            f.cmd == 3 && f.key == 0x21 ->
                if (!authenticated) listOf(errorFrame(f, XalgoProtocol.Err.NOT_AUTHENTICATED))
                else listOf(reply(f, deviceInfoBytes()))
            f.cmd == 3 && f.key == 0x20 -> listOf(reply(f, LeBytes().u16(4000).u8(77).u8(0).toByteArray()))
            f.cmd == 2 -> listOf(reply(f, byteArrayOf(1)))
            f.cmd == 4 && f.key == 4 -> history(f)
            f.cmd == 4 && f.key == 6 -> {
                val type = f.data.u8(0)
                val upTo = f.data.u64(1)
                acks += type to upTo
                listOf(reply(f, LeBytes().u8(type).u8(0).u64(upTo).toByteArray()))
            }
            f.cmd == 6 && f.key in 0x10..0x14 -> sessionCommand(f)
            f.cmd == 6 && f.key == 1 -> listOf(reply(f, byteArrayOf(0)))
            else -> listOf(errorFrame(f, XalgoProtocol.Err.UNKNOWN_KEY))
        }
    }


    /** Firmware timeout/low-battery history is independent of the phone process. */
    fun expireSession(reason: Int = 1) {
        if(activeId != 0L && (reason != 1 || nowSec >= activeStart + activeMax * 60L)) {
            writeMark(2,activeKind,0,activeId,nowSec,reason,4)
            activeId=0;activeKind=0;activeMax=0;activeStart=0
        }
    }
    private fun ByteArray.u16(i:Int)=u8(i) or (u8(i+1) shl 8)
    private fun ByteArray.u32(i:Int):Long { var n=0L;for(k in 3 downTo 0)n=(n shl 8) or u8(i+k).toLong();return n }
    private fun writeMark(kind:Int,sessionKind:Int,activity:Int,id:Long,user:Long,reason:Int,flags:Int):Long {
        val seq=++markSeq
        val data=LeBytes().u32(nowSec).u8(kind).u8(sessionKind).u16(activity).u32(id).u32(user).u8(reason).u8(flags).toByteArray()
        records[0x61]=records[0x61].orEmpty()+listOf(seq to data)
        return seq
    }
    private fun sessionCommand(f:XalgoFrame):List<ByteArray> {
        if(!authenticated)return listOf(errorFrame(f,XalgoProtocol.Err.NOT_AUTHENTICATED))
        if(!sessionCommands)return listOf(errorFrame(f,XalgoProtocol.Err.UNKNOWN_KEY))
        val d=f.data
        fun out(data:ByteArray)=listOf(reply(f,data))
        when(f.key) {
            0x10 -> {
                if(d.size!=16)return listOf(errorFrame(f,XalgoProtocol.Err.INVALID_PARAM))
                val id=d.u32(0);val kind=d.u8(4);val requestedMax=d.u16(9);val max=if(requestedMax==0)(if(kind==1)840 else 180)else requestedMax
                val cached=commandResults["start:$id"]
                if(cached!=null)return out(cached)
                val rejection=rejectNextStart.also{rejectNextStart=null}
                val code=rejection ?: when { id==0L || kind !in 1..2 || max<1 || max>(if(kind==1)840 else 360)->4;d.u8(5)!=0->3;activeId!=0L->1;else->0 }
                var seq=0L
                if(code==0) {
                    activeId=id;activeKind=kind;activeStart=d.u32(11);activeMax=max
                    seq=writeMark(if(d.u8(15)and 1!=0)3 else 1,kind,d.u16(6),id,activeStart,0,4 or(if(d.u8(15)and 1!=0)2 else 0))
                }
                val result=LeBytes().u8(code).u32(if(code==1)activeId else id).u32(nowSec).u16(max).u8(batteryPct).u64(seq).toByteArray()
                if(code==0)commandResults["start:$id"]=result
                return out(result)
            }
            0x11 -> {
                if(d.size!=9)return listOf(errorFrame(f,XalgoProtocol.Err.INVALID_PARAM))
                val id=d.u32(0);commandResults["end:$id"]?.let{return out(it)}
                val code=if(activeId==0L)1 else if(id!=activeId)2 else 0
                val seq=if(code==0)writeMark(2,activeKind,0,id,d.u32(4),d.u8(8),4) else 0
                val result=LeBytes().u8(code).u32(id).u32(nowSec).u64(seq).toByteArray()
                if(code==0){activeId=0;activeKind=0;activeMax=0;activeStart=0;commandResults["end:$id"]=result}
                return out(result)
            }
            0x12 -> return out(LeBytes().u8(if(activeId!=0L)1 else 0).u32(activeId).u8(activeKind).u8(0).u16(0).u32(activeStart).u32(nowSec).u16(activeMax).u16(((activeStart+activeMax*60L-nowSec)/60).coerceAtLeast(0).toInt()).u64(markSeq).toByteArray())
            0x13 -> {
                if(d.size!=6)return listOf(errorFrame(f,XalgoProtocol.Err.INVALID_PARAM))
                val max=d.u16(4);val code=if(activeId==0L || d.u32(0)!=activeId || max<activeMax || max>(if(activeKind==1)840 else 360))4 else 0
                if(code==0)activeMax=max
                return out(LeBytes().u8(code).u16(activeMax).u16(activeMax).toByteArray())
            }
            0x14 -> {
                if(d.size!=13)return listOf(errorFrame(f,XalgoProtocol.Err.INVALID_PARAM))
                val key="${d.u32(0)}:${d.u8(4)}"
                backfills[key]?.let{return out(if(it.first.contentEquals(d))it.second else LeBytes().u8(4).u64(0).toByteArray())}
                val seq=writeMark(if(d.u8(4)==1)3 else 4,d.u8(5),d.u16(6),d.u32(0),d.u32(8),d.u8(12),6)
                val result=LeBytes().u8(0).u64(seq).toByteArray();backfills[key]=d.copyOf() to result
                return out(result)
            }
        }
        return listOf(errorFrame(f,XalgoProtocol.Err.UNKNOWN_KEY))
    }

    private fun history(f: XalgoFrame): List<ByteArray> {
        val type = f.data.u8(0)
        val since = f.data.u64(1)
        historyRequests += type to since
        val recs = records[type].orEmpty().filter { java.lang.Long.compareUnsigned(it.first, since) > 0 }
        val chunks = if (recs.isEmpty()) listOf(emptyList()) else recs.chunked(packetRecords)
        return chunks.mapIndexed { idx, chunk ->
            val w = LeBytes()
            w.u8(type).u16(1).u16(idx).u8(if (idx == chunks.lastIndex) 1 else 0).u16(chunk.size)
            w.u64(chunk.firstOrNull()?.first ?: 0).u64(chunk.lastOrNull()?.first ?: 0)
            for ((s, p) in chunk) w.u64(s).bytes(p)
            reply(f, w.toByteArray())
        }
    }

    companion object {
        /** 类型 0（心率）记录载荷：`ts u32 (UTC 秒) | hr u8`。 */
        fun hrRecord(tsSec: Long, hr: Int): ByteArray = LeBytes().u32(tsSec).u8(hr).toByteArray()

        /** 类型 3（皮温）记录载荷：`ts u32 | temp i32 (0.01 °C)`。 */
        fun tempRecord(tsSec: Long, centi: Int): ByteArray =
            LeBytes().u32(tsSec).u32(centi.toLong() and 0xFFFFFFFFL).toByteArray()
    }
}

/**
 * 假 GATT：App 写入的字节重组成帧交给 [FakeXalgoRing]，应答按 [notifyChunk] 切成 Notify 发回。
 *
 * 故障注入：
 * - [failWriteWhen]：对满足条件的帧，写入抛 [BleException]（`DISCONNECTED`）并把连接置为断开，**该帧不会到达戒指**
 *   （例如对 `04 06` 确认帧使用，模拟"`commit()` 发出前断连"）；
 * - [disconnect] 之后写入同样失败。
 */
class FakeXalgoGatt(
    val ring: FakeXalgoRing,
    override val mac: String = "C0:2E:84:32:05:65",
    var notifyChunk: Int = 100,
) : GattClient {
    private val notif = MutableSharedFlow<Notification>(extraBufferCapacity = 8192)
    private val state = MutableStateFlow(ConnectionState.DISCONNECTED)
    private val txAssembler = FrameAssembler()

    val writtenFrames = ArrayList<XalgoFrame>()
    var connectCount = 0
        private set

    /** 非空时，写入满足条件的帧会触发断连。 */
    var dropReplyWhen: ((XalgoFrame) -> Boolean)? = null

    var failWriteWhen: ((XalgoFrame) -> Boolean)? = null

    /** connect 失败（如蓝牙关闭）。 */
    var connectError: BleException? = null

    override suspend fun connect(timeoutMs: Long) {
        connectError?.let { throw it }
        connectCount++
        state.value = ConnectionState.CONNECTED
    }

    override suspend fun requestMtu(mtu: Int): Int = mtu

    override suspend fun enableNotify(service: UUID, characteristic: UUID) {}

    override val notifications: Flow<Notification> get() = notif.asSharedFlow()

    override suspend fun write(service: UUID, characteristic: UUID, data: ByteArray, withResponse: Boolean) {
        if (state.value != ConnectionState.CONNECTED) {
            throw BleException(BleException.Kind.DISCONNECTED, "fake gatt not connected")
        }
        val out = ByteArrayOutputStream()
        for (ev in txAssembler.feed(data, 0)) {
            if (ev is FrameEvent.Frame) {
                writtenFrames += ev.frame
                if (failWriteWhen?.invoke(ev.frame) == true) {
                    state.value = ConnectionState.DISCONNECTED
                    txAssembler.reset()
                    throw BleException(BleException.Kind.DISCONNECTED, "injected disconnect")
                }
                for (r in ring.onFrame(ev.frame)) if(dropReplyWhen?.invoke(ev.frame)!=true) out.write(r)
            }
        }
        emitFromRing(out.toByteArray())
    }

    private fun emitFromRing(bytes: ByteArray) {
        var off = 0
        while (off < bytes.size) {
            val end = minOf(bytes.size, off + notifyChunk)
            check(notif.tryEmit(Notification(XalgoProtocol.NOTIFY_UUID, bytes.copyOfRange(off, end), 1_000L + off))) {
                "fake notify buffer full"
            }
            off = end
        }
    }

    override suspend fun disconnect() {
        state.value = ConnectionState.DISCONNECTED
    }

    override val connectionState: StateFlow<ConnectionState> get() = state
}
