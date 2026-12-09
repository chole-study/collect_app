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
 * V1.15 会话（兼容层，PDF §2.4）：`04 02` 开始 → 逐类型 `04 04 status=1` 拉取 → `04 04 status=2` 删除已传历史。
 *
 * V1.15 没有序号游标：戒指每次都重发"今天"的数据（`today=0`，永不删除），历史数据（`today=1`）确认后才删。
 * 所以本类的确认动作是**破坏性**的，只有同时满足下面全部条件才会登记：
 * 1. 该类型历史数据已作为 `Batch` 交给编排层，且编排层 `commit` 了它（落库事务已提交）；
 * 2. 收到的帧整体格式自洽（天数/点数/长度全部对上），没有截断；
 * 3. 若 `04 02` 报告了该类型的未同步天数，则已收到的天数 ≥ 报告天数；
 * 4. [XalgoConfig.v115SendDeleteAck] 为 true。
 * 5. 不是 exact23 的已发货布局：本次只确认其读请求格式，不启用或扩展其删除确认路径。
 *
 * 游标（`history_<type>`）仅用于报告：值 = 最近一次已落库记录的设备时间戳原值；V1.15 请求本身不带游标。
 */
internal class XalgoSessionV115(
    link: XalgoLink,
    device: BoundDevice,
    config: XalgoConfig,
    info: DeviceInfo,
    deviceReply: XalgoDeviceReply,
    /** 设备时间戳相对 UTC 的偏移秒数（UTC 解释为 0）。 */
    private val tsOffsetSec: Int,
) : XalgoSessionBase(link, device, config, info, deviceReply) {

    override val protocol = RingProtocol.V115

    // Only the exact SN[16]+soft[7] device-info layout identifies the shipped byte-type request.
    // Typed 24-byte V1.15 and all V1.16 traffic keep their existing encodings.
    private val legacyByteTypeRequests = deviceReply.deviceType == null

    private class DayCount(val days: Int)

    override suspend fun FlowCollector<SyncEvent>.runSync(cursors: List<SyncCursor>, stats: SyncStats) {
        val types = if (legacyByteTypeRequests) Legacy23History.TYPES else XalgoAssumptions.V115_TYPES
        val reported = queryDayCounts(types)
        var step = 0L
        val total = types.size * (if (legacyByteTypeRequests && config.v115TodayOnly) 1L else 2L)
        for (type in types) {
            for (today in intArrayOf(1, 0)) {
                // Exact SN16+soft7 firmware uses today=0 for its live/current-day buffer.
                if (legacyByteTypeRequests && config.v115TodayOnly && today == 1) continue
                emit(SyncEvent.Progress(SyncStage.DOWNLOADING, step++, total))
                val reportedDays = if (today == 1) reported?.get(type)?.days else null
                if (today == 1 && reportedDays == 0) continue
                when (collectType(type, today, reportedDays, stats)) {
                    CommitWait.TIMEOUT -> {
                        stats.fail(SyncError.TIMEOUT)
                        return
                    }
                    CommitWait.ACK_FAILED -> stats.fail(SyncError.BATCH_INCOMPLETE)
                    else -> {}
                }
            }
        }
        if (legacyByteTypeRequests && collectCurrentSteps(stats) == CommitWait.TIMEOUT) {
            stats.fail(SyncError.TIMEOUT)
            return
        }
        // 结束同步（`04 03`，应答 KEY 在 PDF 里写成 0x01，两种都接受）；失败不影响已落库的数据
        try {
            link.request(
                XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_END, lenient = true,
                alts = listOf(XalgoProtocol.CMD_SYNC to 0x01), timeoutMs = 1_000,
            )
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("XALGO V1.15 end-sync (04 03) not acknowledged: %s", e.javaClass.simpleName)
        }
    }

    private suspend fun FlowCollector<SyncEvent>.collectCurrentSteps(stats: SyncStats): CommitWait? {
        link.send(XalgoProtocol.CMD_GET, XalgoProtocol.KEY_GET_STEPS)
        val ev = link.awaitFrame(XalgoAssumptions.V115_FIRST_FRAME_MS) {
            it.cmd == XalgoProtocol.CMD_GET && it.key == XalgoProtocol.KEY_GET_STEPS
        }
        val raws = ArrayList<RawPacket>()
        val samples = ArrayList<Sample>()
        if (ev == null) stats.fail(SyncError.TIMEOUT) else {
            val sample = CurrentStepsSnapshot.decode(ev.frame.data, device.deviceId, ev.hostUtcMs, 0, config.nowMs())
            if (sample == null) stats.fail(SyncError.PROTOCOL_ERROR) else samples += sample
            raws += newRaw("cmd_03_key_24_current_steps", ev.hostUtcMs, ev.frame.data.copyOf(),
                deviceTs = null, deviceTsUtcMs = sample?.tsUtcMs,
                json = jsonOf("source" to "current_steps_snapshot", "cumulative" to true, "decoded" to (sample != null),
                    "history_scope" to if (config.v115TodayOnly) "TODAY_ONLY" else "ALL_AVAILABLE"),
                version = "1.15-legacy23-b")
        }
        raws.addAll(link.drainStray())
        if (raws.isEmpty()) return null
        val issued = ledger.issue(null)
        return emitBatch(SyncEvent.Batch(issued.token, raws, samples, emptyList(), emptyList()), issued.done, stats)
    }

    /**
     * `04 02`：按位图请求各类型未同步天数。应答里 `(count u8, size u32)` 的排布 PDF 没写全（缺步数项），
     * 只有"应答对数 == 请求类型数"时才按类型升序对应，否则视为未知（改用空闲超时判定结束）。
     */
    private suspend fun queryDayCounts(types: List<Int>): Map<Int, DayCount>? {
        val bitmap = types.fold(0L) { acc, t -> acc or (1L shl t) }
        val reply = try {
            link.request(
                XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_START, LeWriter(4).u32(bitmap).toByteArray(),
                lenient = true,
            )
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("XALGO V1.15 start-sync (04 02) failed: %s", e.javaClass.simpleName)
            return null
        }
        val d = reply.data
        val sorted = types.sorted()
        if (d.size % 5 != 0 || d.size / 5 != sorted.size) {
            Timber.w("XALGO V1.15 04 02 layout unknown (len=%d), falling back to idle timeout", d.size)
            return null
        }
        return sorted.withIndex().associate { (i, t) -> t to DayCount(d.u8(i * 5)) }
    }

    private suspend fun FlowCollector<SyncEvent>.collectType(
        type: Int, today: Int, reportedDays: Int?, stats: SyncStats,
    ): CommitWait? {
        if (legacyByteTypeRequests) return collectLegacyType(type, today, reportedDays, stats)
        val kind = rawKind(type, if (today == 0) "_today" else "")
        val seq = link.send(
            XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_DETAIL,
            if (legacyByteTypeRequests) LeWriter(3).u8(type).u8(1).u8(today).toByteArray()
            else LeWriter(6).u32(type.toLong()).u8(1).u8(today).toByteArray(),
        )
        val match = link.matcher(seq, XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_DETAIL, lenient = true)
        val raws = ArrayList<RawPacket>()
        val samples = ArrayList<Sample>()
        val waves = ArrayList<WaveformChunk>()
        var days = 0
        var frames = 0
        var layoutOk = true
        var maxTs: Long? = null

        var ev = link.awaitFrame(XalgoAssumptions.V115_FIRST_FRAME_MS, match)
        while (ev != null) {
            val f = ev.frame
            if (f.isErrorFrame || f.cmd != XalgoProtocol.CMD_SYNC || f.key != XalgoProtocol.KEY_SYNC_DETAIL ||
                f.data.size < 4 || f.data.u8(0) != type
            ) {
                // 不是这个类型的数据帧：原始字节留作 stray，不计入，也不允许确认
                link.addStray(link.rawFromFrame(ev, XalgoLink.kindOf(f.cmd, f.key)))
                layoutOk = false
            } else {
                val ctx = DecodeContext(device.deviceId, raws.size, ev.hostUtcMs, config.nowMs(), tsOffsetSec)
                val p = XalgoV115Decoder.parse(f.data, ctx)
                var json: String? = null
                if (p == null) {
                    layoutOk = false
                } else {
                    days += p.days
                    if (!p.layoutOk) layoutOk = false
                    samples += p.samples
                    waves += p.waveforms
                    p.maxTs?.let { if (maxTs == null || it > maxTs!!) maxTs = it }
                    if (p.layoutOk && type !in XalgoAssumptions.V115_RAW_ONLY_TYPES) {
                        json = jsonOf(
                            "type" to type, "today" to today, "days" to p.days,
                            "samples" to p.samples.size, "skipped_invalid_ts" to p.invalidTsRecords,
                        )
                    }
                }
                raws += newRaw(
                    kind = kind, hostMs = ev.hostUtcMs, payload = f.data.copyOf(),
                    deviceTs = p?.maxTs?.toString(),
                    deviceTsUtcMs = p?.maxTs?.takeIf { ctx.plausible(it) }?.let { ctx.utcSec(it) * 1000L },
                    json = json, version = XalgoHistoryDecoder.VERSION_V115,
                )
                frames++
                if (today == 1 && reportedDays != null && days >= reportedDays) break
            }
            ev = link.awaitFrame(XalgoAssumptions.V115_IDLE_END_MS, match)
        }
        // This shipped layout explicitly returns type/days=0 for an empty history.
        // Silence is not evidence of emptiness, even when earlier control replies remain as stray.
        if (legacyByteTypeRequests && frames == 0) {
            stats.fail(SyncError.TIMEOUT)
            Timber.w("XALGO legacy23 history response missing type=%d today=%d", type, today)
        }
        if (raws.isEmpty() && !link.hasStray()) return null

        val dayCountOk = reportedDays == null || days >= reportedDays
        if (legacyByteTypeRequests && frames > 0) {
            if (!layoutOk) stats.fail(SyncError.PROTOCOL_ERROR)
            else if (!dayCountOk) stats.fail(SyncError.BATCH_INCOMPLETE)
        }
        val canAck = !legacyByteTypeRequests && today == 1 && frames > 0 && layoutOk && dayCountOk && config.v115SendDeleteAck
        if (today == 1 && frames > 0 && !canAck) {
            // 关闭是默认状态（D7 第 1 条），只在"本应发送却被格式/天数检查拦下"时才告警
            if (config.v115SendDeleteAck) {
                Timber.w("XALGO V1.15 type %d: delete-ack withheld (layoutOk=%s dayCountOk=%s legacy23=%s)", type, layoutOk, dayCountOk, legacyByteTypeRequests)
            } else {
                Timber.d("XALGO V1.15 type %d: delete-ack disabled by config", type)
            }
        }
        val issued = ledger.issue(if (canAck) AckAction.V115(type, maxTs?.toString() ?: "") else null)
        val newCursors = if (today == 1 && maxTs != null) {
            listOf(cursorOf(type, maxTs.toString()))
        } else {
            emptyList()
        }
        raws.addAll(link.drainStray())
        return emitBatch(SyncEvent.Batch(issued.token, raws, samples, waves, newCursors), issued.done, stats)
    }

    private suspend fun FlowCollector<SyncEvent>.collectLegacyType(type: Int, today: Int, reportedDays: Int?, stats: SyncStats): CommitWait? {
        link.send(XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_DETAIL, LeWriter(3).u8(type).u8(1).u8(today).toByteArray())
        val parts = ArrayList<Legacy23History.Part>()
        val raws = ArrayList<RawPacket>()
        var bytes = 0L
        val match: (XalgoFrame) -> Boolean = { it.cmd == XalgoProtocol.CMD_SYNC && it.key == XalgoProtocol.KEY_SYNC_DETAIL }
        var ev = link.awaitFrame(XalgoAssumptions.V115_FIRST_FRAME_MS, match)
        while (ev != null) {
            val f = ev.frame
            parts += Legacy23History.Part(f.seq, f.data.copyOf(), ev.hostUtcMs)
            raws += newRaw(rawKind(type, if (today == 0) "_today" else ""), ev.hostUtcMs, f.data.copyOf(),
                deviceTs = null, deviceTsUtcMs = null,
                json = jsonOf("legacy23" to true, "packet_seq" to f.seq, "source_type" to type,
                    "timestamp_offset_sec" to tsOffsetSec,
                    "record_layout_supported" to true, "reference_profile" to com.lab.ringcollect.core.model.ApolloR18Protocol.PROFILE), version = "1.15-legacy23-c")
            bytes += f.data.size
            if (parts.size >= Legacy23History.MAX_PACKETS || bytes > Legacy23History.MAX_BYTES) break
            ev = link.awaitFrame(XalgoAssumptions.V115_IDLE_END_MS, match)
        }
        val parsed = Legacy23History.decode(type, parts, device.deviceId, config.nowMs(), tsOffsetSec)
        parsed.error?.let { failure ->
            stats.fail(failure)
            raws.indices.forEach { i ->
                raws[i] = raws[i].copy(decodedJson = jsonOf("legacy23" to true, "packet_seq" to parts[i].seq,
                    "source_type" to type, "timestamp_offset_sec" to tsOffsetSec, "parse_error" to failure.name, "diagnostic" to parsed.diagnostic))
            }
        }
        val receivedDays = parts.firstOrNull()?.payload?.let { if (it.size >= 4) it.u8(1) else 0 } ?: 0
        if (parsed.error == null && today == 1 && reportedDays != null && reportedDays > receivedDays) {
            stats.fail(SyncError.BATCH_INCOMPLETE)
            raws.indices.forEach { i ->
                raws[i] = raws[i].copy(decodedJson = jsonOf("legacy23" to true, "packet_seq" to parts[i].seq,
                    "source_type" to type, "timestamp_offset_sec" to tsOffsetSec, "reported_days" to reportedDays, "received_days" to receivedDays,
                    "diagnostic" to "incomplete_day_coverage", "history_paging_requires_firmware" to true))
            }
        }
        raws.addAll(link.drainStray())
        if (raws.isEmpty()) return null
        val issued = ledger.issue(null) // Never delete legacy history, including explicit opt-in configs.
        val cursors = if (today == 1 && parsed.error == null && parsed.maxTs != null)
            listOf(cursorOf(type, parsed.maxTs.toString())) else emptyList()
        return emitBatch(SyncEvent.Batch(issued.token, raws, parsed.samples, emptyList(), cursors), issued.done, stats)
    }

    /** `04 04 type status=2 today=1`：戒指删除该类型已传历史。唯一出口，只由 `commit` 调用。 */
    override suspend fun sendAck(action: AckAction) {
        val a = action as? AckAction.V115 ?: error("V1.15 session received a V1.16 ack")
        val seq = link.send(
            XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_DETAIL,
            LeWriter(6).u32(a.type.toLong()).u8(2).u8(1).toByteArray(),
        )
        val ev = link.awaitFrame(
            config.timeouts.commandMs,
            link.matcher(seq, XalgoProtocol.CMD_SYNC, XalgoProtocol.KEY_SYNC_DETAIL, lenient = true),
        )
        if (ev == null) {
            // 应答格式 PDF 未写；没回应不当作失败（确认已发出，数据早已在本地落库）
            Timber.w("XALGO V1.15 delete-ack for type %d: no reply", a.type)
        } else {
            link.addStray(link.rawFromFrame(ev, XalgoLink.kindOf(ev.frame.cmd, ev.frame.key)))
            if (ev.frame.isErrorFrame) throw RingException(SyncError.PROTOCOL_ERROR)
        }
        if (a.upToValue.isNotEmpty()) recordAcked(a.type, a.upToValue)
    }
}
