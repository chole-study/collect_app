package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import java.io.File
import java.time.ZoneId
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExportContractTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun zipHasRequiredPathsAndManifestFields() {
        val dir = File.createTempFile("contract", "").parentFile!!
        val builder = ExportZipBuilder(dir)
        val built = builder.build(
            ExportBuildInput(
                participant = Participant("P009", 1, "https://x", 1),
                exportId = 17,
                mode = ExportMode.FULL,
                rangeStartUtcMs = 0,
                rangeEndUtcMs = 86_400_000,
                devices = listOf(
                    DeviceEntity(
                        id = 1, ringType = RingType.OURA, mac = "11:11:11:11:11:11",
                        serial = "SN", model = "COR", firmware = "1", adNamePrefix = null,
                        deviceCode = "01", boundAtUtcMs = 0, unboundAtUtcMs = null,
                    ),
                    DeviceEntity(
                        id = 2, ringType = RingType.XALGO, mac = "C0:2E:84:32:05:65",
                        serial = "XR", model = "XALGO_RING", firmware = "1.0", adNamePrefix = "XALGO_RING",
                        deviceCode = "01", boundAtUtcMs = 0, unboundAtUtcMs = null,
                    ),
                ),
                samples = listOf(
                    SampleEntity(2, Metric.HR, 1000, 0, 72.0, null, null, null, SampleSource.RING, null, null),
                    SampleEntity(2, Metric.SKIN_TEMP, 2000, 0, 36.5, null, null, null, SampleSource.RING, null, null),
                ),
                labels = emptyList(),
                sessions = emptyList(),
                xalgoPackets = emptyList(),
                captureFiles = emptyList(),
                captureRoots = emptyMap(),
                waveformFiles = emptyList(),
                filesRoot = dir,
                appMeta = ExportAppMeta("0.1.0", 1),
                phoneMeta = PhoneMeta("test", 33),
                ouraCaptureMeta = OuraCaptureMeta("7.18.1", "snap", mapOf("ready" to "1")),
                zoneId = ZoneId.of("Asia/Shanghai"),
            ),
        )
        ZipFile(built.zipFile).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            for (path in ExportPaths.REQUIRED_CSV_OR_JSON) {
                assertTrue(names.contains(path), "missing $path")
            }
            assertTrue(names.any { it.startsWith("xalgo/") && it.endsWith("_merged.csv") })
            val manifestText = zip.getInputStream(zip.getEntry("manifest.json")).reader().readText()
            val root = json.parseToJsonElement(manifestText).jsonObject
            for (key in ExportPaths.MANIFEST_REQUIRED_KEYS) {
                assertTrue(root.containsKey(key), "manifest missing $key")
            }
            assertTrue(root["timezone"]!!.jsonPrimitive.content == "Asia/Shanghai")
            assertTrue(root["devices"]!!.jsonArray.size >= 2)
            assertTrue(root["coverage"]!!.jsonArray.isNotEmpty())
            assertTrue(root["oura_capture"]!!.jsonObject.containsKey("status"))
        }
    }
}
