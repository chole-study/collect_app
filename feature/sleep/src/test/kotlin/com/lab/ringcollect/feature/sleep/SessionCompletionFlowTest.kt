package com.lab.ringcollect.feature.sleep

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
        val e = SleepEnv()
        val owners = mutableListOf<Long>()
        val repo = DefaultSleepRepository(e.coordinator, e.sessions, e.labels, e.time,
            SessionCompletionSync { owner ->
                runBlocking { withTimeout(1_000) { e.coordinator.tick() } }
                owners += owner
            })
        val s = assertIs<StartResult.Started>(repo.startSleep()).session
        e.time.advanceMs(60_000)
        assertIs<FinishResult.Finished>(repo.wake(s.id))
        assertIs<FinishResult.NotActive>(repo.wake(s.id))
        assertEquals(listOf(s.enrollmentId), owners)
    }

    @Test fun invalidEndDoesNotScheduleAndSchedulerFailureDoesNotUndoFinish() = runTest {
        val e = SleepEnv()
        var calls = 0
        val repo = DefaultSleepRepository(e.coordinator, e.sessions, e.labels, e.time,
            SessionCompletionSync { calls++; error("scheduler unavailable") })
        val s = assertIs<StartResult.Started>(repo.startSleep()).session
        assertIs<FinishResult.InvalidTime>(repo.endAt(s.id, s.startUtcMs - 1))
        assertEquals(0, calls)
        e.time.advanceMs(60_000)
        val done = assertIs<FinishResult.Finished>(repo.endAt(s.id, e.time.now))
        assertEquals(done.session.endUtcMs, e.sessions.get(s.id)!!.endUtcMs)
        assertEquals(1, calls)
    }
}
