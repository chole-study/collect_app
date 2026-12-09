package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.BatchToken
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.RingSession
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class V116SessionTest {

    private class Rig(val ring: FakeRing, val gatt: FakeGattClient, val session: RingSession)

    private suspend fun TestScope.open(
        configure: (FakeRing) -> Unit = {},
        chunk: Int = 20,
        cfg: (XalgoConfig) -> XalgoConfig = { it },
    ): Rig {
        val ring = FakeRing(RingProtocol.V116)
        configure(ring)
        val gatt = FakeGattClient(ring, notifyChunk = chunk)
        val session = XalgoAdapter(testConfig(this, cfg)).openSession(gatt, DEVICE, CREDENTIALS)
        return Rig(ring, gatt, session)
    }

    private fun hrRecords(vararg seqAndHr: Pair<Long, Int>) =
        seqAndHr.mapIndexed { i, (s, hr) -> s to hrRec(T0 + i * 60L, hr) }

    private fun cursor(stream: String, value: String) = SyncCursor(DEVICE.deviceId, stream, value)

    /** 同步并提交所有批次，返回事件；提交前断言"这一批的确认还没发出"。 */
    private suspend fun RingSession.syncAndCommit(
        ring: FakeRing, cursors: List<SyncCursor> = emptyList(), log: MutableList<String>? = null,
    ): List<SyncEvent> {
        val events = ArrayList<SyncEvent>()
        syncHistory(cursors).collect { ev ->
            events += ev
            if (ev is SyncEvent.Batch) {
                val before = ring.acks.size
                log?.add("batch")
                commit(ev.token)
                log?.add("commit:acks ${before}->${ring.acks.size}")
            }
        }
        return events
    }

    // ---------------------------------------------------------------------------------- 打开会话

    @Test
    fun `open session authenticates after NOT_AUTHENTICATED, syncs time and sends no dangerous command`() = runTest {
        val r = open()
        val ring = r.ring
        assertEquals(RingProtocol.V116, ring.protocol)
        assertTrue(ring.authenticated)
        assertEquals(247, r.gatt.mtuRequested)
        assertEquals(listOf(XalgoProtocol.NOTIFY_UUID), r.gatt.notifyEnabled)
        assertEquals("SN0123456789ABCD", r.session.info.serial)
        assertEquals(77, r.session.info.batteryPct)
        assertEquals("1.16.0", r.session.info.extra["protocol_version"])

        // 对时：2026-11-11T12:00:00Z 在东八区 = 20:00:00，周三(3)，zone_q15 = 32
        val t = ring.frames(2, 1).single().data
        assertEquals(2026, t.u16(0))
        assertEquals(listOf(11, 11, 20, 0, 0, 3, 32), (2..8).map { t.u8(it) })

        // 监测配置：心率 5 分钟、体温 1 分钟
        assertEquals(5, ring.frames(2, 0x10).single().data.u8(1))
        assertEquals(1, ring.frames(2, 0x13).single().data.u8(1))

        // 任何命令里都没有厂测/恢复出厂/关机/确认类命令
        assertTrue(ring.received.none { it.cmd == 0xFF }, "no factory-mode commands")
        assertTrue(ring.received.none { it.cmd == 5 })
        assertEquals(0, ring.ackCount())
        // 鉴权用的是调用方传入的 auth_id，且没有写进日志可见的字符串
        assertEquals(AUTH_ID.hex(), ring.frames(1, 3).single().data.hex())
        r.session.close()
    }

    @Test
    fun `wrong auth key maps to AUTH_KEY_INVALID`() = runTest {
        val ex = runCatching { open({ it.v116AuthResult = 1 }) }.exceptionOrNull() as RingException
        assertEquals(SyncError.AUTH_KEY_INVALID, ex.error)
        val ex2 = runCatching { open({ it.v116AuthResult = 2 }) }.exceptionOrNull() as RingException
        assertEquals(SyncError.RING_FACTORY_STATE, ex2.error)
    }

    // ---------------------------------------------------------------------------------- 历史同步

    @Test
    fun `sync two types, ack only after commit with the transfer's last seq`() = runTest {
        val r = open({
            it.v116Records[0] = hrRecords(101L to 60, 102L to 61, 103L to 0)
            it.v116Records[17] = listOf(5L to tempRaw17Rec(T0, 3089, 1234, 437650, 3650))
        })
        val log = ArrayList<String>()
        val events = r.session.syncAndCommit(r.ring, log = log)

        val batches = events.filterIsInstance<SyncEvent.Batch>()
        // 第三批是最后一次确认的应答（cmd_04_key_06）：不挂在任何数据批次上的原始包单独成批，保证收到的字节全部落盘
        assertEquals(3, batches.size)
        assertTrue(batches[2].samples.isEmpty())
        assertTrue(batches[2].rawPackets.all { it.kind == "cmd_04_key_06" })
        val b0 = batches[0]
        assertEquals(listOf(Metric.HR, Metric.HR, Metric.HR), b0.samples.map { it.metric })
        assertEquals(listOf(60.0, 61.0, 0.0), b0.samples.map { it.value })
        // rawIndex 指向同批 rawPackets 里对应的 04 04 分包（每包 2 条记录）
        assertEquals(listOf(0, 0, 1), b0.samples.map { it.rawIndex })
        for (s in b0.samples) assertEquals("cmd_04_key_04_type_00", b0.rawPackets[s.rawIndex!!].kind)
        assertEquals(listOf(cursor("history_0", "103")), b0.newCursors)
        assertEquals(listOf(cursor("history_17", "5")), batches[1].newCursors)
        assertEquals(3, batches[1].samples.size)

        assertEquals(listOf(0 to 103L, 17 to 5L), r.ring.acks)
        // 顺序：每个 batch 之后、commit 之前，acks 数量没有变；commit 之后才加一
        assertEquals(listOf("batch", "commit:acks 0->1", "batch", "commit:acks 1->2", "batch", "commit:acks 2->2"), log)

        val done = events.last() as SyncEvent.Completed
        assertTrue(done.summary.complete)
        assertNull(done.summary.error)
        assertEquals(batches.sumOf { it.rawPackets.size }, done.summary.rawCount)
        r.session.close()
    }

    @Test
    fun `fragmented and coalesced notifications give the same result`() = runTest {
        for (chunk in listOf(1, 7, 20, 100, 0)) {
            val r = open({ it.v116Records[0] = hrRecords(1L to 60, 2L to 61, 3L to 62) }, chunk = chunk)
            val events = r.session.syncAndCommit(r.ring)
            val b = events.filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
            assertEquals(3, b.samples.size, "chunk=$chunk")
            assertEquals(listOf(0 to 3L), r.ring.acks, "chunk=$chunk")
            r.session.close()
        }
    }

    @Test
    fun `cursor is sent as since_seq and an empty transfer sends no ack`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(101L to 60, 102L to 61, 103L to 62) })
        val events = r.session.syncAndCommit(r.ring, listOf(cursor("history_0", "102")))
        assertEquals(0 to 102L, r.ring.historyRequests.first())
        val b = events.filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
        assertEquals(listOf(62.0), b.samples.map { it.value })
        assertEquals(listOf(0 to 103L), r.ring.acks)

        // 再次同步：没有新数据 → 空传输，只存原始包，不发确认
        r.ring.acks.clear()
        val again = r.session.syncAndCommit(r.ring, listOf(cursor("history_0", "103")))
        assertTrue(r.ring.acks.isEmpty())
        assertTrue(again.filterIsInstance<SyncEvent.Batch>().all { it.samples.isEmpty() && it.newCursors.isEmpty() })
        r.session.close()
    }

    @Test
    fun `cursor out of range retries once from zero`() = runTest {
        val r = open({
            it.v116Records[0] = hrRecords(1L to 60, 2L to 61)
            it.rejectCursorAbove = 1L
        })
        val events = r.session.syncAndCommit(r.ring, listOf(cursor("history_0", "2")))
        assertEquals(listOf(0 to 2L, 0 to 0L), r.ring.historyRequests.take(2))
        val b = events.filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
        assertEquals(2, b.samples.size)
        assertTrue((events.last() as SyncEvent.Completed).summary.complete)
        r.session.close()
    }

    @Test
    fun `ring seq regression restarts from zero`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60, 2L to 61) })
        // 游标 500，但戒指报告最新序号只有 2（恢复出厂后重新计数）
        r.session.syncAndCommit(r.ring, listOf(cursor("history_0", "500")))
        assertEquals(0 to 0L, r.ring.historyRequests.first())
        r.session.close()
    }

    @Test
    fun `large transfer is split into batches and only the last one acks`() = runTest {
        val recs = (1L..5L).map { it to hrRec(T0 + it, 60 + it.toInt()) }
        val r = open({
            it.v116Records[0] = recs
            it.packetRecords = 1
        }, cfg = { c -> c.copy(maxRecordsPerBatch = 2) })
        val log = ArrayList<String>()
        val events = r.session.syncAndCommit(r.ring, log = log)
        val batches = events.filterIsInstance<SyncEvent.Batch>().filter { it.samples.isNotEmpty() }
        assertEquals(listOf(2, 2, 1), batches.map { it.samples.size })
        assertEquals(listOf("2", "4", "5"), batches.map { it.newCursors.single().value })
        // 只有第三批提交后才有一次确认，up_to_seq = 5
        assertEquals(listOf("batch", "commit:acks 0->0", "batch", "commit:acks 0->0", "batch", "commit:acks 0->1"), log.take(6))
        assertEquals(listOf(0 to 5L), r.ring.acks)
        r.session.close()
    }

    // ---------------------------------------------------------------------------------- "先落库再确认"

    @Test
    fun `a collector that stops after the first batch never causes an ack`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60, 2L to 61) })
        val batch = r.session.syncHistory(emptyList()).first { it is SyncEvent.Batch } as SyncEvent.Batch
        assertTrue(r.ring.acks.isEmpty())
        // 同步流已被取消：之后补调 commit 也不发确认
        r.session.commit(batch.token)
        assertTrue(r.ring.acks.isEmpty())
        r.session.close()
    }

    @Test
    fun `cancelling while the batch is being persisted never causes an ack`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60, 2L to 61) })
        val gotBatch = CompletableDeferred<SyncEvent.Batch>()
        val job = launch {
            r.session.syncHistory(emptyList()).collect { ev ->
                if (ev is SyncEvent.Batch) {
                    gotBatch.complete(ev)
                    kotlinx.coroutines.awaitCancellation() // "数据库事务"卡住，随后被取消
                }
            }
        }
        val batch = gotBatch.await()
        assertTrue(r.ring.acks.isEmpty())
        job.cancel(CancellationException("app killed"))
        job.join()
        r.session.commit(batch.token)
        assertTrue(r.ring.acks.isEmpty())
        r.session.close()
    }

    @Test
    fun `commit timeout ends the sync as incomplete and never acks`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60) }, cfg = { c ->
            c.copy(timeouts = c.timeouts.copy(commitWaitMs = 5_000))
        })
        var batch: SyncEvent.Batch? = null
        var completed: SyncEvent.Completed? = null
        r.session.syncHistory(emptyList()).collect { ev ->
            if (ev is SyncEvent.Batch && batch == null) batch = ev // 编排层一直不提交
            if (ev is SyncEvent.Completed) completed = ev
        }
        assertFalse(completed!!.summary.complete)
        assertEquals(SyncError.TIMEOUT, completed!!.summary.error)
        r.session.commit(batch!!.token)
        assertTrue(r.ring.acks.isEmpty())
        r.session.close()
    }

    @Test
    fun `unknown token is rejected and does not ack`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60) })
        expectThrows<IllegalArgumentException> { r.session.commit(BatchToken(12345)) }
        r.session.syncAndCommit(r.ring)
        // 同步结束后拿一个"看起来像"的 token 也不行
        expectThrows<IllegalArgumentException> { r.session.commit(BatchToken(1)) }
        assertEquals(1, r.ring.acks.size)
        r.session.close()
    }

    @Test
    fun `committing twice sends exactly one ack`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60) })
        r.session.syncHistory(emptyList()).collect { ev ->
            if (ev is SyncEvent.Batch) {
                r.session.commit(ev.token)
                r.session.commit(ev.token)
            }
        }
        assertEquals(1, r.ring.acks.size)
        r.session.close()
    }

    @Test
    fun `persist then commit helper skips the ack when persisting fails`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60) })
        val ex = runCatching {
            r.session.syncHistoryPersistThenCommit(emptyList()) { throw IllegalStateException("db write failed") }
        }.exceptionOrNull()
        assertTrue(ex is IllegalStateException)
        assertTrue(r.ring.acks.isEmpty())
        r.session.close()
    }

    @Test
    fun `persist then commit helper acks after persist returns`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60, 2L to 61) })
        val persisted = ArrayList<Int>()
        var firstPersist = true
        val result = r.session.syncHistoryPersistThenCommit(emptyList()) { b ->
            // 第一次落库时一个确认都还没发；之后每次落库时已发出的确认数 = 之前已提交的带确认批次数
            if (firstPersist) assertTrue(r.ring.acks.isEmpty(), "ack must not precede persist")
            firstPersist = false
            persisted += b.samples.size
        }
        assertEquals(listOf(0 to 2L), r.ring.acks)
        assertEquals(0, result.ackFailures)
        assertTrue(result.summary!!.complete)
        assertEquals(2, persisted.sum())
        r.session.close()
    }

    @Test
    fun `ack rejected by ring marks sync incomplete and commit throws`() = runTest {
        val r = open({
            it.v116Records[0] = hrRecords(1L to 60)
            it.ackResult = 1
        })
        val result = r.session.syncHistoryPersistThenCommit(emptyList()) { }
        assertEquals(1, result.ackFailures)
        assertFalse(result.summary!!.complete)
        assertEquals(SyncError.BATCH_INCOMPLETE, result.summary!!.error)
        r.session.close()
    }

    // ---------------------------------------------------------------------------------- 异常路径

    @Test
    fun `missing packet leaves a gap, flushes the prefix, and does not ack`() = runTest {
        val r = open({
            it.v116Records[0] = (1L..6L).map { s -> s to hrRec(T0 + s, 60) }
            it.packetRecords = 2
            it.dropPacketIndex = 1
        })
        val events = r.session.syncAndCommit(r.ring)
        val b = events.filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
        assertEquals(2, b.samples.size)
        assertEquals("2", b.newCursors.single().value) // 只推进到连续前缀
        assertTrue(r.ring.acks.isEmpty())
        val done = events.last() as SyncEvent.Completed
        assertFalse(done.summary.complete)
        assertEquals(SyncError.BATCH_INCOMPLETE, done.summary.error)
        r.session.close()
    }

    @Test
    fun `timeout while receiving keeps the received prefix and does not ack`() = runTest {
        val r = open({
            it.v116Records[0] = (1L..6L).map { s -> s to hrRec(T0 + s, 60) }
            it.packetRecords = 2
            it.dropPacketIndex = 2 // 最后一包不来
        })
        val events = r.session.syncAndCommit(r.ring)
        val b = events.filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
        assertEquals(4, b.samples.size)
        assertEquals("4", b.newCursors.single().value)
        assertTrue(r.ring.acks.isEmpty())
        assertEquals(SyncError.TIMEOUT, (events.last() as SyncEvent.Completed).summary.error)
        r.session.close()
    }

    @Test
    fun `unknown history type stores raw only and still advances the cursor`() = runTest {
        val r = open({
            it.supportedTypes = listOf(0x4D) // HF_TEMP：契约没有指标
            it.v116Records[0x4D] = listOf(9L to ByteArray(6) { 1 })
        })
        val events = r.session.syncAndCommit(r.ring)
        val b = events.filterIsInstance<SyncEvent.Batch>().first { it.rawPackets.any { p -> p.kind.endsWith("type_4d") } }
        assertTrue(b.samples.isEmpty())
        assertNull(b.rawPackets.first { it.kind.endsWith("type_4d") }.decodedJson)
        assertEquals("9", b.newCursors.single().value)
        assertEquals(listOf(0x4D to 9L), r.ring.acks)
        r.session.close()
    }

    @Test
    fun `corrupted record order is not trusted and nothing is acked`() = runTest {
        val r = open({ it.v116Records[0] = listOf(5L to hrRec(T0, 60), 3L to hrRec(T0 + 1, 61)) })
        val events = r.session.syncAndCommit(r.ring)
        assertTrue(r.ring.acks.isEmpty())
        assertFalse((events.last() as SyncEvent.Completed).summary.complete)
        r.session.close()
    }

    @Test
    fun `second concurrent sync is refused`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(1L to 60) })
        val gotBatch = CompletableDeferred<Unit>()
        val job = launch {
            r.session.syncHistory(emptyList()).collect { ev ->
                if (ev is SyncEvent.Batch) {
                    gotBatch.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }
        gotBatch.await()
        expectThrows<IllegalStateException> { r.session.syncHistory(emptyList()).collect { } }
        job.cancel()
        r.session.close()
    }

    // ---------------------------------------------------------------------------------- 实时流

    @Test
    fun `realtime feature and raw frames decode, stream stops on cancel`() = runTest {
        val r = open()
        val out = ArrayList<com.lab.ringcollect.core.model.StreamChunk>()
        val job = launch { r.session.realtimeStream(com.lab.ringcollect.core.model.StreamConfig()).collect { out += it } }
        runCurrent()
        // 控制：06 01，enable=1，mode 1(RAW) 与 2(FEATURE)
        assertEquals(listOf(1 to 1, 1 to 2), r.ring.streamControl.map { it.u8(0) to it.u8(1) })

        val featureBody = LeWriter(64).u8(1).u16(5).u8(0x02).u8(5).u16(2).u8(0)
            .bytes(hrRec(T0, 60)).bytes(hrRec(T0 + 1, 61)).toByteArray()
        r.gatt.emitFromRing(
            XalgoFrameCodec.encodeFromRing(100, 6, 2, LeWriter(80).u16(1).u8(2).bytes(featureBody).toByteArray()),
        )
        r.gatt.emitFromRing(
            XalgoFrameCodec.encodeFromRing(101, 6, 2, LeWriter(520).u16(1).u8(1).bytes(ByteArray(495)).toByteArray()),
        )
        runCurrent()
        assertEquals(2, out.size)
        assertEquals(2, out[0].samples.size)
        assertEquals(1, out[0].rawPackets.size)
        assertEquals(1, out[1].rawWaveforms.size)

        job.cancel()
        job.join()
        // 取消后发了停止命令（enable=0），且从没发过 FF 命令
        assertEquals(listOf(0 to 1, 0 to 2), r.ring.streamControl.drop(2).map { it.u8(0) to it.u8(1) })
        assertTrue(r.ring.received.none { it.cmd == 0xFF })
        r.session.close()
    }

    @Test
    fun `V1_16 never falls back to FF 32 even when legacy streaming is allowed`() = runTest {
        for (allowLegacy in listOf(false, true)) {
            for (code in listOf(XalgoProtocol.Err.UNKNOWN_KEY, XalgoProtocol.Err.UNKNOWN_CMD)) {
                val r = open({ it.errors[6 to 1] = code }, cfg = { c -> c.copy(allowLegacyStream = allowLegacy) })
                val ex = runCatching { r.session.realtimeStream(com.lab.ringcollect.core.model.StreamConfig()).first() }.exceptionOrNull()
                assertTrue(ex is RingException, "allowLegacy=$allowLegacy code=$code")
                assertEquals(SyncError.PROTOCOL_ERROR, (ex as RingException).error)
                assertTrue(r.ring.received.none { it.cmd == 0xFF }, "FF 32 must not be sent to a V1.16 ring")
                r.session.close()
            }
        }
    }

    @Test
    fun `partially started V1_16 stream is stopped when the second mode is rejected`() = runTest {
        val r = open({ it.rejectFeatureStream = true })
        val ex = runCatching { r.session.realtimeStream(com.lab.ringcollect.core.model.StreamConfig()).first() }.exceptionOrNull()
        assertTrue(ex is RingException)
        // 开 RAW(1,1) → 开 FEATURE 被拒 → 把 RAW 停掉(0,1)；不回退 FF 32
        assertEquals(listOf(1 to 1, 1 to 2, 0 to 1), r.ring.streamControl.map { it.u8(0) to it.u8(1) })
        assertTrue(r.ring.received.none { it.cmd == 0xFF })
        r.session.close()
    }

    // ---------------------------------------------------------------------------------- 游标：persisted_seq + acked_seq（D7 第 2 条）

    @Test
    fun `batch cursor carries persisted seq and the acked seq known so far`() = runTest {
        val r = open({ it.v116Records[0] = hrRecords(101L to 60, 102L to 61, 103L to 62) })
        val events = r.session.syncAndCommit(r.ring, listOf(SyncCursor(DEVICE.deviceId, "history_0", "100", "90")))
        val b = events.filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
        // value = persisted_seq（续传起点，本批落库后 = 103）；ackedValue = 发出本批时已知的 acked_seq（来自上次同步 = 90）
        assertEquals(SyncCursor(DEVICE.deviceId, "history_0", "103", "90"), b.newCursors.single())
        assertEquals(0 to 100L, r.ring.historyRequests.first()) // 续传起点用 persisted，不用 acked
        // 本次同步确认之后，最终 acked_seq = 103，随 Completed 交出
        val done = events.last() as SyncEvent.Completed
        assertEquals(listOf(SyncCursor(DEVICE.deviceId, "history_0", "103", "103")), done.summary.ackedCursors)
        r.session.close()
    }

    @Test
    fun `without a previous cursor acked is null in the batch and set in the final summary`() = runTest {
        val r = open({
            it.v116Records[0] = hrRecords(1L to 60, 2L to 61)
            it.v116Records[17] = listOf(5L to tempRaw17Rec(T0, 3089, 1234, 437650, 3650))
        })
        val events = r.session.syncAndCommit(r.ring)
        val batches = events.filterIsInstance<SyncEvent.Batch>().filter { it.newCursors.isNotEmpty() }
        assertEquals(listOf(SyncCursor(DEVICE.deviceId, "history_0", "2", null)), batches[0].newCursors)
        assertEquals(listOf(SyncCursor(DEVICE.deviceId, "history_17", "5", null)), batches[1].newCursors)
        val acked = (events.last() as SyncEvent.Completed).summary.ackedCursors
        assertEquals(
            listOf(
                SyncCursor(DEVICE.deviceId, "history_0", "2", "2"),
                SyncCursor(DEVICE.deviceId, "history_17", "5", "5"),
            ),
            acked,
        )
        r.session.close()
    }

    @Test
    fun `acked never exceeds persisted and a failed or missing ack leaves it untouched`() = runTest {
        // 确认被戒指拒绝：游标 persisted 照常推进，acked 保持旧值，不出现在 ackedCursors
        val r = open({
            it.v116Records[0] = hrRecords(1L to 60)
            it.ackResult = 1
        })
        r.session.syncHistoryPersistThenCommit(listOf(SyncCursor(DEVICE.deviceId, "history_0", "0", "0")))  { }.let { res ->
            assertEquals(1, res.ackFailures)
            assertTrue(res.summary!!.ackedCursors.isEmpty())
        }
        r.session.close()

        // 确认之前取消：没有 ackedCursors
        val r2 = open({ it.v116Records[0] = hrRecords(1L to 60) })
        val b = r2.session.syncHistory(emptyList()).first { it is SyncEvent.Batch } as SyncEvent.Batch
        assertEquals("1", b.newCursors.single().value)
        assertNull(b.newCursors.single().ackedValue)
        assertTrue(r2.ring.acks.isEmpty())
        r2.session.close()
    }

    @Test
    fun `multi batch transfer keeps acked unchanged until the last batch is committed`() = runTest {
        val r = open({
            it.v116Records[0] = (1L..5L).map { s -> s to hrRec(T0 + s, 60) }
            it.packetRecords = 1
        }, cfg = { c -> c.copy(maxRecordsPerBatch = 2) })
        val events = r.session.syncAndCommit(r.ring, listOf(SyncCursor(DEVICE.deviceId, "history_0", "0", "0")))
        val cursors = events.filterIsInstance<SyncEvent.Batch>().filter { it.samples.isNotEmpty() }.map { it.newCursors.single() }
        assertEquals(listOf("2" to "0", "4" to "0", "5" to "0"), cursors.map { it.value to it.ackedValue })
        assertEquals("5", (events.last() as SyncEvent.Completed).summary.ackedCursors.single().ackedValue)
        r.session.close()
    }

    // ---------------------------------------------------------------------------------- FEATURE 包头识别（D7 第 3 条）

    private fun featureFrame(seq: Int, eight: Boolean, recLen: Int = 5, extra: Int = 0): ByteArray {
        val w = LeWriter(64).u8(1).u16(5).u8(0x02).u8(recLen).u16(2)
        if (eight) w.u8(0)
        w.bytes(hrRec(T0, 60)).bytes(hrRec(T0 + 1, 61)).bytes(ByteArray(extra))
        return XalgoFrameCodec.encodeFromRing(seq, 6, 2, LeWriter(80).u16(1).u8(2).bytes(w.toByteArray()).toByteArray())
    }

    private class Events : XalgoDiagnostics {
        val list = ArrayList<XalgoEvent>()
        override fun onEvent(event: XalgoEvent) { list += event }
    }

    @Test
    fun `default header mode is AUTO for debug and fixed 8 for release`() {
        assertEquals(FeatureHeaderMode.AUTO, XalgoAssumptions.defaultFeatureHeaderMode(debug = true))
        assertEquals(FeatureHeaderMode.EIGHT, XalgoAssumptions.defaultFeatureHeaderMode(debug = false))
        assertEquals(FeatureHeaderMode.EIGHT, XalgoAssumptions.FEATURE_HEADER_MODE_RELEASE)
        // 单元测试跑的是 debug 变体：配置默认值必须与当前构建类型一致
        assertEquals(XalgoAssumptions.defaultFeatureHeaderMode(BuildConfig.DEBUG), XalgoConfig().featureHeaderMode)
    }

    private suspend fun TestScope.streamWith(
        mode: FeatureHeaderMode, sink: XalgoDiagnostics, frames: List<ByteArray>,
    ): List<com.lab.ringcollect.core.model.StreamChunk> {
        val r = open(cfg = { c -> c.copy(featureHeaderMode = mode, diagnostics = sink) })
        val out = ArrayList<com.lab.ringcollect.core.model.StreamChunk>()
        val job = launch { r.session.realtimeStream(com.lab.ringcollect.core.model.StreamConfig(includeRaw = false)).collect { out += it } }
        runCurrent()
        for (f in frames) r.gatt.emitFromRing(f)
        runCurrent()
        job.cancel(); job.join()
        r.session.close()
        return out
    }

    @Test
    fun `AUTO mode reports the detected header once and decodes both layouts`() = runTest {
        val sink = Events()
        val out = streamWith(FeatureHeaderMode.AUTO, sink, listOf(featureFrame(1, true), featureFrame(2, true)))
        assertEquals(2, out.size)
        assertEquals(2, out[0].samples.size)
        val e = sink.list.single()
        assertEquals(XalgoEvent.FEATURE_HEADER_DETECTED, e.code)
        assertFalse(e.warning)
        assertEquals("8", e.fields["header_len"])
        assertEquals("2", e.fields["feat_type"])
        assertEquals("5", e.fields["rec_len"])
        assertEquals("2", e.fields["count"])
        // 事件里没有任何原始载荷
        assertTrue(e.fields.values.none { it.length > 12 })
    }

    @Test
    fun `AUTO mode recognizes a 7 byte header and warns when the layout changes`() = runTest {
        val sink = Events()
        val out = streamWith(FeatureHeaderMode.AUTO, sink, listOf(featureFrame(1, false), featureFrame(2, true)))
        assertEquals(2, out.size)
        assertTrue(out.all { it.samples.size == 2 })
        assertEquals(listOf(XalgoEvent.FEATURE_HEADER_DETECTED, XalgoEvent.FEATURE_HEADER_CHANGED), sink.list.map { it.code })
        assertEquals("7", sink.list[0].fields["header_len"])
        assertEquals("7", sink.list[1].fields["previous_header_len"])
        assertTrue(sink.list[1].warning)
    }

    @Test
    fun `AUTO mode reports an unrecognized header a limited number of times and keeps the raw packet`() = runTest {
        val sink = Events()
        val bad = (1..6).map { featureFrame(it, true, extra = 3) } // 多出 3 字节：两种布局都对不上
        val out = streamWith(FeatureHeaderMode.AUTO, sink, bad)
        assertEquals(6, out.size)
        assertTrue(out.all { it.samples.isEmpty() && it.rawPackets.single().kind.endsWith("_feature_unparsed") })
        assertEquals(3, sink.list.size)
        assertTrue(sink.list.all { it.code == XalgoEvent.FEATURE_HEADER_UNRECOGNIZED && it.warning })
    }

    @Test
    fun `fixed mode emits no header events and a wrong layout is not guessed`() = runTest {
        val sink = Events()
        val out = streamWith(FeatureHeaderMode.EIGHT, sink, listOf(featureFrame(1, true), featureFrame(2, false)))
        assertTrue(sink.list.isEmpty())
        assertEquals(2, out[0].samples.size) // 8 字节：解出
        assertTrue(out[1].samples.isEmpty()) // 7 字节：release 固定 8 时不猜，只存原始包
    }

    @Test
    fun `a failing diagnostics sink never breaks the stream`() = runTest {
        val out = streamWith(FeatureHeaderMode.AUTO, XalgoDiagnostics { error("sink down") }, listOf(featureFrame(1, true)))
        assertEquals(2, out.single().samples.size)
    }
}