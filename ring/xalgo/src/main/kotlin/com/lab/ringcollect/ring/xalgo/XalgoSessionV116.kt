package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.DeviceInfo
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.WaveformChunk
import kotlinx.coroutines.flow.FlowCollector
import timber.log.Timber

/**
 * V1.16 会话：按 `record_seq u64` 游标拉取，`04 06 up_to_seq` 逻辑确认（草案 §5、决策 D4）。
 *
 * 一次 `04 04` 传输 = 若干分包（`transfer_id` 相同，`packet_index` 从 0 连续，最后一包 `is_last=1`）。
 * 每收到若干分包就作为一个 `Batch` 交给编排层落库（`newCursors` = 已落库的最大 `record_seq`），
 * 编排层 `commit` 后继续收；**只有最后一批**携带 `04 06`，且其 `up_to_seq` = 本次传输的最大 `record_seq`。
 */
internal class XalgoSessionV116(
    link: XalgoLink,
    device: BoundDevice,
    config: XalgoConfig,
    info: DeviceInfo,
    deviceReply: XalgoDeviceReply,
) : XalgoSessionBase(link, device, config, info, deviceReply) {

    override val protocol = RingProtocol.V116

    private sealed interface TypeResult {
        data object Ok : TypeResult
        class Incomplete(val error: SyncError) : TypeResult
        class Abort(val error: SyncError) : TypeResult
    }

    /** 当前批次的累加器。 */
    private class Acc {
        val raws = ArrayList<RawPacket>()
        val samples = ArrayList<Sample>()
        val waves = ArrayList<WaveformChunk>()
        val marks = ArrayList<com.lab.ringcollect.core.model.session.RingSessionMarkRecord>()
        var records = 0
        /** 本批已含记录的最大 record_seq（0 = 无记录）。 */
        var lastSeq = 0L

        fun isEmpty() = raws.isEmpty() && waves.isEmpty()
    }

    private class PacketDecode(
        val raw: RawPacket,
        val samples: List<Sample>,
        val waves: List<WaveformChunk>,
        val marks: List<com.lab.ringcollect.core.model.session.RingSessionMarkRecord>,
        val count: Int,
        val first: Long,
        val last: Long,
    )

    override suspend fun FlowCollector<SyncEvent>.runSync(cursors: List<SyncCursor>, stats: SyncStats) {
        val entries = deviceReply.extension?.entries
        val byType = entries?.associateBy { it.type }
        val types = (entries?.filter { it.supported }?.map { it.type } ?: XalgoAssumptions.V116_DEFAULT_TYPES)
            .filter { it != XalgoHistoryType.SLEEP && it != 8 }
            .distinct()
        for ((i, type) in types.withIndex()) {
            emit(SyncEvent.Progress(SyncStage.DOWNLOADING, i.toLong(), types.size.toLong()))
            var since = 0L
            cursorValue(cursors, type)?.let { v ->
                since = parseU64(v) ?: 0L.also { Timber.w("XALGO bad cursor for type %d, restarting from 0", type) }
            }
            val e = byType?.get(type)
            if (e != null && since != 0L && u64Compare(e.newestSeq, since) < 0) {
                // 戒指端序号回退（清除用户数据/恢复出厂后重新计数）：从 0 重拉，靠去重避免重复；否则新数据会被旧游标挡住
                Timber.w("XALGO ring seq regressed for type %d (newest=%s < cursor=%s), restarting from 0", type, u64ToString(e.newestSeq), u64ToString(since))
                since = 0L
            }
            when (val r = syncType(type, since, stats)) {
                TypeResult.Ok -> {}
                is TypeResult.Incomplete -> stats.fail(r.error)
                is TypeResult.Abort -> {
                    stats.fail(r.error)
                    return
                }
            }
        }
    }

    private suspend fun FlowCollector<SyncEvent>.flush(
        type: Int, acc: Acc, final: Boolean, transferLast: Long, hadRecords: Boolean, stats: SyncStats,
    ): CommitWait? {
        if (acc.isEmpty() && !link.hasStray()) return null
        val ack = if (final && hadRecords) AckAction.V116(type, transferLast) else null
        val issued = ledger.issue(ack)
        val cursors = if (acc.lastSeq != 0L) {
            listOf(cursorOf(type, u64ToString(acc.lastSeq)))
        } else {
            emptyList()
        }
        // 先放本批数据原始包（下标与 Sample.rawIndex 对应），迟到/异常的 stray 原始包追加在末尾，不改变前面的下标
        val raws = ArrayList(acc.raws).also { it.addAll(link.drainStray()) }
        val batch = SyncEvent.Batch(issued.token, raws, ArrayList(acc.samples), ArrayList(acc.waves), cursors, sessionMarks = ArrayList(acc.marks))
        val r = emitBatch(batch, issued.done, stats)
        acc.raws.clear(); acc.samples.clear(); acc.waves.clear(); acc.marks.clear(); acc.records = 0; acc.lastSeq = 0L
        return r
    }

    private suspend fun FlowCollector<SyncEvent>.syncType(type: Int, since0: Long, stats: SyncStats): TypeResult {
        var since = since0
        var retriedFromZero = false
        val timeouts = config.timeouts
        outer@ while (true) {
            val seq = link.send(XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_DETAIL, LeWriter(9).u8(type).u64(since).toByteArray())
            val match = link.matcher(seq, XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_DETAIL, lenient = false)
            val acc = Acc()
            var expectedIndex = 0
            var transferId = -1
            var transferLast = 0L
            var hadRecords = false

            /** 异常结束：先把已收到的连续前缀落库（游标只推进到前缀末尾，不带确认），再按 [result] 返回。 */
            suspend fun FlowCollector<SyncEvent>.bail(result: TypeResult): TypeResult {
                val r = flush(type, acc, final = false, transferLast = 0, hadRecords = false, stats = stats)
                return if (r == CommitWait.TIMEOUT) TypeResult.Abort(SyncError.TIMEOUT) else result
            }

            while (true) {
                val ev = link.awaitFrame(timeouts.transferPacketMs, match)
                    ?: return bail(TypeResult.Incomplete(SyncError.TIMEOUT))
                val f = ev.frame
                if (f.isErrorFrame) {
                    link.addStray(link.rawFromFrame(ev, XalgoLink.kindOf(f.cmd, f.key)))
                    val code = if (f.data.size >= 3) f.data.u8(2) else 0xFF
                    when (code) {
                        XalgoProtocol.Err.CURSOR_OUT_OF_RANGE ->
                            if (since != 0L && !retriedFromZero && expectedIndex == 0) {
                                Timber.w("XALGO cursor rejected for type %d, retrying from 0", type)
                                since = 0L
                                retriedFromZero = true
                                continue@outer
                            } else {
                                return bail(TypeResult.Incomplete(SyncError.PROTOCOL_ERROR))
                            }
                        XalgoProtocol.Err.BUSY -> return bail(TypeResult.Incomplete(SyncError.DEVICE_BUSY))
                        XalgoProtocol.Err.DEPRECATED, XalgoProtocol.Err.UNKNOWN_KEY, XalgoProtocol.Err.UNKNOWN_CMD,
                        XalgoProtocol.Err.INVALID_PARAM, XalgoProtocol.Err.UNSUPPORTED_VERSION -> {
                            Timber.w("XALGO type %d not available (err=%02x), skipped", type, code)
                            return TypeResult.Ok
                        }
                        XalgoProtocol.Err.NOT_AUTHENTICATED -> return TypeResult.Abort(SyncError.PROTOCOL_ERROR)
                        else -> return bail(TypeResult.Incomplete(SyncError.PROTOCOL_ERROR))
                    }
                }
                val d = f.data
                if (f.cmd != XalgoProtocol.CMD_SYNC || f.key != XalgoProtocol.KEY_SYNC_DETAIL || d.size < 24 || d.u8(0) != type) {
                    link.addStray(link.rawFromFrame(ev, XalgoLink.kindOf(f.cmd, f.key)))
                    return bail(TypeResult.Incomplete(SyncError.PROTOCOL_ERROR))
                }
                val tid = d.u16(1)
                val pidx = d.u16(3)
                val isLast = d.u8(5) != 0
                val count = d.u16(6)
                val first = d.u64(8)
                val last = d.u64(16)
                if (expectedIndex == 0) transferId = tid
                val strayKind = rawKind(type)
                if (tid != transferId || pidx > expectedIndex) {
                    link.addStray(link.rawFromFrame(ev, strayKind))
                    return bail(TypeResult.Incomplete(SyncError.BATCH_INCOMPLETE))
                }
                if (pidx < expectedIndex) {
                    // 重复包：留原始字节，不重复计入
                    link.addStray(link.rawFromFrame(ev, strayKind))
                    continue
                }
                val p = decodePacket(type, d, ev.hostUtcMs, acc.raws.size, tid, pidx, isLast, count, first, last)
                if (p == null || (p.count > 0 && hadRecords && u64Compare(p.first, transferLast) <= 0)) {
                    Timber.w("XALGO inconsistent history packet type=%d idx=%d", type, pidx)
                    link.addStray(link.rawFromFrame(ev, strayKind))
                    return bail(TypeResult.Incomplete(SyncError.PROTOCOL_ERROR))
                }
                acc.raws += p.raw
                acc.samples += p.samples
                acc.waves += p.waves
                acc.marks += p.marks
                if (p.count > 0) {
                    acc.records += p.count
                    acc.lastSeq = p.last
                    transferLast = p.last
                    hadRecords = true
                }
                expectedIndex++

                if (isLast) {
                    return when (flush(type, acc, final = true, transferLast = transferLast, hadRecords = hadRecords, stats = stats)) {
                        CommitWait.TIMEOUT -> TypeResult.Abort(SyncError.TIMEOUT)
                        CommitWait.ACK_FAILED -> TypeResult.Incomplete(SyncError.BATCH_INCOMPLETE)
                        else -> TypeResult.Ok
                    }
                }
                if (acc.records >= config.maxRecordsPerBatch) {
                    if (flush(type, acc, final = false, transferLast = 0, hadRecords = false, stats = stats) == CommitWait.TIMEOUT) {
                        return TypeResult.Abort(SyncError.TIMEOUT)
                    }
                }
            }
        }
    }

    /**
     * 解一个 `04 04` 分包。返回 null = 包内部不自洽（序号乱序/与包头不符），调用方不得据此推进游标或确认。
     * 类型未知或长度对不上时**不算不自洽**：只存原始包（`decoded_json=NULL`），仍可推进游标（原始字节已落盘）。
     */
    private fun decodePacket(
        type: Int, d: ByteArray, hostMs: Long, rawIndex: Int,
        tid: Int, pidx: Int, isLast: Boolean, count: Int, first: Long, last: Long,
    ): PacketDecode? {
        val body = d.copyOfRange(24, d.size)
        if (count == 0) {
            if (body.isNotEmpty()) return null
        } else if (u64Compare(first, last) > 0) {
            return null
        }
        val recLen = XalgoHistoryDecoder.v116RecordLen(type)
        val samples = ArrayList<Sample>()
        val waves = ArrayList<WaveformChunk>()
        val notes = ArrayList<Map<String, Any?>>()
        val marks = ArrayList<com.lab.ringcollect.core.model.session.RingSessionMarkRecord>()
        var decoded = false
        var skippedTs = 0
        var firstTsUtcMs: Long? = null
        if (count > 0 && recLen != null) {
            val stride = 8 + recLen
            if (body.size == count * stride) {
                var prev = 0L
                for (i in 0 until count) {
                    val s = body.u64(i * stride)
                    if (i == 0 && s != first) return null
                    if (i > 0 && u64Compare(s, prev) <= 0) return null
                    prev = s
                }
                if (prev != last) return null
                val ctx = DecodeContext(device.deviceId, rawIndex, hostMs, config.nowMs())
                decoded = true
                for (i in 0 until count) {
                    val payload = body.copyOfRange(i * stride + 8, (i + 1) * stride)
                    if (type == 0x61) {
                        try { marks += XalgoSessionMarkCodec.history(payload,device.deviceId,body.u64(i * stride)) }
                        catch (e: RingException) { return null }
                        continue
                    }
                    val rec = XalgoHistoryDecoder.decodeRecord(type, payload, ctx)
                    if (rec == null) {
                        decoded = false
                        continue
                    }
                    samples += rec.samples
                    waves += rec.waveforms
                    rec.note?.let { notes += it }
                    if (rec.skippedInvalidTs) skippedTs++
                    if (i == 0) {
                        val ts = payload.u32(0)
                        if (ctx.plausible(ts)) firstTsUtcMs = ctx.utcSec(ts) * 1000L
                    }
                }
            } else {
                Timber.w("XALGO packet length mismatch for type %d: body=%d count=%d stride=%d", type, body.size, count, stride)
            }
        }
        if (!decoded) {
            samples.clear()
            waves.clear()
            notes.clear()
            marks.clear()
        }
        val json = if (decoded) {
            jsonOf(
                linkedMapOf<String, Any?>(
                    "type" to type, "transfer_id" to tid, "packet_index" to pidx, "is_last" to isLast,
                    "count" to count, "first_seq" to u64ToString(first), "last_seq" to u64ToString(last),
                    "samples" to samples.size, "skipped_invalid_ts" to skippedTs,
                ).also { if (notes.isNotEmpty()) it["events"] = notes },
            )
        } else {
            null
        }
        val raw = newRaw(
            kind = rawKind(type), hostMs = hostMs, payload = d.copyOf(),
            deviceTs = if (count > 0) "${u64ToString(first)}-${u64ToString(last)}" else null,
            deviceTsUtcMs = firstTsUtcMs, json = json, version = XalgoHistoryDecoder.VERSION_V116,
        )
        return PacketDecode(raw, samples, waves, marks, count, first, last)
    }

    override suspend fun sendAck(action: AckAction) {
        val a = action as? AckAction.V116 ?: error("V1.16 session received a V1.15 ack")
        val reply = try {
            link.request(
                XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_ACK,
                LeWriter(9).u8(a.type).u64(a.upToSeq).toByteArray(),
                lenient = false,
            )
        } catch (e: XalgoErrorFrameException) {
            throw e.toRingException()
        }
        // 应答：type u8 | result u8 (0=成功) | acked_up_to_seq u64
        if (reply.data.size < 10 || reply.data.u8(1) != 0) throw RingException(SyncError.PROTOCOL_ERROR)
        recordAcked(a.type, u64ToString(a.upToSeq))
        Timber.d("XALGO ack type=%d acked=%s", a.type, u64ToString(reply.data.u64(2)))
    }
}
