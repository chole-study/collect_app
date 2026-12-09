package com.lab.ringcollect.feature.cycle

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.core.model.session.TimeSource
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.LocalDate
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

/**
 * @property pendingPhoto 刚拍的、净化过但还没保存的试纸照片（界面可给被试确认/重拍；保存后即清除，之后不再展示）。
 * @property retakesUsed 本次检测已重拍次数，上限 [PhotoLimits.MAX_RETAKES]。
 */
data class CycleUiState(
    val snapshot: CycleSnapshot = CycleSnapshot(),
    val todayLocalDate: String = "",
    val pendingPhoto: SanitizedPhoto? = null,
    val retakesUsed: Int = 0,
    val lhPrompt: LhPrompt = LhPrompt.NONE,
) {
    val openPeriod: PeriodRecord? get() = snapshot.openPeriod
    val canRetake: Boolean get() = pendingPhoto != null && retakesUsed < PhotoLimits.MAX_RETAKES
    val todayLhDone: Boolean get() = snapshot.lhTests.any { it.localDate == todayLocalDate }
    val todayNotTested: Boolean get() = snapshot.notTested.any { it.localDate == todayLocalDate }
}

enum class CycleEvent {
    PERIOD_STARTED, PERIOD_ENDED, PERIOD_ALREADY_OPEN, PERIOD_BACKFILLED, PERIOD_OVERLAP, DAILY_SAVED,
    LH_SAVED, LH_SAVED_NO_PHOTO, LH_DELETED, PHOTO_FAILED, RETAKE_LIMIT, NO_PHOTO_TO_SAVE,
    NOT_TESTED_SAVED, NOT_WORN_SAVED, INVALID_TIME,
}

@HiltViewModel
class CycleViewModel @Inject constructor(
    private val repo: CycleRepository,
    private val sanitizer: PhotoSanitizer,
    private val time: TimeSource,
) : ViewModel() {

    private val pending = MutableStateFlow<SanitizedPhoto?>(null)
    private var photoEnrollmentId: Long? = null
    private var photoGeneration = 0L
    private val retakes = MutableStateFlow(0)
    private val clock = MutableStateFlow(time.nowUtcMs())
    private val _events = MutableSharedFlow<CycleEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<CycleEvent> = _events.asSharedFlow()

    val state: StateFlow<CycleUiState> = combine(repo.observe(), pending, retakes, clock) { snap, photo, n, now ->
        val today = localDate(now)
        CycleUiState(snap, today, photo, n, LhWindow.prompt(snap, today))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CycleUiState(todayLocalDate = localDate(clock.value)))

    /** 界面回到前台时调用，跨天后"今天"跟着变。 */
    fun refreshClock() { clock.value = time.nowUtcMs() }

    fun today(): String = localDate(time.nowUtcMs())

    // ── 经期 ──
    fun startPeriod(flow: PeriodFlow, localDate: String = today(), endLocalDate: String? = null) = launch {
        val saved = repo.startPeriod(localDate, flow, endLocalDate)
        _events.emit(when {
            saved != null && endLocalDate != null -> CycleEvent.PERIOD_BACKFILLED
            saved != null -> CycleEvent.PERIOD_STARTED
            state.value.openPeriod != null -> CycleEvent.PERIOD_ALREADY_OPEN
            else -> CycleEvent.PERIOD_OVERLAP
        })
    }

    fun endPeriod(endLocalDate: String = today()) = launch {
        val open = state.value.openPeriod ?: return@launch
        _events.emit(if (repo.endPeriod(open.labelId, endLocalDate)) CycleEvent.PERIOD_ENDED else CycleEvent.INVALID_TIME)
    }

    fun setDailyFlow(localDate: String, isPeriod: Boolean, flow: PeriodFlow?) = launch {
        repo.setDailyFlow(localDate, isPeriod, flow)
        _events.emit(CycleEvent.DAILY_SAVED)
    }

    // ── 排卵试纸 ──
    suspend fun captureEnrollmentId(): Long = repo.currentEnrollmentId()

    /** 系统相机返回了原图。 */
    fun onPhotoCaptured(raw: ByteArray, expectedEnrollmentId: Long) {
        val generation = ++photoGeneration
        launch {
            try {
                if (expectedEnrollmentId <= 0 || repo.currentEnrollmentId() != expectedEnrollmentId) {
                    cancelPhoto(); _events.emit(CycleEvent.PHOTO_FAILED); return@launch
                }
                val photo = sanitizer.sanitize(raw)
                if (generation != photoGeneration) return@launch
                if (photo == null || repo.currentEnrollmentId() != expectedEnrollmentId) {
                    cancelPhoto(); _events.emit(CycleEvent.PHOTO_FAILED)
                } else {
                    photoEnrollmentId = expectedEnrollmentId
                    pending.value = photo
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { cancelPhoto(); _events.emit(CycleEvent.PHOTO_FAILED) }
            finally { raw.fill(0) }
        }
    }

    /** 不满意重拍：清掉当前照片并计数；超过 3 次不再允许（保留当前这张，被试只能保存或选择不带照片）。 */
    fun retakePhoto() = launch {
        if (pending.value == null) return@launch
        if (retakes.value >= PhotoLimits.MAX_RETAKES) {
            _events.emit(CycleEvent.RETAKE_LIMIT)
            return@launch
        }
        retakes.value = retakes.value + 1
        pending.value = null
        photoEnrollmentId = null
        photoGeneration++
    }

    /** 放弃这次检测的照片流程（回到干净状态）。 */
    fun cancelPhoto() { pending.value = null; photoEnrollmentId = null; photoGeneration++; retakes.value = 0 }

    fun saveLh(read: LhRead, note: String? = null, testUtcMs: Long = time.nowUtcMs()) = launch {
        val photo = pending.value
        if (photo == null) { _events.emit(CycleEvent.NO_PHOTO_TO_SAVE); return@launch }
        persist(read, photo, testUtcMs, note)
    }

    fun saveLhWithoutPhoto(read: LhRead, note: String? = null, testUtcMs: Long = time.nowUtcMs()) = launch {
        persist(read, null, testUtcMs, note)
    }

    fun deleteLh(labelId: Long) = launch {
        repo.deleteLhTest(labelId)
        _events.emit(CycleEvent.LH_DELETED)
    }

    fun markNotTested(reason: String? = null, localDate: String = today()) = launch {
        repo.markNotTested(localDate, reason)
        _events.emit(CycleEvent.NOT_TESTED_SAVED)
    }

    fun markNotWorn(fromUtcMs: Long, toUtcMs: Long, reason: String) = launch {
        if (toUtcMs <= fromUtcMs) { _events.emit(CycleEvent.INVALID_TIME); return@launch }
        repo.markNotWorn(fromUtcMs, toUtcMs, reason)
        _events.emit(CycleEvent.NOT_WORN_SAVED)
    }

    private suspend fun persist(read: LhRead, photo: SanitizedPhoto?, testUtcMs: Long, note: String?) {
        try {
            val owner = if (photo != null) photoEnrollmentId else repo.currentEnrollmentId()
            if (owner == null || owner <= 0 || owner != repo.currentEnrollmentId()) {
                cancelPhoto(); _events.emit(CycleEvent.PHOTO_FAILED); return
            }
            val rec = repo.recordLhTest(read, testUtcMs, photo, note = note, expectedEnrollmentId = owner)
            cancelPhoto()
            _events.emit(if (rec.noPhoto) CycleEvent.LH_SAVED_NO_PHOTO else CycleEvent.LH_SAVED)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { cancelPhoto(); _events.emit(CycleEvent.PHOTO_FAILED) }
    }

    private fun localDate(utcMs: Long): String = LocalDate.ofInstant(Instant.ofEpochMilli(utcMs), time.zone()).toString()

    private fun launch(block: suspend () -> Unit) { viewModelScope.launch { block() } }
}
