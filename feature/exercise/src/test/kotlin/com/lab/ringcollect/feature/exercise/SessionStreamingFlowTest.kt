package com.lab.ringcollect.feature.exercise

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
        val e = ExerciseEnv()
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
        val repo = DefaultExerciseRepository(e.coordinator,e.sessions,e.labels,e.time,hook)
        val s = assertIs<StartResult.Started>(repo.start(1)).session
        repo.start(1)
        assertEquals(listOf("start:${s.enrollmentId}"),events)
        e.time.advanceMs(60_000)
        repo.end(s.id)
        repo.end(s.id)
        assertEquals(listOf("start:${s.enrollmentId}","end:${s.enrollmentId}:true"),events)
    }
    @Test fun unknownEndAlsoReevaluatesAndStartHookFailureCannotUndoCommit() = runTest {
        val e=ExerciseEnv(); val ended=mutableListOf<Boolean>()
        val hook=object:SessionCompletionSync {
            override fun request(enrollmentId:Long)=Unit
            override fun onSessionStarted(enrollmentId:Long) { error("unavailable") }
            override fun onSessionEnded(enrollmentId:Long,syncHistory:Boolean) { ended+=syncHistory }
        }
        val repo=DefaultExerciseRepository(e.coordinator,e.sessions,e.labels,e.time,hook)
        val s=assertIs<StartResult.Started>(repo.start(1)).session
        e.time.advanceMs(60_000); repo.endUnknown(s.id)
        assertEquals(listOf(true),ended)
    }
    @Test fun discardStopsCollectionWithoutRequestingHistory() = runTest {
        val e=ExerciseEnv(); val ended=mutableListOf<Boolean>()
        val hook=object:SessionCompletionSync {
            override fun request(enrollmentId:Long) { error("discard must not sync") }
            override fun onSessionEnded(enrollmentId:Long,syncHistory:Boolean) { ended+=syncHistory }
        }
        val repo=DefaultExerciseRepository(e.coordinator,e.sessions,e.labels,e.time,hook)
        val s=assertIs<StartResult.Started>(repo.start(1)).session
        repo.discard(s.id); repo.discard(s.id)
        assertEquals(listOf(false),ended)
    }
}
