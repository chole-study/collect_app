package com.lab.ringcollect.source.ouracapture.parse.parsed

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.source.ouracapture.parse.SampleSeq
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

internal object ParserSampleMapper {
    private val json = kotlinx.serialization.json.Json { encodeDefaults = true }

    fun map(deviceId: Long, blocks: List<OuraTextEventParser.Block>, linkKey: String): Pair<List<Sample>, List<String>> {
        val samples = mutableListOf<Sample>()
        val warnings = mutableListOf<String>()
        for ((bi, block) in blocks.withIndex()) {
            val name = block.name
            val ts = timestampMs(block) ?: continue
            when {
                name.contains("ibi", ignoreCase = true) && block.fields.containsKey("hr_bpm") ->
                    samples += mapIbiChain(deviceId, block, ts, linkKey, bi)
                name == "hrv_event" || block.fields.containsKey("rmssd_ms") ->
                    samples += mapHrv(deviceId, block, ts, linkKey, bi)
                name.contains("temp", ignoreCase = true) || block.fields.containsKey("temps_c") ->
                    samples += mapTemp(deviceId, block, ts, linkKey, bi)
                name.contains("spo2", ignoreCase = true) || block.fields.containsKey("r") ->
                    samples += mapSpo2(deviceId, block, ts, linkKey, bi)
                name.contains("motion", ignoreCase = true) && !name.contains("sleep_acm") ->
                    samples += mapMotion(deviceId, block, ts, linkKey, bi)
                name.contains("sleep_acm", ignoreCase = true) || block.fields.containsKey("acm_mad") ->
                    samples += mapAcm(deviceId, block, ts, linkKey, bi)
                name.contains("activity", ignoreCase = true) || block.fields.containsKey("met") ->
                    samples += mapMet(deviceId, block, ts, linkKey, bi)
                name.contains("wear", ignoreCase = true) || block.fields.containsKey("state") && name.contains("wear") ->
                    samples += mapWear(deviceId, block, ts, linkKey, bi)
                name.contains("bedtime", ignoreCase = true) ->
                    samples += mapBedtime(deviceId, block, ts, linkKey, bi)
                name == "embedded_fields" -> samples += mapEmbedded(deviceId, block, ts, linkKey)
                else -> warnings += "unmapped parser block: $name"
            }
        }
        return samples to warnings
    }

    private fun timestampMs(block: OuraTextEventParser.Block): Long? {
        val candidates = listOf("timestamp", "ring_timestamp", "start_timestamp", "bedtime_start_ds")
        for (key in candidates) {
            val v = block.fields[key]?.firstOrNull()?.toLongOrNull()
            if (v != null && v >= 1_000_000_000_000L) return v
        }
        return null
    }

    private fun mapIbiChain(
        deviceId: Long,
        block: OuraTextEventParser.Block,
        ts: Long,
        linkKey: String,
        blockIndex: Int,
    ): List<Sample> {
        val hr = block.fields["hr_bpm"].orEmpty()
        val ibi = block.fields["ibi_ms"].orEmpty()
        val amp = block.fields["amplitude"].orEmpty()
        val quality = block.fields["quality"]
        val n = maxOf(hr.size, ibi.size, 1)
        val out = mutableListOf<Sample>()
        val eventKey = "$linkKey:$blockIndex"
        for (i in 0 until n) {
            val beatTs = ts + i
            if (i < hr.size) {
                out += Sample(
                    deviceId = deviceId,
                    metric = Metric.HR,
                    tsUtcMs = beatTs,
                    seq = SampleSeq.beat(eventKey, i * 2),
                    value = hr[i].toDoubleOrNull(),
                    quality = quality?.getOrNull(i)?.toIntOrNull(),
                    source = SampleSource.RING,
                    extraJson = extraBlock(block.name),
                )
            }
            if (i < ibi.size) {
                out += Sample(
                    deviceId = deviceId,
                    metric = Metric.IBI,
                    tsUtcMs = beatTs,
                    seq = SampleSeq.beat(eventKey, i * 2 + 1),
                    value = ibi[i].toDoubleOrNull(),
                    value2 = amp.getOrNull(i)?.toDoubleOrNull(),
                    quality = quality?.getOrNull(i)?.toIntOrNull(),
                    source = SampleSource.RING,
                    extraJson = extraBlock(block.name),
                )
            }
        }
        return out
    }

    private fun mapHrv(deviceId: Long, block: OuraTextEventParser.Block, ts: Long, linkKey: String, bi: Int): List<Sample> {
        val rmssd = block.fields["rmssd_ms"]?.firstOrNull()?.toDoubleOrNull()
            ?: block.fields["rmssd"]?.firstOrNull()?.toDoubleOrNull()
        val out = mutableListOf<Sample>()
        if (rmssd != null) {
            out += Sample(
                deviceId, Metric.HRV_RMSSD, ts,
                seq = SampleSeq.stable(Metric.HRV_RMSSD, ts, "$linkKey:$bi", 0),
                value = rmssd, source = SampleSource.RING, extraJson = extraBlock(block.name),
            )
        }
        block.fields["hr_bpm"]?.forEachIndexed { i, v ->
            out += Sample(
                deviceId, Metric.HR, ts + i,
                seq = SampleSeq.stable(Metric.HR, ts, "$linkKey:$bi:hrv", i),
                value = v.toDoubleOrNull(), source = SampleSource.RING, extraJson = extraBlock(block.name),
            )
        }
        return out
    }

    private fun mapTemp(deviceId: Long, block: OuraTextEventParser.Block, ts: Long, linkKey: String, bi: Int): List<Sample> {
        val temps = block.fields["temps_c"] ?: block.fields["temperature"].orEmpty()
        val primary = temps.firstOrNull()?.toDoubleOrNull() ?: return emptyList()
        val extra = if (temps.size > 1) {
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("block", JsonPrimitive(block.name))
                    put("temps_c_tail", JsonPrimitive(temps.drop(1).joinToString(",")))
                },
            )
        } else {
            extraBlock(block.name)
        }
        return listOf(
            Sample(
                deviceId, Metric.SKIN_TEMP, ts,
                seq = SampleSeq.stable(Metric.SKIN_TEMP, ts, "$linkKey:$bi", 0),
                value = primary, source = SampleSource.RING, extraJson = extra,
            ),
        )
    }

    private fun mapSpo2(deviceId: Long, block: OuraTextEventParser.Block, ts: Long, linkKey: String, bi: Int): List<Sample> {
        val r = block.fields["r"] ?: block.fields["spo2_r"]
        val pi = block.fields["perfusion_index"] ?: block.fields["pi"]
        val n = maxOf(r?.size ?: 0, pi?.size ?: 0, 1)
        return (0 until n).mapNotNull { i ->
            val rv = r?.getOrNull(i)?.toDoubleOrNull()
            if (rv == null) return@mapNotNull null
            Sample(
                deviceId, Metric.SPO2_R, ts + i,
                seq = SampleSeq.stable(Metric.SPO2_R, ts, "$linkKey:$bi", i),
                value = rv,
                value2 = pi?.getOrNull(i)?.toDoubleOrNull(),
                source = SampleSource.RING,
                extraJson = extraBlock(block.name),
            )
        }
    }

    private fun mapMotion(deviceId: Long, block: OuraTextEventParser.Block, ts: Long, linkKey: String, bi: Int): List<Sample> {
        val enmo = block.fields["enmo"]?.firstOrNull()?.toDoubleOrNull()
            ?: block.fields["total_amplitude_mg"]?.firstOrNull()?.toDoubleOrNull()
            ?: block.fields["motion_seconds"]?.firstOrNull()?.toDoubleOrNull()
        val std = block.fields["sum_accel_mg_std"]?.firstOrNull()?.toDoubleOrNull()
        if (enmo == null) return emptyList()
        return listOf(
            Sample(
                deviceId, Metric.MOTION, ts,
                seq = SampleSeq.stable(Metric.MOTION, ts, "$linkKey:$bi", 0),
                value = enmo, value2 = std, source = SampleSource.RING, extraJson = extraBlock(block.name),
            ),
        )
    }

    private fun mapAcm(deviceId: Long, block: OuraTextEventParser.Block, ts: Long, linkKey: String, bi: Int): List<Sample> {
        val mads = block.fields["acm_mad"].orEmpty()
        if (mads.isEmpty()) return emptyList()
        val mean = mads.mapNotNull { it.toDoubleOrNull() }.average().takeIf { !it.isNaN() }
        val max = mads.mapNotNull { it.toDoubleOrNull() }.maxOrNull()
        if (mean == null) return emptyList()
        return listOf(
            Sample(
                deviceId, Metric.ACM_MAD, ts,
                seq = SampleSeq.stable(Metric.ACM_MAD, ts, "$linkKey:$bi", 0),
                value = mean, value2 = max, source = SampleSource.RING, extraJson = extraBlock(block.name),
            ),
        )
    }

    private fun mapMet(deviceId: Long, block: OuraTextEventParser.Block, ts: Long, linkKey: String, bi: Int): List<Sample> {
        val met = block.fields["met"]?.mapNotNull { it.toDoubleOrNull() }?.average()?.takeIf { !it.isNaN() }
            ?: block.fields["met"]?.firstOrNull()?.toDoubleOrNull()
        if (met == null) return emptyList()
        return listOf(
            Sample(
                deviceId, Metric.MET, ts,
                seq = SampleSeq.stable(Metric.MET, ts, "$linkKey:$bi", 0),
                value = met, source = SampleSource.RING,
                extraJson = json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("block", JsonPrimitive(block.name))
                        if (block.fields["state"] != null) put("state", JsonPrimitive(block.fields["state"]!!.first()))
                    },
                ),
            ),
        )
    }

    private fun mapWear(deviceId: Long, block: OuraTextEventParser.Block, ts: Long, linkKey: String, bi: Int): List<Sample> {
        val state = block.fields["state"]?.firstOrNull()?.toDoubleOrNull()
            ?: when (block.fields["state"]?.firstOrNull()?.lowercase()) {
                "on", "worn", "1" -> 1.0
                "off", "0" -> 0.0
                "charging", "charge", "2" -> 2.0
                else -> null
            }
        if (state == null) return emptyList()
        return listOf(
            Sample(
                deviceId, Metric.WEAR, ts,
                seq = SampleSeq.stable(Metric.WEAR, ts, "$linkKey:$bi", 0),
                value = state, source = SampleSource.RING, extraJson = extraBlock(block.name),
            ),
        )
    }

    private fun mapBedtime(deviceId: Long, block: OuraTextEventParser.Block, ts: Long, linkKey: String, bi: Int): List<Sample> {
        val end = block.fields["bedtime_end_ds"]?.firstOrNull()?.toLongOrNull()
            ?: block.fields["end_timestamp"]?.firstOrNull()?.toLongOrNull()
        return listOf(
            Sample(
                deviceId, Metric.BEDTIME, ts,
                seq = SampleSeq.stable(Metric.BEDTIME, ts, "$linkKey:$bi", 0),
                endUtcMs = end,
                source = SampleSource.RING,
                extraJson = extraBlock(block.name),
            ),
        )
    }

    private fun mapEmbedded(deviceId: Long, block: OuraTextEventParser.Block, @Suppress("UNUSED_PARAMETER") ts: Long, linkKey: String): List<Sample> {
        val beatTs = timestampMs(block) ?: return emptyList()
        return mapIbiChain(deviceId, block.copy(name = "ibi_and_amplitude_event"), beatTs, linkKey, 0)
    }

    private fun extraBlock(name: String): String =
        json.encodeToString(JsonObject.serializer(), buildJsonObject { put("block", JsonPrimitive(name)) })
}
