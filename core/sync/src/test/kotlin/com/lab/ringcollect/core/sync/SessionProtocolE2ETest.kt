package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.core.model.repo.SyncTrigger
import com.lab.ringcollect.core.model.session.*
import com.lab.ringcollect.core.db.repo.RoomSessionRepository
import com.lab.ringcollect.core.db.snapshot
import com.lab.ringcollect.core.session.SessionCoordinator
import com.lab.ringcollect.core.session.StartResult
import com.lab.ringcollect.ring.xalgo.*
import com.lab.ringcollect.testing.replay.xalgo.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import androidx.room.withTransaction
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.repo.InsertSessionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[33])
class SessionProtocolE2ETest {
    private suspend fun bind(env: SyncTestEnv): Long {
        val id=env.insertXalgoDevice()
        env.db.enrollmentDeviceDao().insert(env.db.deviceDao().getById(id)!!.snapshot(1))
        return id
    }
    private fun time(r: FakeXalgoRing)=object:TimeSource {
        override fun nowUtcMs()=r.nowSec*1000
        override fun zone()=ZoneId.of("UTC")
    }
    @Test fun realMarkerProtocolReconnectHistoryConfirmsAfterDatabaseCommit()=runBlocking {
        val env=SyncTestEnv()
        try {
            env.ring.sessionCommands=true;env.ring.nowSec=System.currentTimeMillis()/1000-300
            val device=bind(env)
            val repo=RoomSessionRepository(env.db)
            val marker=XalgoRingSessionMarker(env.orchestrator,env.log)
            val coordinator=SessionCoordinator(repo,marker,time(env.ring))
            env.orchestrator.sessionCoordinatorProvider=dagger.Lazy { coordinator }
            env.gatt.failWriteWhen={it.cmd==6 && it.key==0x10}
            val started=(coordinator.startSleep() as StartResult.Started).session
            assertEquals(RingMarkState.PENDING,started.ringMarkStartState)
            env.gatt.failWriteWhen=null
            coordinator.tick()
            assertEquals(RingMarkState.ACKED,repo.get(started.id)!!.ringMarkStartState)
            assertEquals(3,env.ring.records[0x61]!!.single().second[4].toInt()) // RETRO start
            env.ring.nowSec+=60
            coordinator.endSession(started.id)
            env.ingest.failAfterWrite=true
            val failed=env.orchestrator.syncXalgo(device,SyncTrigger.MANUAL)
            assertFalse(failed.complete)
            assertTrue(env.ring.acks.isEmpty())
            assertTrue(env.db.ringSessionMarkDao().owned(1).isEmpty())
            assertEquals(RingMarkState.ACKED,repo.get(started.id)!!.ringMarkEndState)
            env.ingest.failAfterWrite=false
            var observedCommit=false
            env.gatt.failWriteWhen={ frame ->
                if(frame.cmd==4 && frame.key==6) {
                    runBlocking {
                        assertEquals(RingMarkState.CONFIRMED,repo.get(started.id)!!.ringMarkEndState)
                        assertEquals(2,env.db.ringSessionMarkDao().owned(1).size)
                    }
                    observedCommit=true
                }
                false
            }
            val outcome=env.orchestrator.syncXalgo(device,SyncTrigger.MANUAL)
            assertTrue(observedCommit)
            assertTrue(outcome.toString(),outcome.complete)
            val ended=repo.get(started.id)!!
            assertEquals(RingMarkState.CONFIRMED,ended.ringMarkStartState)
            assertEquals(RingMarkState.CONFIRMED,ended.ringMarkEndState)
            assertEquals(2,env.db.ringSessionMarkDao().owned(1).size)
            assertTrue(env.ring.acks.any{it.first==0x61})
        } finally {env.close()}
    }
    @Test fun unsupportedFirmwareStillRecordsLocalSessionWithoutSendingSessionCommands()=runBlocking {
        val env=SyncTestEnv()
        try {
            bind(env);val repo=RoomSessionRepository(env.db)
            val coordinator=SessionCoordinator(repo,XalgoRingSessionMarker(env.orchestrator,env.log),time(env.ring))
            val s=(coordinator.startSleep() as StartResult.Started).session
            assertTrue(SessionFlags.RING_MARK_UNSUPPORTED in s.flags)
            assertEquals(RingMarkState.NOT_SENT,s.ringMarkStartState)
            assertFalse(env.ring.received.any{it.cmd==6 && it.key in 0x10..0x14})
        }finally{env.close()}
    }
    private suspend fun withTransport(block:suspend(FakeXalgoRing,SessionMarkTransport)->Unit) {
        val r=FakeXalgoRing().apply{sessionCommands=true;nowSec=System.currentTimeMillis()/1000-300}
        val g=FakeXalgoGatt(r);g.connect()
        val s=XalgoAdapter().openSession(g,BoundDevice(7,RingType.XALGO,g.mac,null,null,null,null),Credentials.Xalgo(ByteArray(16)))
        try{block(r,s as SessionMarkTransport)}finally{s.close();g.disconnect()}
    }
    private fun request(id:Long=17,retro:Boolean=false)=MarkStartRequest(id,SessionKind.SLEEP,RingProfile.NIGHT_V1,null,null,840,System.currentTimeMillis()/1000-300,retro)
    @Test fun versionTwoWithoutCapabilityDoesNotSendCommands()=runBlocking{withTransport{r,s->
        // Separate fresh handshake after changing firmware capability.
        r.supportedProfileMask=0
        val g=FakeXalgoGatt(r);g.connect()
        val session=XalgoAdapter().openSession(g,BoundDevice(7,RingType.XALGO,g.mac,null,null,null,null),Credentials.Xalgo(ByteArray(16)))
        try {
            val transport=session as SessionMarkTransport
            assertFalse(transport.sessionMarksSupported)
            assertEquals(MarkResult.Unsupported,transport.startMark(request()))
            assertFalse(r.received.any{it.cmd==6 && it.key==0x10})
        }finally{session.close();g.disconnect()}
    }}
    @Test fun occupiedHistoryConnectionDoesNotDeadlockCoordinatorOrOpenSecondGatt()=runBlocking {
        val env=SyncTestEnv()
        try {
            env.ring.sessionCommands=true;val device=bind(env)
            env.ring.records[0]=SyncTestEnv.hrRecords(1,1)
            env.gatt.dropReplyWhen={it.cmd==4 && it.key==4}
            val job=launch(Dispatchers.IO){env.orchestrator.syncXalgo(device,SyncTrigger.MANUAL)}
            try {
                awaitUntil(3000,"history request"){env.ring.historyRequests.isNotEmpty()}
                val count=env.gatt.connectCount
                assertEquals(MarkResult.NotConnected,withTimeout(1000){XalgoRingSessionMarker(env.orchestrator,env.log).start(request())})
                assertEquals(count,env.gatt.connectCount)
            }finally{job.cancelAndJoin()}
        }finally{env.close()}
    }
    @Test fun startUsesMarkOnlyAndRetainsRetroTimestamp()=runBlocking { withTransport {r,s->
        val req=request(retro=true);assertTrue(s.startMark(req) is MarkResult.Acked)
        val f=r.received.last{it.cmd==6 && it.key==0x10};assertEquals(0,f.data[5].toInt());assertEquals(1,f.data[15].toInt())
        assertEquals(3,r.records[0x61]!!.single().second[4].toInt())
        val again=s.startMark(req);assertTrue(again is MarkResult.Acked);assertEquals(1,r.records[0x61]!!.size)
    }}
    @Test fun backfillIsIdempotentAndNeverCreatesAnActiveSession()=runBlocking{withTransport{r,s->
        val req=MarkBackfillRequest(23,RingMarkKind.BACKFILL_START,SessionKind.EXERCISE,2,r.nowSec)
        val a=s.backfillMark(req) as MarkResult.Acked
        assertEquals(a,s.backfillMark(req));assertEquals(1,r.records[0x61]!!.size)
        assertTrue(s.backfillMark(req.copy(userTsS=r.nowSec+1)) is MarkResult.Rejected)
        assertFalse(s.queryMark()!!.active)
    }}
    @Test fun extendCannotExceedSleepLimitAndFirmwareTimeoutWritesEnd()=runBlocking{withTransport{r,s->
        s.startMark(request());assertEquals(MarkResult.Rejected(4),s.extendMark(17,841))
        r.nowSec+=841*60;s.queryMark();assertFalse(s.queryMark()!!.active)
        assertEquals(1,r.records[0x61]!!.last().second[16].toInt())
    }}
    @Test fun lowBatteryRejectionDoesNotPretendToHaveRecordedStart()=runBlocking{withTransport{r,s->
        r.rejectNextStart=2;assertEquals(MarkResult.Rejected(2),s.startMark(request()));assertTrue(r.records[0x61].isNullOrEmpty())
    }}
    @Test fun exerciseExtendUsesAbsoluteTotalAndHardLimit()=runBlocking{withTransport{r,s->
        val req=request().copy(kind=SessionKind.EXERCISE,maxDurationMin=180,activityTypeId=2,catalogVersion=1)
        s.startMark(req)
        assertEquals(240,(s.extendMark(17,240) as MarkResult.Acked).effectiveMaxMin)
        assertEquals(MarkResult.Rejected(4),s.extendMark(17,361))
        assertEquals(1,r.received.count{it.cmd==6 && it.key==0x13})
    }}
    @Test fun commandTimeoutKeepsPhoneSessionPendingAndCanRetry()=runBlocking {
        val adapter=XalgoAdapter(XalgoConfig(timeouts=XalgoTimeouts(commandMs=300)))
        val env=SyncTestEnv(adapterOverride=adapter)
        try {
            env.ring.sessionCommands=true;env.ring.nowSec=System.currentTimeMillis()/1000-300;bind(env)
            val repo=RoomSessionRepository(env.db);val coordinator=SessionCoordinator(repo,XalgoRingSessionMarker(env.orchestrator,env.log),time(env.ring))
            env.gatt.dropReplyWhen={it.cmd==6 && it.key==0x10}
            val started=(coordinator.startSleep() as StartResult.Started).session
            assertEquals(RingMarkState.PENDING,started.ringMarkStartState)
            env.gatt.dropReplyWhen=null;coordinator.tick()
            assertEquals(RingMarkState.ACKED,repo.get(started.id)!!.ringMarkStartState)
            assertEquals(1,env.ring.records[0x61]!!.size)
        } finally {env.close()}
    }
    @Test fun interruptedCommandPersistsPendingBeforeIoAndReleasesConnectionLock()=runBlocking {
        val env=SyncTestEnv()
        try {
            env.ring.sessionCommands=true;env.ring.nowSec=System.currentTimeMillis()/1000-300;bind(env)
            val repo=RoomSessionRepository(env.db);val coordinator=SessionCoordinator(repo,XalgoRingSessionMarker(env.orchestrator,env.log),time(env.ring))
            env.gatt.dropReplyWhen={it.cmd==6 && it.key==0x10}
            val job=launch(Dispatchers.IO){coordinator.startSleep()}
            awaitUntil(3000,"start reached firmware"){env.ring.received.any{it.cmd==6 && it.key==0x10}}
            job.cancelAndJoin()
            val active=repo.active()!!
            assertEquals(RingMarkState.PENDING,active.ringMarkStartState)
            env.gatt.dropReplyWhen=null
            withTimeout(3000){coordinator.recover()}
            assertEquals(RingMarkState.ACKED,repo.get(active.id)!!.ringMarkStartState)
            assertEquals(1,env.ring.records[0x61]!!.size)
        }finally{env.close()}
    }
    @Test fun unknownFirmwareExtensionFailsOnceWithProtocolDiagnosticInsteadOfEndlessPending()=runBlocking {
        val env=SyncTestEnv()
        try {
            env.ring.sessionCommands=true;env.ring.extensionVersionOverride=9;bind(env)
            val repo=RoomSessionRepository(env.db);val coordinator=SessionCoordinator(repo,XalgoRingSessionMarker(env.orchestrator,env.log),time(env.ring))
            val s=(coordinator.startSleep() as StartResult.Started).session
            assertEquals(RingMarkState.FAILED,s.ringMarkStartState)
            assertTrue(env.log.entries.any { it.fields["error"]==SyncError.PROTOCOL_ERROR.name })
            val before=env.ring.received.size;coordinator.tick();assertEquals(before,env.ring.received.size)
            assertFalse(env.ring.received.any{it.cmd==6 && it.key==0x10})
        }finally{env.close()}
    }
    @Test fun changedEnrollmentDuringHandshakeIsNotHiddenAsConnectionFailure()=runBlocking {
        val env=SyncTestEnv()
        try {
            env.ring.sessionCommands=true;bind(env)
            env.gatt.failWriteWhen={f->
                if(f.cmd==3 && f.key==0x20)runBlocking {
                    env.db.participantDao().deleteAll()
                    env.db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="NEW-SYNTHETIC",consentAtUtcMs=2,serverUrl=null,enrolledAtUtcMs=2,enrollmentId=2))
                }
                false
            }
            val repo=RoomSessionRepository(env.db);val coordinator=SessionCoordinator(repo,XalgoRingSessionMarker(env.orchestrator,env.log),time(env.ring))
            assertTrue(runCatching{coordinator.startSleep()}.exceptionOrNull() is IllegalArgumentException)
            assertFalse(env.ring.received.any{it.cmd==6 && it.key==0x10})
        }finally{env.close()}
    }
    @Test fun successfulReplyCannotAckAnotherSessionOrMissingDurableMark() {
        val wrong=LeBytes().u8(0).u32(18).u32(100).u16(840).u8(77).u64(9).toByteArray()
        val missing=LeBytes().u8(0).u32(17).u32(100).u16(840).u8(77).u64(0).toByteArray()
        assertTrue(runCatching{XalgoSessionMarkCodec.startReply(wrong,17)}.isFailure)
        assertTrue(runCatching{XalgoSessionMarkCodec.startReply(missing,17)}.isFailure)
    }
    @Test fun uiStartAndEndConcurrentWithMarkSyncUseCoordinatorBeforeDatabaseWithoutSkippingConfirmation()=runBlocking {
        for (ending in listOf(false,true)) {
            val env=SyncTestEnv()
            try {
                env.ring.sessionCommands=true;env.ring.nowSec=System.currentTimeMillis()/1000-300
                val device=bind(env);val real=RoomSessionRepository(env.db)
                val active=if(ending)(real.insertActive(NewSession(kind=SessionKind.SLEEP,startUtcMs=(env.ring.nowSec-120)*1000,
                    startTzOffsetMin=0,maxDurationMin=840,enrollmentId=1)) as InsertSessionResult.Inserted).session else null
                val uiOwnsCoordinator=CompletableDeferred<Unit>();val allowUiDatabase=CompletableDeferred<Unit>()
                val syncRequestsCoordinator=CompletableDeferred<Unit>()
                val wrapper=object:SessionRepository by real {
                    override suspend fun insertActive(new:NewSession):InsertSessionResult {
                        if(!ending){uiOwnsCoordinator.complete(Unit);allowUiDatabase.await()}
                        return real.insertActive(new)
                    }
                    override suspend fun update(session:CollectionSession) {
                        if(ending && session.id==active!!.id && !session.isActive && !uiOwnsCoordinator.isCompleted) {
                            uiOwnsCoordinator.complete(Unit);allowUiDatabase.await()
                        }
                        real.update(session)
                    }
                }
                val coordinator=SessionCoordinator(wrapper,XalgoRingSessionMarker(env.orchestrator,env.log),time(env.ring))
                env.orchestrator.sessionCoordinatorProvider=dagger.Lazy {
                    syncRequestsCoordinator.complete(Unit);coordinator
                }
                fun history(mark:Int,user:Long)=LeBytes().u32(user).u8(mark).u8(1).u16(0).u32(987).u32(user).u8(0).u8(4).toByteArray()
                env.ring.records[0x61]=listOf(1L to history(1,env.ring.nowSec-7200),2L to history(2,env.ring.nowSec-7000))
                val ui=async(Dispatchers.IO){if(ending)coordinator.endSession(active!!.id) else coordinator.startSleep()}
                val sync=async(Dispatchers.IO){uiOwnsCoordinator.await();env.orchestrator.syncXalgo(device,SyncTrigger.MANUAL)}
                try {
                    // get() runs before the helper waits for the state mutex; old DB->state locking
                    // would reach this exact barrier while holding Room and deadlock the UI below.
                    withTimeout(5000){syncRequestsCoordinator.await()}
                    allowUiDatabase.complete(Unit)
                    val outcome=withTimeout(5000){ui.await();sync.await()}
                    assertTrue(outcome.toString(),outcome.complete)
                    val orphan=real.byRingSessionId(987)!!
                    assertEquals(RingMarkState.CONFIRMED,orphan.ringMarkStartState)
                    assertEquals(RingMarkState.CONFIRMED,orphan.ringMarkEndState)
                    assertTrue(env.ring.acks.any{it.first==0x61})
                }finally{allowUiDatabase.complete(Unit);ui.cancelAndJoin();sync.cancelAndJoin()}
            }finally{env.close()}
        }
    }
    @Test fun randomIdsRejectZeroAndPersistedCollision()=runBlocking{
        val seq=ArrayDeque(listOf(0L,9L,42L))
        assertEquals(42L,RandomRingSessionId.allocate({it==9L},{seq.removeFirst()}))
    }
    @Test fun unknownExtensionVersionAndTruncatedVersionTwoAreRejected() {
        val prefix=ByteArray(24)
        assertTrue(runCatching{XalgoProtocolSelector.parse(prefix+byteArrayOf(3,1,16,0)+ByteArray(40))}.isFailure)
        assertTrue(runCatching{XalgoProtocolSelector.parse(prefix+byteArrayOf(2,1,16,0))}.isFailure)
    }
}
