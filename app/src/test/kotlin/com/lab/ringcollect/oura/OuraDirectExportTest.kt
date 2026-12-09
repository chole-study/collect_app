package com.lab.ringcollect.oura

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.ble.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class OuraDirectExportTest {
    private class Ring(
        val times: List<Long> = listOf(1), val factory: Boolean = false, val rejectBinding: Boolean = false,
    ) : GattClient {
        var bound = false
        var readCursor: Long? = null
        var writes = 0
        override val mac = "00:11:22:33:44:55"
        override val connectionState = MutableStateFlow(ConnectionState.CONNECTED)
        override val notifications = MutableSharedFlow<Notification>(extraBufferCapacity = 16)
        override suspend fun connect(timeoutMs: Long) = Unit
        override suspend fun requestMtu(mtu: Int) = mtu
        override suspend fun enableNotify(service: UUID, characteristic: UUID) = Unit
        override suspend fun disconnect() = Unit
        override suspend fun write(service: UUID, characteristic: UUID, data: ByteArray, withResponse: Boolean) {
            writes++
            val frame = when {
                data[0] == 0x2f.toByte() && data[2] == 0x2b.toByte() -> byteArrayOf(0x2f, 16, 0x2c) + ByteArray(15) { 1 }
                data[0] == 0x2f.toByte() && data[2] == 0x2d.toByte() -> byteArrayOf(0x2f, 2, 0x2e, if (factory && !bound) 2 else 0)
                data[0] == 0x24.toByte() -> { bound = !rejectBinding; byteArrayOf(0x25, 1, if (rejectBinding) 1 else 0) }
                else -> {
                    readCursor = java.nio.ByteBuffer.wrap(data, 2, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toUInt().toLong()
                    times.fold(byteArrayOf()) { all, tick -> all + java.nio.ByteBuffer.allocate(6).order(java.nio.ByteOrder.LITTLE_ENDIAN).put(0x41).put(4).putInt(tick.toInt()).array() } +
                        byteArrayOf(0x11, 6, 0, 0, 0, 0, 0, 0)
                }
            }
            notifications.emit(Notification(OuraNotify, frame, 1000))
        }
    }
    @Test fun unscopedReadMustNotProduceEvenAnInMemoryArchive() = runBlocking {
        val ring = Ring()
        val key = ByteArray(16) { 7 }
        val result = runCatching { readReferenceRingEvents(ring, key, scope = null) }
        assertTrue("A read without an enrollment anchor must be unavailable", result.isFailure)
        assertEquals(0, ring.writes)
        assertArrayEquals(ByteArray(16), key)
    }
    @Test fun scopedReadKeepsDeviceTimeAndNeverClaimsUtc() = runBlocking {
        val result = readReferenceRingEvents(Ring(), ByteArray(16) { 7 }, com.lab.ringcollect.core.model.repo.ReferenceReadScope(3, 1))
        assertEquals(3L, result.enrollmentId)
        assertEquals(1L, result.events.single().deviceTimestamp)
        assertEquals("unverified", result.utcAlignment)
    }

    @Test fun reassociationDiscardsHistoryAndAnchorsAfterLastDeviceTick() = runBlocking {
        assertEquals(2L, referenceAssociationCursor(Ring(), ByteArray(16) { 7 }))
    }

    @Test fun anchoredReadRequestsTheAnchorAndFiltersAnyOlderReturnedEvents() = runBlocking {
        val ring = Ring(listOf(9, 10, 11))
        val result = readReferenceRingEvents(ring, ByteArray(16), com.lab.ringcollect.core.model.repo.ReferenceReadScope(3, 10))
        assertEquals(10L, ring.readCursor)
        assertEquals(listOf(10L, 11L), result.events.map { it.deviceTimestamp })
    }
    @Test fun resetAndBackwardFramesFailClosedAndClearAuthenticationKey() = runBlocking {
        for (ring in listOf(Ring(listOf(12, 11)), Ring(listOf(9)), Ring(emptyList()))) {
            val key = ByteArray(16) { 7 }
            val result = runCatching { readReferenceRingEvents(ring, key, com.lab.ringcollect.core.model.repo.ReferenceReadScope(3, 10, 12)) }
            val error = result.exceptionOrNull() as com.lab.ringcollect.core.model.repo.ReferenceUnavailableException
            assertEquals(com.lab.ringcollect.core.model.repo.ReferenceUnavailableReason.RING_BUFFER_UNALIGNED_OR_RESET, error.reason)
            assertArrayEquals(ByteArray(16), key)
        }
    }
    @Test fun factoryBindingCommitsAnchorOnlyAfterAcknowledgment() = runBlocking {
        val order = mutableListOf<String>()
        authenticateReferenceRing(Ring(factory = true), ByteArray(16), firstBinding = true,
            beforeWrite = { order += "pending" }, rejected = { order += "rejected" }, accepted = { order += "anchor-zero" })
        assertEquals(listOf("pending", "anchor-zero"), order)
        order.clear()
        val result = runCatching { authenticateReferenceRing(Ring(factory = true, rejectBinding = true), ByteArray(16), firstBinding = true,
            beforeWrite = { order += "pending" }, rejected = { order += "rejected" }, accepted = { order += "anchor-zero" }) }
        assertTrue(result.isFailure)
        assertEquals(listOf("pending", "rejected"), order)
    }
    @Test fun associationCannotWrapMaximumDeviceCounter() = runBlocking {
        val result = runCatching { referenceAssociationCursor(Ring(listOf(0xffffffffL)), ByteArray(16)) }
        assertTrue(result.exceptionOrNull() is com.lab.ringcollect.core.model.repo.ReferenceUnavailableException)
    }

}
