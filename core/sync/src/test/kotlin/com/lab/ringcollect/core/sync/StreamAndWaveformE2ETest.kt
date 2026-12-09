package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.StreamChunk
import com.lab.ringcollect.core.model.WaveformChunk
import com.lab.ringcollect.core.model.WaveformKind
import com.lab.ringcollect.core.model.repo.SyncTrigger
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 夜间实时流：缓冲冲刷、波形文件、与历史同步的互斥/抢占。适配器用桩（不涉及戒指协议）。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class StreamAndWaveformE2ETest {

    private val waveHostMs = 1_700_000_000_000L
    private val wavePayload = ByteArray(40) { it.toByte() }
    private lateinit var env: SyncTestEnv
    private lateinit var stub: StubRingAdapter
    private var deviceId = 0L

    @Before
    fun setUp() {
        // 新建的内存库里第一个设备 id 恒为 1
        stub = StubRingAdapter(
            listOf(
                StreamChunk(
                    rawPackets = listOf(RawPacket(deviceId = 1, hostUtcMs = waveHostMs, kind = "stream_feature", deviceTs = null, payload = byteArrayOf(7), decoderVersion = "t")),
                    samples = listOf(Sample(deviceId = 1, metric = Metric.HR, tsUtcMs = waveHostMs, value = 58.0, rawIndex = 0)),
                    rawWaveforms = listOf(WaveformChunk(1, WaveformKind.XALGO_SLEEP_RAW, waveHostMs, wavePayload)),
                ),
            ),
        )
        env = SyncTestEnv(adapterOverride = stub)
        deviceId = env.insertXalgoDevice()
        assertEquals(1L, deviceId)
    }

    @After
    fun tearDown() {
        runBlocking { env.orchestrator.applyStreamPolicy(false) }
        env.close()
    }

    private fun streaming() = env.orchestrator.streamingDevices.value.contains(deviceId)

    @Test
    fun stoppingTheStream_flushesBufferedDataAndWaveformFileInOneTransaction() {
        runBlocking { env.orchestrator.applyStreamPolicy(true) }
        awaitUntil(what = "stream connected") { streaming() }
        runBlocking { env.orchestrator.applyStreamPolicy(false) }
        awaitUntil(what = "stream stopped") { !streaming() }

        runBlocking {
            assertEquals(1, env.db.sampleDao().listInRange(0, Long.MAX_VALUE).count { it.metric == Metric.HR })
            assertEquals(1, env.db.rawPacketDao().countAll())
            val wf = env.db.waveformFileDao().inRange(0, Long.MAX_VALUE).single()
            assertEquals(WaveformKind.XALGO_SLEEP_RAW, wf.kind)
            assertEquals(1, wf.recordCount)
            val file = File(env.context.filesDir, wf.path)
            assertTrue("waveform file exists: ${wf.path}", file.exists())
            // 记录格式：u64 host_utc_ms LE | u32 len LE | payload
            val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(waveHostMs, buf.getLong())
            assertEquals(wavePayload.size, buf.getInt())
            val payload = ByteArray(wavePayload.size).also { buf.get(it) }
            assertTrue(payload.contentEquals(wavePayload))
            assertFalse(buf.hasRemaining())
            // 会话行：触发来源 STREAM，已结束
            val session = env.db.syncSessionDao().listInRange(0, Long.MAX_VALUE).single()
            assertEquals(SyncTrigger.STREAM, session.trigger)
            assertNotNull(session.endedUtcMs)
            assertTrue(session.complete)
            assertEquals(1, session.sampleCount)
        }
    }

    @Test
    fun scheduledSyncDoesNotInterruptTheStream_butManualSyncPausesAndResumesIt() {
        runBlocking { env.orchestrator.applyStreamPolicy(true) }
        awaitUntil(what = "stream connected") { streaming() }
        val opensBefore = stub.openCount

        val scheduled = runBlocking { env.orchestrator.syncXalgo(deviceId, SyncTrigger.SCHEDULED) }
        assertNotNull(scheduled.skippedReason)
        assertEquals(0, stub.historyCount)
        assertTrue("stream untouched", streaming())

        val manual = runBlocking { env.orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL) }
        assertTrue(manual.complete)
        assertEquals(1, stub.historyCount)

        // 同步结束后，夜间窗口仍然有效 → 流自动恢复
        awaitUntil(what = "stream resumed") { streaming() && stub.openCount > opensBefore + 1 }
        // 先停流，等最终冲刷落库，tearDown 才能安全关库
        runBlocking { env.orchestrator.applyStreamPolicy(false) }
        awaitUntil(what = "stream stopped") { !streaming() }
    }

    @Test
    fun waveformWriter_groupsByUtcHour_andKeepsEarlierImmutableSegments() {
        val w = WaveformWriter(env.context)
        val hour = 3_600_000L
        val t0 = 1_700_000_000_000L / hour * hour
        val first = w.append(
            listOf(
                WaveformChunk(5, WaveformKind.XALGO_PPG_RAW, t0 + 10, byteArrayOf(1, 2, 3)),
                WaveformChunk(5, WaveformKind.XALGO_PPG_RAW, t0 + 20, byteArrayOf(4)),
                WaveformChunk(5, WaveformKind.XALGO_PPG_RAW, t0 + hour + 5, byteArrayOf(9)),
            ),
            1,
        )
        assertEquals(2, first.size)
        val h0 = first.first { it.firstHostUtcMs == t0 + 10 }
        assertEquals(2, h0.addedRecords)
        assertEquals((12 + 3 + 12 + 1).toLong(), h0.fileBytes)

        val again = w.append(listOf(WaveformChunk(5, WaveformKind.XALGO_PPG_RAW, t0 + 30, byteArrayOf(5, 5))), 1)
        assertTrue(h0.path != again.single().path)
        assertEquals(14L, again.single().fileBytes)
        assertEquals(h0.fileBytes, File(env.context.filesDir, h0.path).length())
        assertTrue(h0.path.startsWith("waveform/1/xalgo/5/"))
    }
    private fun pendingTails() = File(env.context.filesDir,"stream_pending").listFiles().orEmpty().filter { it.name.endsWith(".tail") }

    @Test fun committedNullTimestampTailIsNotDuplicatedAcrossRestartButNextBatchIsKept() {
        env.orchestrator.afterStreamCommit = { error("kill after Room commit before WAL removal") }
        runBlocking { env.orchestrator.applyStreamPolicy(true) }
        awaitUntil(what="durable tail") { pendingTails().isNotEmpty() }
        runBlocking { env.orchestrator.applyStreamPolicy(false) }
        runBlocking { assertEquals(1,env.db.rawPacketDao().countAll()) }
        assertEquals(1,pendingTails().size)
        val restarted = env.newOrchestrator()
        assertTrue(runBlocking { restarted.syncXalgo(deviceId,SyncTrigger.MANUAL) }.complete)
        assertTrue("local WAL ledger must never reach hardware",stub.historyCursors.none { it.stream.startsWith("app_stream_tail_") })
        runBlocking {
            assertEquals(1,env.db.rawPacketDao().countAll())
            val stream=env.db.syncSessionDao().listInRange(0,Long.MAX_VALUE).single { it.trigger==SyncTrigger.STREAM }
            assertEquals(1,stream.rawCount)
            assertEquals(1,stream.sampleCount)
        }
        assertTrue(pendingTails().isEmpty())
        runBlocking { restarted.applyStreamPolicy(true) }
        awaitUntil(what="independent batch persisted") { pendingTails().isNotEmpty() }
        runBlocking { restarted.applyStreamPolicy(false) }
        runBlocking { assertEquals(2,env.db.rawPacketDao().countAll()) }
        assertTrue(pendingTails().isEmpty())
    }

    @Test fun failedFinalRoomCommitIsNotSuccessAndSurvivesOrchestratorRestart() {
        env.ingest.failAfterWrite=true
        runBlocking { env.orchestrator.applyStreamPolicy(true) }
        awaitUntil(what="durable tail") { pendingTails().isNotEmpty() }
        runBlocking { env.orchestrator.applyStreamPolicy(false) }
        runBlocking {
            val failed=env.db.syncSessionDao().listInRange(0,Long.MAX_VALUE).single()
            assertFalse(failed.complete);assertNotNull(failed.error)
            assertEquals(0,env.db.sampleDao().countAll())
            assertEquals(1,pendingTails().size)
        }
        env.ingest.failAfterWrite=false
        val restarted=env.newOrchestrator()
        val result=runBlocking { restarted.syncXalgo(deviceId,SyncTrigger.MANUAL) }
        assertTrue(result.complete)
        runBlocking {
            assertEquals(1,env.db.sampleDao().countAll())
            assertEquals(1,env.db.rawPacketDao().countAll())
            assertEquals(1,env.db.waveformFileDao().inRange(0,Long.MAX_VALUE).single().recordCount)
        }
        assertTrue(pendingTails().isEmpty())
    }

    @Test fun failedFinalWaveformWriteRetainsTheTailAndRetriesOnNextSync() {
        val blocker=File(env.context.filesDir,"waveform/1/xalgo/1/xalgo_sleep_raw")
        blocker.parentFile!!.mkdirs();assertTrue(blocker.createNewFile())
        try {
            runBlocking { env.orchestrator.applyStreamPolicy(true) }
            awaitUntil(what="durable tail") { pendingTails().isNotEmpty() }
            runBlocking { env.orchestrator.applyStreamPolicy(false) }
            runBlocking { assertFalse(env.db.syncSessionDao().listInRange(0,Long.MAX_VALUE).single().complete) }
            assertEquals(1,pendingTails().size)
            assertTrue(blocker.delete())
            val result=runBlocking { env.newOrchestrator().syncXalgo(deviceId,SyncTrigger.MANUAL) }
            assertTrue(result.complete)
            runBlocking { assertEquals(1,env.db.sampleDao().countAll()) }
            assertTrue(pendingTails().isEmpty())
        } finally { blocker.delete() }
    }

    @Test fun journalRoundTripPreservesRawIndexBytesAndRejectsAnotherOwner() {
        val journal=StreamTailJournal(File(env.context.filesDir,"roundtrip_journal"))
        val buffer=SyncOrchestrator.ChunkBuffer()
        val raw=RawPacket(1,hostUtcMs=waveHostMs,kind="tail",payload=byteArrayOf(1,2),decoderVersion="t")
        buffer.add(StreamChunk(rawPackets=listOf(raw),samples=listOf(Sample(1,Metric.HR,waveHostMs,value=60.0,rawIndex=0)),
            rawWaveforms=listOf(WaveformChunk(1,WaveformKind.XALGO_SLEEP_RAW,waveHostMs,wavePayload))))
        journal.save(1,1,123,buffer)
        val restored=StreamTailJournal(File(env.context.filesDir,"roundtrip_journal")).load(1,1).single()
        assertEquals(raw,restored.buffer.raws.single())
        assertEquals(0,restored.buffer.samples.single().rawIndex)
        assertTrue(restored.buffer.waves.single().payload.contentEquals(wavePayload))
        assertTrue(journal.load(2,1).isEmpty())
        journal.remove(1,1,123)
    }

    @Test fun journalRecoversAtomicBackupAndDoesNotDeleteCorruptTail() {
        val root=File(env.context.filesDir,"backup_journal")
        val journal=StreamTailJournal(root)
        val b=SyncOrchestrator.ChunkBuffer()
        b.add(StreamChunk(rawPackets=listOf(RawPacket(1,hostUtcMs=1,kind="tail",payload=byteArrayOf(7),decoderVersion="t"))))
        journal.save(1,1,123,b)
        val base=File(root,"1_1_123.tail")
        assertTrue(base.renameTo(File(root,"1_1_123.tail.bak")))
        assertEquals(7,journal.load(1,1).single().buffer.raws.single().payload.single().toInt())
        journal.remove(1,1,123)
        val bad=File(root,"1_1_124.tail");bad.writeBytes(byteArrayOf(0,0,0,0))
        try { journal.load(1,1);org.junit.Assert.fail("Corruption must fail explicitly") }
        catch (expected:Exception) { assertTrue(bad.exists()) }
        assertTrue(bad.delete())
    }

    @Test fun restartReusesDurableOrphanWhenCrashPrecedesJournalMetadataUpdate() {
        env.waveforms.afterDurableWrite={ throw java.io.IOException("injected crash after fsync before journal metadata") }
        runBlocking { env.orchestrator.applyStreamPolicy(true) }
        awaitUntil(what="durable tail") { pendingTails().isNotEmpty() }
        runBlocking { env.orchestrator.applyStreamPolicy(false) }
        val root=File(env.context.filesDir,"waveform/1/xalgo/1/xalgo_sleep_raw")
        val before=root.listFiles().orEmpty().filter { it.name.endsWith(".bin") }
        assertEquals(1,before.size)
        val original=before.single().readBytes()
        runBlocking { assertEquals(0,env.db.waveformFileDao().inRange(0,Long.MAX_VALUE).size) }
        env.waveforms.afterDurableWrite={}
        val result=runBlocking { env.newOrchestrator().syncXalgo(deviceId,SyncTrigger.MANUAL) }
        assertTrue(result.complete)
        val after=root.listFiles().orEmpty().filter { it.name.endsWith(".bin") }
        assertEquals(listOf(before.single().name),after.map { it.name })
        assertTrue(original.contentEquals(after.single().readBytes()))
        runBlocking { assertEquals(1,env.db.waveformFileDao().inRange(0,Long.MAX_VALUE).single().recordCount) }
        assertTrue(pendingTails().isEmpty())
    }

    @Test fun eachCommittedStreamBufferUsesANewImmutableWaveformBatchToken() {
        val buffer=SyncOrchestrator.ChunkBuffer()
        val a=buffer.batchToken
        buffer.clear()
        assertTrue("A new batch must never overwrite the previous file",a!=buffer.batchToken)
        val writer=WaveformWriter(env.context)
        val first=writer.append(listOf(WaveformChunk(1,WaveformKind.XALGO_SLEEP_RAW,waveHostMs,byteArrayOf(1))),1,a).single()
        val second=writer.append(listOf(WaveformChunk(1,WaveformKind.XALGO_SLEEP_RAW,waveHostMs+1,byteArrayOf(2))),1,buffer.batchToken).single()
        assertTrue(first.path!=second.path)
        assertEquals(1,File(env.context.filesDir,first.path).readBytes().last().toInt())
        assertEquals(2,File(env.context.filesDir,second.path).readBytes().last().toInt())
    }

    @Test fun corruptedJournalBodyCannotBeReplayedAsValidData() {
        val root=File(env.context.filesDir,"checksum_journal")
        val journal=StreamTailJournal(root)
        val b=SyncOrchestrator.ChunkBuffer()
        b.add(StreamChunk(rawPackets=listOf(RawPacket(1,hostUtcMs=1,kind="tail",payload=byteArrayOf(7),decoderVersion="t"))))
        journal.save(1,1,125,b)
        val f=File(root,"1_1_125.tail");val bytes=f.readBytes()
        bytes[bytes.size-33]=(bytes[bytes.size-33].toInt() xor 1).toByte();f.writeBytes(bytes)
        try { journal.load(1,1);org.junit.Assert.fail("corrupt body must not be replayed") }
        catch (expected:IllegalStateException) { assertTrue(expected.message!!.contains("checksum"));assertTrue(f.exists()) }
        assertTrue(f.delete())
    }

    @Test fun rebindPausesActiveStreamAndLogsRunIdAndFirstChunk() {
        runBlocking { env.orchestrator.applyStreamPolicy(true) }
        awaitUntil(what = "stream connected and first chunk logged") {
            streaming() && env.log.entries.any { it.tag == "stream" && it.message == "stream first chunk" }
        }
        val firstChunkLog = env.log.entries.first { it.tag == "stream" && it.message == "stream first chunk" }
        assertNotNull(firstChunkLog.fields["run_id"])
        assertNotNull(firstChunkLog.fields["first_chunk_ms"])

        var streamingDuringBind = true
        runBlocking {
            env.orchestrator.withBindExclusive(env.gatt.mac) {
                streamingDuringBind = streaming()
            }
        }
        assertFalse("active stream must be paused before binding the same ring", streamingDuringBind)
        awaitUntil(what = "stream resumed after bind") { streaming() }
        runBlocking { env.orchestrator.applyStreamPolicy(false) }
        awaitUntil(what = "stream stopped") { !streaming() }
    }

    private fun recoveryRepairsMissingOrTruncatedSegment(delete: Boolean) {
        env.ingest.failAfterWrite=true
        runBlocking { env.orchestrator.applyStreamPolicy(true) }
        awaitUntil(what="durable tail") { pendingTails().isNotEmpty() }
        runBlocking { env.orchestrator.applyStreamPolicy(false) }
        val root=File(env.context.filesDir,"waveform/1/xalgo/1/xalgo_sleep_raw")
        val f=root.listFiles().orEmpty().single { it.name.endsWith(".bin") }
        val original=f.readBytes()
        if (delete) assertTrue(f.delete()) else f.writeBytes(byteArrayOf(1,2))
        env.ingest.failAfterWrite=false
        val result=runBlocking { env.newOrchestrator().syncXalgo(deviceId,SyncTrigger.MANUAL) }
        assertTrue(result.complete)
        assertTrue(original.contentEquals(f.readBytes()))
        runBlocking { assertEquals(1,env.db.waveformFileDao().inRange(0,Long.MAX_VALUE).single().recordCount) }
        assertTrue(pendingTails().isEmpty())
    }
    @Test fun recoveryRebuildsMissingBinBeforeItCanIndexAndDeleteTheWal() = recoveryRepairsMissingOrTruncatedSegment(true)
    @Test fun recoveryRepairsTruncatedBinBeforeItCanReportComplete() = recoveryRepairsMissingOrTruncatedSegment(false)

    @Test fun journalRefusesNestedForeignDevicesOnSaveAndOnLoadWithoutDeletingEvidence() {
        val root=File(env.context.filesDir,"owner_journal")
        val journal=StreamTailJournal(root)
        val badBuffers=listOf(
            SyncOrchestrator.ChunkBuffer().also { it.waves+=WaveformChunk(2,WaveformKind.XALGO_SLEEP_RAW,1,byteArrayOf(7)) },
            SyncOrchestrator.ChunkBuffer().also { it.raws+=RawPacket(1,hostUtcMs=1,kind="foreign",payload=byteArrayOf(7),decoderVersion="t",enrollmentId=2) },
            SyncOrchestrator.ChunkBuffer().also { it.samples+=Sample(1,Metric.HR,1,value=60.0,enrollmentId=2) },
            SyncOrchestrator.ChunkBuffer().also { it.waveUpdates=listOf(WaveformFileUpdate(1,WaveformKind.XALGO_SLEEP_RAW,"waveform/2/foreign",1,1,1,1,2)) },
        )
        for (bad in badBuffers) {
            try { journal.save(1,1,126,bad);org.junit.Assert.fail("nested foreign owner/device must be refused") }
            catch (expected:IllegalArgumentException) { assertFalse(File(root,"1_1_126.tail").exists()) }
        }
        val good=SyncOrchestrator.ChunkBuffer()
        good.add(StreamChunk(rawPackets=listOf(RawPacket(1,hostUtcMs=1,kind="tail",payload=byteArrayOf(7),decoderVersion="t"))))
        journal.save(1,1,127,good)
        val f=File(root,"1_1_127.tail");val original=f.readBytes()
        val body=original.copyOfRange(0,original.size-32)
        // Header, owner/device/session, token length/token and raw count precede raw.deviceId.
        ByteBuffer.wrap(body).putLong(76,2)
        val changed=body+java.security.MessageDigest.getInstance("SHA-256").digest(body)
        f.writeBytes(changed)
        try { journal.load(1,1);org.junit.Assert.fail("foreign raw device must not replay") }
        catch (expected:IllegalArgumentException) { assertTrue(changed.contentEquals(f.readBytes())) }
        assertTrue(f.delete())
    }

}
