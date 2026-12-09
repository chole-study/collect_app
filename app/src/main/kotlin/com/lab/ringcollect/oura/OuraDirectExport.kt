package com.lab.ringcollect.oura

import android.content.Context
import com.lab.ringcollect.core.ble.*
import com.lab.ringcollect.core.model.repo.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect

internal class OuraAuthRejected(val result: Int) : IllegalStateException("参考戒指认证未完成，请重新关联设备")

private class ReferenceProtocol(private val gatt: GattClient, private val notifications: Channel<ByteArray>) {
    private var pending = byteArrayOf()
    private suspend fun write(bytes: ByteArray) = gatt.write(OuraService, OuraCommand, bytes, withResponse = true)
    private suspend fun nextFrame(): ByteArray = withTimeout(20_000) {
        while (pending.size < 2 || pending.size < 2 + pending[1].toUByte().toInt()) {
            pending += notifications.receive()
            check(pending.size <= 65536) { "参考戒指响应无法识别" }
        }
        val length = 2 + pending[1].toUByte().toInt()
        pending.copyOfRange(0, length).also { pending = pending.copyOfRange(length, pending.size) }
    }
    private suspend fun awaitFrame(tag: Int, extended: Int? = null): ByteArray = withTimeout(25_000) {
        var frame = nextFrame()
        while (frame[0].toUByte().toInt() != tag || (extended != null && frame.getOrNull(2)?.toUByte()?.toInt() != extended)) frame = nextFrame()
        frame
    }
    private suspend fun authenticate(key: ByteArray): Int {
        write(byteArrayOf(0x2f, 0x01, 0x2b))
        val nonce = awaitFrame(0x2f, 0x2c)
        check(nonce.size == 18) { "参考戒指认证响应不完整" }
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        write(byteArrayOf(0x2f, 0x11, 0x2d) + cipher.doFinal(nonce.copyOfRange(3, 18)))
        return awaitFrame(0x2f, 0x2e).getOrNull(3)?.toUByte()?.toInt() ?: error("参考戒指认证响应不完整")
    }
    suspend fun authorize(key: ByteArray, firstBinding: Boolean, beforeWrite: suspend () -> Unit, rejected: suspend () -> Unit, accepted: suspend () -> Unit) {
        if (firstBinding) {
            if (authenticate(key) != 2) throw OuraAuthRejected(-1)
            beforeWrite()
            val command = byteArrayOf(0x24, 0x10) + key
            try { write(command) } finally { command.fill(0) }
            if (awaitFrame(0x25).getOrNull(2) != 0.toByte()) { rejected(); throw OuraAuthRejected(-1) }
            accepted()
        }
        val code = authenticate(key)
        if (code != 0) throw OuraAuthRejected(code)
    }
    data class Scan(val events: List<ReferenceEvent>, val maximum: Long?)
    suspend fun read(from: Long, collectPayload: Boolean): Scan {
        if (from !in 0..0xffffffffL) unavailable()
        var cursor = from
        var previous = -1L
        var total = 0
        var bytes = 0L
        val events = mutableListOf<ReferenceEvent>()
        try {
        for (batch in 1..512) {
            write(ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
                .put(0x10).put(0x09).putInt(cursor.toInt()).put(0xff.toByte()).putInt(4096).array())
            var highest = cursor - 1
            var remaining: Long? = null
            withTimeout(120_000) {
                while (remaining == null) {
                    val frame = nextFrame()
                    val tag = frame[0].toUByte().toInt()
                    if (tag == 0x11 && frame.size >= 8) remaining = frame.readUInt(4)
                    else if (tag >= 0x41 && frame.size >= 6) {
                        val timestamp = frame.readUInt(2)
                        if (timestamp < previous) unavailable()
                        previous = timestamp
                        highest = maxOf(highest, timestamp)
                        total++; bytes += frame.size
                        if (total > 200_000 || bytes > 16 * 1024 * 1024) unavailable()
                        if (collectPayload && timestamp >= from) events += ReferenceEvent(timestamp, tag, frame.copyOfRange(6, frame.size))
                    }
                }
            }
            if (remaining == 0L) return Scan(events, previous.takeIf { it >= 0 })
            if (highest < cursor || highest >= 0xffffffffL || batch == 512) unavailable()
            cursor = highest + 1
        }
        unavailable()
        } catch (failure: Throwable) {
            events.forEach { it.payload.fill(0) }
            throw failure
        }
    }
}

private fun unavailable(): Nothing = throw ReferenceUnavailableException(ReferenceUnavailableReason.RING_BUFFER_UNALIGNED_OR_RESET)
private suspend fun <T> withReferenceProtocol(
    gatt: GattClient, key: ByteArray, firstBinding: Boolean = false,
    beforeWrite: suspend () -> Unit = {}, rejected: suspend () -> Unit = {}, accepted: suspend () -> Unit = {},
    block: suspend (ReferenceProtocol) -> T,
): T = coroutineScope {
    val frames = Channel<ByteArray>(128)
    val listener = launch(start = CoroutineStart.UNDISPATCHED) {
        gatt.notifications.collect { if (it.characteristic == OuraNotify) frames.send(it.data) }
    }
    try {
        gatt.enableNotify(OuraService, OuraNotify)
        val protocol = ReferenceProtocol(gatt, frames)
        protocol.authorize(key, firstBinding, beforeWrite, rejected, accepted)
        block(protocol)
    } finally { listener.cancel(); frames.cancel(); key.fill(0) }
}

internal suspend fun authenticateReferenceRing(
    gatt: GattClient, key: ByteArray, firstBinding: Boolean = false,
    beforeWrite: suspend () -> Unit = {}, rejected: suspend () -> Unit = {}, accepted: suspend () -> Unit = {},
) = withReferenceProtocol(gatt, key, firstBinding, beforeWrite, rejected, accepted) { Unit }

/** Association is explicit: inspect timestamps only, discard every historical payload. */
internal suspend fun referenceAssociationCursor(gatt: GattClient, key: ByteArray): Long =
    withReferenceProtocol(gatt, key) {
        val maximum = it.read(0, collectPayload = false).maximum ?: unavailable()
        if (maximum >= 0xffffffffL) unavailable()
        maximum + 1
    }

internal suspend fun readReferenceRingEvents(gatt: GattClient, key: ByteArray, scope: ReferenceReadScope?): ReferenceBatch {
    if (scope == null || scope.enrollmentId <= 0 || scope.startCursor == null) { key.fill(0); unavailable() }
    return withReferenceProtocol(gatt, key) { protocol ->
        val scan = protocol.read(requireNotNull(scope.startCursor), collectPayload = true)
        try { validateReferenceBatch(scope, scan.events) }
        finally { scan.events.forEach { it.payload.fill(0) } }
    }
}

internal suspend fun readOuraForJointExport(
    context: Context, request: ReferenceReadRequest, store: ReferencePairingStore,
): ReferenceReadResult {
    val keys = OuraPairingKeys(store, request.enrollmentId)
    return try {
        withTimeout(75_000) {
            suspend fun anchored(slot: String): Boolean {
                val pair = keys.loadForRead(slot) ?: return false
                pair.clear()
                return true
            }
            val eligible = pairedOura(context).mapNotNull { ring ->
                val identity = ring.identity?.let(OuraPairingKeys::identitySlot)
                val slot = when {
                    identity != null && anchored(identity) -> identity
                    anchored(ring.address) -> ring.address
                    else -> return@mapNotNull null
                }
                ring to slot
            }
            if (eligible.size != 1) return@withTimeout ReferenceReadResult.Unavailable(ReferenceUnavailableReason.NOT_BOUND)
            val (ring, slot) = eligible.single()
            val pair = keys.loadForRead(slot) ?: return@withTimeout ReferenceReadResult.Unavailable(ReferenceUnavailableReason.NOT_BOUND)
            val client = AndroidGattClient(context, ring.address, GattTimeouts(serviceDiscoveryMs = 12_000, connectRetries = 0), scannedDevice = ring.device)
            try {
                client.connect(22_000)
                val batch = readReferenceRingEvents(client, pair.key.copyOf(), ReferenceReadScope(request.enrollmentId, pair.startCursor, pair.lastSeenCursor))
                // Store enforces the still-current consenting owner after BLE returns.
                keys.save(slot, ReferencePairing(pair.key, pair.startCursor, batch.lastCursor))
                ReferenceReadResult.Available(batch)
            } finally {
                pair.clear()
                withContext(NonCancellable) { runCatching { client.disconnect() } }
            }
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        ReferenceReadResult.Unavailable(ReferenceUnavailableReason.READ_FAILED)
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (error: ReferenceUnavailableException) { ReferenceReadResult.Unavailable(error.reason) }
    catch (_: Exception) { ReferenceReadResult.Unavailable(ReferenceUnavailableReason.READ_FAILED) }
}

private fun ByteArray.readUInt(offset: Int): Long = ByteBuffer.wrap(this, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toUInt().toLong()
