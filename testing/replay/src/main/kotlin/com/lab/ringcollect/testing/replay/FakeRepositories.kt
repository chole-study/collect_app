package com.lab.ringcollect.testing.replay

import com.lab.ringcollect.core.model.BindResult
import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.DeviceInfo
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.CollectionSignal
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.repo.CyclePrediction
import com.lab.ringcollect.core.model.repo.DailySteps
import com.lab.ringcollect.core.model.repo.DeviceConnection
import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.DeviceStatus
import com.lab.ringcollect.core.model.repo.DeviceSyncState
import com.lab.ringcollect.core.model.repo.EnrollFailure
import com.lab.ringcollect.core.model.repo.EnrollmentSummary
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.ExportController
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.ExportRow
import com.lab.ringcollect.core.model.repo.ExportStage
import com.lab.ringcollect.core.model.repo.HourCoverage
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.MetricsRepository
import com.lab.ringcollect.core.model.repo.NightTemp
import com.lab.ringcollect.core.model.repo.OuraZipImportProgress
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.SampleRepository
import com.lab.ringcollect.core.model.repo.ScannedRing
import com.lab.ringcollect.core.model.repo.SyncController
import com.lab.ringcollect.core.model.repo.SyncSessionRow
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.core.model.repo.UserLabel
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 全部仓库接口的内存假实现 + 约 7 天合成数据（[FakeData]）。
 * WP6 用它独立开发界面，不依赖任何真实数据层；各 Flow 都是热数据驱动的，修改后会重新发射。
 *
 * ```
 * val fakes = FakeRepositories()
 * fakes.devices.devices      // DeviceRepository
 * fakes.samples.samples(Metric.HR, from, to)
 * ```
 *
 * @param scope 假同步/假导出的后台协程所在作用域；测试里传 `backgroundScope` 以便受虚拟时间控制。
 */
class FakeRepositories(
    val data: FakeData = FakeData(),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    val participant: FakeParticipantRepository = FakeParticipantRepository(data)
    val samples: FakeSampleRepository = FakeSampleRepository(data)
    val labels: FakeLabelRepository = FakeLabelRepository(data)
    val devices: FakeDeviceRepository = FakeDeviceRepository(data)
    val sync: FakeSyncController = FakeSyncController(data, scope)
    val metrics: FakeMetricsRepository = FakeMetricsRepository(data, labels)
    val export: FakeExportController = FakeExportController(data)
}

// ------------------------------------------------------------------ 被试 / 入组

class FakeParticipantRepository(private val data: FakeData) : ParticipantRepository {
    private val state = MutableStateFlow<Participant?>(
        Participant(
            enrollmentId = 1,
            code = "P000", consentAtUtcMs = data.nowUtcMs - 8 * FakeData.DAY_MS,
            serverUrl = "https://ring.lab.internal", enrolledAtUtcMs = data.nowUtcMs - 8 * FakeData.DAY_MS,
        ),
    )
    override val participant: Flow<Participant?> = state.asStateFlow()

    /** 测试/演示入口：清掉被试，回到"未入组"状态，便于走扫码流程。 */
    fun reset() { state.value = null }

    override suspend fun resetEnrollment() {
        reset()
    }

    override suspend fun ensureLocalEnrollment(): EnrollResult = ensureLocalOwner(data.nowUtcMs)

    override suspend fun ensureLocalWorkspace(): EnrollResult = ensureLocalOwner(0L)

    private fun ensureLocalOwner(consentAtUtcMs: Long): EnrollResult {
        val current = state.value
        if (current != null) {
            val result = if (consentAtUtcMs > 0 && current.consentAtUtcMs == 0L) current.copy(
                consentAtUtcMs = consentAtUtcMs, consentVersion = com.lab.ringcollect.core.model.repo.ConsentNotice.VERSION,
            ) else current
            state.value = result
            return EnrollResult.Success(result, showCyclePrediction = result.showCyclePrediction)
        }
        val local = Participant(code = "LOCAL-DEMO", consentAtUtcMs = consentAtUtcMs,
            serverUrl = null, enrolledAtUtcMs = data.nowUtcMs, enrollmentId = 1,
            consentVersion = if (consentAtUtcMs > 0) com.lab.ringcollect.core.model.repo.ConsentNotice.VERSION else "")
        state.value = local
        return EnrollResult.Success(local)
    }

    override suspend fun enroll(qrPayload: String): EnrollResult {
        if (state.value != null) {
            return EnrollResult.Failure(EnrollFailure.ALREADY_ENROLLED, "这台手机已经入组")
        }
        if (!qrPayload.startsWith(QR_PREFIX)) {
            return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码格式不对")
        }
        val obj: JsonObject = try {
            val bytes = Base64.getUrlDecoder().decode(qrPayload.removePrefix(QR_PREFIX).trim())
            Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
        } catch (e: Exception) {
            return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码内容无法解析")
        }
        if (obj["v"]?.jsonPrimitive?.intOrNull != 2) {
            return EnrollResult.Failure(EnrollFailure.UNSUPPORTED_VERSION, "二维码版本不支持，请联系研究员")
        }
        val code = obj["participant"]?.jsonPrimitive?.contentOrNull
        val server = obj["server"]?.jsonPrimitive?.contentOrNull
        val token = obj["upload_token"]?.jsonPrimitive?.contentOrNull
        if (code.isNullOrBlank() || server.isNullOrBlank() || token.isNullOrBlank()) {
            return EnrollResult.Failure(EnrollFailure.MISSING_FIELD, "二维码缺少必要信息")
        }
        val now = data.nowUtcMs
        val showPred = obj["show_cycle_prediction"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        val p = Participant(
            enrollmentId = 1,
            code = code, consentAtUtcMs = now, serverUrl = server, enrolledAtUtcMs = now,
            showCyclePrediction = showPred,
        )
        state.value = p
        val oura = obj["oura"] as? JsonObject
        val xalgo = obj["xalgo"] as? JsonObject
        return EnrollResult.Success(
            participant = p,
            ouraSerial = oura?.get("serial")?.jsonPrimitive?.contentOrNull,
            ouraDeviceCode = oura?.get("device_code")?.jsonPrimitive?.contentOrNull,
            xalgoMac = xalgo?.get("mac")?.jsonPrimitive?.contentOrNull,
            xalgoDeviceCode = xalgo?.get("device_code")?.jsonPrimitive?.contentOrNull,
            showCyclePrediction = showPred,
        )
    }

    private companion object {
        const val QR_PREFIX = "RINGCOLLECT2:"
    }
}

// ------------------------------------------------------------------ 样本

class FakeSampleRepository(private val data: FakeData) : SampleRepository {
    private val all = MutableStateFlow(data.samples)

    /** 测试/演示入口：追加样本，已订阅的 Flow 会重新发射。 */
    fun add(samples: List<Sample>) = all.update { it + samples }

    override fun collectionSignals(enrollmentId: Long, start: Long, end: Long): Flow<List<CollectionSignal>> {
        val types = data.devices.associate { it.deviceId to it.ringType }
        return all.map { samples ->
            samples.asSequence()
                .filter { it.tsUtcMs in start until end && it.source == SampleSource.RING && it.value != null }
                .filter { it.metric != Metric.BATTERY && it.metric != Metric.WEAR && it.deviceId in types }
                .groupBy { types.getValue(it.deviceId) to it.metric }
                .map { (key, rows) ->
                    CollectionSignal(key.first, key.second, rows.size.toLong(), rows.minOf { it.tsUtcMs }, rows.maxOf { it.tsUtcMs })
                }.sortedWith(compareBy({ it.ringType.name }, { it.metric.name }))
        }
    }

    override fun samples(metric: Metric, fromUtcMs: Long, toUtcMs: Long, deviceId: Long?): Flow<List<Sample>> =
        all.map { list ->
            list.filter {
                it.metric == metric && it.tsUtcMs >= fromUtcMs && it.tsUtcMs < toUtcMs &&
                    (deviceId == null || it.deviceId == deviceId)
            }
        }

    override fun hourlyCoverage(fromUtcMs: Long, toUtcMs: Long): Flow<List<HourCoverage>> =
        all.map { list ->
            val hourStart = data.floorToHour(fromUtcMs)
            val present = list.asSequence()
                .filter { (it.metric == Metric.HR || it.metric == Metric.SKIN_TEMP) && it.tsUtcMs in fromUtcMs until toUtcMs }
                .map { it.deviceId to data.floorToHour(it.tsUtcMs) }
                .toSet()
            buildList {
                for (device in data.devices) {
                    var h = hourStart
                    while (h < toUtcMs) {
                        add(HourCoverage(device.deviceId, device.ringType, h, (device.deviceId to h) in present))
                        h += FakeData.HOUR_MS
                    }
                }
            }
        }
}

// ------------------------------------------------------------------ 标签

class FakeLabelRepository(data: FakeData) : LabelRepository {
    override suspend fun currentEnrollmentId(): Long = 1
    private val all = MutableStateFlow(data.labels)
    private var nextId = (data.labels.maxOfOrNull { it.id } ?: 0L) + 1

    /** 已删除的也保留在这里（软删除），测试可检查。 */
    val allIncludingDeleted: List<UserLabel> get() = all.value

    override fun labels(type: LabelType, fromUtcMs: Long, toUtcMs: Long): Flow<List<UserLabel>> =
        all.map { list ->
            list.filter {
                !it.deleted && it.type == type &&
                    it.startUtcMs < toUtcMs && (it.endUtcMs ?: it.startUtcMs) >= fromUtcMs
            }.sortedBy { it.startUtcMs }
        }

    override fun forSession(sessionId: Long): Flow<List<UserLabel>> =
        all.map { list -> list.filter { !it.deleted && it.sessionId == sessionId }.sortedBy { it.startUtcMs } }

    override suspend fun upsert(label: UserLabel): Long {
        var id = label.id
        all.update { list ->
            if (id == 0L || list.none { it.id == id }) {
                if (id == 0L) id = nextId++
                list + label.copy(id = id)
            } else {
                list.map { if (it.id == id) label else it }
            }
        }
        return id
    }

    override suspend fun softDelete(id: Long) {
        all.update { list -> list.map { if (it.id == id) it.copy(deleted = true) else it } }
    }
}

// ------------------------------------------------------------------ 设备

class FakeDeviceRepository(private val data: FakeData) : DeviceRepository {
    private val deviceList = MutableStateFlow(
        data.devices.map { toStatus(it, data) },
    )
    private val capture = MutableStateFlow(
        CaptureStatus(
            installed = true, versionName = "7.18.1", signatureMatches = true, providerReady = true,
            rawStatus = mapOf("ready" to "1", "version" to "7.18.1"),
            latestBleEventUtcMs = data.ouraLatestUtcMs,
        ),
    )
    private var nextDeviceId = 100L

    /** [launchOura] 被调用的次数，测试用。 */
    var launchOuraCount: Int = 0
        private set

    override val devices: Flow<List<DeviceStatus>> = deviceList.asStateFlow()
    override val ouraCapture: Flow<CaptureStatus> = capture.asStateFlow()

    /** 测试/演示入口：改变采集版状态（例如模拟"未安装"）。 */
    fun setCaptureStatus(status: CaptureStatus) { capture.value = status }

    override suspend fun bindXalgo(mac: String): BindResult {
        val device = BoundDevice(
            deviceId = 0, ringType = RingType.XALGO, mac = mac, serial = "XR-FAKE-${mac.takeLast(5).replace(":", "")}",
            model = "XALGO_RING", firmware = "1.00.00", adNamePrefix = "XALGO_RING",
        )
        val info = DeviceInfo(
            serial = device.serial, model = device.model, firmware = device.firmware,
            mac = mac, batteryPct = 100, charging = false,
        )
        val saved = device.copy(deviceId = nextDeviceId++)
        deviceList.update { list -> list.filterNot { it.device.mac == mac } + toStatus(saved, data, battery = 100) }
        return BindResult(device, info)
    }

    override fun launchOura() {
        launchOuraCount++
    }

    override suspend fun unbind(deviceId: Long) {
        deviceList.update { list -> list.filterNot { it.device.deviceId == deviceId } }
    }

    override fun importOuraZip(contentUri: String): Flow<OuraZipImportProgress> = flow {
        if (contentUri.isBlank()) {
            emit(OuraZipImportProgress.Failed("未选择文件"))
            return@flow
        }
        if (contentUri.contains("fail", ignoreCase = true)) {
            emit(OuraZipImportProgress.Running("正在校验导出包…", 0.2f))
            delay(400)
            emit(OuraZipImportProgress.Failed("导出包校验未通过，请在采集助手中重新导出后再试"))
            return@flow
        }
        emit(OuraZipImportProgress.Running("正在校验导出包…", 0.15f))
        delay(300)
        emit(OuraZipImportProgress.Running("正在写入数据…", 0.6f))
        delay(400)
        capture.update {
            it.copy(latestBleEventUtcMs = data.nowUtcMs)
        }
        deviceList.update { list ->
            list.map { s ->
                if (s.device.ringType == RingType.OURA) {
                    s.copy(lastSyncUtcMs = data.nowUtcMs, latestDataUtcMs = data.nowUtcMs, lastError = null)
                } else {
                    s
                }
            }
        }
        emit(OuraZipImportProgress.Succeeded(data.nowUtcMs))
    }

    override fun scanXalgo(): Flow<List<ScannedRing>> = flow {
        emit(emptyList())
        delay(300)
        val a = ScannedRing(mac = "C0:2E:84:32:05:65", name = "XALGO_RING", rssi = -58, matchesEnrolledMac = true)
        emit(listOf(a))
        delay(300)
        emit(listOf(a, ScannedRing(mac = "C0:2E:84:32:05:99", name = "XALGO_RING", rssi = -81)))
    }

    private companion object {
        fun toStatus(device: BoundDevice, data: FakeData, battery: Int? = null): DeviceStatus {
            val oura = device.ringType == RingType.OURA
            val latest = if (oura) data.ouraLatestUtcMs else data.xalgoLatestUtcMs
            return DeviceStatus(
                device = device,
                deviceCode = "01",
                connection = if (oura) DeviceConnection.DISCONNECTED else DeviceConnection.CONNECTED,
                batteryPct = battery ?: if (oura) 64 else 78,
                charging = false,
                lastSyncUtcMs = latest,
                latestDataUtcMs = latest,
                lastError = null,
            )
        }
    }
}

// ------------------------------------------------------------------ 同步

class FakeSyncController(private val data: FakeData, private val scope: CoroutineScope) : SyncController {
    private val states = MutableStateFlow(
        data.devices.associate {
            it.deviceId to DeviceSyncState(
                deviceId = it.deviceId,
                lastCompleteUtcMs = if (it.deviceId == FakeData.OURA_ID) data.ouraLatestUtcMs else data.xalgoLatestUtcMs,
            )
        },
    )
    private val nightStream = MutableStateFlow(true)

    override val state: StateFlow<Map<Long, DeviceSyncState>> = states.asStateFlow()
    override val nightStreamEnabled: StateFlow<Boolean> = nightStream.asStateFlow()

    override fun syncNow(deviceId: Long?) {
        val targets = states.value.keys.filter { deviceId == null || it == deviceId }
        for (id in targets) {
            if (states.value[id]?.running == true) continue
            scope.launch {
                val stages = listOf(
                    SyncStage.SCANNING, SyncStage.CONNECTING, SyncStage.AUTHENTICATING,
                    SyncStage.CHECKING, SyncStage.TIME_SYNC, SyncStage.DOWNLOADING, SyncStage.FINISHING,
                )
                stages.forEachIndexed { i, stage ->
                    set(id) { it.copy(running = true, stage = stage, done = i.toLong(), total = stages.size.toLong(), error = null) }
                    delay(STAGE_DELAY_MS)
                }
                set(id) {
                    it.copy(
                        running = false, stage = null, done = 0, total = null,
                        lastCompleteUtcMs = data.nowUtcMs,
                    )
                }
            }
        }
    }

    private fun set(id: Long, f: (DeviceSyncState) -> DeviceSyncState) {
        states.update { m -> m + (id to f(m[id] ?: DeviceSyncState(id))) }
    }

    override suspend fun setNightStreamEnabled(enabled: Boolean) { nightStream.value = enabled }

    override fun recentSessions(limit: Int): Flow<List<SyncSessionRow>> =
        MutableStateFlow(data.sessions.take(limit))

    companion object {
        const val STAGE_DELAY_MS = 200L
    }
}

// ------------------------------------------------------------------ 派生指标

class FakeMetricsRepository(
    private val data: FakeData,
    private val labels: FakeLabelRepository,
) : MetricsRepository {

    override fun nightlyTemperature(days: Int): Flow<List<NightTemp>> = flow {
        // 夜间 = 本地 22:00–次日 08:00，归属到起床那天
        val nights = data.samples.asSequence()
            .filter { it.metric == Metric.SKIN_TEMP && it.value != null }
            .mapNotNull { s ->
                val h = data.localHour(s.tsUtcMs)
                val date = when {
                    h >= 22 -> data.localDate(s.tsUtcMs).plusDays(1)
                    h < 8 -> data.localDate(s.tsUtcMs)
                    else -> return@mapNotNull null
                }
                Triple(s.deviceId, date, s.value!!)
            }
            .groupBy { it.first to it.second }
        val minDate = data.localDate(data.nowUtcMs).minusDays(days.toLong())
        emit(
            nights.mapNotNull { (key, rows) ->
                val (deviceId, date) = key
                if (date.isBefore(minDate)) return@mapNotNull null
                val ring = data.devices.first { it.deviceId == deviceId }.ringType
                NightTemp(deviceId, ring, date.toString(), median(rows.map { it.third }), rows.size)
            }.sortedWith(compareBy({ it.localDate }, { it.deviceId })),
        )
    }

    override fun dailySteps(days: Int): Flow<List<DailySteps>> = flow {
        val minDate = data.localDate(data.nowUtcMs).minusDays(days.toLong())
        val byDay = data.samples.asSequence()
            .filter { it.metric == Metric.STEPS && it.value != null }
            .groupBy { it.deviceId to data.localDate(it.tsUtcMs) }
        emit(
            byDay.mapNotNull { (key, rows) ->
                val (deviceId, date) = key
                if (date.isBefore(minDate)) return@mapNotNull null
                val device = data.devices.first { it.deviceId == deviceId }
                DailySteps(
                    deviceId, device.ringType, date.toString(),
                    rows.sumOf { it.value!! }.toInt(),
                    estimated = device.ringType == RingType.OURA,
                )
            }.sortedWith(compareBy({ it.localDate }, { it.deviceId })),
        )
    }

    override fun cyclePrediction(): Flow<CyclePrediction?> = labels.labels(
        LabelType.PERIOD, Long.MIN_VALUE / 2, Long.MAX_VALUE / 2,
    ).map { periods ->
        val last = periods.maxByOrNull { it.startUtcMs } ?: return@map null
        val start = data.localDate(last.startUtcMs)
        val cycle = 28
        val next = start.plusDays(cycle.toLong())
        CyclePrediction(
            nextPeriodStart = next.toString(),
            fertileWindowStart = next.minusDays(19).toString(),
            fertileWindowEnd = next.minusDays(13).toString(),
            ovulationDetected = false,
            averageCycleDays = cycle.toDouble(),
            basedOnCycles = 1,
        )
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
    }
}

// ------------------------------------------------------------------ 导出

class FakeExportController(private val data: FakeData) : ExportController {
    override suspend fun hasResearchKey(enrollmentId: Long): Boolean = true
    private val rows = MutableStateFlow(data.exports)

    /** [pingServer] 的返回值，测试可改。 */
    @Volatile var serverReachable: Boolean = true

    override suspend fun export(mode: ExportMode, upload: Boolean): Flow<ExportProgress> = flow {
        val stages = buildList {
            add(ExportStage.COLLECTING to "正在整理数据")
            add(ExportStage.PACKING to "正在打包")
            add(ExportStage.SAVING to "正在保存到 Download/RingCollect")
        }
        stages.forEachIndexed { i, (stage, msg) ->
            emit(ExportProgress.Running(stage, i / stages.size.toFloat(), msg))
            delay(STAGE_DELAY_MS)
        }
        val id = (rows.value.maxOfOrNull { it.id } ?: 0L) + 1
        val start = if (mode == ExportMode.FULL) data.startUtcMs else rows.value.maxOfOrNull { it.rangeEndUtcMs } ?: data.startUtcMs
        val dateOf = { ms: Long -> data.localDate(ms).toString().replace("-", "") }
        var row = ExportRow(
            id = id, createdUtcMs = data.nowUtcMs, rangeStartUtcMs = start, rangeEndUtcMs = data.nowUtcMs,
            fileName = "P000_${dateOf(start)}-${dateOf(data.nowUtcMs)}_$id.zip",
            bytes = 24_000_000, sha256 = "f".repeat(64), savedPath = "content://downloads/ringcollect/$id",
            uploadId = null, uploadedUtcMs = null,
            uploadStatus = if (upload) UploadStatus.PENDING else UploadStatus.NONE,
        )
        rows.update { listOf(row) + it }
        emit(ExportProgress.Saved(row))
        if (upload) {
            emit(ExportProgress.Running(ExportStage.UPLOADING, 0.5f, "正在上传"))
            delay(STAGE_DELAY_MS)
            emit(ExportProgress.Running(ExportStage.VERIFYING, 0.9f, "服务器校验中"))
            delay(STAGE_DELAY_MS)
            row = row.copy(uploadId = "u_demo_$id", uploadedUtcMs = data.nowUtcMs, uploadStatus = UploadStatus.VERIFIED)
            rows.update { list -> list.map { if (it.id == id) row else it } }
        }
        emit(ExportProgress.Done(row))
    }

    /** 演示用：一次当前入组 + 一次已结束的旧入组，让"按入组导出"页有内容。 */
    override suspend fun enrollments(): List<EnrollmentSummary> = listOf(
        EnrollmentSummary(
            enrollmentId = 2, participantCode = "P000", enrolledAtUtcMs = data.nowUtcMs - 8 * FakeData.DAY_MS,
            endedAtUtcMs = null, exportCount = rows.value.size,
        ),
        EnrollmentSummary(
            enrollmentId = 1, participantCode = "P000", enrolledAtUtcMs = data.nowUtcMs - 40 * FakeData.DAY_MS,
            endedAtUtcMs = data.nowUtcMs - 9 * FakeData.DAY_MS, exportCount = 2,
        ),
    )

    override suspend fun exportEnrollment(enrollmentId: Long, upload: Boolean): Flow<ExportProgress> =
        export(ExportMode.FULL, upload)

    override fun history(): Flow<List<ExportRow>> = rows.asStateFlow()

    override suspend fun retryUpload(exportId: Long) {
        rows.update { list ->
            list.map {
                if (it.id == exportId && it.uploadStatus != UploadStatus.VERIFIED) {
                    it.copy(uploadId = "u_demo_$exportId", uploadedUtcMs = data.nowUtcMs, uploadStatus = UploadStatus.VERIFIED)
                } else {
                    it
                }
            }
        }
    }

    override suspend fun pingServer(): Boolean = serverReachable

    companion object {
        const val STAGE_DELAY_MS = 200L
    }
}
