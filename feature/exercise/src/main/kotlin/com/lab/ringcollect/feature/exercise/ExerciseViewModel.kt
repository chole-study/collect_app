package com.lab.ringcollect.feature.exercise

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.TimeSource
import com.lab.ringcollect.core.session.BackfillResult
import com.lab.ringcollect.core.session.FinishResult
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

enum class ExercisePhase {
    /** 选类型、点开始。 */
    PICK,

    /** 已点开始，3、2、1 准备；这时还没有运动会话。 */
    COUNTDOWN,

    /** 运动中。 */
    RUNNING,

    /** 刚结束，等 RPE。 */
    NEEDS_RPE,
}

data class ExerciseUiState(
    val choices: List<ActivityChoice> = emptyList(),
    val selectedTypeId: Int? = null,
    val phase: ExercisePhase = ExercisePhase.PICK,
    /** 准备倒计时还剩几秒。只在 [ExercisePhase.COUNTDOWN] 有值，3、2 或 1。 */
    val countdownSec: Int? = null,
    val active: CollectionSession? = null,
    val activeType: ActivityType? = null,
    val elapsedMs: Long? = null,
    val lastEnded: CollectionSession? = null,
    val nowUtcMs: Long = 0,
    val ringMarkUnavailable: Boolean = false,
    /** 最近用过、现在仍可选的类型，最多 3 个。空则选择器不显示这一行。 */
    val recentTypeIds: List<Int> = emptyList(),
    /** 距离建议最短时长还差多少毫秒（运动中且不足时）；0 = 已够。界面用来提示"再动一会儿数据更好用"。 */
    val belowRecommendedMinMs: Long = 0,
) {
    val canStart: Boolean get() = phase == ExercisePhase.PICK && selectedTypeId != null
}

enum class ExerciseEvent {
    STARTED, ENDED, ENDED_ESTIMATED, ENDED_UNKNOWN, DISCARDED, BACKFILL_SAVED, RPE_SAVED,
    ALREADY_ACTIVE, NOT_ACTIVE, INVALID_TIME, OVERLAPS, ACTIVITY_NOT_AVAILABLE,
}

@HiltViewModel
class ExerciseViewModel @Inject constructor(
    private val repo: ExerciseRepository,
    private val time: TimeSource,
) : ViewModel() {

    private val clock = MutableStateFlow(time.nowUtcMs())
    private val selected = MutableStateFlow<Int?>(null)
    private val _events = MutableSharedFlow<ExerciseEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<ExerciseEvent> = _events.asSharedFlow()
    /** 被试选择"不填强度"的那次运动；它不再卡在 NEEDS_RPE，可以直接开始下一次。 */
    private val skippedRpeFor = MutableStateFlow<Long?>(null)
    private val countdown = MutableStateFlow<Int?>(null)
    private var pendingBattery: Int? = null

    init {
        viewModelScope.launch { repo.refreshChoices() }
    }

    val state: StateFlow<ExerciseUiState> = combine(
        repo.observe(),
        clock,
        selected,
        skippedRpeFor,
        combine(repo.choicesFlow(), countdown) { choices, left -> choices to left },
    ) { snap, now, sel, skipped, choicesAndCountdown ->
        build(snap, now, sel, skipped, choicesAndCountdown.first, choicesAndCountdown.second)
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ExerciseUiState(choices = repo.choices(), nowUtcMs = clock.value))

    fun refreshClock() { clock.value = time.nowUtcMs() }

    fun select(typeId: Int) {
        if (repo.choices().any { it.type.activityTypeId == typeId && it.type.isSelectable }) selected.value = typeId
    }

    fun addCustom(name: String) = launch {
        val saved = repo.addCustom(name) ?: return@launch
        selected.value = saved.activityTypeId
    }

    fun deleteCustom(typeId: Int) = launch {
        if (repo.deleteCustom(typeId) && selected.value == typeId) selected.value = null
    }

    /** 点「开始」只进入 3 秒准备，不创建会话。界面每秒调用 [tickCountdown]。 */
    fun start(batteryPct: Int? = null) = launch {
        if (selected.value == null || countdown.value != null) return@launch
        if (state.value.phase != ExercisePhase.PICK) return@launch
        pendingBattery = batteryPct
        countdown.value = 3
    }

    /** 准备倒计时减一秒。从 1 再减才真正开始会话。 */
    fun tickCountdown() = launch {
        val left = countdown.value ?: return@launch
        if (left > 1) {
            countdown.value = left - 1
            return@launch
        }
        val id = selected.value
        if (id == null) {
            countdown.value = null
            return@launch
        }
        val result = repo.start(id, pendingBattery)
        countdown.value = null
        _events.emit(
            when (result) {
                is StartResult.Started -> ExerciseEvent.STARTED
                is StartResult.AlreadyActive -> ExerciseEvent.ALREADY_ACTIVE
                StartResult.UnknownActivity, StartResult.ActivityNotEnabled -> ExerciseEvent.ACTIVITY_NOT_AVAILABLE
            },
        )
    }

    /** 准备过程中取消：不创建会话。 */
    fun cancelCountdown() = launch { countdown.value = null }

    fun end() = withActive { repo.end(it).emitFinish(ExerciseEvent.ENDED) }
    fun endAt(endUtcMs: Long) = withActive { repo.endAt(it, endUtcMs).emitFinish(ExerciseEvent.ENDED_ESTIMATED) }
    fun endUnknown() = withActive { repo.endUnknown(it).emitFinish(ExerciseEvent.ENDED_UNKNOWN) }
    fun discard() = withActive { repo.discard(it).emitFinish(ExerciseEvent.DISCARDED) }

    fun backfill(typeId: Int, startUtcMs: Long, endUtcMs: Long) = launch {
        _events.emit(
            when (repo.backfill(typeId, startUtcMs, endUtcMs)) {
                is BackfillResult.Saved -> ExerciseEvent.BACKFILL_SAVED
                is BackfillResult.Overlaps -> ExerciseEvent.OVERLAPS
                BackfillResult.UnknownActivity, BackfillResult.ActivityNotEnabled -> ExerciseEvent.ACTIVITY_NOT_AVAILABLE
                BackfillResult.InvalidTime -> ExerciseEvent.INVALID_TIME
            },
        )
    }

    fun saveRpe(rpe: Int) = launch {
        val id = state.value.lastEnded?.id ?: return@launch
        _events.emit(if (repo.saveRpe(id, rpe)) ExerciseEvent.RPE_SAVED else ExerciseEvent.INVALID_TIME)
    }

    private suspend fun FinishResult.emitFinish(ok: ExerciseEvent) {
        _events.emit(
            when (this) {
                is FinishResult.Finished -> ok
                FinishResult.NotActive -> ExerciseEvent.NOT_ACTIVE
                else -> ExerciseEvent.INVALID_TIME
            },
        )
    }

    private fun withActive(block: suspend (Long) -> Unit) = launch {
        val id = state.value.active?.id ?: return@launch
        block(id)
    }

    private fun launch(block: suspend () -> Unit) { viewModelScope.launch { block() } }

    /** RPE 是可选的：这次不填，直接回到选类型。 */
    fun skipRpe() {
        skippedRpeFor.value = state.value.lastEnded?.id
    }

    private fun build(snap: ExerciseSnapshot, now: Long, sel: Int?, skipped: Long?, choices: List<ActivityChoice>, countdownSec: Int?): ExerciseUiState {
        val active = snap.active
        val last = snap.lastEnded
        val needsRpe = active == null && last != null && last.rpe == null && last.endUtcMs != null && last.id != skipped
        val type = active?.let { session ->
            val id = session.activityTypeId ?: return@let null
            choices.firstOrNull { it.type.activityTypeId == id }?.type
                ?: if (session.catalogVersion == ActivityCatalogV1.VERSION) ActivityCatalogV1.find(id) else ActivityCatalogV2.find(id)
                ?: ActivityCatalogV1.find(id)
        }
        val elapsed = active?.let { (now - it.startUtcMs).coerceAtLeast(0) }
        val selectable = choices.filter { it.type.isSelectable }.map { it.type.activityTypeId }.toSet()
        return ExerciseUiState(
            choices = choices,
            selectedTypeId = sel?.takeIf { id -> choices.any { it.type.activityTypeId == id && it.type.isSelectable } },
            recentTypeIds = ActivityCatalogV2.recentTypeIds(snap.recent, selectable),
            phase = when {
                active != null -> ExercisePhase.RUNNING
                needsRpe -> ExercisePhase.NEEDS_RPE
                countdownSec != null -> ExercisePhase.COUNTDOWN
                else -> ExercisePhase.PICK
            },
            countdownSec = if (active == null && !needsRpe) countdownSec else null,
            active = active,
            activeType = type,
            elapsedMs = elapsed,
            lastEnded = last,
            nowUtcMs = now,
            ringMarkUnavailable = active?.ringMarkStartState.let { it == RingMarkState.NOT_SENT || it == RingMarkState.PENDING } && active != null,
            belowRecommendedMinMs = if (type != null && elapsed != null) {
                (type.minDurationSRecommended * 1000L - elapsed).coerceAtLeast(0)
            } else 0,
        )
    }
}
