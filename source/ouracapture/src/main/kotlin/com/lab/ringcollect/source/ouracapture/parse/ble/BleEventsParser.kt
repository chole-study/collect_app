package com.lab.ringcollect.source.ouracapture.parse.ble

import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.core.model.CaptureParser
import com.lab.ringcollect.core.model.ParsedCapture
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.source.ouracapture.parse.CaptureFileReader
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `device/codex_ble/events.tsv` + `payloads.bin` → `raw_packet`（契约 §10.5）。
 */
@Singleton
class BleEventsParser @Inject constructor(
    private val files: CaptureFileReader,
) : CaptureParser {
    override val version: String = "0.1.0"

    override fun accepts(relativePath: String): Boolean =
        relativePath == EVENTS_PATH

    override fun parse(file: CaptureFileRef, previous: CaptureFileRef?): ParsedCapture {
        val warnings = mutableListOf<String>()
        val eventsText = files.readBytes(file).decodeToString()
        val lines = eventsText.lines()
        if (lines.isEmpty() || !lines[0].contains('\t')) {
            warnings += "events.tsv missing header"
            return ParsedCapture(warnings = warnings)
        }
        val header = lines[0].split('\t')
        val startRow = previousRows(previous) + 1
        val payloads = files.relatedBytes(file, PAYLOADS_PATH)
            ?: throw IllegalStateException("BLE payload snapshot missing; events version ${file.version} remains pending")
        if (payloads.isEmpty() && lines.size > startRow) {
            warnings += "payloads.bin missing while events present"
        }

        val packets = mutableListOf<RawPacket>()
        for (i in startRow until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val cols = line.split('\t')
            val row = header.indices.associate { idx ->
                header[idx] to cols.getOrElse(idx) { "" }
            }
            val direction = row["direction"].orEmpty().ifBlank { row["kind"].orEmpty() }
            if (direction.isBlank()) continue
            val len = row["len"]?.toIntOrNull() ?: 0
            val offset = row["payload_offset"]?.toIntOrNull() ?: -1
            val epochMs = row["epoch_ms"]?.toLongOrNull()
            if (epochMs == null) {
                warnings += "event row $i missing epoch_ms"
                continue
            }
            val deviceTs = row["ring_timestamp_ds"] ?: row["device_timestamp"] ?: row["device_ts"]
            if (len > 0 && (offset < 0 || offset + len > payloads.size)) {
                warnings += "event row $i payload slice out of range"
                continue
            }
            val payload = if (len > 0) payloads.copyOfRange(offset, offset + len) else ByteArray(0)
            packets += RawPacket(
                deviceId = file.deviceId,
                hostUtcMs = epochMs,
                kind = direction,
                deviceTs = deviceTs,
                deviceTsUtcMs = null,
                payload = payload,
                decodedJson = null,
                decoderVersion = version,
            )
        }
        return ParsedCapture(rawPackets = packets, warnings = warnings)
    }

    private fun previousRows(previous: CaptureFileRef?): Int {
        if (previous == null) return 0
        val prev = runCatching { files.readBytes(previous).decodeToString() }.getOrNull() ?: return 0
        val dataLines = prev.lines().drop(1).count { it.isNotBlank() }
        return dataLines
    }

    companion object {
        const val EVENTS_PATH = "device/codex_ble/events.tsv"
        const val PAYLOADS_PATH = "device/codex_ble/payloads.bin"
    }
}
