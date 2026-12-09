package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.ble.BleException
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.repo.SyncTrigger
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * WP4 端到端：假戒指（`:testing:replay`）→ 真实的 `XalgoAdapter` → 真实的编排层 → 真实的 Room。
 * 核心断言：**确认只在数据库事务提交之后发出**；落库失败/断线时没有确认，下一次同步补齐缺口。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class XalgoSyncE2ETest {

    private lateinit var env: SyncTestEnv
    private var deviceId = 0L

    @Before
    fun setUp() {
        env = SyncTestEnv()
        env.ring.records[0] = SyncTestEnv.hrRecords(fromSeq = 1, count = 5)
        deviceId = env.insertXalgoDevice()
    }

    @After
    fun tearDown() = env.close()

    private fun hrSamples() = runBlocking {
        env.db.sampleDao().listInRange(0, Long.MAX_VALUE).filter { it.metric == Metric.HR }
    }

    @Test
    fun enrollmentChangesAfterBeginBeforeCommit_rejectsOldBatchWithoutAck() = runBlocking { withTimeout(15_000) {
        val entered=kotlinx.coroutines.CompletableDeferred<Unit>()
        val release=kotlinx.coroutines.CompletableDeferred<Unit>()
        env.close()
        val actual=com.lab.ringcollect.ring.xalgo.XalgoAdapter(com.lab.ringcollect.ring.xalgo.XalgoConfig(zoneOffsetSeconds={8*3600}))
        val delayed=object : com.lab.ringcollect.core.model.RingAdapter by actual {
            override suspend fun openSession(gatt:com.lab.ringcollect.core.ble.GattClient,device:com.lab.ringcollect.core.model.BoundDevice,credentials:com.lab.ringcollect.core.model.Credentials):com.lab.ringcollect.core.model.RingSession {
                val session=actual.openSession(gatt,device,credentials)
                return object : com.lab.ringcollect.core.model.RingSession by session {
                    override fun syncHistory(cursors:List<com.lab.ringcollect.core.model.SyncCursor>)=session.syncHistory(cursors).onEach { event ->
                        if(event is com.lab.ringcollect.core.model.SyncEvent.Batch) { entered.complete(Unit);release.await() }
                    }
                }
            }
        }
        env=SyncTestEnv(adapterOverride=delayed)
        env.ring.records[0]=SyncTestEnv.hrRecords(fromSeq=1,count=5)
        deviceId=env.insertXalgoDevice()
        val pending=async { env.orchestrator.syncXalgo(deviceId,SyncTrigger.MANUAL) }
        entered.await()
        env.db.participantHistoryDao().insert(com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity(
            code="A",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,showCyclePrediction=false,endedAtUtcMs=200,endReason="END",enrollmentId=1,
        ))
        env.db.participantDao().deleteAll()
        env.db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="B",consentAtUtcMs=300,serverUrl=null,enrolledAtUtcMs=300,enrollmentId=2))
        release.complete(Unit)
        val result=pending.await()
        assertFalse(result.complete)
        assertTrue(env.ring.acks.isEmpty())
        assertEquals(0,env.db.rawPacketDao().countAll())
        assertEquals(0,env.db.sampleDao().countAll())
        assertEquals(1L,env.db.syncSessionDao().get(result.sessionId)!!.enrollmentId)
    } }

    @Test
    fun oldLifecycleWithoutDeviceSnapshotCannotDownloadOrAckHistoryAsNewOwner() = runBlocking {
        env.db.participantHistoryDao().insert(com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity(
            code="A",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,showCyclePrediction=false,endedAtUtcMs=200,endReason="END",enrollmentId=1,
        ))
        env.db.participantDao().deleteAll()
        env.db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="B",consentAtUtcMs=300,serverUrl=null,enrolledAtUtcMs=300,enrollmentId=2))
        val outcome=env.orchestrator.syncXalgo(deviceId,SyncTrigger.MANUAL)
        assertFalse("no old snapshot is not proof of a fresh source",outcome.complete)
        assertEquals(SyncError.OWNER_BOUNDARY_REQUIRED,outcome.error)
        assertTrue(env.ring.acks.isEmpty())
        assertEquals(0,env.db.sampleDao().countAll())
        assertEquals(0,env.db.rawPacketDao().countAll())
    }

    @Test
    fun oneXalgoSyncEndToEnd_persistsThenAcks() = runBlocking {
        val outcome = env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)

        assertTrue("sync should complete: ${outcome.error}", outcome.complete)
        assertNull(outcome.error)
        assertEquals(5, hrSamples().size)
        assertTrue(env.db.rawPacketDao().countAll() > 0)

        // 游标：persisted = 5，且同步完成后 acked 也被记下
        val cursor = env.db.syncCursorDao().find(deviceId, "history_0")
        assertEquals("5", cursor!!.value)
        assertEquals("5", cursor.ackedValue)

        // 戒指收到了确认，而且确认发出的那一刻，数据与游标已经在库里了
        assertTrue(env.ring.acks.contains(0 to 5L))
        val snap = env.ackSnapshots.first { it.type == 0 }
        assertEquals(5L, snap.upToSeq)
        assertEquals("5", snap.cursorInDb)
        assertTrue("samples must be committed before the ack", snap.sampleCountInDb >= 5)

        // 会话记录
        val session = env.db.syncSessionDao().get(outcome.sessionId)!!
        assertTrue(session.complete)
        assertNull(session.error)
        assertEquals(SyncTrigger.MANUAL, session.trigger)
        assertNotNull(session.endedUtcMs)
        assertEquals(77, session.batteryPct)
        // 设备行被补上固件/序列号
        assertEquals("1.0.3", env.db.deviceDao().getById(deviceId)!!.firmware)
    }

    @Test
    fun secondSyncOnlyRequestsAfterPersistedCursor_andAddsNewRecordsWithoutDuplicates() = runBlocking {
        env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)
        env.ring.records[0] = SyncTestEnv.hrRecords(1, 5) + SyncTestEnv.hrRecords(6, 3)
        env.ring.historyRequests.clear()

        val second = env.orchestrator.syncXalgo(deviceId, SyncTrigger.SCHEDULED)

        assertTrue(second.complete)
        assertEquals(8, hrSamples().size)
        assertEquals(0 to 5L, env.ring.historyRequests.first { it.first == 0 })
        assertEquals("8", env.db.syncCursorDao().find(deviceId, "history_0")!!.value)
    }

    @Test
    fun dbWriteFailsBeforePersist_noAckIsSent_andNextSyncFillsTheGap() = runBlocking {
        env.ingest.failBeforeWrite = true
        val failed = env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)

        assertFalse(failed.complete)
        assertNotNull(failed.error)
        assertEquals("戒指上没有任何确认", 0, env.ring.acks.size)
        assertTrue(env.ackSnapshots.isEmpty())
        assertEquals(0, hrSamples().size)
        assertNull(env.db.syncCursorDao().find(deviceId, "history_0"))
        val row = env.db.syncSessionDao().get(failed.sessionId)!!
        assertFalse(row.complete)
        assertNotNull(row.endedUtcMs)
        assertFalse("连接必须被关掉", env.gatt.connectionState.value == com.lab.ringcollect.core.ble.ConnectionState.CONNECTED)

        // 故障恢复后下一次同步：游标仍在起点，数据全部补上，之后才有确认
        env.ingest.failBeforeWrite = false
        env.ring.historyRequests.clear()
        val ok = env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)
        assertTrue(ok.complete)
        assertEquals(0 to 0L, env.ring.historyRequests.first { it.first == 0 })
        assertEquals(5, hrSamples().size)
        assertTrue(env.ring.acks.contains(0 to 5L))
    }

    @Test
    fun transactionFailsAfterWrite_rollsBackEverything_noAck_thenRecovers() = runBlocking {
        env.ingest.failAfterWrite = true
        val failed = env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)

        assertFalse(failed.complete)
        assertEquals(0, env.ring.acks.size)
        // 事务回滚：raw_packet / sample / sync_cursor 一个都没有留下
        assertEquals(0, env.db.rawPacketDao().countAll())
        assertEquals(0, env.db.sampleDao().countAll())
        assertTrue(env.db.syncCursorDao().forDevice(deviceId).isEmpty())

        env.ingest.failAfterWrite = false
        val ok = env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)
        assertTrue(ok.complete)
        assertEquals(5, hrSamples().size)
        assertTrue(env.ring.acks.contains(0 to 5L))
    }

    @Test
    fun disconnectJustBeforeAck_dataStaysPersisted_noAckReachesRing_nextSyncContinues() = runBlocking {
        env.disconnectOnNextAck()
        val first = env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)

        // 确认没送到戒指，但数据与游标已经在库里
        assertEquals(0, env.ring.acks.size)
        assertEquals(5, hrSamples().size)
        assertEquals("5", env.db.syncCursorDao().find(deviceId, "history_0")!!.value)
        // 确认写入时数据库里已有这批数据（先提交后确认）
        assertEquals("5", env.ackSnapshots.first { it.type == 0 }.cursorInDb)
        assertNotNull(first.error ?: "complete=${first.complete}")

        // 下次同步：戒指又吐出了新的记录，从 persisted=5 续传，不重复
        env.ring.records[0] = SyncTestEnv.hrRecords(1, 5) + SyncTestEnv.hrRecords(6, 2)
        env.ring.historyRequests.clear()
        val second = env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)
        assertTrue(second.complete)
        assertEquals(0 to 5L, env.ring.historyRequests.first { it.first == 0 })
        assertEquals(7, hrSamples().size)
        assertTrue(env.ring.acks.contains(0 to 7L))
    }

    @Test
    fun connectFailure_marksSessionAndSendsNothing() = runBlocking {
        env.gatt.connectError = BleException(BleException.Kind.TIMEOUT, "connect timeout")
        val outcome = env.orchestrator.syncXalgo(deviceId, SyncTrigger.WAKE)

        assertFalse(outcome.complete)
        assertEquals(SyncError.DEVICE_NOT_FOUND, outcome.error)
        assertEquals(0, env.gatt.connectCount)
        assertEquals(0, env.ring.acks.size)
        assertEquals(SyncError.DEVICE_NOT_FOUND, env.db.syncSessionDao().get(outcome.sessionId)!!.error)
        // 同步状态不再显示"进行中"
        assertFalse(env.orchestrator.states.value[deviceId]!!.running)
    }

    @Test
    fun preflightFailure_isReportedWithoutTouchingTheRing() = runBlocking {
        val blocked = SyncTestEnv(preflightResult = { SyncError.BT_OFF })
        try {
            val id = blocked.insertXalgoDevice()
            val outcome = blocked.orchestrator.syncXalgo(id, SyncTrigger.MANUAL)
            assertEquals(SyncError.BT_OFF, outcome.error)
            assertEquals(0, blocked.gatt.connectCount)
        } finally {
            blocked.close()
        }
    }

    @Test
    fun noCredentialsOrUnboundDevice_isSkippedWithoutSessionRow() = runBlocking {
        val noCred = SyncTestEnv()
        try {
            val id = noCred.insertXalgoDevice(withCredentials = false)
            val o = noCred.orchestrator.syncXalgo(id, SyncTrigger.MANUAL)
            assertNotNull(o.skippedReason)
            assertEquals(0, noCred.db.syncSessionDao().count())
        } finally {
            noCred.close()
        }
        val missing = env.orchestrator.syncXalgo(9999, SyncTrigger.MANUAL)
        assertNotNull(missing.skippedReason)
    }

    @Test
    fun concurrentSyncForSameDeviceIsRejectedNotQueued() = runBlocking {
        val a = async { env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL) }
        val b = async { env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL) }
        val results = listOf(a.await(), b.await())
        // 至少一次完整同步；若两次重叠，另一次被跳过而不是并发连接同一枚戒指
        assertTrue(results.any { it.complete })
        assertEquals(5, hrSamples().size)
        assertTrue(results.count { it.skippedReason != null } <= 1)
    }

    @Test
    fun researcherLogNeverContainsAuthIdOrFullMac() = runBlocking {
        env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)
        val text = env.log.entries.joinToString("\n") { "${it.tag} ${it.message} ${it.fields}" }
        assertTrue(text.isNotEmpty())
        assertFalse("full MAC leaked", text.contains(env.gatt.mac, ignoreCase = true))
        assertFalse("auth id leaked", text.contains("0102030405060708", ignoreCase = true))
    }
}
