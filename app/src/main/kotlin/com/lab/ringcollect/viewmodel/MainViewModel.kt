package com.lab.ringcollect.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.DeviceStatus
import com.lab.ringcollect.core.model.repo.EnrollmentSummary
import com.lab.ringcollect.core.model.repo.ExportController
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.ExportRow
import com.lab.ringcollect.core.model.repo.ReferenceReadRequest
import com.lab.ringcollect.core.model.repo.ReferenceReadResult
import com.lab.ringcollect.core.model.repo.RingExportSelection
import com.lab.ringcollect.core.model.repo.OuraZipImportProgress
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.SyncController
import com.lab.ringcollect.core.model.repo.SyncSessionRow
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 「我的」页与全局弹层的状态。D13：只有采集状态、同步、导入、导出——没有任何分析结果；
 * 睡眠 / 运动 / 女性各自的状态在各自的 ViewModel（`:feature:*`）里。
 */
data class MainUiState(
    val participant: Participant? = null,
    val devices: List<DeviceStatus> = emptyList(),
    val capture: CaptureStatus? = null,
    val showCompanionNotReadyBanner: Boolean = false,
    val showCompanionStaleBanner: Boolean = false,
    val exportProgress: ExportProgress? = null,
    val exportHistory: List<ExportRow> = emptyList(),
    val enrollments: List<EnrollmentSummary> = emptyList(),
    val syncSessions: List<SyncSessionRow> = emptyList(),
    val importMessage: String? = null,
    val importError: String? = null,
    val importRunning: Boolean = false,
    val researchKeyAvailable: Boolean? = null,
    val exportableEnrollments: Set<Long> = emptySet(),
    val ownSyncRunning: Boolean = false,
    val ownSyncFeedback: String? = null,
    val ringExportSelection: RingExportSelection? = null,
)

@HiltViewModel
class MainViewModel @Inject constructor(
    private val participantRepository: ParticipantRepository,
    private val devices: DeviceRepository,
    private val sync: SyncController,
    private val export: ExportController,
) : ViewModel() {

    private val now = System.currentTimeMillis()

    private val extras = MutableStateFlow(Extras())
    private val companionImport = MutableStateFlow(Triple(false, null as String?, null as String?))

    private data class Extras(
        val exportProgress: ExportProgress? = null,
        val enrollments: List<EnrollmentSummary> = emptyList(),
        val keyOwner: Long? = null,
        val keyAvailable: Boolean? = null,
        val exportableEnrollments: Set<Long> = emptySet(),
        val ownSyncRunning: Boolean = false,
        val ownSyncFeedback: String? = null,
        val ringExportSelection: RingExportSelection? = null,
    )

    val uiState: StateFlow<MainUiState> = combine(
        participantRepository.participant,
        devices.devices,
        devices.ouraCapture,
        combine(export.history(), sync.recentSessions()) { history, sessions -> history to sessions },
        combine(companionImport, extras) { imp, extra -> imp to extra },
    ) { participant, deviceList, capture, historyAndSessions, importAndExtra ->
        val (history, sessions) = historyAndSessions
        val (imp, extra) = importAndExtra
        val companionLatest = capture.latestBleEventUtcMs
            ?: deviceList.firstOrNull { it.device.ringType == RingType.OURA }?.latestDataUtcMs
        val hours = if (companionLatest != null) (now - companionLatest) / 3_600_000.0 else null
        val hasCompanion = deviceList.any { it.device.ringType == RingType.OURA }
        val neverImported = companionLatest == null || !capture.installed
        MainUiState(
            participant = participant,
            devices = deviceList,
            capture = capture,
            showCompanionNotReadyBanner = hasCompanion && neverImported,
            showCompanionStaleBanner = hasCompanion && hours != null && hours > 18 && !neverImported,
            exportProgress = extra.exportProgress,
            exportHistory = history,
            enrollments = extra.enrollments,
            syncSessions = sessions,
            importRunning = imp.first,
            importMessage = imp.second,
            importError = imp.third,
            researchKeyAvailable = extra.keyAvailable.takeIf { extra.keyOwner == participant?.enrollmentId },
            exportableEnrollments = extra.exportableEnrollments,
            ownSyncRunning = extra.ownSyncRunning,
            ownSyncFeedback = extra.ownSyncFeedback,
            ringExportSelection = extra.ringExportSelection,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MainUiState())

    private var exportJob: Job? = null

    init {
        viewModelScope.launch {
            participantRepository.participant.collectLatest { participant ->
                extras.update { it.copy(keyOwner = participant?.enrollmentId, keyAvailable = null) }
                val available = participant?.enrollmentId?.let { keyAvailable(it) } ?: false
                extras.update { it.copy(keyOwner = participant?.enrollmentId, keyAvailable = available) }
            }
        }
    }

    fun refreshResearchKey() {
        viewModelScope.launch {
            val owner = participantRepository.participant.first()?.enrollmentId
            val available = owner?.let { keyAvailable(it) } ?: false
            extras.update { it.copy(keyOwner = owner, keyAvailable = available) }
        }
    }

    private suspend fun keyAvailable(owner: Long): Boolean = try {
        owner > 0 && export.hasResearchKey(owner)
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { false }

    fun syncNow() {
        val ring = uiState.value.devices.firstOrNull { it.device.ringType == RingType.XALGO }
        if (ring != null) syncOwnRing(ring.device.deviceId)
        else extras.update { it.copy(ownSyncFeedback = "请先连接自研戒指。") }
    }

    private fun syncOwnRing(deviceId: Long) {
        if (extras.value.ownSyncRunning) return
        extras.update { it.copy(ownSyncRunning = true, ownSyncFeedback = null) }
        viewModelScope.launch {
            try {
                val error = sync.syncOwnRing(deviceId)
                extras.update { it.copy(ownSyncFeedback = if (error == null) "自研戒指同步完成。" else "自研戒指同步失败，请重试。") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                extras.update { it.copy(ownSyncFeedback = "自研戒指同步失败，请重试。") }
            } finally {
                extras.update { it.copy(ownSyncRunning = false) }
            }
        }
    }

    fun exportRings(
        selection: RingExportSelection,
        upload: Boolean,
        readReference: (suspend (ReferenceReadRequest) -> ReferenceReadResult)? = null,
    ) {
        runExport(selection) { export.exportRings(selection, upload, readReference) }
    }

    fun importCompanionZip(contentUri: String) {
        viewModelScope.launch {
            companionImport.value = Triple(true, null, null)
            try {
                devices.importOuraZip(contentUri).collect { p ->
                    when (p) {
                        is OuraZipImportProgress.Running -> companionImport.value = Triple(true, "正在导入采集文件…", null)
                        is OuraZipImportProgress.Succeeded -> companionImport.value = Triple(false, "导入成功", null)
                        is OuraZipImportProgress.Failed -> companionImport.value = Triple(false, null, "导入失败，请稍后重试")
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                companionImport.value = Triple(false, null, "导入失败，请稍后重试")
            }
        }
    }

    fun clearImportFeedback() {
        companionImport.value = Triple(false, null, null)
    }

    fun startExport(mode: ExportMode, upload: Boolean) {
        runExport {
            val owner = participantRepository.participant.first()?.enrollmentId
            if (owner == null || !keyAvailable(owner)) kotlinx.coroutines.flow.flowOf(ExportProgress.Failed("请联系研究人员重新扫码"))
            else export.export(mode, upload)
        }
    }

    /** D10 #2：按入组单独导出（旧入组数据也能导）。 */
    fun exportEnrollment(enrollmentId: Long, upload: Boolean) {
        runExport {
            if (!keyAvailable(enrollmentId)) kotlinx.coroutines.flow.flowOf(ExportProgress.Failed("请联系研究人员重新扫码"))
            else export.exportEnrollment(enrollmentId, upload)
        }
    }

    fun refreshEnrollments() {
        viewModelScope.launch {
            val list = runCatching { export.enrollments() }.getOrDefault(emptyList())
            val exportable = list.filter { keyAvailable(it.enrollmentId) }.map { it.enrollmentId }.toSet()
            extras.update { it.copy(enrollments = list, exportableEnrollments = exportable) }
        }
    }

    fun clearExportProgress() {
        extras.update { it.copy(exportProgress = null, ringExportSelection = null) }
    }

    private fun runExport(
        selection: RingExportSelection? = null,
        block: suspend () -> kotlinx.coroutines.flow.Flow<ExportProgress>,
    ) {
        exportJob?.cancel()
        extras.update { it.copy(exportProgress = null, ringExportSelection = selection) }
        exportJob = viewModelScope.launch {
            try {
                block().collect { progress ->
                    currentCoroutineContext().ensureActive()
                    extras.update { it.copy(exportProgress = progress) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A cancelled older export must never replace the newer job's state.
                currentCoroutineContext().ensureActive()
                extras.update { it.copy(exportProgress = ExportProgress.Failed("导出失败，请稍后重试")) }
            }
        }
    }
}
