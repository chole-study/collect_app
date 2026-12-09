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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExportZipBuilderTest {

    @Test
    fun zipContainsUtf8BomCsvAndManifest() {
        val dir = File.createTempFile("exp", "").parentFile!!
        val builder = ExportZipBuilder(dir)
        val built = builder.build(
            ExportBuildInput(
                participant = Participant("P009", 1, "https://x", 1),
                exportId = 9,
                mode = ExportMode.FULL,
                rangeStartUtcMs = 0,
                rangeEndUtcMs = 10,
                devices = listOf(
                    DeviceEntity(
                        id = 1, ringType = RingType.OURA, mac = "11:11:11:11:11:11",
                        serial = "SN", model = null, firmware = null, adNamePrefix = null,
                        deviceCode = "01", boundAtUtcMs = 0, unboundAtUtcMs = null,
                    ),
                ),
                samples = listOf(
                    SampleEntity(1, Metric.HR, 5, 0, 70.0, null, null, null, SampleSource.RING, null, null),
                ),
                labels = emptyList(),
                sessions = emptyList(),
                xalgoPackets = emptyList(),
                captureFiles = emptyList(),
                captureRoots = emptyMap(),
                waveformFiles = emptyList(),
                filesRoot = dir,
                appMeta = ExportAppMeta("0.1.0", 1),
                phoneMeta = PhoneMeta("m", 32),
                ouraCaptureMeta = OuraCaptureMeta(),
                zoneId = ZoneId.of("Asia/Shanghai"),
            ),
        )
        ZipFile(built.zipFile).use { zip ->
            val samples = zip.getEntry("samples_all.csv")
            assertTrue(samples != null)
            val bytes = zip.getInputStream(samples).readBytes()
            assertTrue(bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            assertTrue(zip.getEntry("manifest.json") != null)
        }
    }
}
