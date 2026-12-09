package com.lab.ringcollect.core.sync
import com.lab.ringcollect.core.db.requireCurrentEnrollment
import com.lab.ringcollect.core.db.snapshot

import androidx.room.withTransaction
import com.lab.ringcollect.core.db.currentEnrollmentId
import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.ble.GattClientFactory
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.entity.CaptureFileEntity
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SyncCursorEntity
import com.lab.ringcollect.core.db.entity.SyncSessionEntity
import com.lab.ringcollect.core.db.entity.WaveformFileEntity
import com.lab.ringcollect.core.db.toBoundDevice
import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.core.model.CaptureParser
import com.lab.ringcollect.core.model.CaptureSource
import com.lab.ringcollect.core.model.Credentials
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.RingAdapter
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.RingSession
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.StreamChunk
import com.lab.ringcollect.core.model.StreamConfig
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.SyncSummary
import com.lab.ringcollect.core.model.WaveformChunk
import com.lab.ringcollect.core.model.repo.DeviceSyncState
import com.lab.ringcollect.core.model.repo.IngestBatchRequest
import com.lab.ringcollect.core.model.repo.IngestBatchResult
import com.lab.ringcollect.core.model.repo.OuraZipImportProgress
import com.lab.ringcollect.core.model.repo.PreExportSync
import com.lab.ringcollect.core.model.repo.SyncIngestRepository
import com.lab.ringcollect.core.model.repo.SyncTrigger
import com.lab.ringcollect.ring.xalgo.syncHistoryPersistThenCommit
import com.lab.ringcollect.source.ouracapture.saf.OuraDeviceResolver
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 编排层的协程作用域与 IO 调度器；单独成类，方便测试替换。 */
@Singleton
class SyncScope(val scope: CoroutineScope, val io: CoroutineDispatcher) {
    @Inject
    constructor() : this(CoroutineScope(SupervisorJob() + Dispatchers.IO), Dispatchers.IO)
}

/**
 * 一次同步/导入的结果。[skippedReason] 非空表示根本没有开始（未绑定、已在运行、夜间流占用等），此时没有 `sync_session` 行。
 */
data class SyncOutcome(
    val sessionId: Long,
    val deviceId: Long,
    val complete: Boolean,
    val error: SyncError?,
    val insertedRaw: Int = 0,
    val insertedSamples: Int = 0,
    val skippedReason: String? = null,
) {
    companion object {
        fun skipped(deviceId: Long, reason: String) =
            SyncOutcome(0, deviceId, complete = false, error = null, skippedReason = reason)
    }
}

/**
 * 同步编排（WP4）。把 [RingAdapter] / [CaptureSource] 的批次事件落到数据库，并控制确认时机。
 *
 * **最高风险规则：确认只能在数据库事务提交之后。**
 * ```
 * Batch → 写波形文件(fsync) → db.withTransaction { raw_packet → 回填 rawIndex → sample → sync_cursor → waveform_file → capture_file.parsed }
 *       → session.commit(token)   // 唯一会触发"向戒指发确认"的地方
 * ```
 * 任何一步抛异常（含取消、断线）都不会走到 `commit`，戒指上的数据原封不动，下次从 persisted 游标续传。
 *
 * XALGO 与 Oura 互相独立、可并行（各自一把锁）；同一枚戒指同一时刻只有一个连接（同步与夜间流互斥，见 [StreamPreemptPolicy]）。
 */
@Singleton
class SyncOrchestrator @Inject constructor(
    private val db: RingCollectDatabase,
    private val ingest: SyncIngestRepository,
    private val xalgo: RingAdapter,
    private val capture: CaptureSource,
    private val parsers: Set<@JvmSuppressWildcards CaptureParser>,
    private val gattFactory: GattClientFactory,
    private val credentials: XalgoCredentialStore,
    private val waveforms: WaveformWriter,
    private val derivedSteps: DerivedStepsWriter,
    private val ouraDevice: OuraDeviceResolver,
    private val preflight: BluetoothPreflight,
    private val prescan: RingPrescan,
    private val prefs: SyncPreferences,
    private val log: ResearcherLog,
    private val clock: Clock,
    syncScope: SyncScope,
) : PreExportSync {

    private val streamJournal = StreamTailJournal(waveforms.pendingDirectory)
    internal var afterStreamCommit: () -> Unit = {}

    @Inject lateinit var sessionCoordinatorProvider: dagger.Lazy<com.lab.ringcollect.core.session.SessionCoordinator>

    /** Nonblocking shared connection gate: a Coordinator can already own its state lock. */
    suspend fun <T> withSessionControl(action: suspend (RingSession) -> T): T? = withContext(io) {
        val owner = db.currentEnrollmentId()
        if (owner <= 0 || preflight.check() != null) return@withContext null
        val device = db.deviceDao().getBound().singleOrNull { it.ringType == RingType.XALGO } ?: return@withContext null
        if (db.enrollmentDeviceDao().forEnrollment(owner).none { it.deviceId == device.id }) return@withContext null
        val auth = credentials.get(device.mac) ?: return@withContext null
        val lock = lockFor(device.id)
        // Avoid cancelling a pending/active stream when a non-stream operation already holds the link.
        if (lock.isLocked && device.id !in streamHoldingLock) return@withContext null
        if (streamJobs.containsKey(device.id)) stopStream(device.id)
        if (!lock.tryLock()) {
            if (streamWanted) startStreamIfNeeded(device.id)
            return@withContext null
        }
        val runId = runSeq.incrementAndGet()
        var gatt: GattClient? = null
        var ring: RingSession? = null
        try {
            db.requireCurrentEnrollment(owner)
            gatt = connectWithRetry(device.mac, runId) {}
            ring = xalgo.openSession(gatt, device.toBoundDevice(), Credentials.Xalgo(auth))
            db.requireCurrentEnrollment(owner)
            action(ring)
        } finally {
            try { withContext(NonCancellable) { closeQuietly(ring, gatt) } }
            finally {
                lock.unlock()
                if (streamWanted) startStreamIfNeeded(device.id)
            }
        }
    }

    /**
     * Ensures re-binding a MAC never opens a second concurrent BluetoothGatt while a stream or sync
     * already owns that ring. Fresh MACs not bound in DB run directly with no lock overhead.
     */
    internal suspend fun <T> withBindExclusive(mac: String, block: suspend () -> T): T {
        val normalized = normalizeMac(mac)
        val existing = db.deviceDao().getBound()
            .firstOrNull { it.ringType == RingType.XALGO && normalizeMac(it.mac) == normalized }
            ?: return block()
        val lock = lockFor(existing.id)
        if (streamJobs.containsKey(existing.id)) {
            log.info("bind", "pausing active stream before bind", mapOf("device" to LogSanitizer.maskMac(normalized)))
            stopStream(existing.id)
        }
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
            if (streamWanted) startStreamIfNeeded(existing.id)
        }
    }

    private val scope = syncScope.scope
    private val io = syncScope.io

    private val _states = MutableStateFlow<Map<Long, DeviceSyncState>>(emptyMap())

    /** deviceId → 同步状态（界面 `SyncController.state`）。 */
    val states: StateFlow<Map<Long, DeviceSyncState>> = _states.asStateFlow()

    private val _streamRequested = MutableStateFlow(false)
    /** Includes connecting and retry backoff so the service can keep the CPU awake across a disconnect. */
    val streamRequested: StateFlow<Boolean> = _streamRequested.asStateFlow()
    private val streamPolicyMutex = Mutex()
    @Volatile private var streamOwner = 0L

    private val _streaming = MutableStateFlow<Set<Long>>(emptySet())

    /** 正在夜间实时流的设备（已连上）。 */
    val streamingDevices: StateFlow<Set<Long>> = _streaming.asStateFlow()

    private val _dataChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)

    /** 有新数据落库或同步结束时发一次，供设备状态卡片刷新。 */
    val dataChanged: SharedFlow<Unit> = _dataChanged.asSharedFlow()

    private val locks = ConcurrentHashMap<Long, Mutex>()
    private val streamJobs = ConcurrentHashMap<Long, Job>()
    private val streamHoldingLock = ConcurrentHashMap.newKeySet<Long>()
    private val streamLock = Any()
    private val runSeq = AtomicLong(0)

    @Volatile
    private var streamWanted = false

    private fun lockFor(deviceId: Long) = locks.getOrPut(deviceId) { Mutex() }

    private fun now() = clock.millis()

    private fun monoMs() = System.nanoTime() / 1_000_000L

    // ====================================================================== 会话记录

    private class Recording(val id: Long, val deviceId: Long, val trigger: SyncTrigger, val publish: Boolean, val enrollmentId: Long) {
        var stage: SyncStage? = null
        var raw = 0
        var samples = 0
        var battery: Int? = null
        var firmware: String? = null
        var reasonCode: String? = null
        var reasonFile: String? = null
    }

    private suspend fun begin(deviceId: Long, trigger: SyncTrigger, expected: Long, publish: Boolean = true): Recording = db.withTransaction {
        db.requireCurrentEnrollment(expected)
        val device = db.deviceDao().getById(deviceId) ?: error("Device unavailable")
        require(device.unboundAtUtcMs == null)
        db.enrollmentDeviceDao().insert(device.snapshot(expected))
        val prevComplete = _states.value[deviceId]?.lastCompleteUtcMs
            ?: db.syncSessionDao().lastComplete(deviceId)?.endedUtcMs
        val id = db.syncSessionDao().insert(
            SyncSessionEntity(
                deviceId = deviceId, trigger = trigger, startedUtcMs = now(), endedUtcMs = null,
                stageReached = null, error = null, complete = false, rawCount = 0, sampleCount = 0,
                batteryPct = null, firmware = null,
                enrollmentId = expected,
            ),
        )
        if (publish) {
            updateState(deviceId) {
                DeviceSyncState(deviceId, running = true, stage = SyncStage.CONNECTING, lastCompleteUtcMs = prevComplete)
            }
        }
        Recording(id, deviceId, trigger, publish, expected)
    }

    private suspend fun writeSession(rec: Recording, complete: Boolean, error: SyncError?, ended: Boolean) {
        val dao = db.syncSessionDao()
        val row = dao.get(rec.id) ?: return
        require(row.enrollmentId == rec.enrollmentId)
        dao.update(
            row.copy(
                endedUtcMs = if (ended) now() else row.endedUtcMs,
                stageReached = rec.stage ?: row.stageReached,
                error = error,
                complete = complete,
                rawCount = rec.raw,
                sampleCount = rec.samples,
                batteryPct = rec.battery ?: row.batteryPct,
                firmware = rec.firmware ?: row.firmware,
                reasonCode = rec.reasonCode ?: row.reasonCode,
                reasonFile = rec.reasonFile ?: row.reasonFile,
            ),
        )
    }

    private suspend fun finish(rec: Recording, complete: Boolean, error: SyncError?) {
        withContext(NonCancellable) {
            try {
                writeSession(rec, complete, error, ended = true)
            } catch (e: Exception) {
                log.warn("sync", "session row update failed", mapOf("error" to e.javaClass.simpleName))
            }
            if (rec.publish) {
                val endedAt = now()
                updateState(rec.deviceId) {
                    DeviceSyncState(
                        rec.deviceId, running = false, stage = null, error = error,
                        lastCompleteUtcMs = if (complete) endedAt else it.lastCompleteUtcMs,
                    )
                }
            }
            _dataChanged.tryEmit(Unit)
        }
    }

    private fun updateState(deviceId: Long, transform: (DeviceSyncState) -> DeviceSyncState) {
        _states.update { m -> m + (deviceId to transform(m[deviceId] ?: DeviceSyncState(deviceId))) }
    }

    private fun progress(rec: Recording, p: SyncEvent.Progress) {
        rec.stage = p.stage
        if (rec.publish) updateState(rec.deviceId) { it.copy(running = true, stage = p.stage, done = p.done, total = p.total) }
    }

    // ====================================================================== XALGO 历史同步

    suspend fun syncXalgo(deviceId: Long, trigger: SyncTrigger, expectedEnrollmentId: Long? = null): SyncOutcome = withContext(io) {
        val expected = expectedEnrollmentId ?: db.participantDao().get()?.takeIf { it.consentAtUtcMs > 0 }?.enrollmentId?.takeIf { it > 0 }
            ?: return@withContext SyncOutcome.skipped(deviceId, "not enrolled")
        db.requireCurrentEnrollment(expected)
        val device = db.deviceDao().getById(deviceId)
        if (device == null || device.ringType != RingType.XALGO || device.unboundAtUtcMs != null) {
            return@withContext SyncOutcome.skipped(deviceId, "not a bound XALGO device")
        }
        val authId = credentials.get(device.mac)
            ?: return@withContext SyncOutcome.skipped(deviceId, "no credentials for device")

        val lock = lockFor(deviceId)
        val streaming = streamJobs.containsKey(deviceId)
        if (streaming) {
            if (!StreamPreemptPolicy.mayPreempt(trigger)) {
                log.info("sync", "skipped: night stream is running", mapOf("trigger" to trigger.name))
                return@withContext SyncOutcome.skipped(deviceId, "night stream active")
            }
            if (lock.isLocked && deviceId !in streamHoldingLock) {
                return@withContext SyncOutcome.skipped(deviceId, "already running")
            }
            log.info("sync", "pausing night stream for sync", mapOf("trigger" to trigger.name))
            stopStream(deviceId)
        }
        if (!lock.tryLock()) return@withContext SyncOutcome.skipped(deviceId, "already running")
        try {
            runXalgoSync(device, authId, trigger, expected)
        } finally {
            lock.unlock()
            if (streamWanted) startStreamIfNeeded(deviceId)
        }
    }

    private suspend fun runXalgoSync(device: DeviceEntity, authId: ByteArray, trigger: SyncTrigger, expected: Long): SyncOutcome {
        val deviceId = device.id
        val runId = runSeq.incrementAndGet()
        val runStartMono = monoMs()
        prefs.lastAttemptUtcMs = now()
        val rec = begin(deviceId, trigger, expected)
        // A missing device snapshot is not proof that the ring has no older backlog:
        // the previous enrollment may never have synced this physical device.
        if (db.participantHistoryDao().all().any { it.enrollmentId != expected } ||
            db.enrollmentDeviceDao().otherOwners(expected, deviceId) > 0) {
            log.warn("ownership", "history excluded: reused source without boundary", mapOf("count" to "1"))
            finish(rec, false, SyncError.OWNER_BOUNDARY_REQUIRED)
            return SyncOutcome(rec.id, deviceId, false, SyncError.OWNER_BOUNDARY_REQUIRED, 0, 0)
        }
        val macTag = LogSanitizer.maskMac(device.mac)
        log.info("sync", "xalgo sync start", mapOf("run_id" to runId.toString(), "device" to macTag, "trigger" to trigger.name))
        var gatt: GattClient? = null
        var ring: RingSession? = null
        var error: SyncError? = null
        var complete = false
        var connectMs: Long? = null
        var handshakeMs: Long? = null
        try {
            recoverStreamTails(expected, deviceId)
            preflight.check()?.let { throw RingException(it) }
            rec.stage = SyncStage.SCANNING
            val connectStart = monoMs()
            gatt = connectWithRetry(device.mac, runId) { rec.stage = SyncStage.CONNECTING }
            connectMs = monoMs() - connectStart
            rec.stage = SyncStage.AUTHENTICATING
            val handshakeStart = monoMs()
            ring = xalgo.openSession(gatt, device.toBoundDevice(), Credentials.Xalgo(authId))
            handshakeMs = monoMs() - handshakeStart
            rec.battery = ring.info.batteryPct
            rec.firmware = ring.info.firmware
            configurationVerification(ring.info.extra).forEach { (setting, result) ->
                log.info("sync", "configuration verification", mapOf("setting" to setting, "result" to result))
            }
            db.withTransaction {
                db.requireCurrentEnrollment(rec.enrollmentId)
                updateDeviceInfo(device, ring.info.firmware, ring.info.serial)
            }

            val cursors = db.syncCursorDao().forDevice(deviceId).filter { it.enrollmentId == rec.enrollmentId && !it.stream.startsWith("app_stream_tail_") }.map { SyncCursor(deviceId, it.stream, it.value, it.ackedValue) }
            val result = ring.syncHistoryPersistThenCommit(
                cursors = cursors,
                onProgress = { progress(rec, it) },
                persist = { batch -> persistBatch(rec, batch) },
            )
            val summary = result.summary
            if (summary == null) {
                error = SyncError.BATCH_INCOMPLETE
            } else {
                // 同步完成后才写 acked 游标（D7：只用于诊断，不参与续传；没有"启动时补确认"）
                if (summary.ackedCursors.isNotEmpty()) ingest.recordAckedCursors(summary.ackedCursors, now(), rec.enrollmentId)
                rec.stage = summary.stageReached ?: rec.stage
                rec.battery = summary.batteryPct ?: rec.battery
                rec.firmware = summary.firmware ?: rec.firmware
                complete = summary.complete
                error = summary.error ?: if (!summary.complete) SyncError.BATCH_INCOMPLETE else null
            }
            if (result.ackFailures > 0) {
                log.warn("sync", "ack not delivered; data persisted", mapOf("batches" to result.ackFailures.toString()))
            }
        } catch (e: Throwable) {
            if (e is CancellationException && isCallerCancelled()) {
                // 真正被取消（例如 Worker 被系统停掉）：数据没落库就没确认，下次续传
                finish(rec, complete = false, error = SyncError.BATCH_INCOMPLETE)
                closeQuietly(ring, gatt)
                throw e
            }
            // 含适配器内部的超时（TimeoutCancellationException 也是 CancellationException，但调用方并没有被取消）
            val mapped = e.toSyncError(rec.stage)
            error = mapped
            complete = false
            log.warn(
                "sync", "xalgo sync failed",
                linkedMapOf(
                    "run_id" to runId.toString(),
                    "device" to macTag,
                    "stage" to (rec.stage?.name ?: "-"),
                    "error" to mapped.name,
                    "cause" to e.javaClass.simpleName,
                    "elapsed_ms" to (monoMs() - runStartMono).toString(),
                ),
            )
        }
        closeQuietly(ring, gatt)
        finish(rec, complete, error)
        log.info(
            "sync", "xalgo sync end",
            buildMap {
                put("run_id", runId.toString())
                put("device", macTag)
                put("complete", complete.toString())
                put("error", error?.name ?: "-")
                put("raw", rec.raw.toString())
                put("samples", rec.samples.toString())
                connectMs?.let { put("connect_ms", it.toString()) }
                handshakeMs?.let { put("handshake_ms", it.toString()) }
                put("elapsed_ms", (monoMs() - runStartMono).toString())
            },
        )
        return SyncOutcome(rec.id, deviceId, complete, error, rec.raw, rec.samples)
    }

    /** 连接（含一次全新的重试：Android 上 133 等错误常靠换一个新的 `BluetoothGatt` 解决）。 */
    private suspend fun connectWithRetry(mac: String, runId: Long, onAttempt: () -> Unit): GattClient {
        // D10 #3：先按 MAC 预扫描，看到广播再连；超时（部分手机过滤不稳）仍直连兜底，133 重试保留
        val prescanStart = monoMs()
        val seen = prescan.awaitSeen(mac, PRESCAN_TIMEOUT_MS)
        val prescanMs = monoMs() - prescanStart
        log.info(
            "sync",
            if (seen) "prescan: ring seen" else "prescan timeout, falling back to direct connect",
            mapOf("run_id" to runId.toString(), "device" to LogSanitizer.maskMac(mac), "prescan_ms" to prescanMs.toString()),
        )
        var last: Throwable? = null
        repeat(CONNECT_ATTEMPTS) { attempt ->
            onAttempt()
            val client = gattFactory.create(mac)
            try {
                client.connect()
                return client
            } catch (e: CancellationException) {
                withContext(NonCancellable) { runCatching { client.disconnect() } }
                throw e
            } catch (e: Throwable) {
                withContext(NonCancellable) { runCatching { client.disconnect() } }
                last = e
                val retryable = e is com.lab.ringcollect.core.ble.BleException &&
                    e.kind != com.lab.ringcollect.core.ble.BleException.Kind.BT_OFF &&
                    e.kind != com.lab.ringcollect.core.ble.BleException.Kind.PERMISSION_DENIED
                if (!retryable || attempt == CONNECT_ATTEMPTS - 1) throw e
                delay(CONNECT_RETRY_DELAY_MS)
            }
        }
        throw last ?: IllegalStateException("connect failed")
    }

    private suspend fun closeQuietly(ring: RingSession?, gatt: GattClient?) = withContext(NonCancellable) {
        try {
            ring?.close()
        } catch (e: Exception) {
            log.warn("sync", "session close failed", mapOf("cause" to e.javaClass.simpleName))
        }
        try {
            gatt?.disconnect()
        } catch (e: Exception) {
            log.warn("sync", "disconnect failed", mapOf("cause" to e.javaClass.simpleName))
        }
    }

    private suspend fun updateDeviceInfo(device: DeviceEntity, firmware: String?, serial: String?) {
        val updated = device.copy(
            firmware = firmware ?: device.firmware,
            serial = device.serial ?: serial,
            model = device.model ?: "XALGO_RING",
        )
        if (updated != device) db.deviceDao().update(updated)
    }

    /**
     * 一批 XALGO 历史数据落库。返回即代表事务已提交（调用方随后才会 commit/确认）。
     * 波形文件先写盘并 fsync，再进事务；事务内：raw_packet → sample → sync_cursor → waveform_file 元数据。
     */
    private suspend fun persistBatch(rec: Recording, batch: SyncEvent.Batch) {
        val updates = if (batch.rawWaveforms.isEmpty()) emptyList() else withContext(io) { waveforms.append(batch.rawWaveforms, rec.enrollmentId) }
        suspend fun store(confirm: suspend () -> Unit): IngestBatchResult = db.withTransaction {
            val r = ingest.ingestBatch(
                IngestBatchRequest(
                    sessionId = rec.id, deviceId = rec.deviceId,
                    rawPackets = batch.rawPackets, samples = batch.samples,
                    cursorUpdates = batch.newCursors, hostUtcMs = now(),
                    enrollmentId = rec.enrollmentId,
                ),
            )
            upsertWaveformFiles(rec.enrollmentId, updates)
            confirm()
            r
        }
        val result = if (batch.sessionMarks.isEmpty()) store {} else {
            require(batch.sessionMarks.all { it.deviceId == rec.deviceId })
            sessionCoordinatorProvider.get().persistWithSyncedMarks(
                batch.sessionMarks.map { it.copy(enrollmentId = rec.enrollmentId) },
            ) { confirm -> store { confirm(); Unit } }
        }
        rec.raw += result.insertedRawCount
        rec.samples += result.insertedSampleCount
        latestTs(batch.rawPackets, batch.samples)?.let { prefs.bumpLatestData(rec.deviceId, it) }
        _dataChanged.tryEmit(Unit)
    }

    private suspend fun upsertWaveformFiles(owner: Long, updates: List<WaveformFileUpdate>, idempotent: Boolean = false) {
        db.requireCurrentEnrollment(owner)
        if (updates.isEmpty()) return
        val dao = db.waveformFileDao()
        for (u in updates) {
            require(u.enrollmentId == owner && u.path.startsWith("waveform/$owner/"))
            val existing = dao.byPath(u.path)
            if (existing == null) {
                dao.insert(
                    WaveformFileEntity(
                        deviceId = u.deviceId, kind = u.kind, path = u.path,
                        startUtcMs = u.firstHostUtcMs, endUtcMs = u.lastHostUtcMs + 1,
                        recordCount = u.addedRecords, bytes = u.fileBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        enrollmentId = owner,
                    ),
                )
            } else {
                require(existing.enrollmentId == owner)
                dao.update(
                    existing.copy(
                        startUtcMs = minOf(existing.startUtcMs, u.firstHostUtcMs),
                        endUtcMs = maxOf(existing.endUtcMs, u.lastHostUtcMs + 1),
                        recordCount = if (idempotent) maxOf(existing.recordCount, u.addedRecords) else existing.recordCount + u.addedRecords,
                        bytes = u.fileBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    ),
                )
            }
        }
    }

    private fun latestTs(raws: List<RawPacket>, samples: List<Sample>): Long? {
        val a = raws.mapNotNull { it.deviceTsUtcMs }.maxOrNull()
        val b = samples.maxOfOrNull { it.tsUtcMs }
        return listOfNotNull(a, b).maxOrNull()
    }

    // ====================================================================== 全部同步 / 导出前同步

    /** 所有已绑定且有凭证的 XALGO + 已开启自动扫描的 Oura，并行执行、互不影响。 */
    suspend fun syncAll(trigger: SyncTrigger, expectedEnrollmentId: Long? = null): List<SyncOutcome> = supervisorScope {
        val expected = expectedEnrollmentId ?: db.participantDao().get()?.takeIf { it.consentAtUtcMs > 0 }?.enrollmentId?.takeIf { it > 0 }
            ?: return@supervisorScope emptyList()
        db.requireCurrentEnrollment(expected)
        val devices = db.deviceDao().getBound()
        val jobs = devices.mapNotNull { d ->
            when (d.ringType) {
                RingType.XALGO -> if (credentials.has(d.mac)) async { syncXalgo(d.id, trigger, expected) } else null
                RingType.OURA -> async { importOura(trigger, null, expectedEnrollmentId = expected) }
            }
        }
        jobs.awaitAll()
    }

    /** `PreExportSync`：导出前尽力同步一次；失败或超时只记日志，不阻止导出。 */
    override suspend fun syncBeforeExport() {
        val owner = db.participantDao().get()?.enrollmentId ?: return
        syncBeforeExport(owner)
    }

    override suspend fun syncBeforeExport(expectedEnrollmentId: Long) {
        try {
            val outcomes = withTimeoutOrNull(EXPORT_SYNC_TIMEOUT_MS) { syncAll(SyncTrigger.MANUAL, expectedEnrollmentId) }
            if (outcomes == null) log.warn("export", "pre-export sync timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.warn("export", "pre-export sync failed", mapOf("cause" to e.javaClass.simpleName))
        }
    }

    // ====================================================================== Oura 导入

    private suspend fun isAutoImportEnabled(): Boolean =
        try {
            capture.probe().rawStatus["auto_scan_enabled"] == "true"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            false
        }

    /**
     * Oura 导入。[zipUri] 为 null 时走自动扫描（需用户已授权目录并开启自动扫描，否则直接跳过）；
     * 非 null 时只导入这一个用户选好的 ZIP。
     */
    suspend fun importOura(
        trigger: SyncTrigger,
        zipUri: String? = null,
        expectedEnrollmentId: Long? = null,
        onProgress: (OuraZipImportProgress) -> Unit = {},
    ): SyncOutcome = withContext(io) {
        val expected = expectedEnrollmentId ?: db.participantDao().get()?.takeIf { it.consentAtUtcMs > 0 }?.enrollmentId?.takeIf { it > 0 }
            ?: return@withContext SyncOutcome.skipped(0, "not enrolled")
        db.requireCurrentEnrollment(expected)
        if (zipUri == null && !isAutoImportEnabled()) return@withContext SyncOutcome.skipped(0, "oura auto import not enabled")
        val deviceId = try {
            ouraDevice.resolve(expected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.warn("oura_import", "cannot resolve oura device", mapOf("cause" to e.javaClass.simpleName))
            return@withContext SyncOutcome.skipped(0, "no oura device")
        }
        val lock = lockFor(deviceId)
        if (!lock.tryLock()) return@withContext SyncOutcome.skipped(deviceId, "already running")
        try {
            runOuraImport(deviceId, trigger, zipUri, onProgress, expected)
        } finally {
            lock.unlock()
        }
    }

    private suspend fun runOuraImport(
        deviceId: Long,
        trigger: SyncTrigger,
        zipUri: String?,
        onProgress: (OuraZipImportProgress) -> Unit,
        expected: Long,
    ): SyncOutcome {
        val rec = begin(deviceId, trigger, expected)
        rec.stage = SyncStage.DOWNLOADING
        updateState(deviceId) { it.copy(stage = SyncStage.DOWNLOADING) }
        log.info("oura_import", "import start", mapOf("trigger" to trigger.name, "mode" to if (zipUri == null) "auto" else "manual_zip"))
        val completions = ArrayList<SyncSummary>()
        var fatal: SyncError? = null
        var parseFailures = 0
        try {
            val events: Flow<SyncEvent> = if (zipUri == null) capture.import(rec.enrollmentId) else capture.importZip(zipUri, rec.enrollmentId)
            events.collect { ev ->
                when (ev) {
                    is SyncEvent.Progress -> {
                        progress(rec, ev)
                        onProgress(OuraZipImportProgress.Running("正在导入 配套采集数据", fractionOf(ev)))
                    }
                    is SyncEvent.Batch -> {
                        onProgress(OuraZipImportProgress.Running("正在解析并保存", null))
                        parseFailures += persistCaptureBatch(rec, ev)
                        capture.commit(ev.token)  // 采集文件本地已保存且入库后才放行 WP1 继续（Oura 无"确认"概念）
                    }
                    is SyncEvent.Completed -> completions += ev.summary
                }
            }
            // 之前没解析成功的文件（解析器还没就绪 / 上次失败）在这里补解析，保证重新导入不丢数据
            parseFailures += parsePending(rec)
        } catch (e: Throwable) {
            if (e is CancellationException && isCallerCancelled()) {
                finish(rec, complete = false, error = SyncError.BATCH_INCOMPLETE)
                throw e
            }
            fatal = e.toSyncError(SyncStage.DOWNLOADING)
            if (e !is RingException) {
                log.warn("oura_import", "import failed", mapOf("cause" to e.javaClass.simpleName))
            }
        }

        val verdict = judgeImport(completions, fatal)
        rec.reasonCode = verdict.reasonCode
        rec.reasonFile = verdict.reasonFile
        completions.forEachIndexed { i, s ->
            if (!s.complete || s.error != null) {
                log.warn(
                    "oura_import", if (s.complete) "imported with warning" else "zip rejected",
                    buildMap {
                        put("zip_index", (i + 1).toString())
                        put("of", completions.size.toString())
                        put("error", s.error?.name ?: "-")
                        s.reasonCode?.let { put("reason_code", it) }
                        s.reasonFile?.let { put("file", it) }
                    },
                )
            }
        }
        if (parseFailures > 0) {
            log.warn("oura_import", "some capture files failed to parse; will retry", mapOf("files" to parseFailures.toString()))
        }

        // 定时/醒来触发且没有新文件：这是常态，不留 sync_session 行，避免挤掉有用的记录
        if (verdict.noNewZip && trigger != SyncTrigger.MANUAL) {
            withContext(NonCancellable) {
                db.syncSessionDao().delete(rec.id)
                updateState(deviceId) { DeviceSyncState(deviceId, running = false, lastCompleteUtcMs = it.lastCompleteUtcMs) }
            }
            return SyncOutcome.skipped(deviceId, "no new zip")
        }

        if (verdict.complete) {
            val added = try {
                derivedSteps.update(deviceId, rec.id, rec.enrollmentId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("derived_steps", "failed", mapOf("cause" to e.javaClass.simpleName))
                0
            }
            rec.samples += added
        }
        finish(rec, verdict.complete, verdict.error)
        log.info(
            "oura_import", "import end",
            mapOf(
                "complete" to verdict.complete.toString(), "error" to (verdict.error?.name ?: "-"),
                "raw" to rec.raw.toString(), "samples" to rec.samples.toString(),
            ),
        )
        return SyncOutcome(rec.id, deviceId, verdict.complete, verdict.error, rec.raw, rec.samples)
    }

    private fun fractionOf(p: SyncEvent.Progress): Float? {
        val total = p.total ?: return null
        return if (total > 0) (p.done.toFloat() / total).coerceIn(0f, 1f) else null
    }

    /** @return 解析失败的文件数（这些文件保持 `parsed=false`，下次导入重试）。 */
    private suspend fun persistCaptureBatch(rec: Recording, batch: SyncEvent.Batch): Int {
        db.requireCurrentEnrollment(rec.enrollmentId)
        if (batch.rawPackets.isNotEmpty() || batch.samples.isNotEmpty() || batch.rawWaveforms.isNotEmpty()) {
            val updates = withContext(io) { waveforms.append(batch.rawWaveforms, rec.enrollmentId) }
            val r = db.withTransaction {
                val res = ingest.ingestBatch(
                    IngestBatchRequest(rec.id, rec.deviceId, batch.rawPackets, batch.samples, batch.newCursors, now(), rec.enrollmentId),
                )
                upsertWaveformFiles(rec.enrollmentId, updates)
                res
            }
            rec.raw += r.insertedRawCount
            rec.samples += r.insertedSampleCount
        }
        return parseAndStore(rec, batch.captureFiles)
    }

    private suspend fun parsePending(rec: Recording): Int {
        if (parsers.isEmpty()) return 0
        val pending = db.captureFileDao().ownedPending(rec.enrollmentId).map { it.toRef(rec.deviceId) }
        return parseAndStore(rec, pending)
    }

    private suspend fun parseAndStore(rec: Recording, files: List<CaptureFileRef>): Int {
        var failures = 0
        for (ref in files) {
            if (ref.enrollmentId != rec.enrollmentId || !ref.exportEligible || ref.deviceId != rec.deviceId) continue
            val parser = parsers.firstOrNull { it.accepts(ref.relativePath) } ?: continue
            val previous = ref.appendOfVersion?.let { v ->
                db.captureFileDao().get(ref.relativePath, v)?.takeIf { it.enrollmentId == rec.enrollmentId && it.exportEligible }?.toRef(ref.deviceId)
            }
            val parsed = try {
                withContext(Dispatchers.Default) { parser.parse(ref, previous) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failures++
                log.warn("oura_parse", "parse failed", mapOf("file" to ref.relativePath, "version" to ref.version.toString(), "cause" to e.javaClass.simpleName))
                continue
            }
            parsed.warnings.take(MAX_PARSE_WARNINGS_LOGGED).forEach {
                log.warn("oura_parse", it, mapOf("file" to ref.relativePath))
            }
            val updates = if (parsed.rawWaveforms.isEmpty()) emptyList() else withContext(io) { waveforms.append(parsed.rawWaveforms, rec.enrollmentId) }
            val r = db.withTransaction {
                val res = ingest.ingestBatch(
                    IngestBatchRequest(rec.id, ref.deviceId, parsed.rawPackets, parsed.samples, emptyList(), now(), rec.enrollmentId),
                )
                upsertWaveformFiles(rec.enrollmentId, updates)
                db.captureFileDao().markOwnedParsed(rec.enrollmentId, ref.relativePath, ref.version)
                res
            }
            rec.raw += r.insertedRawCount
            rec.samples += r.insertedSampleCount
            latestTs(parsed.rawPackets, parsed.samples)?.let { prefs.bumpLatestData(ref.deviceId, it) }
        }
        return failures
    }

    private fun CaptureFileEntity.toRef(deviceId: Long) = CaptureFileRef(
        deviceId = deviceId, relativePath = relPath, version = version,
        localPath = localPath.removePrefix(RoomCaptureFileIndex.STORE_DIR),
        bytes = bytes, sha256 = sha256, appendOfVersion = appendOfVersion,
        enrollmentId = enrollmentId, exportEligible = exportEligible,
    )

    /**
     * 界面用：导入用户选好的 ZIP。导入跑在编排层自己的作用域里——被试中途离开页面不会把导入打断。
     */
    fun importOuraZip(contentUri: String): Flow<OuraZipImportProgress> = channelFlow {
        send(OuraZipImportProgress.Running("正在校验文件"))
        scope.launch {
            val outcome = try {
                importOura(SyncTrigger.MANUAL, contentUri) { trySend(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                trySend(OuraZipImportProgress.Failed("导入失败，请重试"))
                close()
                return@launch
            }
            trySend(
                when {
                    outcome.skippedReason != null -> OuraZipImportProgress.Failed("正在导入中，请稍候")
                    outcome.complete -> OuraZipImportProgress.Succeeded(now())
                    else -> OuraZipImportProgress.Failed(outcome.error?.userMessage ?: "导入失败，请重试")
                },
            )
            close()
        }
        // 不取消 job：界面离开后导入继续在后台完成
        awaitClose { }
    }

    // ====================================================================== 夜间实时流

    /**
     * 由会话事件和前台服务按有效采集会话及夜间窗口调用（幂等）。`true`：为所有已绑定且有凭证的 XALGO 开流；`false`：全部停止。
     */
    suspend fun applyStreamPolicy(shouldStream: Boolean, expectedEnrollmentId: Long? = null) = streamPolicyMutex.withLock {
        val owner = db.participantDao().get()?.takeIf { it.consentAtUtcMs > 0 && it.enrollmentId > 0 }?.enrollmentId
        if (expectedEnrollmentId != null && owner != expectedEnrollmentId) return@withLock
        val eligible = if (shouldStream && owner != null) db.deviceDao().getBound()
            .filter { it.ringType == RingType.XALGO && credentials.has(it.mac) }.map { it.id }.toSet() else emptySet()
        val changedOwner = streamOwner != (owner ?: 0)
        if (changedOwner || eligible.isEmpty()) streamWanted = false
        streamJobs.keys.toList().filter { changedOwner || it !in eligible }.forEach { stopStream(it) }
        streamOwner = owner ?: 0
        streamWanted = eligible.isNotEmpty()
        _streamRequested.value = streamWanted
        eligible.forEach { startStreamIfNeeded(it) }
    }

    private fun startStreamIfNeeded(deviceId: Long) {
        synchronized(streamLock) {
            if (!streamWanted || streamJobs.containsKey(deviceId)) return
            val owner = streamOwner
            val job = scope.launch(io) { streamLoop(deviceId, owner) }
            streamJobs[deviceId] = job
            job.invokeOnCompletion { synchronized(streamLock) { streamJobs.remove(deviceId, job) } }
        }
    }

    private suspend fun stopStream(deviceId: Long) {
        val job = synchronized(streamLock) { streamJobs.remove(deviceId) }
        job?.cancelAndJoin()
    }

    private suspend fun streamLoop(deviceId: Long, expected: Long) {
        var backoff = STREAM_RETRY_MIN_MS
        while (currentCoroutineContextActive() && streamWanted && streamOwner == expected) {
            val owner = db.participantDao().get()
            if (owner?.enrollmentId != expected || owner.consentAtUtcMs <= 0) return
            val lock = lockFor(deviceId)
            if (lock.tryLock()) {
                streamHoldingLock.add(deviceId)
                try {
                    val connected = runStreamConnection(deviceId, expected)
                    backoff = if (connected) STREAM_RETRY_MIN_MS else minOf(backoff * 2, STREAM_RETRY_MAX_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log.warn("stream", "stream loop error", mapOf("cause" to e.javaClass.simpleName))
                    backoff = minOf(backoff * 2, STREAM_RETRY_MAX_MS)
                } finally {
                    streamHoldingLock.remove(deviceId)
                    lock.unlock()
                }
            }
            delay(backoff)
        }
    }

    private suspend fun currentCoroutineContextActive(): Boolean = currentCoroutineContext().isActive

    /** 当前协程是否真的被取消（区别于适配器内部 `withTimeout` 抛出的 `TimeoutCancellationException`）。 */
    private suspend fun isCallerCancelled(): Boolean = !currentCoroutineContext().isActive

    /** @return 是否成功建立过流连接。 */
    private suspend fun runStreamConnection(deviceId: Long, expected: Long): Boolean {
        db.requireCurrentEnrollment(expected)
        val device = db.deviceDao().getById(deviceId)
        if (device == null || device.unboundAtUtcMs != null) return false
        val authId = credentials.get(device.mac) ?: return false
        val pre = preflight.check()
        if (pre != null) {
            log.info("stream", "preflight failed", mapOf("error" to pre.name))
            return false
        }
        val runId = runSeq.incrementAndGet()
        val runStartMono = monoMs()
        val macTag = LogSanitizer.maskMac(device.mac)
        var gatt: GattClient? = null
        var ring: RingSession? = null
        var rec: Recording? = null
        val buffer = ChunkBuffer()
        var error: SyncError? = null
        var connected = false
        var chunks = 0L
        var firstChunkMs: Long? = null
        var streamStartMono = 0L
        try {
            recoverStreamTails(expected, deviceId)
            db.requireCurrentEnrollment(expected)
            val connectStart = monoMs()
            gatt = try {
                connectWithRetry(device.mac, runId) {}
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.info(
                    "stream", "connect failed",
                    mapOf("run_id" to runId.toString(), "device" to macTag, "error" to e.toSyncError(SyncStage.CONNECTING).name),
                )
                return false
            }
            val connectMs = monoMs() - connectStart
            val handshakeStart = monoMs()
            ring = xalgo.openSession(gatt, device.toBoundDevice(), Credentials.Xalgo(authId))
            val handshakeMs = monoMs() - handshakeStart
            db.requireCurrentEnrollment(expected)
            rec = begin(deviceId, SyncTrigger.STREAM, expected, publish = false)
            rec.battery = ring.info.batteryPct
            rec.firmware = ring.info.firmware
            connected = true
            _streaming.update { it + deviceId }
            streamStartMono = monoMs()
            log.info(
                "stream", "stream connected",
                linkedMapOf(
                    "run_id" to runId.toString(),
                    "device" to macTag,
                    "fw" to (ring.info.firmware ?: "-"),
                    "connect_ms" to connectMs.toString(),
                    "handshake_ms" to handshakeMs.toString(),
                ),
            )
            var lastFlush = now()
            var lastCounterWrite = lastFlush
            val active = rec
            ring.realtimeStream(StreamConfig()).collect { chunk ->
                db.requireCurrentEnrollment(expected)
                chunks++
                if (firstChunkMs == null) {
                    val elapsed = monoMs() - streamStartMono
                    firstChunkMs = elapsed
                    log.info(
                        "stream", "stream first chunk",
                        mapOf("run_id" to runId.toString(), "device" to macTag, "first_chunk_ms" to elapsed.toString()),
                    )
                }
                buffer.add(chunk)
                withContext(io) { streamJournal.save(active.enrollmentId, active.deviceId, active.id, buffer) }
                val t = now()
                if (t - lastFlush >= STREAM_FLUSH_MS || buffer.size >= STREAM_FLUSH_ITEMS) {
                    flushStream(active, buffer)
                    lastFlush = t
                    if (t - lastCounterWrite >= STREAM_COUNTER_WRITE_MS) {
                        writeSession(active, complete = false, error = null, ended = false)
                        lastCounterWrite = t
                    }
                }
            }
        } catch (e: Throwable) {
            if (e is CancellationException && isCallerCancelled()) {
                // 被同步打断或夜间窗口结束：正常结束，下面 finally 里把缓冲写完
                error = null
            } else {
                val mapped = e.toSyncError(SyncStage.DOWNLOADING)
                error = mapped
                log.warn(
                    "stream", "stream ended with error",
                    buildMap {
                        put("run_id", runId.toString())
                        put("device", macTag)
                        put("error", mapped.name)
                        put("cause", e.javaClass.simpleName)
                        put("chunks", chunks.toString())
                        put("first_chunk_seen", (firstChunkMs != null).toString())
                        firstChunkMs?.let { put("first_chunk_ms", it.toString()) }
                        put("elapsed_ms", (monoMs() - runStartMono).toString())
                    },
                )
            }
        } finally {
            val finalRec = rec
            var finalError = error
            val finalRing = ring
            val finalGatt = gatt
            withContext(NonCancellable) {
                _streaming.update { it - deviceId }
                if (finalRec != null) {
                    try {
                        flushStream(finalRec, buffer)
                    } catch (e: Throwable) {
                        finalError = e.toSyncError(SyncStage.DOWNLOADING)
                        log.warn("stream", "final flush failed; tail retained for retry", mapOf("cause" to e.javaClass.simpleName))
                    }
                    finalRec.stage = SyncStage.DOWNLOADING
                    finish(finalRec, complete = finalError == null, error = finalError)
                }
                closeQuietly(finalRing, finalGatt)
            }
        }
        return connected
    }

    private suspend fun flushStream(rec: Recording, buffer: ChunkBuffer) {
        if (buffer.isEmpty()) return
        val raws = buffer.raws.toList()
        val samples = buffer.samples.toList()
        val waves = buffer.waves.toList()
        withContext(io) { streamJournal.save(rec.enrollmentId, rec.deviceId, rec.id, buffer) }
        // Never trust cached file metadata alone: a missing/truncated segment is rebuilt from the WAL.
        val updates = if (waves.isEmpty()) emptyList() else withContext(io) { waveforms.append(waves, rec.enrollmentId, buffer.batchToken) }
        buffer.waveUpdates = updates
        withContext(io) { streamJournal.save(rec.enrollmentId, rec.deviceId, rec.id, buffer) }
        val counts = db.withTransaction {
            db.requireCurrentEnrollment(rec.enrollmentId)
            val marker = "app_stream_tail_${rec.enrollmentId}_${rec.id}"
            val prior = db.syncCursorDao().find(rec.deviceId, marker)
            val inserted = if (prior?.enrollmentId == rec.enrollmentId && prior.value == buffer.batchToken) 0 to 0 else {
                val result = ingest.ingestBatch(IngestBatchRequest(rec.id, rec.deviceId, raws, samples, emptyList(), now(), rec.enrollmentId))
                db.syncCursorDao().upsert(SyncCursorEntity(rec.deviceId, marker, buffer.batchToken, now(), enrollmentId = rec.enrollmentId))
                result.insertedRawCount to result.insertedSampleCount
            }
            upsertWaveformFiles(rec.enrollmentId, updates, idempotent = true)
            val row = db.syncSessionDao().get(rec.id) ?: error("Stream session unavailable")
            require(row.enrollmentId == rec.enrollmentId && row.deviceId == rec.deviceId)
            val rawCount = maxOf(row.rawCount, rec.raw) + inserted.first
            val sampleCount = maxOf(row.sampleCount, rec.samples) + inserted.second
            db.syncSessionDao().update(row.copy(rawCount=rawCount, sampleCount=sampleCount))
            rawCount to sampleCount
        }
        rec.raw = counts.first
        rec.samples = counts.second
        afterStreamCommit()
        withContext(io) { streamJournal.remove(rec.enrollmentId, rec.deviceId, rec.id) }
        buffer.clear()
        latestTs(raws, samples)?.let { prefs.bumpLatestData(rec.deviceId, it) }
    }

    /** Retry only the current owner's durable tail, before consuming more ring data. */
    private suspend fun recoverStreamTails(owner: Long, deviceId: Long) {
        for (tail in withContext(io) { streamJournal.load(owner, deviceId) }) {
            db.requireCurrentEnrollment(owner)
            val previous = db.syncSessionDao().owned(owner).firstOrNull { it.id == tail.session }
                ?: error("Stream tail session unavailable")
            require(previous.deviceId == deviceId) { "Stream tail device conflict" }
            val rec = Recording(tail.session, deviceId, SyncTrigger.STREAM, false, owner)
            rec.raw = previous.rawCount
            rec.samples = previous.sampleCount
            rec.stage = SyncStage.DOWNLOADING
            flushStream(rec, tail.buffer)
            finish(rec, complete = true, error = null)
        }
    }

    /** 实时流小块合并：把各块里的 `rawIndex` 平移到合并后的下标。 */
    internal class ChunkBuffer(batchToken: String = java.util.UUID.randomUUID().toString()) {
        var batchToken: String = batchToken
            private set
        val raws = ArrayList<RawPacket>()
        val samples = ArrayList<Sample>()
        val waves = ArrayList<WaveformChunk>()
        var waveUpdates: List<WaveformFileUpdate>? = null

        val size: Int get() = raws.size + samples.size + waves.size

        fun isEmpty() = size == 0

        fun add(chunk: StreamChunk) {
            val offset = raws.size
            raws += chunk.rawPackets
            for (s in chunk.samples) {
                val idx = s.rawIndex
                samples += if (idx != null) s.copy(rawIndex = idx + offset) else s
            }
            waves += chunk.rawWaveforms
        }

        fun clear() {
            raws.clear()
            samples.clear()
            waves.clear()
            waveUpdates = null
            batchToken = java.util.UUID.randomUUID().toString()
        }
    }

    companion object {
        const val PRESCAN_TIMEOUT_MS = 8_000L
        const val CONNECT_ATTEMPTS = 2
        const val CONNECT_RETRY_DELAY_MS = 1_500L
        const val EXPORT_SYNC_TIMEOUT_MS = 150_000L
        const val MAX_PARSE_WARNINGS_LOGGED = 50
        const val STREAM_FLUSH_MS = 5_000L
        const val STREAM_FLUSH_ITEMS = 500
        const val STREAM_COUNTER_WRITE_MS = 30_000L
        const val STREAM_RETRY_MIN_MS = 5_000L
        const val STREAM_RETRY_MAX_MS = 300_000L
    }
}
