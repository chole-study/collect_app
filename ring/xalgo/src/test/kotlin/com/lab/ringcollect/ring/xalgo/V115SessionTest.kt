package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingSession
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.SyncEvent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class V115SessionTest {

    private val dayTs = T0 - T0 % 86_400

    /** 删除确认默认关闭（D7 第 1 条）；需要验证"发送路径"的测试显式打开。 */
    private val ackOn: (XalgoConfig) -> XalgoConfig = { it.copy(v115SendDeleteAck = true) }

    private class Rig(val ring: FakeRing, val gatt: FakeGattClient, val session: RingSession)

    private suspend fun TestScope.open(
        configure: (FakeRing) -> Unit = {},
        cfg: (XalgoConfig) -> XalgoConfig = { it },
    ): Rig {
        val ring = FakeRing(RingProtocol.V115)
        configure(ring)
        val gatt = FakeGattClient(ring)
        return Rig(ring, gatt, XalgoAdapter(testConfig(this, cfg)).openSession(gatt, DEVICE, CREDENTIALS))
    }

    private suspend fun Rig.syncAndCommit(): List<SyncEvent> {
        val events = ArrayList<SyncEvent>()
        session.syncHistory(emptyList()).collect { ev ->
            events += ev
            if (ev is SyncEvent.Batch) {
                val before = ring.v115Acks.size
                // 提交前：这一批的删除确认绝不能已经发出
                assertEquals(before, ring.v115Acks.size)
                session.commit(ev.token)
            }
        }
        return events
    }

    private val hrFrame get() = v115Frame(0, listOf(dayTs to listOf(hrRec(T0, 60), hrRec(T0 + 60, 61))))

    @Test
    fun `open uses 01 01 and hours for time zone`() = runTest {
        val r = open()
        assertEquals(1, r.ring.frames(1, 1).size)
        assertTrue(r.ring.frames(1, 3).isEmpty())
        assertEquals(AUTH_ID.hex(), r.ring.frames(1, 1).single().data.copyOfRange(1, 17).hex())
        assertEquals(0, r.ring.frames(1, 1).single().data.u8(0)) // phone_type 0 = Android
        assertEquals(8, r.ring.frames(2, 1).single().data.u8(8)) // zone 按小时
        assertEquals("UTC", r.session.info.extra["timestamp_mode"])
        assertTrue(r.ring.received.none { it.cmd == 0xFF })
        r.session.close()
    }

    @Test
    fun `timestamp mode is detected as local when the ring reports local time`() = runTest {
        val r = open({ it.v115TimestampOffset = 8 * 3600 })
        assertEquals("LOCAL", r.session.info.extra["timestamp_mode"])
        r.ring.v115DayCounts = mapOf(0 to 1)
        r.ring.v115Data[0 to 1] = listOf(v115Frame(0, listOf(dayTs to listOf(hrRec(T0 + 8 * 3600, 60)))))
        val b = r.syncAndCommit().filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
        assertEquals(T0 * 1000, b.samples.single().tsUtcMs)
        r.session.close()
    }

    @Test
    fun `delete ack is sent only after commit and only for the committed type`() = runTest {
        val r = open({
            it.v115DayCounts = mapOf(0 to 1)
            it.v115Data[0 to 1] = listOf(hrFrame)
        }, cfg = ackOn)
        val log = ArrayList<String>()
        var seenBatch = false
        r.session.syncHistory(emptyList()).collect { ev ->
            if (ev is SyncEvent.Batch && ev.samples.isNotEmpty()) {
                seenBatch = true
                assertTrue(r.ring.v115Acks.isEmpty(), "no delete ack before commit")
                assertEquals(2, ev.samples.size)
                assertEquals(listOf(0, 0), ev.samples.map { it.rawIndex })
                assertEquals(Metric.HR, ev.samples[0].metric)
                assertEquals("history_0", ev.newCursors.single().stream)
                assertEquals((T0 + 60).toString(), ev.newCursors.single().value)
                r.session.commit(ev.token)
                assertEquals(listOf(0), r.ring.v115Acks)
                log += "acked"
            } else if (ev is SyncEvent.Batch) {
                r.session.commit(ev.token)
            }
        }
        assertTrue(seenBatch)
        assertEquals(listOf("acked"), log)
        assertEquals(listOf(0), r.ring.v115Acks)
        // 今日数据（today=0）永远不删除：没有任何 status=2 且 today=0 的请求
        assertTrue(r.ring.frames(4, 4).none { it.data.u8(4) == 2 && it.data.u8(5) == 0 })
        r.session.close()
    }

    @Test
    fun `nothing is deleted when the collector never commits`() = runTest {
        val r = open({
            it.v115DayCounts = mapOf(0 to 1)
            it.v115Data[0 to 1] = listOf(hrFrame)
        }, cfg = ackOn)
        val batch = r.session.syncHistory(emptyList()).first { it is SyncEvent.Batch } as SyncEvent.Batch
        r.session.commit(batch.token)
        assertTrue(r.ring.v115Acks.isEmpty())
        assertTrue(r.ring.frames(4, 4).none { it.data.u8(4) == 2 })
        r.session.close()
    }

    @Test
    fun `truncated frame withholds the delete ack but keeps the raw bytes`() = runTest {
        val bad = v115Frame(3, listOf(dayTs to listOf(tempRec(T0, 3650), tempRec(T0 + 1, 3651))))
        val r = open({
            it.v115DayCounts = mapOf(3 to 1)
            it.v115Data[3 to 1] = listOf(bad.copyOf(bad.size - 3))
        }, cfg = ackOn)
        val events = r.syncAndCommit()
        assertTrue(r.ring.v115Acks.isEmpty())
        val b = events.filterIsInstance<SyncEvent.Batch>().first { b -> b.rawPackets.any { it.kind.contains("type_03") } }
        val raw = b.rawPackets.first { it.kind.contains("type_03") }
        assertEquals(bad.size - 3, raw.payload.size)
        assertNull(raw.decodedJson)
        r.session.close()
    }

    @Test
    fun `fewer days than reported withholds the ack`() = runTest {
        val r = open({
            it.v115DayCounts = mapOf(0 to 2)
            it.v115Data[0 to 1] = listOf(hrFrame) // 只来了 1 天
        }, cfg = ackOn)
        r.syncAndCommit()
        assertTrue(r.ring.v115Acks.isEmpty())
        r.session.close()
    }

    @Test
    fun `delete ack is off by default, data is stored and cursor is persisted but never acked`() = runTest {
        assertFalse(XalgoAssumptions.V115_SEND_DELETE_ACK)
        assertFalse(XalgoConfig().v115SendDeleteAck)
        val r = open({
            it.v115DayCounts = mapOf(0 to 1)
            it.v115Data[0 to 1] = listOf(hrFrame)
        })
        val events = r.syncAndCommit()
        val b = events.filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
        assertEquals(2, b.samples.size)
        assertEquals(SyncCursor(DEVICE.deviceId, "history_0", (T0 + 60).toString(), null), b.newCursors.single())
        assertTrue(r.ring.v115Acks.isEmpty())
        assertTrue(r.ring.frames(4, 4).none { it.data.u8(4) == 2 })
        assertTrue((events.last() as SyncEvent.Completed).summary.ackedCursors.isEmpty())
        r.session.close()
    }

    @Test
    fun `delete ack can be switched on by config and then reports acked cursor`() = runTest {
        val r = open({
            it.v115DayCounts = mapOf(0 to 1)
            it.v115Data[0 to 1] = listOf(hrFrame)
        }, cfg = ackOn)
        val events = r.syncAndCommit()
        assertEquals(listOf(0), r.ring.v115Acks)
        val acked = (events.last() as SyncEvent.Completed).summary.ackedCursors.single()
        assertEquals(SyncCursor(DEVICE.deviceId, "history_0", (T0 + 60).toString(), (T0 + 60).toString()), acked)
        r.session.close()
    }

    @Test
    fun `legacy stream can be disabled for V1_15`() = runTest {
        val r = open(cfg = { c -> c.copy(allowLegacyStream = false) })
        val ex = runCatching { r.session.realtimeStream(com.lab.ringcollect.core.model.StreamConfig()).first() }.exceptionOrNull()
        assertTrue(ex is com.lab.ringcollect.core.model.RingException)
        assertTrue(r.ring.received.none { it.cmd == 0xFF })
        r.session.close()
    }

    @Test
    fun `raw only type 4 is stored without decoding and acked after commit`() = runTest {
        val frame = byteArrayOf(4, 1, 0, 0, 1, 2, 3, 4, 5, 6)
        val r = open({
            it.v115DayCounts = mapOf(4 to 1)
            it.v115Data[4 to 1] = listOf(frame)
        }, cfg = ackOn)
        val events = r.syncAndCommit()
        val b = events.filterIsInstance<SyncEvent.Batch>().first { b -> b.rawPackets.any { it.kind.contains("type_04") } }
        assertTrue(b.samples.isEmpty())
        assertNull(b.rawPackets.first { it.kind.contains("type_04") }.decodedJson)
        assertEquals(listOf(4), r.ring.v115Acks)
        r.session.close()
    }

    @Test
    fun `realtime stream on V1_15 uses FF 32 only`() = runTest {
        val r = open()
        val out = ArrayList<com.lab.ringcollect.core.model.StreamChunk>()
        val job = launch { r.session.realtimeStream(com.lab.ringcollect.core.model.StreamConfig()).collect { out += it } }
        runCurrent()
        val ff = r.ring.received.filter { it.cmd == 0xFF }
        assertEquals(listOf(0x32), ff.map { it.key })
        assertEquals(1, ff.single().data.u8(0))
        assertEquals(0x3F, ff.single().data.u32(1).toInt())
        r.gatt.emitFromRing(XalgoFrameCodec.encodeFromRing(9, 0xFF, 0x32, ByteArray(1) + ByteArray(495)))
        runCurrent()
        assertEquals(1, out.size)
        assertEquals(com.lab.ringcollect.core.model.WaveformKind.XALGO_SLEEP_RAW, out[0].rawWaveforms.single().kind)
        job.cancel()
        job.join()
        assertEquals(listOf(0x32, 0x32), r.ring.received.filter { it.cmd == 0xFF }.map { it.key })
        assertEquals(0, r.ring.received.last { it.cmd == 0xFF }.data.u8(0)) // 停止
        assertTrue(r.ring.received.none { it.cmd == 0xFF && it.key == 0x01 })
        r.session.close()
    }

    @Test
    fun `today data is re-requested without a delete and uses its own raw kind`() = runTest {
        val r = open({
            it.v115DayCounts = emptyMap()
            it.v115Data[0 to 0] = listOf(v115Frame(0, listOf(dayTs to listOf(hrRec(T0, 70)))))
        })
        val events = r.syncAndCommit()
        val b = events.filterIsInstance<SyncEvent.Batch>().first { it.samples.isNotEmpty() }
        assertTrue(b.rawPackets.first().kind.endsWith("_today"))
        assertTrue(b.newCursors.isEmpty()) // today=0 不推进游标
        assertTrue(r.ring.v115Acks.isEmpty())
        r.session.close()
    }
}
