package com.lab.ringcollect.feature.sleep

import com.lab.ringcollect.core.model.session.SessionCompletionSync
import com.lab.ringcollect.core.session.StartResult
import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertIs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class SessionStreamingFlowTest {
    @Test fun committedStartAndEndNotifyExactlyOnceOutsideCoordinatorMutex() = runTest {
        val e = SleepEnv()
        val events = mutableListOf<String>()
        val hook = object : SessionCompletionSync {
            override fun request(enrollmentId: Long) { error("use lifecycle hook") }
            override fun onSessionStarted(enrollmentId: Long) {
                runBlocking { withTimeout(1000) { e.coordinator.tick() } }
                events += "start:$enrollmentId"
            }
            override fun onSessionEnded(enrollmentId: Long, syncHistory: Boolean) {
                runBlocking { withTimeout(1000) { e.coordinator.tick() } }
                events += "end:$enrollmentId:$syncHistory"
            }
        }
        val repo = DefaultSleepRepository(e.coordinator,e.sessions,e.labels,e.time,hook)
        val s = assertIs<StartResult.Started>(repo.startSleep()).session
        repo.startSleep()
        assertEquals(listOf("start:${s.enrollmentId}"),events)
        e.time.advanceMs(60_000)
        repo.wake(s.id)
        repo.wake(s.id)
        assertEquals(listOf("start:${s.enrollmentId}","end:${s.enrollmentId}:true"),events)
    }
    @Test fun unknownEndAlsoReevaluatesAndStartHookFailureCannotUndoCommit() = runTest {
        val e=SleepEnv(); val ended=mutableListOf<Boolean>()
        val hook=object:SessionCompletionSync {
            override fun request(enrollmentId:Long)=Unit
            override fun onSessionStarted(enrollmentId:Long) { error("unavailable") }
            override fun onSessionEnded(enrollmentId:Long,syncHistory:Boolean) { ended+=syncHistory }
        }
        val repo=DefaultSleepRepository(e.coordinator,e.sessions,e.labels,e.time,hook)
        val s=assertIs<StartResult.Started>(repo.startSleep()).session
        e.time.advanceMs(60_000); repo.endUnknown(s.id)
        assertEquals(listOf(true),ended)
    }
}
