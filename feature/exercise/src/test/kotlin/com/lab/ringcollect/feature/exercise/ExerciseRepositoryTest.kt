package com.lab.ringcollect.feature.exercise

import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityTier
import com.lab.ringcollect.core.model.session.SessionFlags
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
import com.lab.ringcollect.testing.replay.assertFalse
import com.lab.ringcollect.testing.replay.assertIs
import com.lab.ringcollect.testing.replay.assertNotNull
import com.lab.ringcollect.testing.replay.assertNull
import com.lab.ringcollect.testing.replay.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

internal const val MIN = 60_000L

internal class ExerciseEnv {
    // 2026-11-10 10:00 UTC = 18:00 Asia/Shanghai
    val time = FixedTimeSource(1_794_304_800_000L)
    val sessions = InMemorySessionRepository()
    val labels = InMemoryLabelRepository()
    val marker = FakeRingSessionMarker().also { it.clockSec = { time.now / 1000 } }
    val coordinator = SessionCoordinator(sessions, marker, time)
    val repo = DefaultExerciseRepository(coordinator, sessions, labels, time)
}

class ExerciseRepositoryTest {

    @Test
    fun choices_followCatalogV2_swimmingListedButNotSelectable_legacyNamesKept() {
        val choices = ExerciseEnv().repo.choices()
        val ids = choices.map { it.type.activityTypeId }
        assertEquals(33, choices.size)
        assertTrue(6 !in ids, "id 6 不进选择器")
        val swim = choices.first { it.type.activityTypeId == 12 }
        assertEquals(ActivityTier.SCHEDULABLE, swim.type.tier)
        assertFalse(swim.type.isSelectable, "游泳不可选")
        assertEquals("室内固定自行车", choices.first { it.type.activityTypeId == 4 }.type.nameZh)
        assertTrue(choices.first { it.type.activityTypeId == 5 }.type.nameZh.startsWith("户外骑行"))
        for (id in 1..12) {
            val expected = ActivityCatalogV1.find(id)!!.nameZh
            val actual = ActivityCatalogV2.find(id)!!.nameZh
            assertEquals(expected, actual)
            if (id != 6) assertEquals(expected, choices.first { it.type.activityTypeId == id }.type.nameZh)
        }
        val arranged = ActivityCatalogV2.arrange(choices.map { it.type }, "", emptyList())
        assertEquals(ActivityCatalogV2.CORE_ORDER, arranged.core.map { it.activityTypeId })
        assertEquals(ActivityCatalogV2.COMMON_ORDER, arranged.common.map { it.activityTypeId })
        assertEquals(ActivityCatalogV2.SCHEDULED_ORDER, arranged.scheduled.map { it.activityTypeId })
        assertEquals(ActivityTier.ADDON, choices.first { it.type.activityTypeId == 22 }.type.tier)
        assertEquals(ActivityTier.ADDON, choices.first { it.type.activityTypeId == 23 }.type.tier)
    }

    @Test
    fun fullFlow_typeStartEndRpe() = runTest {
        val e = ExerciseEnv()
        val s = assertIs<StartResult.Started>(e.repo.start(3)).session
        assertEquals(SessionKind.EXERCISE, s.kind)
        assertEquals(3, s.activityTypeId)
        assertEquals(ActivityCatalogV2.VERSION, s.catalogVersion)

        e.time.advanceMs(30 * MIN)
        val done = assertIs<FinishResult.Finished>(e.repo.end(s.id))
        assertEquals(SessionStatus.ENDED, done.session.status)
        assertEquals(30 * MIN, done.session.durationMs)

        assertTrue(e.repo.saveRpe(s.id, 7))
        val stored = assertNotNull(e.sessions.get(s.id))
        assertEquals(7, stored.rpe)
        assertEquals("CR10", stored.rpeScale)
        val label = e.labels.snapshot.single()
        assertEquals(LabelType.EXERCISE_RPE, label.type)
        assertEquals(s.id, label.sessionId)
        assertEquals("2026-11-10", label.localDate)
    }

    @Test
    fun rpe_outOfRangeOrWhileRunning_isRejected_andResaveOverwrites() = runTest {
        val e = ExerciseEnv()
        val s = assertIs<StartResult.Started>(e.repo.start(1)).session
        assertFalse(e.repo.saveRpe(s.id, 5), "运动中不能填 RPE")
        e.time.advanceMs(20 * MIN)
        e.repo.end(s.id)
        assertFalse(e.repo.saveRpe(s.id, 11))
        assertFalse(e.repo.saveRpe(s.id, -1))
        assertNull(e.sessions.get(s.id)!!.rpe)
        assertTrue(e.repo.saveRpe(s.id, 3))
        assertTrue(e.repo.saveRpe(s.id, 4))
        assertEquals(1, e.labels.snapshot.size)
        assertEquals(4, e.sessions.get(s.id)!!.rpe)
    }

    @Test
    fun secondStart_whileRunning_isRejected_andOtherKindBlocks() = runTest {
        val e = ExerciseEnv()
        assertIs<StartResult.Started>(e.repo.start(1))
        assertIs<StartResult.AlreadyActive>(e.repo.start(3))
        assertIs<StartResult.AlreadyActive>(e.coordinator.startSleep())
    }

    @Test
    fun shortExercise_getsShortDurationFlag() = runTest {
        val e = ExerciseEnv()
        val s = assertIs<StartResult.Started>(e.repo.start(3)).session
        e.time.advanceMs(2 * MIN)
        val done = assertIs<FinishResult.Finished>(e.repo.end(s.id))
        assertTrue(SessionFlags.SHORT_DURATION in done.session.flags)
    }

    @Test
    fun backfill_marksBackfillSource_andRejectsUnknownType() = runTest {
        val e = ExerciseEnv()
        val now = e.time.now
        val saved = assertIs<BackfillResult.Saved>(e.repo.backfill(1, now - 3 * 60 * MIN, now - 2 * 60 * MIN))
        assertIs<BackfillResult.ActivityNotEnabled>(e.repo.backfill(6, now - 50 * MIN, now - 40 * MIN))
        assertEquals(SessionSource.BACKFILL, saved.session.sourceStart)
        assertIs<BackfillResult.UnknownActivity>(e.repo.backfill(999, now - 60 * MIN, now - 30 * MIN))
        assertIs<BackfillResult.ActivityNotEnabled>(e.repo.backfill(12, now - 60 * MIN, now - 30 * MIN))
    }

    @Test
    fun observe_exposesLastEndedAndActive() = runTest {
        val e = ExerciseEnv()
        val s = assertIs<StartResult.Started>(e.repo.start(4)).session
        assertEquals(s.id, e.repo.observe().first().active?.id)
        e.time.advanceMs(25 * MIN)
        e.repo.end(s.id)
        val snap = e.repo.observe().first()
        assertNull(snap.active)
        assertEquals(s.id, snap.lastEnded?.id)
    }

    @Test
    fun customActivity_canBeSavedAgain_andDeleteKeepsTheSessionName() = runTest {
        val e = ExerciseEnv()
        assertNull(e.repo.addCustom("   "))
        assertNull(e.repo.addCustom("一二三四五六七八九十一二三四五六七八九十一"))
        val saved = assertNotNull(e.repo.addCustom("  夜跑 "))
        assertEquals(35, saved.activityTypeId)
        assertEquals("夜跑", saved.nameZh)
        assertTrue(e.repo.choices().any { it.type.activityTypeId == 35 && it.type.isSelectable })
        val started = assertIs<StartResult.Started>(e.repo.start(35)).session
        assertEquals(ActivityCatalogV2.VERSION, started.catalogVersion)
        assertEquals("夜跑", started.activityTypeId.let { id -> e.sessions.activityCatalog().first { it.activityTypeId == id }.nameZh })
        e.time.advanceMs(12 * MIN)
        e.repo.end(started.id)
        assertTrue(e.repo.deleteCustom(35))
        assertTrue(e.repo.choices().none { it.type.activityTypeId == 35 })
        assertEquals(35, assertNotNull(e.sessions.get(started.id)).activityTypeId)
        val retired = e.sessions.activityCatalog().first { it.activityTypeId == 35 }
        assertEquals("夜跑", retired.nameZh)
        assertEquals(ActivityCatalogV2.VERSION, retired.deprecatedInVersion)
        assertIs<StartResult.ActivityNotEnabled>(e.repo.start(35))
        val again = assertNotNull(e.repo.addCustom("夜跑"))
        assertEquals(36, again.activityTypeId)
        assertTrue(e.repo.choices().any { it.type.activityTypeId == 36 })
    }

    @Test
    fun searchAndRecent_useCatalogRules() = runTest {
        val types = ActivityCatalogV2.pickerBuiltIns()
        val ball = ActivityCatalogV2.arrange(types, "球", emptyList())
        assertTrue(ball.core.isEmpty())
        assertEquals(listOf(16, 17, 18), ball.common.map { it.activityTypeId })
        assertEquals(listOf(24, 25, 26, 27), ball.scheduled.map { it.activityTypeId })
        val swim = ActivityCatalogV2.arrange(types, "游泳", emptyList()).scheduled.single()
        assertEquals(12, swim.activityTypeId)
        assertFalse(swim.isSelectable)
        val e = ExerciseEnv()
        e.repo.start(1); e.time.advanceMs(20 * MIN); e.repo.end(e.sessions.active()!!.id)
        e.repo.start(3); e.time.advanceMs(20 * MIN); e.repo.end(e.sessions.active()!!.id)
        e.repo.start(8); e.time.advanceMs(20 * MIN); e.repo.end(e.sessions.active()!!.id)
        e.repo.start(1); e.time.advanceMs(20 * MIN); e.repo.end(e.sessions.active()!!.id)
        val recent = ActivityCatalogV2.recentTypeIds(e.repo.observe().first().recent, types.filter { it.isSelectable }.map { it.activityTypeId }.toSet())
        assertEquals(listOf(1, 8, 3), recent)
        assertTrue(ActivityCatalogV2.arrange(types, "", recent).recent.map { it.activityTypeId } == listOf(1, 8, 3))
        assertTrue(ActivityCatalogV2.arrange(types, "", emptyList()).recent.isEmpty())
    }
}
