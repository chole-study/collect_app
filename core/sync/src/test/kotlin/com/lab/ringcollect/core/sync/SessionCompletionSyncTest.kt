package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.db.entity.ParticipantEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SessionCompletionSyncTest {
    @Test fun queuedRequestCannotSyncReplacementOwner() = runBlocking {
        val env = SyncTestEnv()
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            env.insertXalgoDevice()
            val hook = DefaultSessionCompletionSync(env.orchestrator, env.log, SyncScope(scope, dispatcher))
            hook.request(1)
            assertEquals(0, env.gatt.connectCount)
            env.db.participantDao().deleteAll()
            env.db.participantDao().insert(ParticipantEntity(code="NEW-SYNTHETIC", consentAtUtcMs=2,
                serverUrl=null,enrolledAtUtcMs=2,enrollmentId=2))
            awaitUntil(what="owner rejection") {
                scheduler.runCurrent()
                env.log.entries.any { it.message == "session completion sync failed" }
            }
            assertEquals(0, env.gatt.connectCount)
            assertTrue(env.log.entries.any { it.message == "session completion sync failed" })
        } finally { scope.cancel(); env.close() }
    }

    @Test fun successRunsRealPipelineAndFailureRemainsReported() = runBlocking {
        val env = SyncTestEnv()
        try {
            env.insertXalgoDevice()
            env.ring.records[0] = SyncTestEnv.hrRecords(1, 3)
            val hook = DefaultSessionCompletionSync(env.orchestrator, env.log, SyncScope(env.scope, kotlinx.coroutines.Dispatchers.IO))
            hook.request(1)
            awaitUntil(what="completion sync") { env.gatt.connectCount > 0 && env.orchestrator.states.value.values.any { !it.running && it.lastCompleteUtcMs != null } }
            env.ingest.failBeforeWrite = true
            env.ring.records[0] = SyncTestEnv.hrRecords(1, 3) + SyncTestEnv.hrRecords(4, 2)
            val count = env.gatt.connectCount
            hook.request(1)
            awaitUntil(what="failed completion sync") { env.gatt.connectCount > count && env.log.entries.any { it.message == "session completion sync incomplete" } }
        } finally { env.close() }
    }
}
