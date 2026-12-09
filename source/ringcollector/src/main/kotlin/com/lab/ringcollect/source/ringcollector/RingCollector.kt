package com.lab.ringcollect.source.ringcollector

import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DeviceProfile(
    val serial: String,
    val address: String,
    val name: String,
    val firmware: String,
    val hardware: String,
    val featureStatus: String = "[]",
)

data class IncomingEvent(
    val tag: Int,
    val ringDs: Long,
    val body: ByteArray,
    val eventName: String,
    val hostMs: Long,
    val decodedJson: String = """{"decode_status":"unvalidated"}""",
)

data class IncomingPacket(
    val direction: String,
    val wireHex: String,
    val hostMs: Long,
    val secret: Boolean = false,
)

data class IncomingBatch(
    val startCursor: Long,
    val nextCursor: Long,
    val events: List<IncomingEvent>,
    val packets: List<IncomingPacket> = emptyList(),
    val bytesLeft: Long,
    val replays: Int = 0,
    val complete: Boolean = true,
    val hostMs: Long,
)

enum class RunStatus { COMPLETE, INTERRUPTED, FAILED }

sealed class StartRun {
    data class Started(val runId: Long) : StartRun()
    data class Blocked(val gate: ElectrodeGate) : StartRun()
}

/**
 * 嵌进其他 App 的采集会话。宿主负责蓝牙收帧和自己的事务；
 * 这里只在电极确认通过后接受完整批次，并在事务成功后移动游标。
 *
 * 中断或失败的一轮不是完整拉取。场景只记录时间，不裁剪已经提交的事件。
 * 密钥帧由宿主标成 secret，导出时丢掉。
 */
class RingCollector(
    private val device: DeviceProfile,
    initialCursor: Long = 0L,
    private val appName: String = "Ring Collector",
    private val appVersion: String = "0.1.2",
) {
    private val runs = mutableListOf<RunRecord>()
    private val events = mutableListOf<StoredEvent>()
    private val packets = mutableListOf<StoredPacket>()
    private val batches = mutableListOf<StoredBatch>()
    private val scenes = mutableListOf<SceneRecord>()
    private val logs = mutableListOf<LogRecord>()
    private var pending: PendingBatch? = null
    private var nextToken = 1L
    private var lastSyncMs = 0L

    var cursor: Long = initialCursor
        private set

    val runCount: Int get() = runs.size

    val fullDrain: Boolean
        get() {
            val run = runs.lastOrNull() ?: return false
            return run.endMs != null && run.status == RunStatus.COMPLETE && run.bytesLeftAtEnd == 0L
        }

    fun startRun(report: ElectrodeReport, hostMs: Long): StartRun {
        val gate = ElectrodeGate.evaluate(report)
        if (!gate.allowed) return StartRun.Blocked(gate)
        if (runs.any { it.endMs == null }) error("a run is already open")
        val record = RunRecord(
            id = runs.size + 1L,
            startMs = hostMs,
            electrodes = report.channels,
        )
        runs += record
        return StartRun.Started(record.id)
    }

    fun offerBatch(batch: IncomingBatch): Long {
        val run = openRun() ?: error("start a confirmed run before offering a batch")
        if (pending != null) error("commit the current batch first")
        require(batch.complete) { "incomplete batch" }
        require(batch.startCursor == cursor) { "batch does not continue the cursor" }
        require(batch.nextCursor >= batch.startCursor) { "cursor moved backwards" }
        require(batch.bytesLeft >= 0L) { "bytes_left" }
        require(batch.replays >= 0) { "replays" }
        if (batch.events.isNotEmpty() && batch.nextCursor == batch.startCursor) {
            throw IllegalArgumentException("events arrived without a cursor advance")
        }
        batch.events.forEach(::validateEvent)
        val token = nextToken++
        pending = PendingBatch(token, run.id, batch)
        return token
    }

    fun commit(token: Long, transactionSucceeded: Boolean) {
        val held = pending ?: throw IllegalArgumentException("no batch waiting")
        require(held.token == token) { "unknown batch token" }
        pending = null
        if (!transactionSucceeded) {
            addLog(held.batch.hostMs, "commit failed; cursor left at $cursor")
            return
        }
        cursor = held.batch.nextCursor
        lastSyncMs = held.batch.hostMs
        val run = runs.first { it.id == held.runId }
        run.bytesLeftAtEnd = held.batch.bytesLeft
        for (event in held.batch.events) {
            events += StoredEvent(id = events.size + 1L, runId = held.runId, event = event)
        }
        var skippedSecrets = 0
        for (packet in held.batch.packets) {
            if (packet.secret) {
                skippedSecrets += 1
                continue
            }
            packets += StoredPacket(id = packets.size + 1L, runId = held.runId, packet = packet)
        }
        if (skippedSecrets > 0) {
            addLog(held.batch.hostMs, "excluded $skippedSecrets secret frames")
        }
        batches += StoredBatch(
            id = batches.size + 1L,
            runId = held.runId,
            batch = held.batch,
            inserted = held.batch.events.size,
        )
    }

    fun finishRun(status: RunStatus, hostMs: Long, error: String = "") {
        val run = openRun() ?: error("no open run")
        if (pending != null) error("commit or drop the current batch before finishing")
        run.endMs = hostMs
        run.status = status
        run.error = when {
            error.isNotEmpty() -> error
            status == RunStatus.COMPLETE -> ""
            else -> "operation_failed"
        }
    }

    fun openScene(name: String, hostMs: Long) {
        if (scenes.any { it.endMs == null }) error("a scene is already open")
        scenes += SceneRecord(id = scenes.size + 1L, name = name, startMs = hostMs, endMs = null)
    }

    fun closeScene(hostMs: Long) {
        val scene = scenes.lastOrNull { it.endMs == null } ?: error("no open scene")
        scene.endMs = hostMs
    }

    fun exportZip(): ByteArray = RingArchive.write(
        ArchiveSnapshot(
            appName = appName,
            appVersion = appVersion,
            device = device,
            cursor = cursor,
            lastSyncMs = lastSyncMs,
            runs = runs.toList(),
            events = events.toList(),
            packets = packets.toList(),
            batches = batches.toList(),
            scenes = scenes.toList(),
            logs = logs.toList(),
        ),
    )

    private fun openRun(): RunRecord? = runs.lastOrNull { it.endMs == null }

    private fun validateEvent(event: IncomingEvent) {
        require(event.tag in 0..255) { "tag" }
        require(event.ringDs in 0L..0xFFFF_FFFFL) { "ring_ds" }
        require(event.body.size <= 251) { "body" }
    }

    private fun addLog(hostMs: Long, message: String) {
        logs += LogRecord(id = logs.size + 1L, hostMs = hostMs, level = "info", message = message)
    }
}

private data class PendingBatch(val token: Long, val runId: Long, val batch: IncomingBatch)

internal class RunRecord(
    val id: Long,
    val startMs: Long,
    val electrodes: List<ElectrodeChannel>,
    var endMs: Long? = null,
    var status: RunStatus? = null,
    var error: String = "",
    var bytesLeftAtEnd: Long = -1L,
)

internal data class StoredEvent(val id: Long, val runId: Long, val event: IncomingEvent)

internal data class StoredPacket(val id: Long, val runId: Long, val packet: IncomingPacket)

internal data class StoredBatch(val id: Long, val runId: Long, val batch: IncomingBatch, val inserted: Int)

internal data class SceneRecord(val id: Long, val name: String, val startMs: Long, var endMs: Long?)

internal data class LogRecord(val id: Long, val hostMs: Long, val level: String, val message: String)

internal data class ArchiveSnapshot(
    val appName: String,
    val appVersion: String,
    val device: DeviceProfile,
    val cursor: Long,
    val lastSyncMs: Long,
    val runs: List<RunRecord>,
    val events: List<StoredEvent>,
    val packets: List<StoredPacket>,
    val batches: List<StoredBatch>,
    val scenes: List<SceneRecord>,
    val logs: List<LogRecord>,
)

internal object RingArchive {
    fun write(snapshot: ArchiveSnapshot): ByteArray {
        val files = linkedMapOf<String, ByteArray>()
        files["metadata.json"] = metadata(snapshot).toByteArray(Charsets.UTF_8)
        files["events.jsonl"] = eventsJsonl(snapshot).toByteArray(Charsets.UTF_8)
        files["events.csv"] = eventsCsv(snapshot).toByteArray(Charsets.UTF_8)
        files["events.bin"] = eventsBin(snapshot)
        files["devices.jsonl"] = devices(snapshot).toByteArray(Charsets.UTF_8)
        files["packets.jsonl"] = packets(snapshot).toByteArray(Charsets.UTF_8)
        files["runs.jsonl"] = runs(snapshot).toByteArray(Charsets.UTF_8)
        files["batches.jsonl"] = batches(snapshot).toByteArray(Charsets.UTF_8)
        files["scenes.jsonl"] = scenes(snapshot).toByteArray(Charsets.UTF_8)
        files["logs.jsonl"] = logs(snapshot).toByteArray(Charsets.UTF_8)
        files["README.txt"] = README.toByteArray(Charsets.UTF_8)
        val manifest = manifest(files)
        val manifestBytes = manifest.toByteArray(Charsets.UTF_8)
        files["manifest.json"] = manifestBytes
        val completed = buildString {
            append("{\"completed\":true,\"event_count\":")
            append(snapshot.events.size)
            append(",\"manifest_sha256\":")
            append(jsonString(sha256(manifestBytes)))
            append("}")
        }
        files["export_completed.json"] = completed.toByteArray(Charsets.UTF_8)
        return zip(files)
    }

    private fun metadata(snapshot: ArchiveSnapshot): String = buildString {
        append("{\"app\":").append(jsonString(snapshot.appName))
        append(",\"version\":").append(jsonString(snapshot.appVersion))
        append(",\"schema_version\":1")
        append(",\"exported_utc\":").append(jsonString(Instant.now().toString()))
        append(",\"event_count\":").append(snapshot.events.size)
        append(",\"contains_auth_key\":false")
        append(",\"electrode_confirmation_required\":true")
        append(",\"time_basis\":").append(jsonString("ring_ds is device deciseconds; host_ms is reception time, not sampling time"))
        append(",\"scope\":").append(jsonString("cumulative committed events; interrupted or failed runs are not a full drain"))
        append("}")
    }

    private fun eventsJsonl(snapshot: ArchiveSnapshot): String = snapshot.events.joinToString("\n") { stored ->
        val event = stored.event
        val frame = RingFrame.encode(event.tag, event.ringDs, event.body)
        buildString {
            append("{\"id\":").append(stored.id)
            append(",\"serial\":").append(jsonString(snapshot.device.serial))
            append(",\"ds\":").append(event.ringDs)
            append(",\"tag\":").append(event.tag)
            append(",\"body\":").append(jsonString(event.body.toHex()))
            append(",\"sha\":").append(jsonString(sha256(frame)))
            append(",\"host_ms\":").append(event.hostMs)
            append(",\"run_id\":").append(stored.runId)
            append(",\"event_name\":").append(jsonString(event.eventName))
            append(",\"ring_ds\":").append(event.ringDs)
            append(",\"host_utc\":").append(jsonString(Instant.ofEpochMilli(event.hostMs).toString()))
            append(",\"decoded\":").append(event.decodedJson)
            append("}")
        }
    }

    private fun eventsCsv(snapshot: ArchiveSnapshot): String {
        val lines = mutableListOf("id,serial,ring_ds,tag,event_name,host_utc,body_hex,decoded_json")
        for (stored in snapshot.events) {
            val event = stored.event
            lines += listOf(
                stored.id.toString(),
                csv(snapshot.device.serial),
                event.ringDs.toString(),
                event.tag.toString(),
                csv(event.eventName),
                csv(Instant.ofEpochMilli(event.hostMs).toString()),
                csv(event.body.toHex()),
                csv(event.decodedJson),
            ).joinToString(",")
        }
        return lines.joinToString("\n")
    }

    private fun eventsBin(snapshot: ArchiveSnapshot): ByteArray {
        val parts = snapshot.events.map { RingFrame.encode(it.event.tag, it.event.ringDs, it.event.body) }
        val out = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private fun devices(snapshot: ArchiveSnapshot): String = buildString {
        append("{\"serial\":").append(jsonString(snapshot.device.serial))
        append(",\"address\":").append(jsonString(snapshot.device.address))
        append(",\"name\":").append(jsonString(snapshot.device.name))
        append(",\"firmware\":").append(jsonString(snapshot.device.firmware))
        append(",\"hardware\":").append(jsonString(snapshot.device.hardware))
        append(",\"cursor\":").append(snapshot.cursor)
        append(",\"last_sync\":").append(snapshot.lastSyncMs)
        append(",\"feature_status\":").append(jsonString(snapshot.device.featureStatus))
        append("}")
    }

    private fun packets(snapshot: ArchiveSnapshot): String = snapshot.packets.joinToString("\n") { stored ->
        buildString {
            append("{\"id\":").append(stored.id)
            append(",\"serial\":").append(jsonString(snapshot.device.serial))
            append(",\"host_ms\":").append(stored.packet.hostMs)
            append(",\"direction\":").append(jsonString(stored.packet.direction))
            append(",\"wire\":").append(jsonString(stored.packet.wireHex))
            append(",\"run_id\":").append(stored.runId)
            append("}")
        }
    }

    private fun runs(snapshot: ArchiveSnapshot): String = snapshot.runs.joinToString("\n") { run ->
        buildString {
            append("{\"id\":").append(run.id)
            append(",\"serial\":").append(jsonString(snapshot.device.serial))
            append(",\"start_ms\":").append(run.startMs)
            append(",\"end_ms\":").append(run.endMs?.toString() ?: "null")
            append(",\"status\":").append(jsonString(run.status?.name?.lowercase() ?: "open"))
            append(",\"error\":").append(jsonString(run.error))
            append(",\"electrode_fit_check\":true,\"electrodes\":[")
            run.electrodes.forEachIndexed { index, channel ->
                if (index > 0) append(",")
                append("{\"name\":").append(jsonString(channel.name))
                append(",\"level\":").append(jsonString(channel.level.name))
                append(",\"required\":").append(channel.required)
                append("}")
            }
            append("]}")
        }
    }

    private fun batches(snapshot: ArchiveSnapshot): String = snapshot.batches.joinToString("\n") { stored ->
        val batch = stored.batch
        buildString {
            append("{\"id\":").append(stored.id)
            append(",\"serial\":").append(jsonString(snapshot.device.serial))
            append(",\"run_id\":").append(stored.runId)
            append(",\"host_ms\":").append(batch.hostMs)
            append(",\"start_cursor\":").append(batch.startCursor)
            append(",\"next_cursor\":").append(batch.nextCursor)
            append(",\"event_count\":").append(stored.inserted)
            append(",\"inserted\":").append(stored.inserted)
            append(",\"replays\":").append(batch.replays)
            append(",\"bytes_left\":").append(batch.bytesLeft)
            append("}")
        }
    }

    private fun scenes(snapshot: ArchiveSnapshot): String = snapshot.scenes.joinToString("\n") { scene ->
        buildString {
            append("{\"id\":").append(scene.id)
            append(",\"name\":").append(jsonString(scene.name))
            append(",\"start_ms\":").append(scene.startMs)
            append(",\"end_ms\":").append(scene.endMs?.toString() ?: "null")
            append("}")
        }
    }

    private fun logs(snapshot: ArchiveSnapshot): String = snapshot.logs.joinToString("\n") { log ->
        buildString {
            append("{\"id\":").append(log.id)
            append(",\"host_ms\":").append(log.hostMs)
            append(",\"level\":").append(jsonString(log.level))
            append(",\"message\":").append(jsonString(log.message))
            append("}")
        }
    }

    private fun manifest(files: Map<String, ByteArray>): String {
        val entries = files.entries.joinToString(",") { (path, bytes) ->
            "{\"path\":${jsonString(path)},\"bytes\":${bytes.size},\"sha256\":${jsonString(sha256(bytes))}}"
        }
        return "{\"schema_version\":1,\"files\":[$entries]}"
    }

    private fun zip(files: Map<String, ByteArray>): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zip ->
            for ((name, bytes) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return buffer.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun csv(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""

    private fun jsonString(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> out.append(ch)
            }
        }
        out.append('"')
        return out.toString()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private val README = """
        Ring Collector
        UTF-8. events.bin is a sequence of frames: u16le frame_length, u8 tag, u8 payload_length, u32le device deciseconds, body. payload_length is 4 plus the body size. One frame matches one events row.
        packets.jsonl stores hex of protocol frames. Secret key and auth frames are omitted.
        A run marked interrupted or failed is not a complete drain. The cursor advances only after a valid full batch and a successful transaction.
        Scenes are timestamps over the cumulative archive. An unclosed scene stays open and does not trim events.
        A run starts only after electrode confirmation. Green and yellow count as fitted. The confirmation snapshot is stored on the run.
        Decoded fields are reference values and still need device validation. Keys stay with the host app and are not in this archive.
    """.trimIndent() + "\n"
}
