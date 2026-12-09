package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.*
import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.core.model.session.*
import java.nio.file.Files
import java.time.ZoneId
import java.util.zip.ZipFile
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CurrentCollectionExportTest {
    private val t = 1_700_000_000_000L
    private fun device(id: Long, type: RingType) = DeviceEntity(id, type, "SYNTHETIC-$id", null, null, null, null, null, t, null)
    private fun sample(id: Long, metric: Metric, value: Double, at: Long = t) = SampleEntity(id, metric, at, 0, value, null, null, null, SampleSource.RING, null, null)
    private fun export(samples: List<SampleEntity>, check: (ZipFile) -> Unit) {
        val root = Files.createTempDirectory("synthetic-current-export").toFile()
        try {
            val session = CollectionSession(id = 1, sessionUuid = "synthetic", ringSessionId = 1, kind = SessionKind.SLEEP,
                startUtcMs = t, endUtcMs = t + 60000, startTzOffsetMin = 0, status = SessionStatus.ENDED,
                maxDurationMin = 840, createdUtcMs = t, updatedUtcMs = t)
            val input = ExportBuildInput(Participant("SYNTHETIC", 1, null, 1), 1, ExportMode.FULL, t, t + 60000,
                listOf(device(1, RingType.XALGO), device(2, RingType.OURA)), samples, emptyList(), emptyList(), emptyList(), emptyList(), emptyMap(), filesRoot = root,
                appMeta = ExportAppMeta("test", 1), phoneMeta = PhoneMeta("synthetic", 33), ouraCaptureMeta = OuraCaptureMeta(), zoneId = ZoneId.of("UTC"),
                sessionBundle = SessionExportBundle(sessions = listOf(session)))
            ZipFile(ExportZipBuilder(root).build(input).zipFile).use(check)
        } finally { root.deleteRecursively() }
    }
    private fun ZipFile.text(path: String): String {
        val entry = getEntry(path)
        assertNotNull(entry, "Missing $path")
        return getInputStream(entry).readBytes().decodeToString().removePrefix("\uFEFF")
    }
    @Test fun perRingTablesContainOnlyTheirOwnMetricRows() = export(listOf(
        sample(1, Metric.HR, 71.0), sample(2, Metric.HR, 61.0), sample(99, Metric.HR, 191.0),
        sample(1, Metric.SKIN_TEMP, 32.0), sample(2, Metric.SKIN_TEMP, 33.0), sample(1, Metric.SPO2_PCT, 98.0),
    )) { zip ->
        assertTrue(zip.text("oura/hr_ibi.csv").contains("61.0"))
        assertFalse(zip.text("oura/hr_ibi.csv").contains("71.0"))
        assertFalse(zip.text("oura/hr_ibi.csv").contains("191.0"))
        assertTrue(zip.text("oura/temperature.csv").contains("33.0"))
        assertFalse(zip.text("oura/temperature.csv").contains("32.0"))
        for ((name, value) in listOf("hr" to "71.0", "spo2" to "98.0", "temperature" to "32.0")) {
            val lines = zip.text("xalgo/$name.csv").trim().lines()
            assertEquals(2, lines.size, name)
            assertTrue(lines[1].endsWith(value))
        }
    }
    @Test fun sessionBloodOxygenHasOwnSliceAndManifestEntry() = export(listOf(
        sample(1, Metric.SPO2_PCT, 98.0), sample(2, Metric.SPO2_PCT, 91.0),
        sample(1, Metric.SPO2_PCT, 88.0, t - 4 * 3_600_000),
    )) { zip ->
        val dir = zip.entries().asSequence().single { it.name.endsWith("/session.json") }.name.removeSuffix("/session.json")
        val path = "$dir/own_ring/spo2.csv"
        val csv = zip.text(path)
        assertTrue(csv.contains("spo2_pct")); assertTrue(csv.contains("98.0"))
        assertFalse(csv.contains("91.0")); assertFalse(csv.contains("88.0"))
        assertTrue(zip.text("manifest.json").contains(path))
    }
    @Test fun missingOwnMetricsStillHaveOneHeaderAndNoFabricatedRows() = export(emptyList()) { zip ->
        for (name in listOf("hr", "spo2", "temperature")) assertEquals(1, zip.text("xalgo/$name.csv").trim().lines().size)
    }
}
