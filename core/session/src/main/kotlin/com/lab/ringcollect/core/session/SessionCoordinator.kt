package com.lab.ringcollect.core.session

import com.lab.ringcollect.core.model.repo.InsertSessionResult
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.MarkBackfillRequest
import com.lab.ringcollect.core.model.session.MarkEndRequest
import com.lab.ringcollect.core.model.session.MarkResult
import com.lab.ringcollect.core.model.session.MarkStartRequest
import com.lab.ringcollect.core.model.session.NewSession
import com.lab.ringcollect.core.model.session.RingMarkKind
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingProfile
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import com.lab.ringcollect.core.model.session.RingSessionMarker
import com.lab.ringcollect.core.model.session.SessionEndReason
import com.lab.ringcollect.core.model.session.SessionFlags
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.core.model.session.TimeSource
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface StartResult {
    data class Started(val session: CollectionSession) : StartResult
    data class AlreadyActive(val active: CollectionSession) : StartResult
    data object UnknownActivity : StartResult
    data object ActivityNotEnabled : StartResult
}

sealed interface FinishResult {
    data class Finished(val session: CollectionSession) : FinishResult
    data object NotActive : FinishResult

    /** 结束时间早于开始或在未来。 */
    data object InvalidTime : FinishResult
}

sealed interface BackfillResult {
    data class Saved(val session: CollectionSession) : BackfillResult
    data class Overlaps(val other: CollectionSession) : BackfillResult
    data object InvalidTime : BackfillResult
    data object UnknownActivity : BackfillResult
    data object ActivityNotEnabled : BackfillResult
}

/**
 * 睡眠 / 运动会话的编排层（D13）。
 *
 * 职责：
 * 1. **先落库、再发戒指**：任何开始/结束都先写会话表，再调用 [RingSessionMarker]；戒指没连上不影响会话本身，
 *    标记状态记 PENDING，由 [tick] 在连接可用时补发。
 * 2. **固件未就绪**：[RingSessionMarker.supported] 为 false 时只记 App 侧时间，打 `ring_mark_unsupported`。
 * 3. **超时**：睡眠 14 小时（运动按类型目录）到点自动结束，不依赖用户操作；戒指自己也会超时，之后同步历史确认。
 * 4. **补录**：忘记点结束、整晚/整次运动事后补，`source=BACKFILL`，并向戒指补写历史标记。
 * 5. **同步后确认**：[onRingMarksSynced] 把标记状态推到 CONFIRMED，并为 App 没有记录的孤立标记重建 `RING_MARK` 会话。
 *
 * 公开方法串行执行（内部一把互斥锁），ViewModel 与后台调度可并发调用。
 */
@Singleton
class SessionCoordinator @Inject constructor(
    private val sessions: SessionRepository,
    private val marker: RingSessionMarker,
    private val time: TimeSource,
) {
    private val lock = Mutex()

    // ───────────────────────── 开始 ─────────────────────────

    suspend fun startSleep(batteryPct: Int? = null): StartResult = lock.withLock {
        start(
            NewSession(
                enrollmentId = sessions.currentEnrollmentId(),
                kind = SessionKind.SLEEP,
                startUtcMs = time.nowUtcMs(),
                startTzOffsetMin = time.offsetMinutesAt(time.nowUtcMs()),
                ringProfile = RingProfile.NIGHT_V1,
                maxDurationMin = SessionPolicy.SLEEP_MAX_MIN,
                batteryStartPct = batteryPct,
            ),
        )
    }

    suspend fun startExercise(activityTypeId: Int, batteryPct: Int? = null): StartResult = lock.withLock {
        val type = resolveSelectable(activityTypeId) ?: return@withLock when {
            ActivityCatalogV2.find(activityTypeId) != null || ActivityCatalogV1.find(activityTypeId) != null -> StartResult.ActivityNotEnabled
            sessions.activityCatalog().any { it.activityTypeId == activityTypeId } -> StartResult.ActivityNotEnabled
            else -> StartResult.UnknownActivity
        }
        val now = time.nowUtcMs()
        start(
            NewSession(
                enrollmentId = sessions.currentEnrollmentId(),
                kind = SessionKind.EXERCISE,
                activityTypeId = type.activityTypeId,
                catalogVersion = type.catalogVersion,
                startUtcMs = now,
                startTzOffsetMin = time.offsetMinutesAt(now),
                ringProfile = type.ringProfile,
                maxDurationMin = SessionPolicy.maxDurationMin(SessionKind.EXERCISE, type),
                batteryStartPct = batteryPct,
            ),
        )
    }

    private suspend fun resolveSelectable(activityTypeId: Int): ActivityType? {
        val builtIn = ActivityCatalogV2.find(activityTypeId)
        if (builtIn != null) return builtIn.takeIf { it.isSelectable }
        val stored = sessions.activityCatalog().firstOrNull {
            it.catalogVersion == ActivityCatalogV2.VERSION && it.activityTypeId == activityTypeId
        }
        return stored?.takeIf { it.isSelectable }
    }

    private suspend fun typeOf(session: CollectionSession): ActivityType? {
        val id = session.activityTypeId ?: return null
        return when (session.catalogVersion) {
            ActivityCatalogV1.VERSION -> ActivityCatalogV1.find(id)
            else -> ActivityCatalogV2.find(id) ?: sessions.activityCatalog().firstOrNull {
                it.catalogVersion == ActivityCatalogV2.VERSION && it.activityTypeId == id
            }
        }
    }

    private suspend fun start(new: NewSession): StartResult =
        when (val r = sessions.insertActive(new)) {
            is InsertSessionResult.ActiveExists -> StartResult.AlreadyActive(r.active)
            is InsertSessionResult.Overlaps -> StartResult.AlreadyActive(r.other)
            is InsertSessionResult.Inserted -> StartResult.Started(sendStartMark(r.session, retro = false))
        }

    // ───────────────────────── 结束 ─────────────────────────

    /**
     * 被试点"起床 / 结束"。[atUtcMs] 为空表示"现在"；不为空表示被试事后指定了结束时间（忘记点结束），
     * 此时状态为 [SessionStatus.ENDED_ASSUMED]，来源 [SessionSource.BACKFILL]。
     */
    suspend fun endSession(sessionId: Long, atUtcMs: Long? = null): FinishResult = lock.withLock {
        val s = sessions.get(sessionId)?.takeIf { it.isActive } ?: return@withLock FinishResult.NotActive
        val now = time.nowUtcMs()
        val end = atUtcMs ?: now
        if (end <= s.startUtcMs || end > now + SessionPolicy.FUTURE_TOLERANCE_MS) return@withLock FinishResult.InvalidTime
        val backfilled = atUtcMs != null && now - atUtcMs > SessionPolicy.FUTURE_TOLERANCE_MS
        val ended = finalize(
            s = s,
            endUtcMs = end,
            status = if (backfilled) SessionStatus.ENDED_ASSUMED else SessionStatus.ENDED,
            reason = if (backfilled) SessionEndReason.BACKFILL else SessionEndReason.USER,
            source = if (backfilled) SessionSource.BACKFILL else SessionSource.USER,
        )
        FinishResult.Finished(sendEndMark(ended, userEndAt = end, appCleanup = false, retro = backfilled))
    }

    /** 被试"不记得什么时候醒的 / 练完的"：状态 ENDED_ASSUMED，结束时间留空，标 `end_estimated`。 */
    suspend fun endUnknown(sessionId: Long): FinishResult = lock.withLock {
        val s = sessions.get(sessionId)?.takeIf { it.isActive } ?: return@withLock FinishResult.NotActive
        val now = time.nowUtcMs()
        val ended = s.copy(
            status = SessionStatus.ENDED_ASSUMED,
            endReason = SessionEndReason.BACKFILL,
            sourceEnd = SessionSource.BACKFILL,
            endTzOffsetMin = time.offsetMinutesAt(now),
            flags = s.flags + SessionFlags.END_ESTIMATED,
            updatedUtcMs = now,
        )
        sessions.update(ended)
        // 结束时间未知：不向戒指补写终点标记；戒指自己到点会写 TIMEOUT 终点，同步后再确认。
        FinishResult.Finished(ended)
    }

    /** 丢弃：数据保留（导出时标记 DISCARDED），戒指侧发结束让它退出采集模式。 */
    suspend fun discard(sessionId: Long): FinishResult = lock.withLock {
        val s = sessions.get(sessionId) ?: return@withLock FinishResult.NotActive
        if (s.status == SessionStatus.DISCARDED) return@withLock FinishResult.NotActive
        val now = time.nowUtcMs()
        val wasActive = s.isActive
        val d = s.copy(
            status = SessionStatus.DISCARDED,
            endUtcMs = s.endUtcMs ?: now,
            endTzOffsetMin = s.endTzOffsetMin ?: time.offsetMinutesAt(now),
            endReason = s.endReason ?: SessionEndReason.USER,
            sourceEnd = s.sourceEnd ?: SessionSource.USER,
            updatedUtcMs = now,
        )
        sessions.update(d)
        FinishResult.Finished(if (wasActive) sendEndMark(d, userEndAt = now, appCleanup = true, retro = false) else d)
    }

    private suspend fun finalize(
        s: CollectionSession,
        endUtcMs: Long,
        status: SessionStatus,
        reason: SessionEndReason,
        source: SessionSource,
    ): CollectionSession {
        val tz = time.offsetMinutesAt(endUtcMs)
        var flags = s.flags
        val type = typeOf(s)
        if (type != null && (endUtcMs - s.startUtcMs) / 1000 < type.minDurationSRecommended) flags = flags + SessionFlags.SHORT_DURATION
        if (tz != s.startTzOffsetMin) flags = flags + SessionFlags.TZ_CHANGED
        val ended = s.copy(
            endUtcMs = endUtcMs,
            endTzOffsetMin = tz,
            status = status,
            endReason = reason,
            sourceEnd = source,
            nightLocalDate = if (s.kind == SessionKind.SLEEP) SessionPolicy.nightLocalDate(endUtcMs, tz) else null,
            flags = flags,
            updatedUtcMs = time.nowUtcMs(),
        )
        sessions.update(ended)
        return ended
    }

    // ───────────────────────── 补录 ─────────────────────────

    /** 补录整晚睡眠（就寝、起床时间都由被试手填）。 */
    suspend fun backfillSleep(bedUtcMs: Long, wakeUtcMs: Long): BackfillResult = lock.withLock {
        backfill(SessionKind.SLEEP, null, bedUtcMs, wakeUtcMs, SessionPolicy.BACKFILL_MAX_SLEEP_MIN)
    }

    suspend fun backfillExercise(activityTypeId: Int, startUtcMs: Long, endUtcMs: Long): BackfillResult = lock.withLock {
        val type = resolveSelectable(activityTypeId) ?: return@withLock when {
            ActivityCatalogV2.find(activityTypeId) != null || ActivityCatalogV1.find(activityTypeId) != null -> BackfillResult.ActivityNotEnabled
            sessions.activityCatalog().any { it.activityTypeId == activityTypeId } -> BackfillResult.ActivityNotEnabled
            else -> BackfillResult.UnknownActivity
        }
        backfill(SessionKind.EXERCISE, type, startUtcMs, endUtcMs, SessionPolicy.BACKFILL_MAX_EXERCISE_MIN)
    }

    private suspend fun backfill(
        kind: SessionKind,
        type: ActivityType?,
        startMs: Long,
        endMs: Long,
        maxMin: Int,
    ): BackfillResult {
        val now = time.nowUtcMs()
        if (endMs <= startMs || endMs > now + SessionPolicy.FUTURE_TOLERANCE_MS || (endMs - startMs) > maxMin * 60_000L) {
            return BackfillResult.InvalidTime
        }
        val startTz = time.offsetMinutesAt(startMs)
        val endTz = time.offsetMinutesAt(endMs)
        var flags = emptySet<String>()
        if (startTz != endTz) flags = flags + SessionFlags.TZ_CHANGED
        val draft = CollectionSession(
            enrollmentId = sessions.currentEnrollmentId(),
            sessionUuid = UUID.randomUUID().toString(),
            ringSessionId = 0, // 由仓库分配
            kind = kind,
            activityTypeId = type?.activityTypeId,
            catalogVersion = type?.catalogVersion,
            startUtcMs = startMs,
            endUtcMs = endMs,
            startTzOffsetMin = startTz,
            endTzOffsetMin = endTz,
            nightLocalDate = if (kind == SessionKind.SLEEP) SessionPolicy.nightLocalDate(endMs, endTz) else null,
            sourceStart = SessionSource.BACKFILL,
            sourceEnd = SessionSource.BACKFILL,
            status = SessionStatus.ENDED,
            endReason = SessionEndReason.BACKFILL,
            ringProfile = type?.ringProfile ?: RingProfile.NIGHT_V1,
            maxDurationMin = SessionPolicy.maxDurationMin(kind, type),
            flags = flags,
            createdUtcMs = now,
            updatedUtcMs = now,
        )
        return when (val r = sessions.insertFinished(draft)) {
            is InsertSessionResult.Overlaps -> BackfillResult.Overlaps(r.other)
            is InsertSessionResult.ActiveExists -> BackfillResult.Overlaps(r.active)
            is InsertSessionResult.Inserted -> {
                var s = r.session
                s = sendBackfillMark(s, RingMarkKind.BACKFILL_START)
                s = sendBackfillMark(s, RingMarkKind.BACKFILL_END)
                BackfillResult.Saved(s)
            }
        }
    }

    // ───────────────────────── 戒指标记 ─────────────────────────

    private suspend fun sendStartMark(s: CollectionSession, retro: Boolean): CollectionSession {
        require(sessions.currentEnrollmentId() == s.enrollmentId && s.enrollmentId > 0)
        if (!marker.supported) return persist(s.withUnsupported())
        val pending = persist(s.copy(ringMarkStartState = RingMarkState.PENDING))
        val r = marker.start(
            MarkStartRequest(
                ringSessionId = s.ringSessionId,
                kind = s.kind,
                profile = s.ringProfile,
                activityTypeId = s.activityTypeId,
                catalogVersion = s.catalogVersion,
                maxDurationMin = s.maxDurationMin,
                userStartTsS = s.startUtcMs / 1000,
                retro = retro,
            ),
        )
        return persist(applyStart(pending, r, retro))
    }

    private suspend fun sendEndMark(s: CollectionSession, userEndAt: Long, appCleanup: Boolean, retro: Boolean): CollectionSession {
        require(sessions.currentEnrollmentId() == s.enrollmentId && s.enrollmentId > 0)
        if (!marker.supported) return persist(s.withUnsupported())
        // 起点从没发出去（还在 PENDING）：先补起点，再发终点；两者都靠 [tick] 在连上后补齐。
        if (s.ringMarkStartState == RingMarkState.PENDING) return persist(s.copy(ringMarkEndState = RingMarkState.PENDING))
        val pending = persist(s.copy(ringMarkEndState = RingMarkState.PENDING))
        val r = marker.end(
            MarkEndRequest(
                ringSessionId = s.ringSessionId,
                userEndTsS = userEndAt / 1000,
                reason = if (appCleanup) 1 else 0,
                retro = retro,
            ),
        )
        return persist(applyEnd(pending, r))
    }

    private suspend fun sendBackfillMark(s: CollectionSession, kind: RingMarkKind): CollectionSession {
        require(sessions.currentEnrollmentId() == s.enrollmentId && s.enrollmentId > 0)
        if (!marker.supported) return persist(s.withUnsupported())
        val isStart = kind == RingMarkKind.BACKFILL_START || kind == RingMarkKind.START
        val pending = persist(if (isStart) s.copy(
            ringMarkStartState = RingMarkState.PENDING,
            ringMarkEndState = if (s.endUtcMs != null && s.ringMarkEndState == RingMarkState.NOT_SENT) RingMarkState.PENDING else s.ringMarkEndState,
        ) else s.copy(ringMarkEndState = RingMarkState.PENDING))
        val r = marker.backfill(
            MarkBackfillRequest(
                ringSessionId = s.ringSessionId,
                markKind = kind,
                kind = s.kind,
                activityTypeId = s.activityTypeId,
                userTsS = (if (isStart) s.startUtcMs else s.endUtcMs ?: s.startUtcMs) / 1000,
            ),
        )
        return persist(
            if (isStart) {
                val started = applyStart(pending, r, retro = false)
                // 起点是靠补标记写进戒指历史的：戒指当时并没有进入采集模式，终点也只能补标记，不能再发实时结束命令。
                if (r is MarkResult.Acked) started.withFlag(SessionFlags.RING_MARK_BACKFILLED) else started
            } else {
                applyEnd(pending, r)
            },
        )
    }

    private fun CollectionSession.withUnsupported(): CollectionSession =
        copy(
            ringMarkStartState = RingMarkState.NOT_SENT,
            ringMarkEndState = RingMarkState.NOT_SENT,
            flags = flags + SessionFlags.RING_MARK_UNSUPPORTED,
        )

    private fun applyStart(s: CollectionSession, r: MarkResult, retro: Boolean): CollectionSession = when (r) {
        is MarkResult.Acked -> s.copy(
            ringMarkStartState = RingMarkState.ACKED,
            ringMarkStartRingTsS = r.ringTsS,
            ringMarkStartSeq = r.markSeq ?: s.ringMarkStartSeq,
            batteryStartPct = s.batteryStartPct ?: r.batteryPct,
            maxDurationMin = r.effectiveMaxMin ?: s.maxDurationMin,
            flags = if (retro) s.flags + SessionFlags.RING_MODE_LATE_START else s.flags,
        )
        MarkResult.NotConnected -> s.copy(ringMarkStartState = RingMarkState.PENDING)
        MarkResult.Unsupported -> s.withUnsupported()
        is MarkResult.Rejected -> {
            val n = s.markRetryCount + 1
            if (r.code == 4 || n >= SessionPolicy.MARK_MAX_RETRY) {
                s.copy(
                    ringMarkStartState = RingMarkState.FAILED,
                    markRetryCount = n,
                    flags = s.flags + SessionFlags.RING_MODE_MISSING +
                        (if (r.code == 2) setOf(SessionFlags.BATTERY_LOW_START) else emptySet()),
                )
            } else {
                s.copy(ringMarkStartState = RingMarkState.PENDING, markRetryCount = n)
            }
        }
    }

    private fun applyEnd(s: CollectionSession, r: MarkResult): CollectionSession = when (r) {
        is MarkResult.Acked -> s.copy(
            ringMarkEndState = RingMarkState.ACKED,
            ringMarkEndRingTsS = r.ringTsS,
            ringMarkEndSeq = r.markSeq ?: s.ringMarkEndSeq,
            batteryEndPct = s.batteryEndPct ?: r.batteryPct,
        )
        MarkResult.NotConnected -> s.copy(ringMarkEndState = RingMarkState.PENDING)
        MarkResult.Unsupported -> s.withUnsupported()
        is MarkResult.Rejected -> {
            val n = s.markRetryCount + 1
            if (r.code == 4 || n >= SessionPolicy.MARK_MAX_RETRY) {
                s.copy(ringMarkEndState = RingMarkState.FAILED, markRetryCount = n)
            } else {
                s.copy(ringMarkEndState = RingMarkState.PENDING, markRetryCount = n)
            }
        }
    }

    private suspend fun persist(s: CollectionSession): CollectionSession {
        val updated = s.copy(updatedUtcMs = time.nowUtcMs())
        sessions.update(updated)
        return updated
    }

    // ───────────────────────── 周期任务 / 恢复 ─────────────────────────

    /**
     * 周期调用（App 启动、回到前台、戒指连上、每分钟的计时器）：
     * 1. 到点的进行中会话自动结束；
     * 2. 仍是 PENDING 的戒指标记补发。
     * 返回本次处理的会话数。
     */
    suspend fun tick(): Int = lock.withLock {
        var touched = 0
        val now = time.nowUtcMs()
        sessions.active()?.let { a ->
            if (SessionPolicy.isTimedOut(a, now)) {
                val end = SessionPolicy.timeoutAtUtcMs(a)
                // 戒指到点会自己结束并写 TIMEOUT 终点，这里不再发结束命令；同步后由 onRingMarksSynced 确认。
                finalize(a, end, SessionStatus.ENDED_TIMEOUT, SessionEndReason.TIMEOUT_APP, SessionSource.APP)
                touched++
            }
        }
        if (marker.supported) {
            for (s in sessions.pendingMarkSessions()) {
                retryMarks(s)
                touched++
            }
        }
        touched
    }

    private suspend fun retryMarks(original: CollectionSession) {
        require(sessions.currentEnrollmentId() == original.enrollmentId && original.enrollmentId > 0)
        var s = original
        if (s.ringMarkStartState == RingMarkState.PENDING) {
            s = if (s.isActive) {
                sendStartMark(s, retro = true)
            } else {
                sendBackfillMark(s, RingMarkKind.BACKFILL_START)
            }
        }
        if (s.ringMarkEndState == RingMarkState.PENDING && s.endUtcMs != null && s.ringMarkStartState != RingMarkState.PENDING) {
            val started = s.ringMarkStartState == RingMarkState.ACKED || s.ringMarkStartState == RingMarkState.CONFIRMED
            s = if (started && s.sourceStart != SessionSource.BACKFILL && SessionFlags.RING_MARK_BACKFILLED !in s.flags) {
                require(sessions.currentEnrollmentId() == s.enrollmentId)
                val r = marker.end(
                    MarkEndRequest(
                        ringSessionId = s.ringSessionId,
                        userEndTsS = s.endUtcMs!! / 1000,
                        reason = if (s.status == SessionStatus.DISCARDED) 1 else 0,
                        retro = true,
                    ),
                )
                persist(applyEnd(s, r))
            } else {
                sendBackfillMark(s, RingMarkKind.BACKFILL_END)
            }
        }
    }

    /** 启动时恢复：与 [tick] 相同；被杀的 App 重启后会话仍在库里，这里只负责超时与补发。 */
    suspend fun recover(): Int = tick()

    // ───────────────────────── 同步后确认 ─────────────────────────

    /**
     * 历史同步解出新的 0x61 标记后调用（[SessionRepository.upsertRingMarks] 已由调用方写入则幂等）：
     * - 与本地会话匹配（`ringSessionId`）：对应一侧标记状态置 CONFIRMED，记录戒指时间与序号；
     * - 找不到本地会话（换手机/重装/App 数据丢失）：用戒指标记重建一条 `RING_MARK` 来源的已结束会话。
     */
    suspend fun onRingMarksSynced(marks: List<RingSessionMarkRecord>): Int = lock.withLock {
        confirmSyncedMarks(marks)
    }

    /** Lock order is Coordinator -> database, same as UI start/end. The caller supplies its
     * atomic persistence transaction and invokes confirm inside that transaction before ACK. */
    suspend fun <T> persistWithSyncedMarks(
        marks: List<RingSessionMarkRecord>,
        transaction: suspend (confirm: suspend () -> Int) -> T,
    ): T = lock.withLock {
        transaction { confirmSyncedMarks(marks) }
    }

    private suspend fun confirmSyncedMarks(marks: List<RingSessionMarkRecord>): Int {
        if (marks.isEmpty()) return 0
        val owner = sessions.currentEnrollmentId()
        require(owner > 0 && marks.all { it.enrollmentId == owner }) { "Ring mark owner conflict" }
        sessions.upsertRingMarks(marks)
        var changed = 0
        val now = time.nowUtcMs()
        for ((ringSessionId, group) in marks.groupBy { it.ringSessionId }) {
            val start = group.firstOrNull { it.markKind == RingMarkKind.START || it.markKind == RingMarkKind.BACKFILL_START }
            val end = group.firstOrNull { it.markKind == RingMarkKind.END || it.markKind == RingMarkKind.BACKFILL_END }
            val local = sessions.byRingSessionId(ringSessionId)
            if (local == null) {
                if (rebuildOrphan(start, end, now)) changed++
                continue
            }
            var s = local
            if (start != null && s.ringMarkStartState != RingMarkState.CONFIRMED) {
                s = s.copy(
                    ringMarkStartState = RingMarkState.CONFIRMED,
                    ringMarkStartRingTsS = start.ringTsS,
                    ringMarkStartSeq = start.recordSeq,
                )
            }
            if (end != null && s.ringMarkEndState != RingMarkState.CONFIRMED) {
                s = s.copy(
                    ringMarkEndState = RingMarkState.CONFIRMED,
                    ringMarkEndRingTsS = end.ringTsS,
                    ringMarkEndSeq = end.recordSeq,
                )
                // App 超时结束、戒指同样超时：把原因与来源改成戒指标记。
                if (s.endReason == SessionEndReason.TIMEOUT_APP && end.endReason == RING_END_TIMEOUT) {
                    s = s.copy(endReason = SessionEndReason.TIMEOUT_RING, sourceEnd = SessionSource.RING_MARK)
                }
            }
            if (s != local) {
                persist(s)
                changed++
            }
        }
        return changed
    }

    private suspend fun rebuildOrphan(start: RingSessionMarkRecord?, end: RingSessionMarkRecord?, now: Long): Boolean {
        if (start == null) return false
        if (start.enrollmentId <= 0 || start.enrollmentId != sessions.currentEnrollmentId() || (end != null && (end.enrollmentId != start.enrollmentId || end.deviceId != start.deviceId))) return false
        val startMs = (start.userTsS ?: start.ringTsS).takeIf { it > 0 }?.times(1000) ?: return false
        val type = start.activityTypeId?.let { id ->
            ActivityCatalogV1.find(id)
        }
        val maxMin = SessionPolicy.maxDurationMin(start.sessionKind, type)
        val endMs: Long
        val reason: SessionEndReason
        if (end != null) {
            endMs = (end.userTsS ?: end.ringTsS) * 1000
            reason = when (end.endReason) {
                RING_END_TIMEOUT -> SessionEndReason.TIMEOUT_RING
                RING_END_LOW_BATTERY -> SessionEndReason.LOW_BATTERY
                RING_END_CHARGING -> SessionEndReason.CHARGING
                else -> SessionEndReason.USER
            }
        } else if (now >= startMs + maxMin * 60_000L) {
            endMs = startMs + maxMin * 60_000L
            reason = SessionEndReason.TIMEOUT_RING
        } else {
            return false // 仍在进行：等下次同步，不凭空建 ACTIVE 会话
        }
        if (endMs <= startMs) return false
        val startTz = time.offsetMinutesAt(startMs)
        val endTz = time.offsetMinutesAt(endMs)
        val draft = CollectionSession(
            sessionUuid = UUID.randomUUID().toString(),
            ringSessionId = start.ringSessionId,
            enrollmentId = start.enrollmentId,
            kind = start.sessionKind,
            activityTypeId = start.activityTypeId,
            // Ring marks carry no catalog version, even when an id exists locally.
            catalogVersion = null,
            startUtcMs = startMs,
            endUtcMs = endMs,
            startTzOffsetMin = startTz,
            endTzOffsetMin = endTz,
            nightLocalDate = if (start.sessionKind == SessionKind.SLEEP) SessionPolicy.nightLocalDate(endMs, endTz) else null,
            sourceStart = SessionSource.RING_MARK,
            sourceEnd = SessionSource.RING_MARK,
            status = if (reason == SessionEndReason.USER) SessionStatus.ENDED else SessionStatus.ENDED_TIMEOUT,
            endReason = reason,
            ringProfile = if (start.sessionKind == SessionKind.SLEEP) RingProfile.NIGHT_V1 else (type?.ringProfile ?: RingProfile.EXERCISE_V1),
            ringMarkStartState = RingMarkState.CONFIRMED,
            ringMarkEndState = if (end != null) RingMarkState.CONFIRMED else RingMarkState.NOT_SENT,
            ringMarkStartRingTsS = start.ringTsS,
            ringMarkEndRingTsS = end?.ringTsS,
            ringMarkStartSeq = start.recordSeq,
            ringMarkEndSeq = end?.recordSeq,
            maxDurationMin = maxMin,
            flags = if (startTz != endTz) setOf(SessionFlags.TZ_CHANGED) else emptySet(),
            createdUtcMs = now,
            updatedUtcMs = now,
        )
        return sessions.insertFinished(draft) is InsertSessionResult.Inserted
    }

    private companion object {
        // 戒指 end_reason：0=用户 1=超时 2=低电 3=充电 4=App 清理
        const val RING_END_TIMEOUT = 1
        const val RING_END_LOW_BATTERY = 2
        const val RING_END_CHARGING = 3
    }
}
