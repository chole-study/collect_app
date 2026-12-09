package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.ble.ConnectionState
import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.ble.Notification
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingSession
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Independent firmware receiver: read the first u8 type/status/today exactly as the shipped C parser. */
class Legacy23HistoryRequestTest {
    private class Firmware(val legacy23: Boolean = true) {
        val requests = mutableListOf<XalgoFrame>()
        val history = mutableMapOf<Pair<Int, Int>, ByteArray>()
        var silentDetails = false
        var silentOne: Pair<Int, Int>? = null
        var deletes = 0
        var announcedHistoryDays = 1
        var stepsPayload = LeWriter(16).u32(NOW_MS / 1000).u32(0).u32(0).u32(0).toByteArray()
        private val monitoring = mutableMapOf<Int, ByteArray>()
        private fun reply(frame: XalgoFrame, data: ByteArray = byteArrayOf()) =
            XalgoFrameCodec.encodeFromRing(frame.seq, frame.cmd, frame.key, data)
        fun receive(frame: XalgoFrame): List<ByteArray> {
            requests += frame
            return when (frame.cmd to frame.key) {
                1 to 1 -> listOf(reply(frame, ByteArray(31).also { it[0] = 1 }))
                3 to 0x21 -> {
                    val old = "SYNTHETIC-SN-001".toByteArray(Charsets.US_ASCII).copyOf(16) + "9.99.30".toByteArray()
                    listOf(reply(frame, if (legacy23) old else byteArrayOf(1) + old))
                }
                3 to 0x20 -> listOf(reply(frame, LeWriter(4).u16(4000).u8(80).u8(0).toByteArray()))
                3 to 0x24 -> listOf(reply(frame, stepsPayload))
                4 to 2 -> {
                    val data = LeWriter(40)
                    (if (legacy23) Legacy23History.TYPES else XalgoAssumptions.V115_TYPES).sorted().forEach { type ->
                        data.u8(if (history.containsKey(type to 1)) announcedHistoryDays else 0).u32(0)
                    }
                    listOf(reply(frame, data.toByteArray()))
                }
                4 to 3 -> listOf(reply(frame))
                4 to 4 -> historyReply(frame)
                else -> if (frame.cmd == 2) {
                    monitoring[frame.key] = frame.data.copyOf()
                    listOf(reply(frame, byteArrayOf(1)))
                } else if (frame.cmd == 3 && monitoring.containsKey(frame.key)) listOf(reply(frame, monitoring.getValue(frame.key).copyOf(8))) else emptyList()
            }
        }
        private fun historyReply(frame: XalgoFrame): List<ByteArray> {
            if (frame.data.size < (if (legacy23) 3 else 6)) return emptyList()
            // No exact-length shortcut: a malformed old 6-byte request reaches this C-style
            // receiver, whose status byte is data[1] == 0, so it sends no history response.
            val type = if (legacy23) frame.data.u8(0) else frame.data.u32(0).toInt()
            val status = frame.data.u8(if (legacy23) 1 else 4)
            val today = frame.data.u8(if (legacy23) 2 else 5)
            if (status == 2) { deletes++; return emptyList() }
            if (status != 1 || silentDetails || silentOne == (type to today)) return emptyList()
            val payload = history[type to today] ?: byteArrayOf(type.toByte(), 0, 0, 0)
            if (!legacy23) return listOf(reply(frame, payload))
            // Shipped firmware emits a standalone day header followed by untyped body packets.
            val packets = if (payload.size >= 12) listOf(payload.copyOfRange(0, 12)) +
                payload.copyOfRange(12, payload.size).asList().chunked(1024).map { it.toByteArray() }
                else listOf(payload)
            return packets.mapIndexed { index, bytes -> XalgoFrameCodec.encodeFromRing(index, frame.cmd, frame.key, bytes) }
        }
    }

    private class Wire(val firmware: Firmware) : GattClient {
        override val mac = DEVICE.mac!!
        private val incoming = MutableSharedFlow<Notification>(extraBufferCapacity = 4096)
        private val state = MutableStateFlow(ConnectionState.CONNECTED)
        private val assembler = FrameAssembler()
        override val connectionState get() = state
        override val notifications get() = incoming.asSharedFlow()
        override suspend fun connect(timeoutMs: Long) { state.value = ConnectionState.CONNECTED }
        override suspend fun requestMtu(mtu: Int) = mtu
        override suspend fun enableNotify(service: UUID, characteristic: UUID) { }
        override suspend fun disconnect() { state.value = ConnectionState.DISCONNECTED }
        override suspend fun write(service: UUID, characteristic: UUID, data: ByteArray, withResponse: Boolean) {
            check(service == XalgoProtocol.SERVICE_UUID && characteristic == XalgoProtocol.WRITE_UUID && !withResponse)
            assembler.feed(data, NOW_MS).filterIsInstance<FrameEvent.Frame>().forEach { frame ->
                firmware.receive(frame.frame).forEach { response ->
                    response.asList().chunked(20).forEach { part ->
                        check(incoming.tryEmit(Notification(XalgoProtocol.NOTIFY_UUID, part.toByteArray(), NOW_MS)))
                    }
                }
            }
        }
    }

    private suspend fun TestScope.open(firmware: Firmware, deleteAck: Boolean = false): RingSession =
        XalgoAdapter(testConfig(this) { it.copy(v115TimestampMode = V115TimestampMode.UTC, v115SendDeleteAck = deleteAck) })
            .openSession(Wire(firmware), DEVICE, CREDENTIALS)
    private suspend fun collect(session: RingSession): List<SyncEvent> {
        val events = mutableListOf<SyncEvent>()
        session.syncHistory(emptyList()).collect { event ->
            events += event
            if (event is SyncEvent.Batch) session.commit(event.token)
        }
        return events
    }
    // Existing assertions concern historical records; cumulative GET snapshots are tested separately.
    private fun samples(events: List<SyncEvent>) = events.filterIsInstance<SyncEvent.Batch>().flatMap { it.samples }.filter { it.metric != Metric.STEPS }
    private fun raw(events: List<SyncEvent>) = events.filterIsInstance<SyncEvent.Batch>().flatMap { it.rawPackets }
    private fun summary(events: List<SyncEvent>) = events.filterIsInstance<SyncEvent.Completed>().single().summary
    private fun hr() = v115Frame(0, listOf((T0 - T0 % 86_400) to listOf(hrRec(T0, 72))))

    @Test fun exact23FirmwareReceivesThreeByteReadsAndProducesDecodedHeartRate() = runTest {
        val f = Firmware().apply { history[0 to 1] = hr() }
        val session = open(f)
        for (kind in listOf("heart_rate", "spo2", "skin_temp")) {
            assertEquals("CONFIRMED", session.info.extra["monitor_$kind"])
        }
        try {
            val events = collect(session)
            val requests = f.requests.filter { it.cmd == 4 && it.key == 4 }
            assertTrue(requests.isNotEmpty())
            assertTrue(requests.all { it.data.size == 3 && it.data.u8(1) == 1 && it.data.u8(2) in 0..1 })
            assertEquals(Metric.HR, samples(events).single().metric)
            assertEquals(72.0, requireNotNull(samples(events).single().value))
            assertEquals(T0 * 1000L, samples(events).single().tsUtcMs)
            assertTrue(raw(events).any { it.kind.contains("type_00") && it.decodedJson != null })
            assertTrue(summary(events).complete); assertNull(summary(events).error)
            assertEquals(0, f.deletes)
        } finally { session.close() }
    }

    @Test fun explicitFourByteEmptyRepliesAreARealSuccessfulZeroSampleResult() = runTest {
        val f = Firmware(); val session = open(f)
        try {
            val events = collect(session)
            assertTrue(summary(events).complete); assertNull(summary(events).error); assertTrue(samples(events).isEmpty())
            val history = raw(events).filter { it.kind.startsWith("cmd_04_key_04_type_") }
            assertEquals(Legacy23History.TYPES.size, history.size)
            assertTrue(history.all { it.payload.size == 4 && it.payload.u8(1) == 0 })
            assertEquals(0, f.deletes)
        } finally { session.close() }
    }

    @Test fun controlRepliesAloneCannotMasqueradeAsSuccessfulHistorySync() = runTest {
        val f = Firmware().apply { silentDetails = true }; val session = open(f)
        try {
            val events = collect(session)
            assertFalse(summary(events).complete); assertEquals(SyncError.TIMEOUT, summary(events).error)
            assertTrue(raw(events).isNotEmpty(), "Control/diagnostic raw must still be retained")
            assertTrue(raw(events).none { it.kind.startsWith("cmd_04_key_04_type_") })
            assertTrue(samples(events).isEmpty()); assertEquals(0, f.deletes)
        } finally { session.close() }
    }

    @Test fun missingOneRequiredReplyIsIncompleteEvenWhenOtherTypesHaveSamples() = runTest {
        val f = Firmware().apply { history[0 to 1] = hr(); silentOne = 3 to 0 }; val session = open(f)
        try {
            val events = collect(session)
            assertEquals(1, samples(events).size)
            assertFalse(summary(events).complete); assertEquals(SyncError.TIMEOUT, summary(events).error)
            assertEquals(0, f.deletes)
        } finally { session.close() }
    }

    @Test fun typed24V115KeepsItsOriginalSixByteReadEncoding() = runTest {
        val f = Firmware(legacy23 = false).apply { history[0 to 1] = hr() }; val session = open(f)
        try {
            val events = collect(session)
            val requests = f.requests.filter { it.cmd == 4 && it.key == 4 }
            assertTrue(requests.isNotEmpty())
            assertTrue(requests.all { it.data.size == 6 && it.data.u8(4) == 1 && it.data.u8(5) in 0..1 })
            assertEquals(1, samples(events).size); assertTrue(summary(events).complete)
        } finally { session.close() }
    }

    @Test fun malformedLegacyHistoryIsIncompleteAndItsRawIsPreserved() = runTest {
        val malformed = byteArrayOf(0, 1, 0, 0, 1)
        val f = Firmware().apply { history[0 to 1] = malformed }; val session = open(f)
        try {
            val events = collect(session)
            assertFalse(summary(events).complete)
            assertEquals(SyncError.PROTOCOL_ERROR, summary(events).error)
            assertTrue(raw(events).any { it.payload.contentEquals(malformed) })
            assertEquals(0, f.deletes)
        } finally { session.close() }
    }

    @Test fun fewerHistoryDaysThanAnnouncedIsIncompleteEvenWithAValidEmptyFrame() = runTest {
        val empty = byteArrayOf(0, 0, 0, 0)
        val f = Firmware().apply { history[0 to 1] = empty }; val session = open(f)
        try {
            val events = collect(session)
            assertFalse(summary(events).complete)
            assertEquals(SyncError.BATCH_INCOMPLETE, summary(events).error)
            assertTrue(raw(events).any { it.payload.contentEquals(empty) })
            assertEquals(0, f.deletes)
        } finally { session.close() }
    }

    @Test fun enablingOldDeleteOptionCannotActivateAnUnverifiedLegacy23DeletePath() = runTest {
        val f = Firmware().apply { history[0 to 1] = hr() }; val session = open(f, deleteAck = true)
        try {
            val events = collect(session)
            assertEquals(1, samples(events).size); assertTrue(summary(events).complete)
            assertTrue(summary(events).ackedCursors.isEmpty())
            assertEquals(0, f.deletes)
            assertTrue(f.requests.filter { it.cmd == 4 && it.key == 4 }
                .all { it.data.size == 3 && it.data.u8(1) == 1 })
        } finally { session.close() }
    }

    @Test fun currentStepsSnapshotUsesRealRawAndKeepsZeroAsAValidValue() = runTest {
        for (value in listOf(0L, 123L)) {
            val f = Firmware().apply { stepsPayload = LeWriter(16).u32(NOW_MS / 1000).u32(value).u32(0).u32(0).toByteArray() }
            val session = open(f)
            try {
                val events = collect(session)
                val batch = events.filterIsInstance<SyncEvent.Batch>().single { b -> b.samples.any { it.metric == Metric.STEPS } }
                val sample = batch.samples.single()
                assertEquals(value.toDouble(), requireNotNull(sample.value))
                assertEquals(CurrentStepsSnapshot.SEQ, sample.seq); assertEquals(0,sample.rawIndex)
                assertArrayEquals(f.stepsPayload,batch.rawPackets[0].payload)
                assertTrue(sample.extraJson!!.contains("\"cumulative\":true"))
                assertTrue(summary(events).complete)
            } finally { session.close() }
        }
    }

    @Test fun twoAnnouncedDaysButOneReceivedDayKeepsSamplesAndReportsIncompleteCoverage() = runTest {
        val f = Firmware().apply { history[0 to 1] = hr(); announcedHistoryDays = 2 }
        val session = open(f)
        try {
            val events = collect(session)
            assertFalse(summary(events).complete); assertEquals(SyncError.BATCH_INCOMPLETE,summary(events).error)
            assertEquals(1,samples(events).size)
            assertTrue(raw(events).any { it.decodedJson?.contains("incomplete_day_coverage") == true })
            assertTrue(raw(events).any { it.payload.contentEquals(hr().copyOfRange(12,hr().size)) })
            assertEquals(0,f.deletes); assertTrue(summary(events).ackedCursors.isEmpty())
        } finally { session.close() }
    }

    @Test fun malformedOrInvalidTimestampSnapshotIsPreservedAndFailsSync() = runTest {
        for (payload in listOf(ByteArray(15),LeWriter(16).u32(0).u32(12).u32(0).u32(0).toByteArray())) {
            val f = Firmware().apply { stepsPayload = payload }; val session = open(f)
            try {
                val events = collect(session)
                assertFalse(summary(events).complete); assertEquals(SyncError.PROTOCOL_ERROR,summary(events).error)
                assertTrue(events.filterIsInstance<SyncEvent.Batch>().flatMap { it.samples }.none { it.metric == Metric.STEPS })
                assertTrue(raw(events).any { it.kind == "cmd_03_key_24_current_steps" && it.payload.contentEquals(payload) })
            } finally { session.close() }
        }
    }
}
