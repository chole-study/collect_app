package com.lab.ringcollect.feature.exercise

import com.lab.ringcollect.core.model.session.SessionCompletionSync
import com.lab.ringcollect.core.session.FinishResult
import com.lab.ringcollect.core.session.StartResult
import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertIs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class SessionCompletionFlowTest {
    @Test fun successRequestsOnceAfterCommitAndMutexRelease() = runTest {
        val e = ExerciseEnv()
        val owners = mutableListOf<Long>()
        val repo = DefaultExerciseRepository(e.coordinator, e.sessions, e.labels, e.time,
            SessionCompletionSync { owner ->
                runBlocking { withTimeout(1_000) { e.coordinator.tick() } }
                owners += owner
            })
        val s = assertIs<StartResult.Started>(repo.start(1)).session
        e.time.advanceMs(60_000)
        assertIs<FinishResult.Finished>(repo.end(s.id))
        assertIs<FinishResult.NotActive>(repo.end(s.id))
        assertEquals(listOf(s.enrollmentId), owners)
    }

    @Test fun invalidEndDoesNotScheduleAndSchedulerFailureDoesNotUndoFinish() = runTest {
        val e = ExerciseEnv()
        var calls = 0
        val repo = DefaultExerciseRepository(e.coordinator, e.sessions, e.labels, e.time,
            SessionCompletionSync { calls++; error("scheduler unavailable") })
        val s = assertIs<StartResult.Started>(repo.start(1)).session
        assertIs<FinishResult.InvalidTime>(repo.endAt(s.id, s.startUtcMs - 1))
        assertEquals(0, calls)
        e.time.advanceMs(60_000)
        val done = assertIs<FinishResult.Finished>(repo.endAt(s.id, e.time.now))
        assertEquals(done.session.endUtcMs, e.sessions.get(s.id)!!.endUtcMs)
        assertEquals(1, calls)
    }
}
