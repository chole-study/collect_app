package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.db.toEntity
import com.lab.ringcollect.core.model.session.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import javax.inject.Provider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[33])
class CurrentCollectionPolicyTest {
    private val now=Instant.parse("2026-12-02T12:00:00Z").toEpochMilli()
    private fun scheduler(e:SyncTestEnv)=SyncScheduler(e.context,e.db,e.credentials,e.prefs,ZoneOffset.UTC,
        Clock.fixed(Instant.ofEpochMilli(now),ZoneOffset.UTC),Provider { e.orchestrator })
    private fun session(kind:SessionKind=SessionKind.SLEEP,owner:Long=1)=CollectionSession(
        sessionUuid="synthetic-${kind.name}",ringSessionId=kind.ordinal.toLong()+1,kind=kind,startUtcMs=now-60_000,startTzOffsetMin=0,
        maxDurationMin=60,createdUtcMs=now,updatedUtcMs=now,enrollmentId=owner)
    @Test fun activeSleepAndExerciseOverrideNightToggleButEndedDiscardedExpiredAndForeignDoNot() = runBlocking {
        val e=SyncTestEnv(); e.prefs.nightStreamEnabled=false
        try {
            val policy=scheduler(e)
            for(kind in listOf(SessionKind.SLEEP,SessionKind.EXERCISE)) {
                val s=session(kind); val id=e.db.collectionSessionDao().insert(s.toEntity())
                assertTrue(policy.shouldStreamNow(1))
                for(invalid in listOf(s.copy(status=SessionStatus.ENDED),s.copy(status=SessionStatus.DISCARDED),
                    s.copy(deleted=true),s.copy(startUtcMs=now-3_600_000),s.copy(startUtcMs=now+60_000),
                    s.copy(enrollmentId=2),s.copy(kind=SessionKind.OTHER))) {
                    e.db.collectionSessionDao().update(invalid.copy(id=id).toEntity())
                    assertFalse(policy.shouldStreamNow(1))
                }
                e.db.collectionSessionDao().update(s.copy(id=id,status=SessionStatus.ENDED).toEntity())
            }
        } finally { e.close() }
    }
    @Test fun staleOwnerAndMissingConsentCannotActivateEvenNightStream() = runBlocking {
        val e=SyncTestEnv();e.prefs.nightStreamEnabled=true
        try {
            val policy=SyncScheduler(e.context,e.db,e.credentials,e.prefs,ZoneOffset.UTC,
                Clock.fixed(Instant.parse("2026-12-02T23:00:00Z"),ZoneOffset.UTC),Provider { e.orchestrator })
            assertTrue(policy.shouldStreamNow(1));assertFalse(policy.shouldStreamNow(2))
            val p=e.db.participantDao().get()!!
            e.db.participantDao().deleteAll()
            e.db.participantDao().insert(p.copy(consentAtUtcMs=0))
            assertFalse(policy.shouldStreamNow())
        } finally { e.close() }
    }
    @Test fun lifecycleHookStartsStreamAndDiscardStopsWithoutHistoryThenNormalEndSyncs() = runBlocking {
        val stub=StubRingAdapter(emptyList());val e=SyncTestEnv(adapterOverride=stub)
        e.prefs.nightStreamEnabled=false
        try {
            e.insertXalgoDevice();val s=session(SessionKind.EXERCISE);val id=e.db.collectionSessionDao().insert(s.toEntity())
            val hook=DefaultSessionCompletionSync(e.orchestrator,e.log,SyncScope(e.scope,kotlinx.coroutines.Dispatchers.IO),Provider { scheduler(e) })
            hook.onSessionStarted(1)
            awaitUntil(what="session stream") { e.orchestrator.streamingDevices.value.isNotEmpty() }
            e.db.collectionSessionDao().update(s.copy(id=id,status=SessionStatus.DISCARDED).toEntity())
            hook.onSessionEnded(1,false)
            awaitUntil(what="discard stop") { e.orchestrator.streamingDevices.value.isEmpty() }
            assertEquals(0,stub.historyCount)
            e.db.collectionSessionDao().update(s.copy(id=id).toEntity());hook.onSessionStarted(1)
            awaitUntil(what="second stream") { e.orchestrator.streamingDevices.value.isNotEmpty() }
            e.db.collectionSessionDao().update(s.copy(id=id,status=SessionStatus.ENDED,endUtcMs=now).toEntity());hook.onSessionEnded(1,true)
            awaitUntil(what="end sync") { stub.historyCount==1 && e.orchestrator.streamingDevices.value.isEmpty() }
        } finally { e.orchestrator.applyStreamPolicy(false);e.close() }
    }
}
