package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.BatchToken
import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.DeviceInfo
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.RingSession
import com.lab.ringcollect.core.model.StreamChunk
import com.lab.ringcollect.core.model.StreamConfig
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import com.lab.ringcollect.core.model.SyncSummary
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** 等待某个批次被提交的结果。 */
internal enum class CommitWait { OK, ACK_FAILED, TIMEOUT }

/** 同步过程中的累计统计，最终进入 `SyncSummary`。 */
internal class SyncStats {
    var rawCount = 0
    var sampleCount = 0
    var complete = true
    var error: SyncError? = null

    fun fail(e: SyncError) {
        complete = false
        if (error == null) error = e
    }
}

/**
 * V1.15 / V1.16 会话的公共部分：账本、`commit`、实时流、关闭。
 *
 * ### "先落库再确认"的结构性保证
 * - 本类及子类**没有任何**公开方法可以向戒指发送确认；确认帧只会在 [commit] → [sendAck] 里构造，
 *   且 [AckAction] 只由 `runSync` 在发出 `Batch` 之后登记进 [CommitLedger]。
 * - `syncHistory` 在每个 `Batch` 发出后**挂起**，直到编排层调用 `commit(token)`（或超时 → 本次同步不完整、不确认）。
 * - 一次传输（V1.16 的一个 `transfer_id`）可能拆成多个 `Batch`；只有**最后一批**带确认动作，
 *   且它排在所有前序批次之后提交，所以确认的 `up_to_seq` 永远不会超出已落库的数据。
 */
internal abstract class XalgoSessionBase(
    protected val link: XalgoLink,
    protected val device: BoundDevice,
    protected val config: XalgoConfig,
    final override val info: DeviceInfo,
    protected val deviceReply: XalgoDeviceReply,
) : RingSession, com.lab.ringcollect.core.model.session.SessionMarkTransport {

    override val sessionMarksSupported: Boolean get() = protocol == RingProtocol.V116 &&
        deviceReply.extension?.let { it.extVer == 2 && it.supportedProfileMask and 1 != 0 } == true

    private suspend fun <T> markCommand(key: Int, payload: ByteArray, parse: (ByteArray) -> T): T = opMutex.withLock {
        check(!closed)
        val frame = link.request(6, key, payload, lenient = false)
        parse(frame.data)
    }
    override suspend fun startMark(request: com.lab.ringcollect.core.model.session.MarkStartRequest): com.lab.ringcollect.core.model.session.MarkResult =
        if (!sessionMarksSupported) com.lab.ringcollect.core.model.session.MarkResult.Unsupported else
        markCommand(0x10, XalgoSessionMarkCodec.start(request)) { XalgoSessionMarkCodec.startReply(it, request.ringSessionId) }
    override suspend fun endMark(request: com.lab.ringcollect.core.model.session.MarkEndRequest): com.lab.ringcollect.core.model.session.MarkResult =
        if (!sessionMarksSupported) com.lab.ringcollect.core.model.session.MarkResult.Unsupported else
        markCommand(0x11, XalgoSessionMarkCodec.end(request)) { XalgoSessionMarkCodec.endReply(it, request.ringSessionId) }
    override suspend fun backfillMark(request: com.lab.ringcollect.core.model.session.MarkBackfillRequest): com.lab.ringcollect.core.model.session.MarkResult =
        if (!sessionMarksSupported) com.lab.ringcollect.core.model.session.MarkResult.Unsupported else
        markCommand(0x14, XalgoSessionMarkCodec.backfill(request), XalgoSessionMarkCodec::backfillReply)
    override suspend fun queryMark(): com.lab.ringcollect.core.model.session.RingSessionQuery? =
        if (!sessionMarksSupported) null else markCommand(0x12, byteArrayOf(), XalgoSessionMarkCodec::queryReply)
    override suspend fun extendMark(ringSessionId: Long, newMaxDurationMin: Int): com.lab.ringcollect.core.model.session.MarkResult {
        if (!sessionMarksSupported) return com.lab.ringcollect.core.model.session.MarkResult.Unsupported
        val active = queryMark()
        val limit = if(active?.kind == com.lab.ringcollect.core.model.session.SessionKind.SLEEP) 840 else 360
        if(active?.active != true || active?.ringSessionId != ringSessionId || newMaxDurationMin !in 1..limit)
            return com.lab.ringcollect.core.model.session.MarkResult.Rejected(4)
        return markCommand(0x13, XalgoSessionMarkCodec.extend(ringSessionId, newMaxDurationMin), XalgoSessionMarkCodec::extendReply)
    }

    abstract val protocol: RingProtocol

    protected val ledger = CommitLedger()
    private val syncActive = AtomicBoolean(false)

    /** 保护"请求/应答型操作"：实时流启动阶段与历史同步互斥（共享同一应答队列）。 */
    private val opMutex = Mutex()

    @Volatile
    private var closed = false
    private val startedStreams = ArrayList<StartedStream>()

    // ---- 游标状态（D7 第 2 条：persisted_seq + acked_seq 两个值）
    private val persistedSeq = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val ackedSeq = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val ackedThisSync = java.util.Collections.synchronizedSet(java.util.TreeSet<Int>())

    private fun typeOfStream(stream: String): Int? =
        if (stream.startsWith("history_")) stream.removePrefix("history_").toIntOrNull() else null

    private fun seedCursors(cursors: List<SyncCursor>) {
        persistedSeq.clear(); ackedSeq.clear(); ackedThisSync.clear()
        for (c in cursors) {
            if (c.deviceId != device.deviceId) continue
            val t = typeOfStream(c.stream) ?: continue
            persistedSeq[t] = c.value
            c.ackedValue?.let { ackedSeq[t] = it }
        }
    }

    /** 本批落库后的游标：`value` = persisted_seq（续传起点），`ackedValue` = 发出本批时已知的 acked_seq。 */
    protected fun cursorOf(type: Int, persisted: String): SyncCursor {
        persistedSeq[type] = persisted
        return SyncCursor(device.deviceId, XalgoHistoryType.cursorStream(type), persisted, ackedSeq[type])
    }

    /** 确认已送达戒指（只会在 [commit] → [sendAck] 成功之后调用）。 */
    protected fun recordAcked(type: Int, acked: String) {
        ackedSeq[type] = acked
        ackedThisSync += type
    }

    private fun ackedCursorsSnapshot(): List<SyncCursor> = synchronized(ackedThisSync) {
        ackedThisSync.mapNotNull { t ->
            val acked = ackedSeq[t] ?: return@mapNotNull null
            SyncCursor(device.deviceId, XalgoHistoryType.cursorStream(t), persistedSeq[t] ?: acked, acked)
        }
    }

    // ------------------------------------------------------------------ 历史同步

    final override fun syncHistory(cursors: List<SyncCursor>): Flow<SyncEvent> = flow {
        check(!closed) { "session closed" }
        check(syncActive.compareAndSet(false, true)) { "syncHistory already running on this session" }
        try {
            opMutex.withLock {
                val stats = SyncStats()
                seedCursors(cursors)
                runSync(cursors, stats)
                // 没有挂在任何批次上的原始包（迟到的应答、CRC 错误帧等）单独成批，保证"收到的字节都落盘"
                if (link.hasStray()) {
                    val issued = ledger.issue(null)
                    emitBatch(
                        SyncEvent.Batch(
                            token = issued.token, rawPackets = link.drainStray(),
                            samples = emptyList(), rawWaveforms = emptyList(), newCursors = emptyList(),
                        ),
                        issued.done, stats,
                    )
                }
                emit(
                    SyncEvent.Completed(
                        SyncSummary(
                            deviceId = device.deviceId,
                            complete = stats.complete,
                            rawCount = stats.rawCount,
                            sampleCount = stats.sampleCount,
                            batteryPct = info.batteryPct,
                            firmware = info.firmware,
                            stageReached = com.lab.ringcollect.core.model.SyncStage.FINISHING,
                            error = stats.error,
                            ackedCursors = ackedCursorsSnapshot(),
                        ),
                    ),
                )
            }
        } finally {
            ledger.abandonAll()
            syncActive.set(false)
        }
    }

    protected abstract suspend fun FlowCollector<SyncEvent>.runSync(cursors: List<SyncCursor>, stats: SyncStats)

    /** 发出一个批次并等待编排层提交。 */
    protected suspend fun FlowCollector<SyncEvent>.emitBatch(
        batch: SyncEvent.Batch,
        done: CompletableDeferred<Boolean>,
        stats: SyncStats,
    ): CommitWait {
        stats.rawCount += batch.rawPackets.size
        stats.sampleCount += batch.samples.size
        emit(batch)
        val r = withTimeoutOrNull(config.timeouts.commitWaitMs) { done.await() }
        return when (r) {
            null -> {
                Timber.w("XALGO commit not received in time; abandoning batch (no ack will be sent)")
                CommitWait.TIMEOUT
            }
            true -> CommitWait.OK
            false -> CommitWait.ACK_FAILED
        }
    }

    // ------------------------------------------------------------------ 提交 / 确认

    final override suspend fun commit(token: BatchToken) {
        check(!closed) { "session closed" }
        ledger.commit(token) { sendAck(it) }
    }

    /** 唯一会向戒指发送确认的地方。 */
    protected abstract suspend fun sendAck(action: AckAction)

    // ------------------------------------------------------------------ 实时流

    private class StartedStream(val legacy: Boolean, val mode: Int)

    final override fun realtimeStream(config: StreamConfig): Flow<StreamChunk> = flow {
        check(!closed) { "session closed" }
        require(config.includeRaw || config.includeFeature) { "nothing to stream" }
        val streamStartMono = this@XalgoSessionBase.config.monoMs()
        try {
            opMutex.withLock { startStream(config) }
        } catch (e: Throwable) {
            // 部分开启后失败（例如 RAW 已开、FEATURE 被拒）：把已开的停掉再抛出
            withContext(NonCancellable) { stopStreams() }
            throw e
        }
        val startMs = this@XalgoSessionBase.config.monoMs() - streamStartMono
        Timber.i(
            "XALGO stream_started protocol=%s legacy=%s raw=%s feature=%s start_ms=%d",
            protocol.name, protocol != RingProtocol.V116, config.includeRaw, config.includeFeature, startMs,
        )
        link.setStreamActive(true)
        var framesReceived = 0L
        var firstFrameMs: Long? = null
        var endCause: String? = null
        try {
            link.streamFrames().collect { ev ->
                val f = ev.frame
                framesReceived++
                if (firstFrameMs == null) {
                    val elapsed = this@XalgoSessionBase.config.monoMs() - streamStartMono
                    firstFrameMs = elapsed
                    Timber.i(
                        "XALGO stream_first_frame protocol=%s first_frame_ms=%d cmd=%02x key=%02x bytes=%d",
                        protocol.name, elapsed, f.cmd, f.key, f.data.size,
                    )
                }
                val chunk = if (f.cmd == XalgoProtocol.CMD_RESEARCH) {
                    if (f.data.size < 3) return@collect
                    observeFeatureHeader(f.data.copyOfRange(3, f.data.size), f.data.u8(2))
                    XalgoStreamDecoder.decode(
                        data = f.data.copyOfRange(3, f.data.size),
                        declaredMode = f.data.u8(2),
                        kindPrefix = XalgoLink.kindOf(f.cmd, f.key),
                        deviceId = device.deviceId, hostUtcMs = ev.hostUtcMs, nowMs = this@XalgoSessionBase.config.nowMs(),
                        config = config, headerMode = this@XalgoSessionBase.config.featureHeaderMode,
                    )
                } else {
                    if (f.data.isEmpty()) return@collect
                    // r18's FF32 carries the complete packed struct, including mode/proto.
                    // The older envelope has an extra outer mode; retain that path for old devices.
                    val sourceProfile = deviceReply.deviceType == null &&
                        info.firmware == com.lab.ringcollect.core.model.ApolloR18Protocol.REFERENCE_VERSION
                    val envelope = XalgoStreamDecoder.legacyEnvelope(f.data,sourceProfile)
                    val payload = envelope.payload
                    if (!envelope.sourceFormat) observeFeatureHeader(payload, null)
                    XalgoStreamDecoder.decode(
                        data = payload,
                        declaredMode = null,
                        kindPrefix = XalgoLink.kindOf(f.cmd, f.key),
                        deviceId = device.deviceId, hostUtcMs = ev.hostUtcMs, nowMs = this@XalgoSessionBase.config.nowMs(),
                        config = config, headerMode = this@XalgoSessionBase.config.featureHeaderMode,
                        apolloSourceProfile = envelope.sourceFormat,
                    )
                }
                if (chunk.rawPackets.isNotEmpty() || chunk.samples.isNotEmpty() || chunk.rawWaveforms.isNotEmpty()) emit(chunk)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            endCause = "cancelled"
            throw e
        } catch (e: Throwable) {
            endCause = (e as? RingException)?.error?.name ?: e.javaClass.simpleName
            throw e
        } finally {
            withContext(NonCancellable) {
                link.setStreamActive(false)
                stopStreams()
                val elapsed = this@XalgoSessionBase.config.monoMs() - streamStartMono
                if (firstFrameMs == null && endCause != "cancelled") {
                    Timber.w(
                        "XALGO stream_ended protocol=%s frames=%d first_frame_seen=false elapsed_ms=%d cause=%s",
                        protocol.name, framesReceived, elapsed, endCause ?: "none",
                    )
                } else {
                    Timber.i(
                        "XALGO stream_ended protocol=%s frames=%d first_frame_seen=%s first_frame_ms=%d elapsed_ms=%d cause=%s",
                        protocol.name, framesReceived, firstFrameMs != null, firstFrameMs ?: -1L, elapsed, endCause ?: "none",
                    )
                }
            }
        }
    }

    // ---- FEATURE 包头识别结果 → 研究员日志（D7 第 3 条；仅 AUTO 模式，即 debug 构建）
    private var reportedHeaderLen: Int? = null
    private var unrecognizedReports = 0

    private fun emitEvent(e: XalgoEvent) {
        try {
            config.diagnostics.onEvent(e)
        } catch (t: Exception) {
            Timber.w("XALGO diagnostics sink failed: %s", t.javaClass.simpleName)
        }
    }

    private fun observeFeatureHeader(payload: ByteArray, declaredMode: Int?) {
        if (config.featureHeaderMode != FeatureHeaderMode.AUTO) return
        val isFeature = declaredMode == 2 || (declaredMode == null && payload.size != XalgoAssumptions.RAW_STREAM_BYTES)
        if (!isFeature) return
        val base = linkedMapOf("mode" to "AUTO", "packet_len" to payload.size.toString())
        when (val p = XalgoStreamDecoder.parseFeature(payload, FeatureHeaderMode.AUTO)) {
            is FeatureParse.Ok -> {
                val prev = reportedHeaderLen
                if (prev == p.headerLen) return
                reportedHeaderLen = p.headerLen
                val fields = LinkedHashMap(base).also {
                    it["header_len"] = p.headerLen.toString()
                    it["feat_type"] = p.featType.toString()
                    it["rec_len"] = p.recLen.toString()
                    it["count"] = p.count.toString()
                    if (prev != null) it["previous_header_len"] = prev.toString()
                }
                emitEvent(
                    if (prev == null) {
                        XalgoEvent(XalgoEvent.FEATURE_HEADER_DETECTED, "FEATURE header recognized as ${p.headerLen} bytes", fields)
                    } else {
                        XalgoEvent(XalgoEvent.FEATURE_HEADER_CHANGED, "FEATURE header length changed $prev -> ${p.headerLen}", fields, warning = true)
                    },
                )
            }
            is FeatureParse.Bad -> {
                if (unrecognizedReports >= MAX_UNRECOGNIZED_EVENTS) return
                unrecognizedReports++
                val fields = LinkedHashMap(base).also {
                    if (payload.size >= 6) {
                        it["feat_type"] = payload.u8(3).toString()
                        it["rec_len"] = payload.u8(4).toString()
                        it["count"] = payload.u16(5).toString()
                    }
                }
                emitEvent(XalgoEvent(XalgoEvent.FEATURE_HEADER_UNRECOGNIZED, "FEATURE header matches neither 7 nor 8 byte layout", fields, warning = true))
            }
        }
    }

    private suspend fun startStream(cfg: StreamConfig) {
        val modes = buildList {
            if (cfg.includeRaw) add(1)
            if (cfg.includeFeature) add(2)
        }
        val mask = if (cfg.typeBitmap != 0) cfg.typeBitmap else XalgoAssumptions.FEATURE_MASK_ALL
        if (protocol == RingProtocol.V116) {
            // D7 第 4 条：V1.16 戒指只走 06 01/06 02；06 不可用就是协议错误，**绝不**回退到 FF 32
            for (m in modes) {
                try {
                    val reply = link.request(
                        XalgoProtocol.CMD_RESEARCH, XalgoProtocol.KEY_RESEARCH_CONTROL,
                        LeWriter(6).u8(1).u8(m).u32(if (m == 2) mask.toLong() and 0xFFFFFFFFL else 0L).toByteArray(),
                        lenient = false,
                    )
                    val result = if (reply.data.isNotEmpty()) reply.data.u8(0) else 0xFF
                    when (result) {
                        0 -> startedStreams += StartedStream(false, m)
                        2 -> throw RingException(SyncError.DEVICE_BUSY)
                        else -> throw RingException(SyncError.PROTOCOL_ERROR)
                    }
                } catch (e: XalgoErrorFrameException) {
                    throw e.toRingException()
                }
            }
        } else {
            // 只有 V1.15 戒指使用旧 FF 32（不发 FF 01 厂测）
            if (!config.allowLegacyStream) throw RingException(SyncError.PROTOCOL_ERROR)
            val bitmap = if (cfg.typeBitmap != 0) cfg.typeBitmap else XalgoAssumptions.LEGACY_STREAM_TYPE_BITMAP
            link.send(
                XalgoProtocol.CMD_FACTORY, XalgoProtocol.KEY_LEGACY_STREAM,
                LeWriter(5).u8(1).u32(bitmap.toLong() and 0xFFFFFFFFL).toByteArray(),
            )
            startedStreams += StartedStream(true, 0)
        }
    }

    private suspend fun stopStreams() {
        val toStop = synchronized(startedStreams) { startedStreams.toList().also { startedStreams.clear() } }
        for (s in toStop) {
            try {
                if (s.legacy) {
                    link.send(XalgoProtocol.CMD_FACTORY, XalgoProtocol.KEY_LEGACY_STREAM, LeWriter(5).u8(0).u32(0).toByteArray())
                } else {
                    link.send(XalgoProtocol.CMD_RESEARCH, XalgoProtocol.KEY_RESEARCH_CONTROL, LeWriter(6).u8(0).u8(s.mode).u32(0).toByteArray())
                }
            } catch (e: Exception) {
                Timber.w(e, "XALGO stop stream failed")
            }
        }
    }

    // ------------------------------------------------------------------ 关闭

    /** 停止后台读取并释放会话；**不**断开 GATT（连接归编排层管理）。 */
    final override suspend fun close() {
        if (closed) return
        withContext(NonCancellable) {
            link.setStreamActive(false)
            stopStreams()
            closed = true
            ledger.abandonAll()
            link.close()
        }
    }

    // ------------------------------------------------------------------ 工具

    protected fun cursorValue(cursors: List<SyncCursor>, type: Int): String? =
        cursors.firstOrNull { it.stream == XalgoHistoryType.cursorStream(type) && (it.deviceId == device.deviceId) }?.value

    protected fun rawKind(type: Int, suffix: String = "") = "cmd_04_key_04_type_%02x%s".format(type, suffix)

    private companion object {
        const val MAX_UNRECOGNIZED_EVENTS = 3
    }

    protected fun newRaw(
        kind: String, hostMs: Long, payload: ByteArray, deviceTs: String?, deviceTsUtcMs: Long?, json: String?, version: String,
    ) = RawPacket(
        deviceId = device.deviceId, hostUtcMs = hostMs, kind = kind, deviceTs = deviceTs, deviceTsUtcMs = deviceTsUtcMs,
        payload = payload, decodedJson = json, decoderVersion = version,
    )
}
