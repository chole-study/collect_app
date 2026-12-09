package com.lab.ringcollect.core.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.ble.GattClientFactory
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.repo.RoomSyncIngestRepository
import com.lab.ringcollect.core.model.BatchToken
import com.lab.ringcollect.core.model.BindResult
import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.Capability
import com.lab.ringcollect.core.model.CaptureParser
import com.lab.ringcollect.core.model.CaptureSource
import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.Credentials
import com.lab.ringcollect.core.model.DeviceInfo
import com.lab.ringcollect.core.model.RingAdapter
import com.lab.ringcollect.core.model.RingSession
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.ScanInfo
import com.lab.ringcollect.core.model.StreamChunk
import com.lab.ringcollect.core.model.StreamConfig
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.SyncEvent
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncSummary
import com.lab.ringcollect.core.model.repo.IngestBatchRequest
import com.lab.ringcollect.core.model.repo.IngestBatchResult
import com.lab.ringcollect.core.model.repo.SyncIngestRepository
import com.lab.ringcollect.ring.xalgo.XalgoAdapter
import com.lab.ringcollect.ring.xalgo.XalgoConfig
import com.lab.ringcollect.testing.replay.xalgo.FakeXalgoGatt
import com.lab.ringcollect.testing.replay.xalgo.FakeXalgoRing
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking

/** 注入故障的落库仓库：用来证明"落库没成功就绝不确认"。 */
class FlakyIngest(private val delegate: SyncIngestRepository) : SyncIngestRepository {
    /** 写库之前就失败（例如磁盘满）。 */
    @Volatile var failBeforeWrite = false

    /** 数据已经写进去、但提交前失败：外层事务回滚，什么都不会留下。 */
    @Volatile var failAfterWrite = false

    @Volatile var ingestCalls = 0

    override suspend fun ingestBatch(request: IngestBatchRequest): IngestBatchResult {
        ingestCalls++
        if (failBeforeWrite) throw IllegalStateException("injected: db write failed")
        val result = delegate.ingestBatch(request)
        if (failAfterWrite) throw IllegalStateException("injected: failure before commit")
        return result
    }

    override suspend fun recordAckedCursors(cursors: List<SyncCursor>, hostUtcMs: Long, enrollmentId: Long) =
        delegate.recordAckedCursors(cursors, hostUtcMs, enrollmentId)
}

/** 戒指收到 `04 06` 确认帧的那一刻，数据库里已经有什么。 */
data class AckSnapshot(val type: Int, val upToSeq: Long, val cursorInDb: String?, val sampleCountInDb: Int)

/** 测试用的编排层装配：真实的 Room（内存库）+ 真实的编排代码，只有戒指、蓝牙、凭证、日志是假的。 */
class SyncTestEnv(
    private val parsers: Set<CaptureParser> = emptySet(),
    val captureFactory: (SyncTestEnv) -> CaptureSource = { NoCapture },
    adapterOverride: RingAdapter? = null,
    val preflightResult: () -> SyncError? = { null },
    /** 预扫描桩：默认立即看到戒指；测试可注入"永远扫不到"。 */
    val prescanOverride: RingPrescan = RingPrescan { _, _ -> true },
) {
    val context: Context = ApplicationProvider.getApplicationContext()
    val db: RingCollectDatabase = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    val ingest = FlakyIngest(RoomSyncIngestRepository(db))
    val ring = FakeXalgoRing()
    val gatt = FakeXalgoGatt(ring)
    val credentials = InMemoryXalgoCredentialStore()
    val log = InMemoryResearcherLog()
    val prefs = SyncPreferences(context.getSharedPreferences("sync_test", Context.MODE_PRIVATE))
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    val clock: Clock = Clock.systemUTC()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val ouraResolver = RoomOuraDeviceResolver(db)
    val waveforms = WaveformWriter(context)
    val ackSnapshots = ArrayList<AckSnapshot>()

    private val adapter: RingAdapter = adapterOverride
        ?: XalgoAdapter(XalgoConfig(zoneOffsetSeconds = { 8 * 3600 }))

    val orchestrator = newOrchestrator()

    fun newOrchestrator() = SyncOrchestrator(
        db = db,
        ingest = ingest,
        xalgo = adapter,
        capture = captureFactory(this),
        parsers = parsers,
        gattFactory = GattClientFactory { gatt },
        credentials = credentials,
        waveforms = waveforms,
        derivedSteps = DerivedStepsWriter(db, ingest, prefs, zone, clock, log),
        ouraDevice = ouraResolver,
        preflight = BluetoothPreflight { preflightResult() },
        prescan = prescanOverride,
        prefs = prefs,
        log = log,
        clock = clock,
        syncScope = SyncScope(scope, Dispatchers.IO),
    )

    init {
        runBlocking {
            db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(
                code="SYNTHETIC",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,enrollmentId=1,
            ))
        }
        // 在 `04 06` 确认帧写出的瞬间，查一次数据库：这就是"先提交、后确认"的直接证据。
        gatt.failWriteWhen = { f -> observe(f); false }
    }

    private var failAckOnce = false

    /** 让下一次 `04 06` 写入失败（连接断开），模拟"落库后、确认发出前断线"。 */
    fun disconnectOnNextAck() {
        failAckOnce = true
        gatt.failWriteWhen = { f ->
            observe(f)
            val isAck = f.cmd == 4 && f.key == 6
            if (isAck && failAckOnce) {
                failAckOnce = false
                true
            } else {
                false
            }
        }
    }

    private fun observe(f: com.lab.ringcollect.ring.xalgo.XalgoFrame) {
        if (f.cmd == 4 && f.key == 6) {
            val type = f.data[0].toInt() and 0xFF
            var upTo = 0L
            for (k in 7 downTo 0) upTo = (upTo shl 8) or (f.data[1 + k].toLong() and 0xFF)
            val deviceId = runBlocking { db.deviceDao().findByMac(gatt.mac)?.id ?: -1L }
            ackSnapshots += AckSnapshot(
                type, upTo,
                cursorInDb = runBlocking { db.syncCursorDao().find(deviceId, "history_$type")?.value },
                sampleCountInDb = runBlocking { db.sampleDao().countAll() },
            )
        }
    }

    fun insertXalgoDevice(withCredentials: Boolean = true): Long {
        val id = runBlocking {
            db.deviceDao().insert(
                DeviceEntity(
                    ringType = RingType.XALGO, mac = gatt.mac, serial = null, model = null, firmware = null,
                    adNamePrefix = null, deviceCode = null, boundAtUtcMs = 1, unboundAtUtcMs = null,
                ),
            )
        }
        if (withCredentials) credentials.save(gatt.mac, ByteArray(16) { (it + 1).toByte() })
        return id
    }

    fun close() {
        scope.cancel()
        db.close()
    }

    companion object {
        /** 当前时间往前一小时，作为假戒指记录的时间起点（UTC 秒）。 */
        fun baseSec(): Long = System.currentTimeMillis() / 1000 - 3600

        fun hrRecords(fromSeq: Long, count: Int, baseSec: Long = baseSec()): List<Pair<Long, ByteArray>> =
            (0 until count).map { i -> (fromSeq + i) to FakeXalgoRing.hrRecord(baseSec + (fromSeq + i) * 60, 60 + ((fromSeq + i) % 30).toInt()) }
    }
}

/** 轮询等待条件成立（真实时间，因为编排层跑在 `Dispatchers.IO` 上）。 */
fun awaitUntil(timeoutMs: Long = 15_000, what: String = "condition", cond: () -> Boolean) = runBlocking {
    val end = System.currentTimeMillis() + timeoutMs
    while (!cond()) {
        if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
        delay(20)
    }
}

object NoCapture : CaptureSource {
    override suspend fun probe() = CaptureStatus(false, null, false, false, emptyMap())
    override fun import(): Flow<SyncEvent> = flow { }
    override suspend fun commit(token: BatchToken) {}
    override fun launchOura() {}
}

/** 不连真戒指的最小适配器：历史同步直接完成，实时流按脚本吐数据后挂起（直到被取消）。 */
class StubRingAdapter(private val streamChunks: List<StreamChunk>) : RingAdapter {
    override val ringType = RingType.XALGO
    override val capabilities = setOf(Capability.HISTORY_SYNC, Capability.REALTIME_STREAM)
    @Volatile var openCount = 0
    @Volatile var historyCount = 0
    @Volatile var historyCursors: List<SyncCursor> = emptyList()
    override fun matches(scan: ScanInfo) = true
    override suspend fun bind(gatt: GattClient, credentials: Credentials): BindResult =
        throw UnsupportedOperationException()

    override suspend fun openSession(gatt: GattClient, device: BoundDevice, credentials: Credentials): RingSession {
        openCount++
        return object : RingSession {
            override val info = DeviceInfo("SN", "XALGO_RING", "1.0", device.mac, 80, false)
            override fun syncHistory(cursors: List<SyncCursor>): Flow<SyncEvent> = flow {
                historyCursors = cursors.toList()
                historyCount++
                emit(SyncEvent.Completed(SyncSummary(device.deviceId, complete = true)))
            }

            override suspend fun commit(token: BatchToken) {}
            override fun realtimeStream(config: StreamConfig): Flow<StreamChunk> = flow {
                streamChunks.forEach { emit(it) }
                awaitCancellation()
            }

            override suspend fun close() {}
        }
    }
}

/** 解析器桩：`fail=true` 时抛异常，用来测"解析失败不丢文件、下次重试"。 */
class StubParser(private val onParse: (com.lab.ringcollect.core.model.CaptureFileRef) -> com.lab.ringcollect.core.model.ParsedCapture) : CaptureParser {
    override val version = "stub-1"
    override fun accepts(relativePath: String) = relativePath.endsWith("events.tsv")
    @Volatile var calls = 0
    override fun parse(file: com.lab.ringcollect.core.model.CaptureFileRef, previous: com.lab.ringcollect.core.model.CaptureFileRef?): com.lab.ringcollect.core.model.ParsedCapture {
        calls++
        return onParse(file)
    }
}
