package com.lab.ringcollect.source.ouracapture.parse.cloud

import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.core.model.CaptureParser
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.ParsedCapture
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.source.ouracapture.parse.CaptureFileReader
import com.lab.ringcollect.source.ouracapture.parse.SampleSeq
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/** `device/codex_cloud/` 下 timeseries v2 上传 JSON → `sample`（stepcount → STEPS + RING）。 */
@Singleton
class CloudBodyParser @Inject constructor(
    private val files: CaptureFileReader,
) : CaptureParser {
    private val json = Json { ignoreUnknownKeys = true }

    override val version: String = "0.1.0"

    override fun accepts(relativePath: String): Boolean =
        relativePath.startsWith("device/codex_cloud/")

    override fun parse(file: CaptureFileRef, previous: CaptureFileRef?): ParsedCapture {
        val endpoint = endpointFromPath(file.relativePath)
        if (isReproductiveDocument(endpoint)) {
            return ParsedCapture()
        }
        val text = runCatching { files.readBytes(file).decodeToString() }.getOrNull()
            ?: return ParsedCapture()
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return ParsedCapture()
        if (!root.containsKey("series")) {
            return ParsedCapture()
        }
        val warnings = mutableListOf<String>()
        val series = CloudTimeseriesCodec.decodeSeries(root)
        val timestamps = series["timestamp"]?.map { it.toLong() }.orEmpty()
        val count = series.values.maxOfOrNull { it.size } ?: 0
        if (count == 0) {
            return ParsedCapture()
        }
        val samples = mutableListOf<Sample>()
        val fromJson = json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("from", "cloud_upload")
                put("endpoint", endpoint)
            },
        )
        for (i in 0 until count) {
            val ts = timestamps.getOrNull(i) ?: continue
            when (endpoint) {
                "sleepfeature" -> {
                    series["sleep_phase"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.SLEEP_STAGE, ts,
                            seq = SampleSeq.stable(Metric.SLEEP_STAGE, ts, endpoint, i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                    series["respiratory_rate"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.RESP_RATE, ts,
                            seq = SampleSeq.stable(Metric.RESP_RATE, ts, endpoint, i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                    series["temperature"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.SKIN_TEMP, ts,
                            seq = SampleSeq.stable(Metric.SKIN_TEMP, ts, "$endpoint:temp", i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                    series["heart_rate"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.HR, ts,
                            seq = SampleSeq.stable(Metric.HR, ts, "$endpoint:hr", i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                }
                "stepcount" -> {
                    series["steps"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.STEPS, ts,
                            seq = SampleSeq.stable(Metric.STEPS, ts, endpoint, i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                }
                "heartrate", "interbeatinterval" -> {
                    series["bpm"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.HR, ts,
                            seq = SampleSeq.stable(Metric.HR, ts, endpoint, i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                    series["ibi"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.IBI, ts,
                            seq = SampleSeq.stable(Metric.IBI, ts, endpoint, i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                    series["rmssd"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.HRV_RMSSD, ts,
                            seq = SampleSeq.stable(Metric.HRV_RMSSD, ts, endpoint, i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                }
                "motion", "stepmotion" -> {
                    series["total_amplitude_mg"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.MOTION, ts,
                            seq = SampleSeq.stable(Metric.MOTION, ts, endpoint, i),
                            value = v,
                            value2 = series["sum_accel_mg_std"]?.getOrNull(i),
                            source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                }
                "temperature" -> {
                    series["temperature"]?.getOrNull(i)?.let { v ->
                        samples += Sample(
                            file.deviceId, Metric.SKIN_TEMP, ts,
                            seq = SampleSeq.stable(Metric.SKIN_TEMP, ts, endpoint, i),
                            value = v, source = SampleSource.RING, extraJson = fromJson,
                        )
                    }
                }
                else -> { /* 未映射端点：文件原样保留在 capture，不记 warning */ }
            }
        }
        return ParsedCapture(samples = samples, warnings = warnings)
    }

    private fun isReproductiveDocument(endpoint: String): Boolean =
        endpoint.startsWith("reproductive") ||
            endpoint == "dailycyclemapping" ||
            endpoint.contains("documents")

    private fun endpointFromPath(path: String): String {
        val name = path.substringAfterLast('/').substringBefore('.')
        val m = Regex("timeseries_v2_([a-z0-9]+)", RegexOption.IGNORE_CASE).find(name)
        if (m != null) return m.groupValues[1].lowercase()
        return name.lowercase()
    }
}
