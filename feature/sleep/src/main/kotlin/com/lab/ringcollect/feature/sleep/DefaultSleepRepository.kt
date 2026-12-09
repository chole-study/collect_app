package com.lab.ringcollect.feature.sleep

import com.lab.ringcollect.core.model.LabelSource
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.repo.UserLabel
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.SessionKind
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@Singleton
class DefaultSleepRepository @Inject constructor(
    private val coordinator: SessionCoordinator,
    private val sessions: SessionRepository,
    private val labels: LabelRepository,
    private val time: TimeSource,
    private val completionSync: SessionCompletionSync = SessionCompletionSync.None,
) : SleepRepository {

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun observe(): Flow<SleepSnapshot> =
        combine(sessions.observeActive(), sessions.observeRecent(60)) { active, recent ->
            active?.takeIf { it.kind == SessionKind.SLEEP } to recent.filter { it.kind == SessionKind.SLEEP && !it.deleted }
        }.flatMapLatest { (active, recent) ->
            val lastEnded = recent.firstOrNull { it.status != SessionStatus.ACTIVE && it.status != SessionStatus.DISCARDED }
            if (lastEnded == null) {
                flowOf(SleepSnapshot(active = active, recent = recent))
            } else {
                labels.forSession(lastEnded.id).map { ls ->
                    SleepSnapshot(
                        active = active,
                        lastEnded = lastEnded,
                        lastDiary = decodeDiary(ls),
                        recent = recent,
                    )
                }
            }
        }

    override suspend fun startSleep(batteryPct: Int?): StartResult = startAndStream(coordinator.startSleep(batteryPct))

    override suspend fun wake(sessionId: Long): FinishResult = finishAndSync(coordinator.endSession(sessionId))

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

    override suspend fun backfill(bedUtcMs: Long, wakeUtcMs: Long): BackfillResult = coordinator.backfillSleep(bedUtcMs, wakeUtcMs)

    override suspend fun saveDiary(sessionId: Long, diary: SleepDiary) {
        val session = sessions.get(sessionId) ?: return
        val now = time.nowUtcMs()
        val existing = existingLabels(sessionId)
        val tz = session.endTzOffsetMin ?: session.startTzOffsetMin
        val date = session.nightLocalDate ?: SessionPolicy.localDate(session.endUtcMs ?: session.startUtcMs, tz)
        val source = if (session.sourceStart == com.lab.ringcollect.core.model.session.SessionSource.BACKFILL) LabelSource.BACKFILL else LabelSource.USER

        val diaryJson = buildJsonObject {
            diary.quality?.let { put("quality", it) }
            diary.awakenings?.let { put("awakenings", it) }
            diary.note?.takeIf { it.isNotBlank() }?.let { put("note", it) }
        }.toString()
        val prev = existing.firstOrNull { it.type == LabelType.SLEEP_DIARY }
        labels.upsert(
            (prev ?: UserLabel(
                type = LabelType.SLEEP_DIARY, startUtcMs = session.endUtcMs ?: now, localDate = date,
                enrollmentId = session.enrollmentId,
                valueJson = diaryJson, createdUtcMs = now, updatedUtcMs = now,
                sessionId = sessionId, source = source, tzOffsetMin = tz,
            )).copy(valueJson = diaryJson, updatedUtcMs = now),
        )

        val dist = existing.firstOrNull { it.type == LabelType.DISTURBANCE }
        if (diary.disturbances.isEmpty()) {
            dist?.let { labels.softDelete(it.id) }
        } else {
            val json = buildJsonObject { put("items", JsonArray(diary.disturbances.sorted().map { JsonPrimitive(it) })) }.toString()
            labels.upsert(
                (dist ?: UserLabel(
                    type = LabelType.DISTURBANCE, startUtcMs = session.endUtcMs ?: now, localDate = date,
                    enrollmentId = session.enrollmentId,
                    valueJson = json, createdUtcMs = now, updatedUtcMs = now,
                    sessionId = sessionId, source = source, tzOffsetMin = tz,
                )).copy(valueJson = json, updatedUtcMs = now),
            )
        }
    }

    private suspend fun existingLabels(sessionId: Long): List<UserLabel> =
        labels.forSession(sessionId).first()

    internal companion object {
        fun decodeDiary(ls: List<UserLabel>): SleepDiary? {
            val d = ls.firstOrNull { it.type == LabelType.SLEEP_DIARY && !it.deleted } ?: return null
            val o = runCatching { Json.parseToJsonElement(d.valueJson).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
            val items = ls.firstOrNull { it.type == LabelType.DISTURBANCE && !it.deleted }
                ?.let { runCatching { Json.parseToJsonElement(it.valueJson).jsonObject["items"]?.jsonArray }.getOrNull() }
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
            return SleepDiary(
                quality = o["quality"]?.jsonPrimitive?.intOrNull,
                awakenings = o["awakenings"]?.jsonPrimitive?.intOrNull,
                disturbances = items,
                note = o["note"]?.jsonPrimitive?.contentOrNull,
            )
        }
    }
}
