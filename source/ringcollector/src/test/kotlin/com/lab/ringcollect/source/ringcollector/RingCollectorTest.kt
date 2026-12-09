package com.lab.ringcollect.source.ringcollector

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.zip.ZipInputStream

class RingCollectorTest {
    private val device = DeviceProfile(
        serial = "RING",
        address = "00:11:22:33:44:55",
        name = "lab-ring",
        firmware = "1",
        hardware = "HW",
    )

    private val fitted = ElectrodeReport(
        fitCheckCompleted = true,
        channels = listOf(ElectrodeChannel("鼻托", ElectrodeLevel.GREEN)),
    )

    @Test
    fun `collection does not start until electrodes are confirmed`() {
        val collector = RingCollector(device)
        val started = collector.startRun(
            ElectrodeReport(fitCheckCompleted = false, channels = fitted.channels),
            hostMs = 10L,
        )
        assertTrue(started is StartRun.Blocked)
        assertEquals(0L, collector.cursor)
        assertEquals(0, collector.runCount)
    }

    @Test
    fun `cursor advances only after a full batch transaction succeeds`() {
        val collector = started()
        val token = collector.offerBatch(batch(start = 0, next = 100, bytesLeft = 40))
        collector.commit(token, transactionSucceeded = false)
        assertEquals(0L, collector.cursor)
        assertEquals(0, eventCount(collector.exportZip()))

        val again = collector.offerBatch(batch(start = 0, next = 100, bytesLeft = 40))
        collector.commit(again, transactionSucceeded = true)
        assertEquals(100L, collector.cursor)
        assertEquals(1, eventCount(collector.exportZip()))
    }

    @Test
    fun `a batch that does not continue the cursor is rejected`() {
        val collector = started()
        assertThrows<IllegalArgumentException> {
            collector.offerBatch(batch(start = 5, next = 10, bytesLeft = 1))
        }
        assertEquals(0L, collector.cursor)
    }

    @Test
    fun `an incomplete batch is rejected and does not move the cursor`() {
        val collector = started()
        assertThrows<IllegalArgumentException> {
            collector.offerBatch(batch(start = 0, next = 10, bytesLeft = 1, complete = false))
        }
        assertEquals(0L, collector.cursor)
    }

    @Test
    fun `interrupted run is not a full drain and keeps the last committed cursor`() {
        val collector = started()
        val token = collector.offerBatch(batch(start = 0, next = 80, bytesLeft = 20))
        collector.commit(token, transactionSucceeded = true)
        collector.finishRun(RunStatus.INTERRUPTED, hostMs = 50L, error = "operation_failed")
        assertEquals(80L, collector.cursor)
        assertFalse(collector.fullDrain)
        val runs = text(collector.exportZip(), "runs.jsonl")
        assertTrue(runs.contains("\"status\":\"interrupted\""))
        assertTrue(runs.contains("operation_failed"))
    }

    @Test
    fun `complete run drains only when the last batch has nothing left`() {
        val partial = started()
        partial.commit(partial.offerBatch(batch(start = 0, next = 10, bytesLeft = 5)), true)
        partial.finishRun(RunStatus.COMPLETE, hostMs = 20L)
        assertFalse(partial.fullDrain)

        val done = started()
        done.commit(done.offerBatch(batch(start = 0, next = 10, bytesLeft = 0)), true)
        done.finishRun(RunStatus.COMPLETE, hostMs = 20L)
        assertTrue(done.fullDrain)
    }

    @Test
    fun `scenes are timestamps and do not trim committed events`() {
        val collector = started()
        collector.commit(collector.offerBatch(batch(start = 0, next = 10, bytesLeft = 0)), true)
        collector.openScene("电极确认", 30L)
        val openZip = collector.exportZip()
        assertEquals(1, eventCount(openZip))
        assertTrue(text(openZip, "scenes.jsonl").contains("\"end_ms\":null"))
        collector.closeScene(40L)
        val closed = text(collector.exportZip(), "scenes.jsonl")
        assertTrue(closed.contains("\"end_ms\":40"))
        assertEquals(1, eventCount(collector.exportZip()))
    }

    @Test
    fun `secret frames stay out of the export and events bin roundtrips`() {
        val collector = started()
        val event = IncomingEvent(tag = 97, ringDs = 57088L, body = "chg".toByteArray(), eventName = "ref", hostMs = 1_700_000_000_000L)
        collector.commit(
            collector.offerBatch(
                IncomingBatch(
                    startCursor = 0,
                    nextCursor = 3,
                    events = listOf(event),
                    packets = listOf(
                        IncomingPacket("RX", "aa", hostMs = 1L, secret = true),
                        IncomingPacket("TX", "bb", hostMs = 2L),
                    ),
                    bytesLeft = 0,
                    hostMs = 2L,
                ),
            ),
            true,
        )
        val zip = collector.exportZip()
        val packets = text(zip, "packets.jsonl")
        assertFalse(packets.contains("aa"))
        assertTrue(packets.contains("bb"))
        val frames = RingFrame.decode(bytes(zip, "events.bin"))
        assertEquals(1, frames.size)
        assertEquals(97, frames[0].tag)
        assertEquals(57088L, frames[0].ringDs)
        assertEquals("chg", frames[0].body.decodeToString())
        val manifest = text(zip, "manifest.json")
        assertFalse(manifest.contains("export_completed.json"))
        assertTrue(text(zip, "export_completed.json").contains("\"completed\":true"))
    }

    private fun started(): RingCollector {
        val collector = RingCollector(device)
        val started = collector.startRun(fitted, hostMs = 1L)
        assertTrue(started is StartRun.Started)
        return collector
    }

    private fun batch(start: Long, next: Long, bytesLeft: Long, complete: Boolean = true) = IncomingBatch(
        startCursor = start,
        nextCursor = next,
        events = listOf(IncomingEvent(tag = 67, ringDs = 1L, body = byteArrayOf(1), eventName = "e", hostMs = 1L)),
        bytesLeft = bytesLeft,
        complete = complete,
        hostMs = 1L,
    )

    private fun eventCount(zip: ByteArray): Int =
        text(zip, "events.jsonl").lineSequence().count { it.isNotBlank() }

    private fun text(zip: ByteArray, name: String): String = bytes(zip, name).decodeToString()

    private fun bytes(zip: ByteArray, name: String): ByteArray {
        ZipInputStream(zip.inputStream()).use { input ->
            var entry = input.nextEntry
            while (entry != null) {
                if (entry.name == name) return input.readBytes()
                entry = input.nextEntry
            }
        }
        error("missing $name")
    }
}
