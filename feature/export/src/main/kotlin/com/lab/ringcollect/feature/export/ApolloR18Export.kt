package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.model.ApolloR18Protocol as Wire
import com.lab.ringcollect.core.db.entity.RawPacketEntity
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.ApolloR18FeatureFields
import com.lab.ringcollect.feature.export.csv.CsvWriter
import kotlinx.serialization.json.*

/** Source-layout export, with actual firmware identity kept separate from the reference contract. */
internal object ApolloR18Export {
    private data class Decoded(val first: RawPacketEntity, val lastId: Long, val layout: String, val raw: Wire.Raw, val offsetSec: Int = 0)
    private fun hash(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun metadata(p: RawPacketEntity): JsonObject? = runCatching {
        Json.parseToJsonElement(p.decodedJson ?: "").jsonObject
    }.getOrNull()
    private fun validTime(t: Long, input: ExportBuildInput) = t >= 1_577_836_800 && t <= input.rangeEndUtcMs / 1000 + 172800

    fun write(input: ExportBuildInput, put: (String, (CsvWriter) -> Unit) -> Int) {
        val decoded = ArrayList<Decoded>()
        val failures = ArrayList<Pair<RawPacketEntity, String>>()
        val features = ArrayList<Pair<RawPacketEntity, Wire.Feature>>()
        val seen = hashSetOf<List<Any>>()
        fun add(d: Decoded, bytes: ByteArray) {
            if (seen.add(listOf(d.first.deviceId,d.layout,d.raw.timestamp,hash(bytes)))) decoded += d
        }
        val packets = input.xalgoPackets.sortedWith(compareBy({ it.hostUtcMs }, { it.id }))
        for (p in packets.filter { it.decoderVersion == Wire.PROFILE }) {
            val raw = Wire.streamRaw(p.payload)
            val feat = Wire.feature(p.payload)
            when {
                raw != null && validTime(raw.timestamp, input) -> add(Decoded(p,p.id,"stream_v2_695",raw),p.payload)
                feat != null -> features += p to feat
                else -> failures += p to "unverified_stream_layout_or_timestamp"
            }
        }
        // Each seq0 starts a new response. Never concatenate across device/session/kind or a missing sequence.
        val history = packets.filter { it.decoderVersion == "1.15-legacy23-c" }
            .groupBy { Triple(it.deviceId, it.sessionId, it.kind) }
        for ((_, list) in history) {
            var batch = ArrayList<RawPacketEntity>()
            fun flush() {
                if (batch.isEmpty()) return
                val first = batch.first(); val h = first.payload
                val type = metadata(first)?.get("source_type")?.jsonPrimitive?.intOrNull
                if (type !in listOf(16,17)) return
                val offset = metadata(first)?.get("timestamp_offset_sec")?.jsonPrimitive?.intOrNull
                if (offset == null || offset !in -64800..64800 || batch.any {
                    metadata(it)?.get("timestamp_offset_sec")?.jsonPrimitive?.intOrNull != offset
                }) { failures += first to "timestamp_offset_unverified"; return }
                val width = if (type == 16) Wire.HISTORY_PPG_BYTES else Wire.HISTORY_TEMP_BYTES
                if (h.size == 4 && Wire.u8(h,1) == 0 && batch.size == 1) return
                val validFrames = batch.withIndex().all { (i,p) ->
                    val m = metadata(p)
                    m?.get("packet_seq")?.jsonPrimitive?.intOrNull == i && m?.get("parse_error") == null &&
                        (i == 0 || p.payload.size in 1..1024)
                }
                if (h.size != 12 || Wire.u8(h,0) != type || Wire.u8(h,1) != 1 || !validFrames ||
                    batch.size > 2048 || batch.sumOf { it.payload.size.toLong() } > 2*1024*1024) {
                    failures += first to "invalid_history_frames"; return
                }
                val count = Wire.u16(h,8)
                val body = batch.drop(1).flatMap { it.payload.asIterable() }.toByteArray()
                if (body.size.toLong() != count.toLong() * width) {
                    failures += first to "history_count_length_mismatch"; return
                }
                val records = List(count) { i -> val bytes = body.copyOfRange(i*width,(i+1)*width)
                    if (type == 16) Wire.historyPpg(bytes) else Wire.historyTemperature(bytes) }
                if (records.any { it == null || !validTime(it.timestamp-offset,input) }) {
                    failures += first to "history_record_invalid"; return
                }
                var byteOffset = 0
                val starts = batch.drop(1).map { p -> val start = byteOffset; byteOffset += p.payload.size; start }
                records.forEachIndexed { i, raw ->
                    val a = starts.indexOfLast { it <= i*width } + 1
                    val b = starts.indexOfLast { it <= (i+1)*width-1 } + 1
                    add(Decoded(batch[a],batch[b].id,"history_type${type}_${width}",requireNotNull(raw).copy(timestamp=raw.timestamp-offset),offset),
                        body.copyOfRange(i*width,(i+1)*width))
                }
            }
            for (p in list) {
                if (metadata(p)?.get("packet_seq")?.jsonPrimitive?.intOrNull == 0) { flush(); batch = ArrayList() }
                batch += p
            }
            flush()
        }
        put("xalgo/firmware_profile.csv") { c ->
            c.writeHeader("device_id","reported_firmware","reference_firmware","reference_commit","profile","identity_status","byte_order","acc_unit","raw_rate_hz")
            input.devices.filter { it.ringType == RingType.XALGO }.forEach { d ->
                c.writeRow(listOf(d.id.toString(),d.firmware,Wire.REFERENCE_VERSION,Wire.SOURCE_COMMIT,Wire.PROFILE,
                    if (d.firmware == Wire.REFERENCE_VERSION) "VERSION_STRING_MATCH_ONLY" else "VERSION_NOT_MATCHED",
                    "little_endian_packed","signed_raw_lsb","25"))
            }
        }
        put("xalgo/raw_ppg_acc.csv") { c ->
            c.writeHeader("device_id","first_raw_packet_id","last_raw_packet_id","layout","device_timestamp_s","timestamp_offset_sec","ts_utc","offset_ms","session_id","packet_seq","sample_index",
                "flags","drop_count","wear_raw","measurement_mode_raw","result0_raw","result1_raw",
                "red_i32","ir_i32","env_i32","green_i32","uv_i32","acc_x_lsb","acc_y_lsb","acc_z_lsb","sample_rate_hz")
            decoded.forEach { d -> d.raw.points.forEachIndexed { i,p ->
                val r = d.raw
                c.writeRow(listOf(d.first.deviceId.toString(),d.first.id.toString(),d.lastId.toString(),d.layout,
                    (r.timestamp+d.offsetSec).toString(),d.offsetSec.toString(),
                    c.tsUtc(r.timestamp*1000+p.offsetMs),p.offsetMs.toString(),r.session?.toString(),r.seq?.toString(),r.sampleIndex?.plus(i)?.toString(),
                    r.flags?.toString(),r.dropCount?.toString(),r.wear?.toString(),r.mode?.toString(),r.result0?.toString(),r.result1?.toString(),
                    p.red.toString(),p.ir.toString(),p.env.toString(),p.green.toString(),p.uv.toString(),p.x.toString(),p.y.toString(),p.z.toString(),"25"))
            } }
        }
        put("xalgo/raw_temperature.csv") { c ->
            c.writeHeader("device_id","first_raw_packet_id","last_raw_packet_id","layout","device_timestamp_s","timestamp_offset_sec","ts_utc","skin_temp_c","heat_flux_adc_raw","heat_flux_uv","estimated_core_temp_c","flux_sensor_temp_raw_centi_c")
            decoded.forEach { d -> d.raw.temperatures.forEach { t ->
                c.writeRow(listOf(d.first.deviceId.toString(),d.first.id.toString(),d.lastId.toString(),d.layout,
                    (d.raw.timestamp+d.offsetSec).toString(),d.offsetSec.toString(),
                    c.tsUtc(d.raw.timestamp*1000+t.offsetMs),t.skinC.toString(),t.heatRaw.toString(),t.heatUv.toString(),t.coreC?.toString(),t.fluxRawCentiC?.toString()))
            } }
        }
        put("xalgo/stream_features_v2.csv") { c ->
            val seenRecords=hashSetOf<List<Any>>()
            c.writeHeader("device_id","raw_packet_id","session_id","proto_ver","feature_type","feature_name","record_bytes","record_index","timestamp_utc","peak_sample_index","record_hex","record_fields_raw_json","same_native_record_seen")
            features.forEach { (p,f) -> f.records.forEachIndexed { i,r ->
                // A 16-bit stream session can be reused after reboot. Retain all native receipts;
                // mark equal records instead of dropping IBI whose index has no standalone UTC.
                val repeated = !seenRecords.add(listOf(p.deviceId,f.session,f.type,hash(r)))
                val first = Wire.u32(r,0)
                c.writeRow(listOf(p.deviceId.toString(),p.id.toString(),f.session.toString(),"2",f.type.toString(),f.name,f.recordBytes.toString(),i.toString(),
                    if (f.type != 1 && validTime(first,input)) c.tsUtc(first*1000) else null,
                    if (f.type == 1) first.toString() else null,r.joinToString("") { "%02x".format(it) },
                    buildJsonObject { ApolloR18FeatureFields.decode(f.type,r)?.forEach { (name,value) -> put(name,JsonPrimitive(value)) } }.toString(),repeated.toString()))
            } }
        }
        put("xalgo/stream_feature_schema.csv") { c ->
            c.writeHeader("feature_type","feature_name","record_bytes","field_name","native_type","byte_offset","field_bytes","value_semantics")
            Wire.features.forEach { (type,spec) -> ApolloR18FeatureFields.schema(type).forEach { f ->
                c.writeRow(listOf(type.toString(),spec.first,spec.second.toString(),f.name,f.kind,f.offset.toString(),f.bytes.toString(),
                    "source_native_integer_preserve_scaling_and_sentinels"))
            } }
        }
        put("xalgo/firmware_decode_status.csv") { c ->
            c.writeHeader("device_id","raw_packet_id","status","reference_profile")
            failures.forEach { (p,reason) -> c.writeRow(listOf(p.deviceId.toString(),p.id.toString(),reason,Wire.PROFILE)) }
        }
    }
}
