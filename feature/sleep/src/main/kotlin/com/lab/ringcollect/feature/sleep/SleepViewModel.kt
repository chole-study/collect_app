package com.lab.ringcollect.feature.sleep

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.TimeSource
import com.lab.ringcollect.core.session.BackfillResult
import com.lab.ringcollect.core.session.FinishResult
import com.lab.ringcollect.core.session.SessionPolicy
import com.lab.ringcollect.core.session.StartResult
import dagger.hilt.android.lifecycle.HiltViewModel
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

enum class SleepPhase {
    /** 没有进行中的睡眠。 */
    IDLE,

    /** 已点「就寝」，会话进行中。App 只知道就寝时间。 */
    SLEEPING,

    /** 进行中但已超过 12 小时：很可能忘了点起床，界面提示补一个起床时间。 */
    FORGOT_PROMPT,
}

data class SleepUiState(
    val snapshot: SleepSnapshot = SleepSnapshot(),
    val nowUtcMs: Long = 0,
    val phase: SleepPhase = SleepPhase.IDLE,
    /** 已睡多久（毫秒）；IDLE 为 null。 */
    val elapsedMs: Long? = null,
    /** 最近一次睡眠已结束、有结束时间、日记还没填。 */
    val needsDiary: Boolean = false,
    /** 戒指支持会话标记时的一行状态；不支持则为 null，界面不显示。 */
    val ringMarkLine: SleepRingMarkLine? = null,
)

/** 一次性反馈（Snackbar）。 */
enum class SleepEvent {
    STARTED, WOKE, ENDED_ESTIMATED, ENDED_UNKNOWN, BACKFILL_SAVED, DIARY_SAVED,
    ALREADY_ACTIVE, NOT_ACTIVE, INVALID_TIME, OVERLAPS,
}

@HiltViewModel
class SleepViewModel @Inject constructor(
    private val repo: SleepRepository,
    private val time: TimeSource,
) : ViewModel() {

    private val clock = MutableStateFlow(time.nowUtcMs())
    private val _events = MutableSharedFlow<SleepEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<SleepEvent> = _events.asSharedFlow()

    val state: StateFlow<SleepUiState> = combine(repo.observe(), clock) { snap, now -> buildState(snap, now) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SleepUiState(nowUtcMs = clock.value))

    /** 界面每 30 秒调用一次，刷新"已睡多久"。 */
    fun refreshClock() { clock.value = time.nowUtcMs() }

    fun startSleep(batteryPct: Int? = null) = launch {
        _events.emit(
            when (repo.startSleep(batteryPct)) {
                is StartResult.Started -> SleepEvent.STARTED
                is StartResult.AlreadyActive -> SleepEvent.ALREADY_ACTIVE
                else -> SleepEvent.INVALID_TIME
            },
        )
    }

    fun wake() = withActive { id -> finish(repo.wake(id), SleepEvent.WOKE) }

    /** 忘了点起床：被试选了一个起床时间。 */
    fun endAt(endUtcMs: Long) = withActive { id -> finish(repo.endAt(id, endUtcMs), SleepEvent.ENDED_ESTIMATED) }

    fun endUnknown() = withActive { id -> finish(repo.endUnknown(id), SleepEvent.ENDED_UNKNOWN) }

    fun backfill(bedUtcMs: Long, wakeUtcMs: Long) = launch {
        _events.emit(
            when (repo.backfill(bedUtcMs, wakeUtcMs)) {
                is BackfillResult.Saved -> SleepEvent.BACKFILL_SAVED
                is BackfillResult.Overlaps -> SleepEvent.OVERLAPS
                else -> SleepEvent.INVALID_TIME
            },
        )
    }

    fun saveDiary(diary: SleepDiary) = launch {
        val id = state.value.snapshot.lastEnded?.id ?: return@launch
        repo.saveDiary(id, diary)
        _events.emit(SleepEvent.DIARY_SAVED)
    }

    private suspend fun finish(r: FinishResult, ok: SleepEvent) {
        _events.emit(
            when (r) {
                is FinishResult.Finished -> ok
                FinishResult.NotActive -> SleepEvent.NOT_ACTIVE
                else -> SleepEvent.INVALID_TIME
            },
        )
    }

    private fun withActive(block: suspend (Long) -> Unit) = launch {
        val id = state.value.snapshot.active?.id ?: return@launch
        block(id)
    }

    private fun launch(block: suspend () -> Unit) { viewModelScope.launch { block() } }

    private fun buildState(snap: SleepSnapshot, now: Long): SleepUiState {
        val active = snap.active?.takeIf { it.kind == SessionKind.SLEEP }
        val phase = when {
            active == null -> SleepPhase.IDLE
            SessionPolicy.looksForgotten(active, now) -> SleepPhase.FORGOT_PROMPT
            else -> SleepPhase.SLEEPING
        }
        val last = snap.lastEnded
        return SleepUiState(
            snapshot = snap,
            nowUtcMs = now,
            phase = phase,
            elapsedMs = active?.let { (now - it.startUtcMs).coerceAtLeast(0) },
            needsDiary = active == null && last != null && last.endUtcMs != null && snap.lastDiary == null,
            ringMarkLine = sleepRingMarkLine(active),
        )
    }
}
