package com.lab.ringcollect.core.session

import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.RingMarkKind
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import com.lab.ringcollect.core.model.session.SessionEndReason
import com.lab.ringcollect.core.model.session.SessionFlags
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.core.model.session.TimeSource
import com.lab.ringcollect.testing.replay.FakeRingSessionMarker
import com.lab.ringcollect.testing.replay.InMemorySessionRepository
import java.time.ZoneId
import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertIs
import com.lab.ringcollect.testing.replay.assertNotNull
import com.lab.ringcollect.testing.replay.assertNull
import com.lab.ringcollect.testing.replay.assertTrue
import org.junit.jupiter.api.Test
import kotlinx.coroutines.test.runTest

private class TestTime(var now: Long, private val zone: ZoneId = ZoneId.of("Asia/Shanghai")) : TimeSource {
    override fun nowUtcMs() = now
    override fun zone(): ZoneId = zone
}

private const val H = 3_600_000L
private const val MIN = 60_000L

class SessionCoordinatorTest {
    // 2026-11-10 15:00 UTC = 23:00 Asia/Shanghai
    private val t0 = 1_794_322_800_000L

    private class Env(t0: Long) {
        val time = TestTime(t0)
        val repo = InMemorySessionRepository()
        val marker = FakeRingSessionMarker().also { it.clockSec = { time.now / 1000 } }
        val coordinator = SessionCoordinator(repo, marker, time)
    }

    @Test
    fun startSleep_persistsFirst_andMarksRingAcked() = runTest {
        val e = Env(t0)
        val r = assertIs<StartResult.Started>(e.coordinator.startSleep(batteryPct = 90))
        val s = e.repo.get(r.session.id)!!
        assertEquals(SessionKind.SLEEP, s.kind)
        assertEquals(SessionStatus.ACTIVE, s.status)
        assertEquals(RingMarkState.ACKED, s.ringMarkStartState)
        assertEquals(840, s.maxDurationMin)
        assertEquals(480, s.startTzOffsetMin)
        assertEquals(1, e.marker.starts.size)
        assertEquals(s.ringSessionId, e.marker.starts[0].ringSessionId)
        assertEquals(false, e.marker.starts[0].retro)
    }

    @Test
    fun onlyOneActiveSession_secondStartIsRejected() = runTest {
        val e = Env(t0)
        e.coordinator.startSleep()
        assertIs<StartResult.AlreadyActive>(e.coordinator.startExercise(1))
        assertEquals(1, e.marker.starts.size, "第二次开始不应向戒指发命令")
    }

    @Test
    fun startExercise_rejectsUnknownAndDisabledTypes() = runTest {
        val e = Env(t0)
        assertIs<StartResult.UnknownActivity>(e.coordinator.startExercise(999))
        assertIs<StartResult.ActivityNotEnabled>(e.coordinator.startExercise(12)) // 游泳列出但不可选
        assertIs<StartResult.ActivityNotEnabled>(e.coordinator.startExercise(6)) // id 6 只留给旧会话
        assertNull(e.repo.active())
    }

    @Test
    fun exerciseCarriesCatalogVersion_andProfile() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startExercise(3)).session
        assertEquals(3, s.activityTypeId)
        assertEquals(ActivityCatalogV2.VERSION, s.catalogVersion)
        assertEquals(180, s.maxDurationMin)
    }

    @Test
    fun ringNotSupported_recordsLocalOnly_andFlagsIt() = runTest {
        val e = Env(t0)
        e.marker.supported = false
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        assertEquals(RingMarkState.NOT_SENT, s.ringMarkStartState)
        assertTrue(SessionFlags.RING_MARK_UNSUPPORTED in s.flags)
        e.time.now += 8 * H
        val f = assertIs<FinishResult.Finished>(e.coordinator.endSession(s.id)).session
        assertEquals(SessionStatus.ENDED, f.status)
        assertEquals(RingMarkState.NOT_SENT, f.ringMarkEndState)
        assertEquals(0, e.marker.ends.size)
        // tick 不应因"不支持"反复尝试
        assertEquals(0, e.coordinator.tick())
    }

    @Test
    fun ringNotConnected_startIsPending_thenRetriedAsLateStart() = runTest {
        val e = Env(t0)
        e.marker.connected = false
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        assertEquals(RingMarkState.PENDING, s.ringMarkStartState)
        e.time.now += 20 * MIN
        e.marker.connected = true
        e.coordinator.tick()
        val u = e.repo.get(s.id)!!
        assertEquals(RingMarkState.ACKED, u.ringMarkStartState)
        assertTrue(SessionFlags.RING_MODE_LATE_START in u.flags)
        assertTrue(e.marker.starts.single().retro)
        assertEquals(s.startUtcMs / 1000, e.marker.starts.single().userStartTsS, "补发要带被试声明的开始时间")
    }

    @Test
    fun endSleep_setsNightLocalDate_byWakeDayInEndTimeZone() = runTest {
        val e = Env(t0) // 23:00 本地
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        e.time.now += 8 * H // 次日 07:00 本地
        val f = assertIs<FinishResult.Finished>(e.coordinator.endSession(s.id)).session
        assertEquals("2026-11-11", f.nightLocalDate)
        assertEquals(SessionSource.USER, f.sourceEnd)
        assertEquals(SessionEndReason.USER, f.endReason)
        assertEquals(8 * H, f.durationMs)
        assertEquals(RingMarkState.ACKED, f.ringMarkEndState)
    }

    @Test
    fun sleepAutoEndsAfter14Hours() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        e.time.now += 13 * H + 59 * MIN
        e.coordinator.tick()
        assertEquals(SessionStatus.ACTIVE, e.repo.get(s.id)!!.status)
        e.time.now += 2 * MIN
        e.coordinator.tick()
        val u = e.repo.get(s.id)!!
        assertEquals(SessionStatus.ENDED_TIMEOUT, u.status)
        assertEquals(SessionEndReason.TIMEOUT_APP, u.endReason)
        assertEquals(SessionSource.APP, u.sourceEnd)
        assertEquals(s.startUtcMs + 14 * H, u.endUtcMs, "超时结束的终点是开始+14h，不是打开 App 的时间")
        assertEquals("2026-11-11", u.nightLocalDate) // 23:00 + 14h = 13:00 次日
        assertEquals(0, e.marker.ends.size, "戒指自己会超时，App 不再发结束")
    }

    @Test
    fun forgotToEnd_backfillWithChosenWakeTime_isAssumed() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        e.time.now += 10 * H
        val wake = s.startUtcMs + 8 * H
        val f = assertIs<FinishResult.Finished>(e.coordinator.endSession(s.id, wake)).session
        assertEquals(SessionStatus.ENDED_ASSUMED, f.status)
        assertEquals(SessionSource.BACKFILL, f.sourceEnd)
        assertEquals(wake, f.endUtcMs)
        assertTrue(e.marker.ends.single().retro)
    }

    @Test
    fun endUnknown_leavesEndEmpty_andFlagsEstimate() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        e.time.now += 13 * H
        val f = assertIs<FinishResult.Finished>(e.coordinator.endUnknown(s.id)).session
        assertNull(f.endUtcMs)
        assertEquals(SessionStatus.ENDED_ASSUMED, f.status)
        assertTrue(SessionFlags.END_ESTIMATED in f.flags)
    }

    @Test
    fun endTime_mustBeAfterStart_andNotInFuture() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        e.time.now += 1 * H
        assertIs<FinishResult.InvalidTime>(e.coordinator.endSession(s.id, s.startUtcMs - 1))
        assertIs<FinishResult.InvalidTime>(e.coordinator.endSession(s.id, e.time.now + 5 * MIN))
        assertEquals(SessionStatus.ACTIVE, e.repo.get(s.id)!!.status)
    }

    @Test
    fun shortExercise_getsShortDurationFlag() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startExercise(3)).session // 跑步建议 ≥ 600 s
        e.time.now += 4 * MIN
        val f = assertIs<FinishResult.Finished>(e.coordinator.endSession(s.id)).session
        assertTrue(SessionFlags.SHORT_DURATION in f.flags)
    }

    @Test
    fun discard_keepsRow_andSendsEndWithAppCleanupReason() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startExercise(1)).session
        e.time.now += 5 * MIN
        val d = assertIs<FinishResult.Finished>(e.coordinator.discard(s.id)).session
        assertEquals(SessionStatus.DISCARDED, d.status)
        assertNotNull(e.repo.get(s.id))
        assertEquals(1, e.marker.ends.single().reason)
        assertNull(e.repo.active())
    }

    @Test
    fun backfillSleep_savedAsBackfill_andOverlapIsRejected() = runTest {
        val e = Env(t0)
        e.time.now = t0 + 24 * H
        val bed = t0
        val wake = t0 + 8 * H
        val saved = assertIs<BackfillResult.Saved>(e.coordinator.backfillSleep(bed, wake)).session
        assertEquals(SessionSource.BACKFILL, saved.sourceStart)
        assertEquals(SessionSource.BACKFILL, saved.sourceEnd)
        assertEquals(SessionEndReason.BACKFILL, saved.endReason)
        assertEquals(RingMarkState.ACKED, saved.ringMarkStartState)
        assertEquals(RingMarkState.ACKED, saved.ringMarkEndState)
        assertEquals(setOf(RingMarkKind.BACKFILL_START, RingMarkKind.BACKFILL_END), e.marker.backfills.map { it.markKind }.toSet())
        assertEquals(0, e.marker.starts.size, "补录只写历史标记，不切换采集模式")
        assertIs<BackfillResult.Overlaps>(e.coordinator.backfillSleep(bed + 2 * H, wake + H))
    }

    @Test
    fun backfill_validatesTimes() = runTest {
        val e = Env(t0)
        assertIs<BackfillResult.InvalidTime>(e.coordinator.backfillSleep(t0, t0)) // 零长度
        assertIs<BackfillResult.InvalidTime>(e.coordinator.backfillSleep(t0 - 20 * H, t0 - 1 * H)) // 超过 18h
        assertIs<BackfillResult.InvalidTime>(e.coordinator.backfillSleep(t0 - H, t0 + 3 * H)) // 终点在未来
        assertIs<BackfillResult.UnknownActivity>(e.coordinator.backfillExercise(404, t0 - H, t0))
    }

    @Test
    fun restart_activeSessionSurvives_andTickResumesPendingMarks() = runTest {
        val e = Env(t0)
        e.marker.connected = false
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        // 模拟进程被杀：新建协调者，仓库（"数据库"）保持不变
        val reborn = SessionCoordinator(e.repo, e.marker, e.time)
        e.time.now += 3 * H
        e.marker.connected = true
        reborn.recover()
        assertEquals(RingMarkState.ACKED, e.repo.get(s.id)!!.ringMarkStartState)
        assertEquals(SessionStatus.ACTIVE, e.repo.get(s.id)!!.status)
    }

    @Test
    fun endWhileStartStillPending_bothMarksBackfilledLater() = runTest {
        val e = Env(t0)
        e.marker.connected = false
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        e.time.now += 8 * H
        val f = assertIs<FinishResult.Finished>(e.coordinator.endSession(s.id)).session
        assertEquals(RingMarkState.PENDING, f.ringMarkStartState)
        assertEquals(RingMarkState.PENDING, f.ringMarkEndState)
        e.marker.connected = true
        e.coordinator.tick()
        val u = e.repo.get(s.id)!!
        assertEquals(RingMarkState.ACKED, u.ringMarkStartState)
        assertEquals(RingMarkState.ACKED, u.ringMarkEndState)
        assertEquals(setOf(RingMarkKind.BACKFILL_START, RingMarkKind.BACKFILL_END), e.marker.backfills.map { it.markKind }.toSet())
    }

    @Test
    fun rejectedRepeatedly_endsAsFailed_withModeMissingFlag() = runTest {
        val e = Env(t0)
        e.marker.rejectCode = 2 // 低电
        var s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        assertEquals(RingMarkState.PENDING, s.ringMarkStartState)
        repeat(SessionPolicy.MARK_MAX_RETRY) { e.coordinator.tick() }
        s = e.repo.get(s.id)!!
        assertEquals(RingMarkState.FAILED, s.ringMarkStartState)
        assertTrue(SessionFlags.RING_MODE_MISSING in s.flags)
        assertTrue(SessionFlags.BATTERY_LOW_START in s.flags)
        assertEquals(0, e.coordinator.tick(), "FAILED 之后不再重试")
    }

    @Test
    fun ringMarksSynced_confirmsLocalSession() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        e.time.now += 8 * H
        e.coordinator.endSession(s.id)
        val marks = listOf(
            RingSessionMarkRecord(1, 11, t0 / 1000, RingMarkKind.START, SessionKind.SLEEP, s.ringSessionId, null, t0 / 1000, null, 0, enrollmentId=1),
            RingSessionMarkRecord(1, 12, (t0 + 8 * H) / 1000, RingMarkKind.END, SessionKind.SLEEP, s.ringSessionId, null, (t0 + 8 * H) / 1000, 0, 0, enrollmentId=1),
        )
        assertEquals(1, e.coordinator.onRingMarksSynced(marks))
        val u = e.repo.get(s.id)!!
        assertEquals(RingMarkState.CONFIRMED, u.ringMarkStartState)
        assertEquals(RingMarkState.CONFIRMED, u.ringMarkEndState)
        assertEquals(11L, u.ringMarkStartSeq)
        assertEquals(2, e.repo.ringMarks().size)
        // 幂等
        assertEquals(0, e.coordinator.onRingMarksSynced(marks))
        assertEquals(2, e.repo.ringMarks().size)
    }

    @Test
    fun ringTimeout_confirmsAppTimeout_asRingMarkSource() = runTest {
        val e = Env(t0)
        val s = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        e.time.now += 15 * H
        e.coordinator.tick()
        val end = s.startUtcMs + 14 * H
        e.coordinator.onRingMarksSynced(
            listOf(
                RingSessionMarkRecord(1, 21, s.startUtcMs / 1000, RingMarkKind.START, SessionKind.SLEEP, s.ringSessionId, null, null, null, 0, enrollmentId=1),
                RingSessionMarkRecord(1, 22, end / 1000, RingMarkKind.END, SessionKind.SLEEP, s.ringSessionId, null, null, 1, 0, enrollmentId=1),
            ),
        )
        val u = e.repo.get(s.id)!!
        assertEquals(SessionEndReason.TIMEOUT_RING, u.endReason)
        assertEquals(SessionSource.RING_MARK, u.sourceEnd)
        assertEquals(RingMarkState.CONFIRMED, u.ringMarkEndState)
    }

    @Test
    fun orphanRingMarks_rebuildSessionFromRing() = runTest {
        val e = Env(t0)
        val start = t0 / 1000
        val end = (t0 + 30 * MIN) / 1000
        e.time.now = t0 + 2 * H
        e.coordinator.onRingMarksSynced(
            listOf(
                RingSessionMarkRecord(1, 5, start, RingMarkKind.START, SessionKind.EXERCISE, 77, 1, start, null, 0, enrollmentId=1),
                RingSessionMarkRecord(1, 6, end, RingMarkKind.END, SessionKind.EXERCISE, 77, 1, end, 0, 0, enrollmentId=1),
            ),
        )
        val s = e.repo.byRingSessionId(77)!!
        assertEquals(SessionKind.EXERCISE, s.kind)
        assertEquals(1, s.activityTypeId)
        assertNull(s.catalogVersion, "Unversioned ring marks must not acquire a catalog version")
        assertEquals(SessionSource.RING_MARK, s.sourceStart)
        assertEquals(SessionSource.RING_MARK, s.sourceEnd)
        assertEquals(30 * MIN, s.durationMs)
        assertEquals(RingMarkState.CONFIRMED, s.ringMarkStartState)
        // 之后本机再开新会话，ringSessionId 必须越过 77
        val n = assertIs<StartResult.Started>(e.coordinator.startSleep()).session
        assertTrue(n.ringSessionId > 77)
    }

    @Test
    fun unversionedOrphanIds_oneThroughTwelveAndUnknown_stayUnversioned() = runTest {
        for (id in (1..12).toList() + 999) {
            val e = Env(t0)
            val start = t0 / 1000
            val end = (t0 + 30 * MIN) / 1000
            e.time.now = t0 + 2 * H
            e.coordinator.onRingMarksSynced(listOf(
                RingSessionMarkRecord(1, 5, start, RingMarkKind.START, SessionKind.EXERCISE, 77, id, start, null, 0, enrollmentId=1),
                RingSessionMarkRecord(1, 6, end, RingMarkKind.END, SessionKind.EXERCISE, 77, id, end, 0, 0, enrollmentId=1),
            ))
            val session = e.repo.byRingSessionId(77)!!
            assertEquals(id, session.activityTypeId)
            assertNull(session.catalogVersion)
        }
    }

    @Test
    fun ringMarksSynced_preservesExistingV1Identity() = runTest {
        val e = Env(t0)
        val started = assertIs<StartResult.Started>(e.coordinator.startExercise(1)).session
        e.repo.update(started.copy(activityTypeId = 6, catalogVersion = 1))
        val start = t0 / 1000
        val end = (t0 + 30 * MIN) / 1000
        e.time.now = t0 + H
        e.coordinator.onRingMarksSynced(listOf(
            RingSessionMarkRecord(1, 5, start, RingMarkKind.START, SessionKind.EXERCISE, started.ringSessionId, 6, start, null, 0, enrollmentId=1),
            RingSessionMarkRecord(1, 6, end, RingMarkKind.END, SessionKind.EXERCISE, started.ringSessionId, 6, end, 0, 0, enrollmentId=1),
        ))
        val session = e.repo.get(started.id)!!
        assertEquals(6, session.activityTypeId)
        assertEquals(1, session.catalogVersion)
    }

    @Test
    fun orphanWithoutEnd_stillRunning_isNotInvented() = runTest {
        val e = Env(t0)
        e.time.now = t0 + 1 * H
        val start = t0 / 1000
        e.coordinator.onRingMarksSynced(
            listOf(RingSessionMarkRecord(1, 5, start, RingMarkKind.START, SessionKind.SLEEP, 9, null, start, null, 0, enrollmentId=1)),
        )
        assertNull(e.repo.byRingSessionId(9))
        // 过了 14 小时仍没终点：按戒指超时重建
        e.time.now = t0 + 15 * H
        e.coordinator.onRingMarksSynced(
            listOf(RingSessionMarkRecord(1, 5, start, RingMarkKind.START, SessionKind.SLEEP, 9, null, start, null, 0, enrollmentId=1)),
        )
        val s = e.repo.byRingSessionId(9)!!
        assertEquals(SessionEndReason.TIMEOUT_RING, s.endReason)
        assertEquals(t0 + 14 * H, s.endUtcMs)
    }

    @Test
    fun policy_looksForgotten_onlyForLongSleep() {
        val base = com.lab.ringcollect.core.model.session.CollectionSession(
            sessionUuid = "u", ringSessionId = 1, kind = SessionKind.SLEEP, startUtcMs = t0, startTzOffsetMin = 480,
            maxDurationMin = 840, createdUtcMs = t0, updatedUtcMs = t0,
        )
        assertTrue(!SessionPolicy.looksForgotten(base, t0 + 11 * H))
        assertTrue(SessionPolicy.looksForgotten(base, t0 + 12 * H))
        assertTrue(!SessionPolicy.looksForgotten(base.copy(kind = SessionKind.EXERCISE), t0 + 13 * H))
    }
}
