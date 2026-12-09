package com.lab.ringcollect.core.sync
import com.lab.ringcollect.core.db.currentEnrollmentId
import com.lab.ringcollect.core.db.requireCurrentEnrollment
import com.lab.ringcollect.core.db.snapshot

import androidx.room.withTransaction
import com.lab.ringcollect.core.ble.GattClientFactory
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SyncSessionEntity
import com.lab.ringcollect.core.db.toBoundDevice
import com.lab.ringcollect.core.model.BindResult
import com.lab.ringcollect.core.model.CaptureSource
import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.Credentials
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingAdapter
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.repo.DeviceConnection
import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.DeviceStatus
import com.lab.ringcollect.core.model.repo.OuraZipImportProgress
import com.lab.ringcollect.core.model.repo.ScannedRing
import com.lab.ringcollect.core.model.repo.SyncTrigger
import java.security.SecureRandom
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 真实的 `DeviceRepository`（D9 #1）：设备状态聚合、XALGO 扫描与绑定、Oura ZIP 导入、拉起采集版 Oura。
 * 导入与同步都委托 [SyncOrchestrator]，这里不碰落库细节。
 */
@Singleton
class DefaultDeviceRepository @Inject constructor(
    private val db: RingCollectDatabase,
    private val orchestrator: SyncOrchestrator,
    private val capture: CaptureSource,
    private val xalgo: RingAdapter,
    private val gattFactory: GattClientFactory,
    private val credentials: XalgoCredentialStore,
    private val preflight: BluetoothPreflight,
    private val scanner: BleScanner,
    private val prefs: SyncPreferences,
    private val scheduler: SyncScheduler,
    private val log: ResearcherLog,
    private val clock: Clock,
    syncScope: SyncScope,
) : DeviceRepository {

    private val io = syncScope.io
    private val bindLocks = ConcurrentHashMap<String, Mutex>()

    override val devices: Flow<List<DeviceStatus>> = combine(
        db.deviceDao().observeBound(),
        db.syncSessionDao().observeRecent(RECENT_SESSIONS),
        orchestrator.states,
        orchestrator.streamingDevices,
        orchestrator.dataChanged.onStart { emit(Unit) },
    ) { bound, sessions, states, streaming, _ ->
        bound.filter { it.ringType == RingType.OURA || credentials.has(it.mac) }
            .map { statusOf(it, sessions, states[it.id]?.running == true, states[it.id]?.stage, it.id in streaming) }
    }

    private suspend fun statusOf(
        d: DeviceEntity,
        sessions: List<SyncSessionEntity>,
        running: Boolean,
        stage: SyncStage?,
        streaming: Boolean,
    ): DeviceStatus {
        val own = sessions.filter { it.deviceId == d.id }
        val history = own.filter { it.trigger != SyncTrigger.STREAM && it.endedUtcMs != null }
        val connection = when {
            streaming -> DeviceConnection.CONNECTED
            running && (stage == null || stage == SyncStage.SCANNING || stage == SyncStage.CONNECTING) -> DeviceConnection.CONNECTING
            running -> DeviceConnection.CONNECTED
            else -> DeviceConnection.DISCONNECTED
        }
        return DeviceStatus(
            device = d.toBoundDevice(),
            deviceCode = d.deviceCode,
            connection = connection,
            batteryPct = own.firstNotNullOfOrNull { it.batteryPct },
            charging = null,
            lastSyncUtcMs = history.firstOrNull { it.complete }?.endedUtcMs,
            latestDataUtcMs = latestData(d),
            lastError = history.firstOrNull()?.error,
        )
    }

    /** 最新数据时间：优先用编排层维护的值，第一次升级后没有时从样本表补一次并缓存。 */
    private suspend fun latestData(d: DeviceEntity): Long? {
        prefs.latestDataUtcMs(d.id)?.let { return it }
        val dao = db.sampleDao()
        val found = listOfNotNull(
            dao.maxTsUtcMs(d.id, Metric.HR),
            dao.maxTsUtcMs(d.id, Metric.SKIN_TEMP),
        ).maxOrNull()
        found?.let { prefs.bumpLatestData(d.id, it) }
        return found
    }

    override val ouraCapture: Flow<CaptureStatus> = flow {
        emit(currentCaptureStatus())
        orchestrator.dataChanged.collect { emit(currentCaptureStatus()) }
    }

    private suspend fun currentCaptureStatus(): CaptureStatus {
        val base = try {
            capture.probe()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            CaptureStatus(installed = false, versionName = null, signatureMatches = false, providerReady = false, rawStatus = emptyMap())
        }
        val oura = db.deviceDao().findLatestByType(RingType.OURA)
        val latestBle = oura?.let { prefs.latestDataUtcMs(it.id) }
            // 解析器（WP2）就绪前没有 BLE 事件时间：退而用最近一次成功导入时间，界面仍能提示"多久没同步"
            ?: base.rawStatus["last_import_utc_ms"]?.toLongOrNull()
        return base.copy(latestBleEventUtcMs = latestBle)
    }

    override fun launchOura() {
        try {
            capture.launchOura()
        } catch (e: RingException) {
            log.warn("oura", "launch failed", mapOf("error" to e.error.name))
        } catch (e: Exception) {
            log.warn("oura", "launch failed", mapOf("cause" to e.javaClass.simpleName))
        }
    }

    // ---------------------------------------------------------------------- XALGO 扫描与绑定

    override fun scanXalgo(): Flow<List<ScannedRing>> = flow {
        // 无权限/蓝牙关闭：给界面一个空列表后正常结束（界面应先用 PermissionChecker 引导用户）
        val pre = preflight.check()
        if (pre != null) {
            log.info("scan", "scan not started", mapOf("error" to pre.name))
            emit(emptyList())
            return@flow
        }
        val enrolledMac = db.deviceDao().getBound()
            .firstOrNull { it.ringType == RingType.XALGO }?.mac?.let(::normalizeMac)
        val found = LinkedHashMap<String, ScannedRing>()
        emit(emptyList())
        try {
            withTimeoutOrNull(SCAN_MAX_MS) {
                scanner.scan().collect { info ->
                    if (!xalgo.matches(info)) return@collect
                    val mac = normalizeMac(info.mac)
                    found[mac] = ScannedRing(mac = mac, name = info.name, rssi = info.rssi, matchesEnrolledMac = mac == enrolledMac)
                    emit(found.values.sortedByDescending { it.rssi })
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.warn("scan", "scan failed", mapOf("cause" to e.javaClass.simpleName))
        }
    }

    override suspend fun bindXalgo(mac: String): BindResult = withContext(io) {
        val normalized = normalizeMac(mac)
        bindLocks.computeIfAbsent(normalized) { Mutex() }.withLock {
            val owner = db.currentEnrollmentId()
            preflight.check()?.let { throw RingException(it) }
            val confirmed = credentials.get(normalized)
            val authId = confirmed ?: credentials.getPending(normalized)
                ?: ByteArray(16).also { SecureRandom().nextBytes(it) }
            try {
                // An unconfirmed ID must be durably recoverable before any device-side effect.
                // Re-save even a cached pending ID: commit(false) may have changed prefs memory.
                if (confirmed == null) credentials.savePending(normalized, authId)
                orchestrator.withBindExclusive(normalized) {
                    val gatt = gattFactory.create(normalized)
                    try {
                        var stage: SyncStage = SyncStage.CONNECTING
                        val result = try {
                            gatt.connect()
                            stage = SyncStage.AUTHENTICATING
                            xalgo.bind(gatt, Credentials.Xalgo(authId))
                        } catch (e: RingException) {
                            logBindFailure(log, stage, e.error, e)
                            throw e
                        } catch (e: CancellationException) {
                            if (e is kotlinx.coroutines.TimeoutCancellationException) {
                                val error = e.toSyncError(stage)
                                logBindFailure(log, stage, error, e)
                                throw RingException(error, e)
                            } else throw e
                        } catch (e: Throwable) {
                            val error = e.toSyncError(stage)
                            logBindFailure(log, stage, error, e)
                            throw RingException(error, e)
                        }
                        // Only the full adapter handshake confirms the intent. No bound DB row is
                        // published on a bind rejection, cancellation or post-ACK metadata failure.
                        if (confirmed == null) credentials.save(normalized, authId)
                        val deviceId = upsertXalgoDevice(normalized, result, owner)
                        log.info("bind", "xalgo bound", mapOf("device" to LogSanitizer.maskMac(normalized)))
                        scheduler.refreshService()
                        result.copy(device = result.device.copy(deviceId = deviceId, mac = normalized))
                    } finally {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            try {
                                gatt.disconnect()
                            } catch (e: Exception) {
                                log.warn("bind", "disconnect failed", mapOf("cause" to e.javaClass.simpleName))
                            }
                        }
                    }
                }
            } finally {
                authId.fill(0)
            }
        }
    }

    private suspend fun upsertXalgoDevice(mac: String, result: BindResult, owner: Long): Long = db.withTransaction {
        db.requireCurrentEnrollment(owner)
        val dao = db.deviceDao()
        val now = clock.millis()
        val dev = result.device
        val existing = dao.findByMac(mac)
        val ownedBinding = existing?.let { row ->
            db.enrollmentDeviceDao().forEnrollment(owner).firstOrNull { it.deviceId == row.id }
        }
        val id = if (existing != null) {
            dao.update(
                existing.copy(
                    serial = dev.serial ?: ownedBinding?.serial,
                    model = dev.model ?: ownedBinding?.model,
                    firmware = dev.firmware ?: ownedBinding?.firmware,
                    adNamePrefix = dev.adNamePrefix ?: ownedBinding?.adNamePrefix,
                    deviceCode = ownedBinding?.deviceCode,
                    boundAtUtcMs = if (existing.unboundAtUtcMs != null) now else existing.boundAtUtcMs,
                    unboundAtUtcMs = null,
                ),
            )
            existing.id
        } else {
            dao.insert(
                DeviceEntity(
                    ringType = RingType.XALGO, mac = mac, serial = dev.serial, model = dev.model, firmware = dev.firmware,
                    adNamePrefix = dev.adNamePrefix, deviceCode = null, boundAtUtcMs = now, unboundAtUtcMs = null,
                ),
            )
        }
        // 一名被试只有一枚自研戒指：其他仍绑定的 XALGO 行解绑（数据保留）
        dao.getBound().filter { it.ringType == RingType.XALGO && it.id != id }.forEach { dao.markUnbound(it.id, now) }
        db.enrollmentDeviceDao().insert(dao.getById(id)!!.snapshot(owner))
        id
    }

    override suspend fun unbind(deviceId: Long) {
        withContext(io) {
            db.deviceDao().markUnbound(deviceId, clock.millis())
            log.info("bind", "device unbound", mapOf("device_id" to deviceId.toString()))
        }
        scheduler.refreshService()
    }

    override fun importOuraZip(contentUri: String): Flow<OuraZipImportProgress> = orchestrator.importOuraZip(contentUri)

    companion object {
        const val RECENT_SESSIONS = 300
        const val SCAN_MAX_MS = 60_000L
    }
}

/** Fixed diagnostic vocabulary only: never log exception messages or binding payloads. */
internal fun logBindFailure(log: ResearcherLog, stage: SyncStage, error: com.lab.ringcollect.core.model.SyncError, failure: Throwable) {
    val type = failure.javaClass.simpleName
        .replace(Regex("[^A-Za-z0-9_$]"), "_").take(64).ifEmpty { "Throwable" }
    val message = "RING_BIND_FAILURE stage=${stage.name} error=${error.name} type=$type"
    // The fixed diagnostic must be observable even when no Timber tree was installed.
    runCatching { android.util.Log.w("RingCollectBind", message) }
    try {
        log.warn("bind", message)
    } catch (_: Exception) {
        // Diagnostics must never replace the original binding failure.
    }
}
