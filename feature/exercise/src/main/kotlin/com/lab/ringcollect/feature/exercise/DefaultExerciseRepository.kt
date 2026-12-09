package com.lab.ringcollect.feature.exercise

import com.lab.ringcollect.core.model.LabelSource
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.repo.UserLabel
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityTier
import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.core.model.session.SessionCompletionSync
import com.lab.ringcollect.core.model.session.TimeSource
import com.lab.ringcollect.core.session.BackfillResult
import com.lab.ringcollect.core.session.FinishResult
import com.lab.ringcollect.core.session.SessionCoordinator
import com.lab.ringcollect.core.session.SessionPolicy
import com.lab.ringcollect.core.session.StartResult
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine

@Singleton
class DefaultExerciseRepository @Inject constructor(
    private val coordinator: SessionCoordinator,
    private val sessions: SessionRepository,
    private val labels: LabelRepository,
    private val time: TimeSource,
    private val completionSync: SessionCompletionSync = SessionCompletionSync.None,
) : ExerciseRepository {

    override fun observe(): Flow<ExerciseSnapshot> =
        combine(sessions.observeActive(), sessions.observeRecent(60)) { active, recent ->
            val ex = recent.filter { it.kind == SessionKind.EXERCISE && !it.deleted }
            ExerciseSnapshot(
                active = active?.takeIf { it.kind == SessionKind.EXERCISE },
                lastEnded = ex.firstOrNull { it.status != SessionStatus.ACTIVE && it.status != SessionStatus.DISCARDED },
                recent = ex,
            )
        }

    private val choiceState = MutableStateFlow(staticChoices())

    override fun choices(): List<ActivityChoice> = choiceState.value

    override fun choicesFlow(): StateFlow<List<ActivityChoice>> = choiceState

    override suspend fun refreshChoices() {
        val customs = sessions.activityCatalog().filter {
            it.catalogVersion == ActivityCatalogV2.VERSION &&
                it.activityTypeId >= ActivityCatalogV2.CUSTOM_ID_MIN &&
                it.deprecatedInVersion == null
        }
        choiceState.value = staticChoices(customs)
    }

    override suspend fun addCustom(nameZh: String): ActivityType? {
        val saved = sessions.saveCustomActivity(nameZh) ?: return null
        refreshChoices()
        return saved
    }

    override suspend fun deleteCustom(activityTypeId: Int): Boolean {
        val ok = sessions.retireCustomActivity(activityTypeId)
        if (ok) refreshChoices()
        return ok
    }

    private fun staticChoices(customs: List<ActivityType> = emptyList()): List<ActivityChoice> =
        (ActivityCatalogV2.pickerBuiltIns() + customs.filter { it.tier == ActivityTier.CUSTOM && it.isSelectable })
            .map { ActivityChoice(it, recommended = it.tier == ActivityTier.CORE) }

    override suspend fun start(activityTypeId: Int, batteryPct: Int?): StartResult =
        startAndStream(coordinator.startExercise(activityTypeId, batteryPct))

    override suspend fun end(sessionId: Long): FinishResult = finishAndSync(coordinator.endSession(sessionId))

    override suspend fun endAt(sessionId: Long, endUtcMs: Long): FinishResult = finishAndSync(coordinator.endSession(sessionId, endUtcMs))

    private fun startAndStream(result: StartResult): StartResult {
        if (result is StartResult.Started) {
            try { completionSync.onSessionStarted(result.session.enrollmentId) } catch (_: Exception) { }
        }
        return result
    }

    // endSession has persisted and released its mutex before requesting background IO.
    private fun finishAndSync(result: FinishResult, syncHistory: Boolean = true): FinishResult {
        if (result is FinishResult.Finished) {
            // A scheduler failure must never turn a committed finish into a failed button action.
            try { completionSync.onSessionEnded(result.session.enrollmentId, syncHistory) } catch (_: Exception) { }
        }
        return result
    }

    override suspend fun endUnknown(sessionId: Long): FinishResult = finishAndSync(coordinator.endUnknown(sessionId))

    override suspend fun discard(sessionId: Long): FinishResult = finishAndSync(coordinator.discard(sessionId), syncHistory = false)

    override suspend fun backfill(activityTypeId: Int, startUtcMs: Long, endUtcMs: Long): BackfillResult =
        coordinator.backfillExercise(activityTypeId, startUtcMs, endUtcMs)

    override suspend fun saveRpe(sessionId: Long, rpe: Int): Boolean {
        if (rpe !in RpeScale.RANGE) return false
        val s = sessions.get(sessionId)?.takeIf { it.kind == SessionKind.EXERCISE } ?: return false
        if (s.isActive) return false
        val now = time.nowUtcMs()
        // 会话上存一份（导出 session.json 直接读），标签表存一份（统一的标签导出与审计）
        sessions.update(s.copy(rpe = rpe, rpeScale = RpeScale.CR10, updatedUtcMs = now))
        val json = """{"scale":"${RpeScale.CR10}","rpe":$rpe}"""
        val prev = labels.forSession(sessionId).first().firstOrNull { it.type == LabelType.EXERCISE_RPE }
        val tz = s.endTzOffsetMin ?: s.startTzOffsetMin
        labels.upsert(
            (prev ?: UserLabel(
                type = LabelType.EXERCISE_RPE,
                enrollmentId = s.enrollmentId,
                startUtcMs = s.endUtcMs ?: now,
                localDate = SessionPolicy.localDate(s.endUtcMs ?: s.startUtcMs, tz),
                valueJson = json, createdUtcMs = now, updatedUtcMs = now,
                sessionId = sessionId,
                source = if (s.sourceStart == SessionSource.BACKFILL) LabelSource.BACKFILL else LabelSource.USER,
                tzOffsetMin = tz,
            )).copy(valueJson = json, updatedUtcMs = now),
        )
        return true
    }
}
