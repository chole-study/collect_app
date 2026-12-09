package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import java.io.FileOutputStream
import java.nio.file.Path
import java.security.MessageDigest
import java.time.ZoneId
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Exercise the production ZIP -> encrypted RCE -> decrypted ZIP path, including small buffers. */
class MergedCsvBufferExportTest {
    @TempDir lateinit var directory: Path
    private val mergedPath = "xalgo/AABBCCDDEEFF_02_merged.csv"
    private val header = "Datetime,skintemp_C,heatflux_uV,heart_rate,code\n"
    private val ts = 1_700_000_000_000L

    private fun sample(metric: Metric, offset: Long, value: Double) =
        SampleEntity(1, metric, ts + offset, 0, value, null, null, null, SampleSource.RING, null, null, 7)

    private fun verify(samples: List<SampleEntity>, expectedRows: List<String>) {
        val root = directory.toFile()
        val input = ExportBuildInput(
            participant = Participant("SYNTHETIC", 1, null, 1, enrollmentId = 7),
            exportId = 1, mode = ExportMode.FULL, rangeStartUtcMs = ts, rangeEndUtcMs = maxOf(ts + 5_000, (samples.maxOfOrNull { it.tsUtcMs } ?: ts) + 1),
            devices = listOf(DeviceEntity(id = 1, ringType = RingType.XALGO, mac = "AA:BB:CC:DD:EE:FF",
                serial = null, model = null, firmware = null, adNamePrefix = null, deviceCode = "02",
                boundAtUtcMs = 1, unboundAtUtcMs = null)),
            samples = samples, labels = emptyList(), sessions = emptyList(), xalgoPackets = emptyList(),
            captureFiles = emptyList(), captureRoots = emptyMap(), filesRoot = root,
            appMeta = ExportAppMeta("test", 1), phoneMeta = PhoneMeta("synthetic", 32),
            ouraCaptureMeta = OuraCaptureMeta(), zoneId = ZoneId.of("UTC"), enrollmentId = 7,
        )
        // Synthetic test key only; never reads any installed app or participant key.
        val key = ByteArray(32) { (it + 1).toByte() }
        val encryptor = ExportEncryptor()
        val rce = directory.resolve("synthetic.rce").toFile()
        ExportZipBuilder(root).buildTo(input, encryptor.openEncryptingStream(FileOutputStream(rce), key))
        val plain = directory.resolve("decrypted.zip").toFile()
        encryptor.decryptRceToZip(rce, plain, key)
        key.fill(0)
        ZipFile(plain).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry(mergedPath)).readBytes()
            val expected = ("\uFEFF" + header + expectedRows.joinToString("") { "$it\n" }).toByteArray(Charsets.UTF_8)
            assertTrue(bytes.isNotEmpty(), "Merged CSV must contain its header even with no samples")
            val completeRows = (bytes.count { it == '\n'.code.toByte() } - 1).coerceAtLeast(0)
            assertTrue(bytes.contentEquals(expected), "Merged CSV must contain exact UTF-8 BOM, header and every data row: " +
                "expectedBytes=${expected.size}, actualBytes=${bytes.size}, expectedDataRows=${expectedRows.size}, " +
                "actualCompleteDataRows=$completeRows, actualTail=${bytes.toString(Charsets.UTF_8).takeLast(64)}")
            val manifest = Json.parseToJsonElement(zip.getInputStream(zip.getEntry("manifest.json"))
                .readBytes().toString(Charsets.UTF_8)).jsonObject
            val entry = manifest.getValue("files").jsonArray.map { it.jsonObject }
                .single { it.getValue("path").jsonPrimitive.content == mergedPath }
            assertEquals(expectedRows.size, entry.getValue("rows").jsonPrimitive.content.toInt())
            assertEquals(expected.size.toLong(), entry.getValue("bytes").jsonPrimitive.content.toLong())
            val expectedSha = MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) }
            assertEquals(expectedSha, entry.getValue("sha256").jsonPrimitive.content)
        }
    }

    @Test fun bufferedMergedCsvRetainsEveryRowThroughEncryptedExport() {
        verify(listOf(sample(Metric.HR, 0, 61.0), sample(Metric.HR, 1_000, 62.0),
            sample(Metric.HEAT_FLUX, 2_000, 4.5), sample(Metric.SKIN_TEMP, 3_000, 32.5)),
            listOf("14/11/2023 22:13:20,,,61.0,1", "14/11/2023 22:13:21,,,62.0,1",
                "14/11/2023 22:13:22,,4.5,,0", "14/11/2023 22:13:23,32.5,,,0"))
    }

    @Test fun emptyMergedCsvStillContainsUtf8HeaderAndAccurateManifest() {
        verify(emptyList(), emptyList())
    }

    @Test fun largeMergedCsvRetainsAllRowsAndFinalTailBeyondWriterBuffer() {
        val samples = (0 until 1_000).map { sample(Metric.HR, it * 1_000L, 60.0 + it % 40) }
        val formatter = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss", java.util.Locale.ROOT)
        val expectedRows = (0 until 1_000).map { index ->
            val date = java.time.Instant.ofEpochMilli(ts + index * 1_000L).atZone(ZoneId.of("UTC")).format(formatter)
            "$date,,,${60.0 + index % 40},1"
        }
        assertEquals("14/11/2023 22:29:59,,,99.0,1", expectedRows.last())
        val expectedBytes = ("\uFEFF" + header + expectedRows.joinToString("") { "$it\n" }).toByteArray(Charsets.UTF_8)
        assertTrue(expectedBytes.size > 16_384, "Fixture must exceed two encoder buffers to expose tail truncation")
        // verify performs a real encrypted RCE round trip and compares every byte including
        // the final row, plus exact manifest row count, byte length and SHA256.
        verify(samples, expectedRows)
    }
}
