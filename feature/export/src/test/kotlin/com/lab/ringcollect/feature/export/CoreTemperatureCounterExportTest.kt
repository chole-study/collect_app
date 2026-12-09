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

class CoreTemperatureCounterExportTest {
    @Test fun estimatedCoreAndCumulativeCounterHaveSeparateFilesAndNeverBecomeSkinOrDelta() {
        val root = Files.createTempDirectory("synthetic-core-counter").toFile()
        try {
            val t = 1_700_000_000_000L
            fun row(metric: Metric, value: Double, extra: String? = null, offset: Long = 0) = SampleEntity(
                deviceId = 1, metric = metric, tsUtcMs = t + offset, seq = 0, value = value, value2 = null,
                endUtcMs = null, quality = null, source = SampleSource.RING, rawPacketId = null, extraJson = extra,
            )
            val marker = """{"cumulative":true,"source":"current_steps_snapshot"}"""
            val rows = listOf(row(Metric.CORE_TEMP, 36.7), row(Metric.STEPS, 100.0, marker), row(Metric.STEPS, 5.0, offset = 1000))
            val session = CollectionSession(id = 1, sessionUuid = "synthetic", ringSessionId = 1, kind = SessionKind.SLEEP,
                startUtcMs = t, endUtcMs = t + 60000, startTzOffsetMin = 0, status = SessionStatus.ENDED, maxDurationMin = 840, createdUtcMs = t, updatedUtcMs = t)
            val device = DeviceEntity(id = 1, ringType = RingType.XALGO, mac = "SYNTHETIC", serial = null,
                model = null, firmware = null, adNamePrefix = null, deviceCode = null, boundAtUtcMs = 1, unboundAtUtcMs = null)
            val input = ExportBuildInput(Participant("SYNTHETIC", 1, null, 1), 1, ExportMode.FULL, t, t + 60000,
                listOf(device), rows, emptyList(), emptyList(), emptyList(), emptyList(), emptyMap(), filesRoot = root,
                appMeta = ExportAppMeta("test", 1), phoneMeta = PhoneMeta("synthetic", 33), ouraCaptureMeta = OuraCaptureMeta(), zoneId = ZoneId.of("UTC"),
                sessionBundle = SessionExportBundle(sessions = listOf(session)))
            ZipFile(ExportZipBuilder(root).build(input).zipFile).use { zip ->
                fun text(path: String) = zip.getInputStream(zip.getEntry(path)).readBytes().decodeToString().removePrefix("\uFEFF")
                val dir = zip.entries().asSequence().single { it.name.endsWith("/session.json") }.name.removeSuffix("/session.json")
                assertTrue(text("xalgo/core_temperature.csv").contains("36.7"))
                assertTrue(text("$dir/own_ring/core_temp.csv").contains("36.7"))
                assertEquals(1, text("$dir/own_ring/skin_temp.csv").trim().lines().size)
                assertFalse(text("xalgo/steps.csv").contains("100.0"))
                assertTrue(text("xalgo/steps.csv").contains("5.0"))
                assertFalse(text("$dir/own_ring/steps.csv").contains("100.0"))
                assertTrue(text("$dir/own_ring/step_counter_snapshots.csv").contains("current_steps_snapshot"))
                assertTrue(text("samples_all.csv").contains("CORE_TEMP"))
                assertTrue(XalgoMergedCsvBuilder.rowsFromSamples(rows).isEmpty())
            }
        } finally { root.deleteRecursively() }
    }
}
