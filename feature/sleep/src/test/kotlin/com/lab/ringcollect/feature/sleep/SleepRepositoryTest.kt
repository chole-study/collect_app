package com.lab.ringcollect.feature.sleep

import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.core.session.BackfillResult
import com.lab.ringcollect.core.session.FinishResult
import com.lab.ringcollect.core.session.SessionCoordinator
import com.lab.ringcollect.core.session.StartResult
import com.lab.ringcollect.testing.replay.FakeRingSessionMarker
import com.lab.ringcollect.testing.replay.FixedTimeSource
import com.lab.ringcollect.testing.replay.InMemoryLabelRepository
import com.lab.ringcollect.testing.replay.InMemorySessionRepository
import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertIs
import com.lab.ringcollect.testing.replay.assertNotNull
import com.lab.ringcollect.testing.replay.assertNull
import com.lab.ringcollect.testing.replay.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

internal const val H = 3_600_000L

internal class SleepEnv {
    // 2026-11-10 15:00 UTC = 23:00 Asia/Shanghai
    val time = FixedTimeSource(1_794_322_800_000L)
    val sessions = InMemorySessionRepository()
    val labels = InMemoryLabelRepository()
    val marker = FakeRingSessionMarker().also { it.clockSec = { time.now / 1000 } }
    val coordinator = SessionCoordinator(sessions, marker, time)
    val repo = DefaultSleepRepository(coordinator, sessions, labels, time)
}

class SleepRepositoryTest {

    @Test
    fun sleepCycle_startThenWake_producesEndedSessionWithNightDate() = runTest {
        val e = SleepEnv()
        val started = assertIs<StartResult.Started>(e.repo.startSleep())
        assertEquals(SessionKind.SLEEP, started.session.kind)
        assertEquals(started.session.id, e.repo.observe().first().active?.id)

        e.time.advanceMs(8 * H)
        val done = assertIs<FinishResult.Finished>(e.repo.wake(started.session.id))
        assertEquals(SessionStatus.ENDED, done.session.status)
        assertEquals("2026-11-11", done.session.nightLocalDate) // 起床日（东八区 07:00）
        val snap = e.repo.observe().first()
        assertNull(snap.active)
        assertEquals(done.session.id, snap.lastEnded?.id)
        assertNull(snap.lastDiary)
    }

    @Test
    fun forgotToWake_endAtGivenTime_marksEstimated() = runTest {
        val e = SleepEnv()
        val s = assertIs<StartResult.Started>(e.repo.startSleep()).session
        e.time.advanceMs(13 * H) // 睡了 13 小时，忘记点起床
        val done = assertIs<FinishResult.Finished>(e.repo.endAt(s.id, s.startUtcMs + 8 * H))
        assertEquals(SessionStatus.ENDED_ASSUMED, done.session.status)
        assertEquals(SessionSource.BACKFILL, done.session.sourceEnd)
        assertEquals(s.startUtcMs + 8 * H, done.session.endUtcMs)
    }

    @Test
    fun backfill_savesBackfillSource_andRejectsOverlap() = runTest {
        val e = SleepEnv()
        val now = e.time.now
        val saved = assertIs<BackfillResult.Saved>(e.repo.backfill(now - 20 * H, now - 12 * H))
        assertEquals(SessionSource.BACKFILL, saved.session.sourceStart)
        assertIs<BackfillResult.Overlaps>(e.repo.backfill(now - 15 * H, now - 10 * H))
        assertIs<BackfillResult.InvalidTime>(e.repo.backfill(now - 5 * H, now - 6 * H))
    }

    @Test
    fun diary_isStoredAsSessionLabels_andReadBack() = runTest {
        val e = SleepEnv()
        val s = assertIs<StartResult.Started>(e.repo.startSleep()).session
        e.time.advanceMs(8 * H)
        e.repo.wake(s.id)
        e.repo.saveDiary(s.id, SleepDiary(quality = 4, awakenings = 2, disturbances = setOf("alcohol", "travel"), note = "晚睡"))

        val snap = e.repo.observe().first()
        val diary = assertNotNull(snap.lastDiary)
        assertEquals(4, diary.quality)
        assertEquals(2, diary.awakenings)
        assertEquals(setOf("alcohol", "travel"), diary.disturbances)
        assertEquals("晚睡", diary.note)

        val labels = e.labels.snapshot
        assertEquals(2, labels.size)
        assertTrue(labels.all { it.sessionId == s.id && it.localDate == "2026-11-11" && it.tzOffsetMin == 480 })
        assertEquals(setOf(LabelType.SLEEP_DIARY, LabelType.DISTURBANCE), labels.map { it.type }.toSet())
    }

    @Test
    fun diary_secondSaveUpdatesInPlace_andClearingDisturbancesSoftDeletes() = runTest {
        val e = SleepEnv()
        val s = assertIs<StartResult.Started>(e.repo.startSleep()).session
        e.time.advanceMs(8 * H)
        e.repo.wake(s.id)
        e.repo.saveDiary(s.id, SleepDiary(quality = 2, disturbances = setOf("unwell")))
        e.repo.saveDiary(s.id, SleepDiary(quality = 5))

        val live = e.labels.snapshot.filter { !it.deleted }
        assertEquals(1, live.size, "日记只有一条，干扰事件被清空后软删除")
        assertEquals(5, assertNotNull(e.repo.observe().first().lastDiary).quality)
        assertTrue(e.labels.snapshot.any { it.type == LabelType.DISTURBANCE && it.deleted })
    }

    @Test
    fun discardedSession_isNotOfferedForDiary() = runTest {
        val e = SleepEnv()
        val s = assertIs<StartResult.Started>(e.repo.startSleep()).session
        e.time.advanceMs(1 * H)
        e.coordinator.discard(s.id)
        assertNull(e.repo.observe().first().lastEnded)
    }
}
