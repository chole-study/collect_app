package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.model.WaveformKind
import com.lab.ringcollect.core.model.ApolloR18Protocol
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** V1.15 PDF §2.255.50.1 pp55–56; V1.16 §8 reuses the same RAW body.
 * The listed fields total 494 B although the PDF names 495 B. Match the adapter's strict 495 B
 * acceptance and preserve the unassigned trailing byte in the opaque waveform, without guessing it.
 * ACC output is signed raw int16 counts, never guessed physical units. No offline 0x51 support.
 */
internal class RawAccelerometerExport(private val input: ExportBuildInput, private val ownIds: Set<Long>) {
    data class Point(val deviceId: Long, val sessionId: Int, val sampleIndex: Long, val tsUtcMs: Long, val x: Int, val y: Int, val z: Int, val version: Int = 1)
    private data class PacketKey(val device: Long, val session: Int, val index: Long, val timestamp: Long, val count: Int, val version: Int)
    var hadUnsupportedPacket: Boolean = false
        private set

    /** Stream per-record, keep only packet identities for retransmit dedup (not a night of 25Hz objects). */
    fun points(fromUtcMs: Long, throughUtcMs: Long): Sequence<Point> = sequence {
        hadUnsupportedPacket = false
        val seen = hashMapOf<PacketKey, String>()
        val lastPointByDevice = hashMapOf<Long, Long>()
        val root = input.filesRoot.canonicalFile.toPath()
        for (wave in input.waveformFiles.filter { it.deviceId in ownIds && it.kind == WaveformKind.XALGO_SLEEP_RAW }
            .sortedBy { it.startUtcMs }) {
            val file = File(input.filesRoot, wave.path).canonicalFile
            require(file.toPath().startsWith(root)) { "RAW waveform path escapes export root" }
            require(wave.bytes >= 0 && file.isFile && file.length() >= wave.bytes) { "Committed RAW waveform missing or truncated" }
            var remaining = wave.bytes.toLong()
            var records = 0
            DataInputStream(file.inputStream().buffered()).use { stream ->
                while (remaining > 0) {
                    require(remaining >= 12) { "Truncated RAW waveform record header" }
                    val header = ByteArray(12).also(stream::readFully)
                    val payloadSize = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(8)
                    remaining -= 12
                    require(payloadSize >= 0 && payloadSize.toLong() <= remaining) { "Truncated RAW waveform payload" }
                    if (payloadSize !in listOf(495,ApolloR18Protocol.STREAM_RAW_BYTES)) {
                        var discard = payloadSize.toLong()
                        while (discard > 0) {
                            val skipped = stream.skip(discard)
                            require(skipped > 0) { "Truncated RAW waveform payload" }
                            discard -= skipped
                        }
                        hadUnsupportedPacket = true
                    } else {
                        val payload = ByteArray(payloadSize).also(stream::readFully)
                        val points = decode(payload, wave.deviceId)
                        if (points == null) hadUnsupportedPacket = true
                        else if (points.isNotEmpty()) {
                            val first = points.first()
                            val key = PacketKey(wave.deviceId, first.sessionId, first.sampleIndex, first.tsUtcMs, points.size,first.version)
                            val axes=ByteBuffer.allocate(points.size*6).order(ByteOrder.LITTLE_ENDIAN)
                            points.forEach { axes.putShort(it.x.toShort());axes.putShort(it.y.toShort());axes.putShort(it.z.toShort()) }
                            val digest = java.security.MessageDigest.getInstance("SHA-256")
                                .digest(axes.array()).joinToString("") { "%02x".format(it) }
                            val old = seen.putIfAbsent(key, digest)
                            require(old == null || old == digest) { "Conflicting RAW accelerometer packet identity" }
                            if (old == null) {
                                require(first.tsUtcMs > (lastPointByDevice[wave.deviceId] ?: Long.MIN_VALUE)) {
                                    "RAW accelerometer clock is non-monotonic"
                                }
                                lastPointByDevice[wave.deviceId] = points.last().tsUtcMs
                                for (point in points) if (point.tsUtcMs in fromUtcMs..throughUtcMs) yield(point)
                            }
                        }
                    }
                    remaining -= payloadSize
                    records++
                }
            }
            require(records == wave.recordCount) { "RAW waveform record count differs from committed metadata" }
        }
    }

    private fun decode(payload: ByteArray, device: Long): List<Point>? {
        if (payload.size == ApolloR18Protocol.STREAM_RAW_BYTES) {
            val r=ApolloR18Protocol.streamRaw(payload) ?: return null
            if(r.timestamp < 1_577_836_800L) return null
            return r.points.mapIndexed { i,p -> Point(device,requireNotNull(r.session),requireNotNull(r.sampleIndex)+i,
                r.timestamp*1000+p.offsetMs,p.x,p.y,p.z,2) }
        }
        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        if ((payload[0].toInt() and 255) != 1) return null
        val count = payload[16].toInt() and 255
        val temps = payload[17].toInt() and 255
        val anchor = b.getInt(7).toLong() and 0xffffffffL
        if (count !in 0..25 || temps !in 0..2 || anchor < 1_577_836_800L) return null
        // Parent window selection below handles valid packet clocks without using host receipt time as sample time.
        val session = b.getShort(1).toInt() and 65535
        val index = b.getInt(11).toLong() and 0xffffffffL
        return List(count) { i ->
            val offset = 320 + i * 6
            Point(device, session, index + i, anchor * 1000 + i * 40L,
                b.getShort(offset).toInt(), b.getShort(offset + 2).toInt(), b.getShort(offset + 4).toInt())
        }
    }
}
