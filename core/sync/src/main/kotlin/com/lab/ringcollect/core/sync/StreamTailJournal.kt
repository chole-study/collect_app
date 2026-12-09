package com.lab.ringcollect.core.sync

import android.util.AtomicFile
import com.lab.ringcollect.core.model.*
import java.io.*
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Private, versioned write-ahead tail. No credentials or export archive is stored here. */
internal class StreamTailJournal(private val root: File) {
    data class Tail(val owner: Long, val device: Long, val session: Long, val buffer: SyncOrchestrator.ChunkBuffer)
    private fun file(owner: Long, device: Long, session: Long): File = File(root, "${owner}_${device}_${session}.tail").also {
        require(it.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Stream journal path outside owner root" }
    }
    fun save(owner: Long, device: Long, session: Long, buffer: SyncOrchestrator.ChunkBuffer) {
        require(owner > 0 && device > 0 && session > 0)
        validate(owner, device, buffer)
        root.mkdirs()
        val atomic = AtomicFile(file(owner, device, session))
        val stream = atomic.startWrite()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val out = DataOutputStream(DigestOutputStream(stream, digest))
            out.writeInt(0x5243544c); out.writeInt(3); out.writeLong(owner); out.writeLong(device); out.writeLong(session); out.string(buffer.batchToken)
            out.writeInt(buffer.raws.size)
            for (r in buffer.raws) {
                out.writeLong(r.deviceId); out.writeLong(r.sessionId); out.writeLong(r.hostUtcMs)
                out.string(r.kind); out.nullString(r.deviceTs); out.nullLong(r.deviceTsUtcMs)
                out.bytes(r.payload); out.nullString(r.decodedJson); out.string(r.decoderVersion); out.writeLong(r.enrollmentId)
            }
            out.writeInt(buffer.samples.size)
            for (s in buffer.samples) {
                out.writeLong(s.deviceId); out.string(s.metric.name); out.writeLong(s.tsUtcMs); out.writeInt(s.seq)
                out.nullDouble(s.value); out.nullDouble(s.value2); out.nullLong(s.endUtcMs); out.nullLong(s.quality?.toLong())
                out.string(s.source.name); out.nullLong(s.rawPacketId); out.nullString(s.extraJson)
                out.nullLong(s.rawIndex?.toLong()); out.writeLong(s.enrollmentId)
            }
            out.writeInt(buffer.waves.size)
            for (w in buffer.waves) { out.writeLong(w.deviceId); out.string(w.kind.name); out.writeLong(w.hostUtcMs); out.bytes(w.payload) }
            val updates = buffer.waveUpdates
            out.writeBoolean(updates != null)
            if (updates != null) {
                out.writeInt(updates.size)
                for (u in updates) {
                    out.writeLong(u.deviceId); out.string(u.kind.name); out.string(u.path); out.writeLong(u.firstHostUtcMs)
                    out.writeLong(u.lastHostUtcMs); out.writeInt(u.addedRecords); out.writeLong(u.fileBytes); out.writeLong(u.enrollmentId)
                }
            }
            out.flush(); stream.write(digest.digest()); check(stream.channel.position() <= 64 * 1024 * 1024L) { "Stream journal too large" }; atomic.finishWrite(stream)
        } catch (t: Throwable) { atomic.failWrite(stream); throw t }
    }
    fun load(owner: Long, device: Long): List<Tail> = root.listFiles().orEmpty()
        .map { File(root, it.name.removeSuffix(".bak").removeSuffix(".new")) }.distinctBy { it.name }
        .filter { it.name.matches(Regex("${owner}_${device}_[0-9]+[.]tail")) }.sortedBy { it.name }
        .map { file ->
            require(file.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Stream journal path outside root" }
            require(maxOf(file.length(), File(file.path + ".bak").length()) <= 64 * 1024 * 1024L) { "Stream journal too large" }
            val encoded = AtomicFile(file).openRead().use { it.readBytes() }
            require(encoded.size >= 32) { "Truncated stream journal" }
            val payload = encoded.copyOfRange(0, encoded.size - 32)
            check(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload), encoded.copyOfRange(encoded.size - 32, encoded.size))) {
                "Stream journal checksum mismatch"
            }
            DataInputStream(payload.inputStream()).use { input ->
                check(input.readInt() == 0x5243544c) { "Invalid stream journal magic" }
                check(input.readInt() == 3) { "Unknown stream journal version" }
                val o = input.readLong(); val d = input.readLong(); val id = input.readLong()
                require(o == owner && d == device && file.name == "${o}_${d}_${id}.tail")
                val token = input.string().also { require(it.matches(Regex("[a-f0-9-]{36}"))) }
                val b = SyncOrchestrator.ChunkBuffer(token)
                repeat(input.count()) {
                    b.raws += RawPacket(input.readLong(), input.readLong(), input.readLong(), input.string(), input.nullString(),
                        input.nullLong(), input.bytes(), input.nullString(), input.string(), input.readLong())
                }
                repeat(input.count()) {
                    b.samples += Sample(input.readLong(), Metric.valueOf(input.string()), input.readLong(), input.readInt(),
                        input.nullDouble(), input.nullDouble(), input.nullLong(), input.nullLong()?.toInt(),
                        SampleSource.valueOf(input.string()), input.nullLong(), input.nullString(), input.nullLong()?.toInt(), input.readLong())
                }
                repeat(input.count()) { b.waves += WaveformChunk(input.readLong(), WaveformKind.valueOf(input.string()), input.readLong(), input.bytes()) }
                if (input.readBoolean()) b.waveUpdates = List(input.count()) {
                    WaveformFileUpdate(input.readLong(), WaveformKind.valueOf(input.string()), input.string(), input.readLong(),
                        input.readLong(), input.readInt(), input.readLong(), input.readLong())
                }
                check(input.read() == -1) { "Trailing stream journal bytes" }
                validate(o, d, b)
                Tail(o, d, id, b)
            }
        }
    private fun validate(owner: Long, device: Long, b: SyncOrchestrator.ChunkBuffer) {
        require(owner > 0 && device > 0) { "Stream tail owner required" }
        require(b.raws.all { it.deviceId == device && (it.enrollmentId == 0L || it.enrollmentId == owner) }) { "Stream tail raw owner mismatch" }
        require(b.samples.all { it.deviceId == device && (it.enrollmentId == 0L || it.enrollmentId == owner) &&
            (it.rawIndex == null || it.rawIndex in b.raws.indices) }) { "Stream tail sample owner/index mismatch" }
        require(b.waves.all { it.deviceId == device }) { "Stream tail waveform owner mismatch" }
        require(b.waveUpdates.orEmpty().all { it.deviceId == device && it.enrollmentId == owner &&
            it.path.startsWith("waveform/$owner/") && !it.path.contains('\\') && ".." !in it.path.split('/') &&
            it.addedRecords >= 0 && it.fileBytes >= 0 }) { "Stream tail file owner mismatch" }
    }

    fun remove(owner: Long, device: Long, session: Long) { AtomicFile(file(owner, device, session)).delete() }

    private fun DataOutputStream.bytes(value: ByteArray) { writeInt(value.size); write(value) }
    private fun DataInputStream.count(): Int = readInt().also { require(it in 0..1_000_000) }
    private fun DataInputStream.bytes(): ByteArray = ByteArray(readInt().also { require(it in 0..16_777_216) }).also { readFully(it) }
    private fun DataOutputStream.string(value: String) = bytes(value.toByteArray(Charsets.UTF_8))
    private fun DataInputStream.string(): String = bytes().toString(Charsets.UTF_8)
    private fun DataOutputStream.nullString(value: String?) { writeBoolean(value != null); if (value != null) string(value) }
    private fun DataInputStream.nullString(): String? = if (readBoolean()) string() else null
    private fun DataOutputStream.nullLong(value: Long?) { writeBoolean(value != null); if (value != null) writeLong(value) }
    private fun DataInputStream.nullLong(): Long? = if (readBoolean()) readLong() else null
    private fun DataOutputStream.nullDouble(value: Double?) { writeBoolean(value != null); if (value != null) writeDouble(value) }
    private fun DataInputStream.nullDouble(): Double? = if (readBoolean()) readDouble() else null
}
