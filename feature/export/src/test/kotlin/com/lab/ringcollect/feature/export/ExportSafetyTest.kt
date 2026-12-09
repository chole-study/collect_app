package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.ZoneId
import java.util.zip.ZipFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** D16：全局日志不跨入组导出，只产出加密 .rce，保留旧密文。 */
class ExportSafetyTest {
    private val key = ByteArray(32) { (it + 7).toByte() }
    private val hex64 = "ab".repeat(32)

    private fun input(dir: File, logDir: File?, enrollmentId: Long = 4L) = ExportBuildInput(
        participant = Participant("P009", 1, "https://x", 1, enrollmentId = enrollmentId),
        exportId = 9,
        mode = ExportMode.FULL,
        rangeStartUtcMs = 0,
        rangeEndUtcMs = 10,
        devices = listOf(
            DeviceEntity(
                id = 1, ringType = RingType.XALGO, mac = "C0:2E:84:32:05:65", serial = null, model = null,
                firmware = null, adNamePrefix = null, deviceCode = "01", boundAtUtcMs = 0, unboundAtUtcMs = null,
            ),
        ),
        samples = emptyList(), labels = emptyList(), sessions = emptyList(), xalgoPackets = emptyList(),
        captureFiles = emptyList(), captureRoots = emptyMap(), waveformFiles = emptyList(),
        filesRoot = dir,
        appMeta = ExportAppMeta("0.1.0", 1), phoneMeta = PhoneMeta("m", 32), ouraCaptureMeta = OuraCaptureMeta(),
        zoneId = ZoneId.of("Asia/Shanghai"),
        researcherLogDir = logDir,
        enrollmentId = enrollmentId,
    )

    private fun tmp(): File = Files.createTempDirectory("exp-safety").toFile()

    @Test
    fun encryptedExport_leavesNoPlaintextZipOnDisk_andRoundTrips() {
        val dir = tmp()
        val rce = File(dir, "export_tmp_9.rce")
        val encryptor = ExportEncryptor()
        val meta = ExportZipBuilder(dir).buildTo(input(dir, null), encryptor.openEncryptingStream(FileOutputStream(rce), key))

        // 目录里只有 .rce，没有 .zip
        assertEquals(listOf("export_tmp_9.rce"), dir.list()!!.toList())
        val blob = rce.readBytes()
        assertEquals('R'.code.toByte(), blob[0])
        assertFalse(blob.decodeToString().contains("manifest.json"))
        // 密文开头不是 ZIP 本地文件头 PK\x03\x04
        assertFalse(blob[16] == 'P'.code.toByte() && blob[17] == 'K'.code.toByte())
        assertEquals(4L, meta.record.enrollmentId)

        val plain = File(dir, "dec.zip")
        encryptor.decryptRceToZip(rce, plain, key)
        ZipFile(plain).use { assertNotNull(it.getEntry("manifest.json")) }
    }

    @Test
    fun globalResearcherLogs_areRetainedLocallyButExcludedFromParticipantPackages() {
        val dir = tmp()
        val logs = File(dir, "researcher_log").apply { mkdirs() }
        File(logs, "researcher_20261110.log").writeText(
            "2026-11-10T01:00:00Z INFO sync connect mac=**:**:**:05:65\n" +
                "2026-11-10T01:00:01Z INFO auth key=$hex64\n" +
                "2026-11-10T01:00:02Z WARN upload upload_token=sk-live-12345 research_key: AAAA auth_id=987\n" +
                "2026-11-10T01:00:03Z INFO http Authorization: Bearer abc.def.ghi\n",
        )
        File(logs, "other.txt").writeText("not a log")
        val out = File(dir, "o.zip")
        FileOutputStream(out).use { ExportZipBuilder(dir).buildTo(input(dir, logs), it) }

        ZipFile(out).use { zip ->
            val entry = zip.getEntry("logs/researcher_20261110.log")
            assertNull(entry)
            assertNull(zip.getEntry("logs/other.txt"))
            val manifest = zip.getInputStream(zip.getEntry("manifest.json")).readBytes().decodeToString()
            assertFalse(manifest.contains("logs/researcher_20261110.log"))
        }
        assertTrue(File(logs,"researcher_20261110.log").isFile)
    }

    @Test
    fun noLogDir_meansNoLogsEntries() {
        val dir = tmp()
        val out = File(dir, "o.zip")
        FileOutputStream(out).use { ExportZipBuilder(dir).buildTo(input(dir, File(dir, "missing")), it) }
        ZipFile(out).use { zip -> assertTrue(zip.entries().asSequence().none { it.name.startsWith("logs/") }) }
    }

    @Test
    fun tempCleaner_removesLeftoverPlaintextButPreservesEncryptedFiles() {
        val dir = tmp()
        File(dir, "export_tmp_1.zip").writeText("PK-plain")
        File(dir, "export_tmp_2.rce").writeText("PK plaintext despite encrypted extension")
        val encrypted = File(dir, "export_tmp_4.rce")
        ExportEncryptor().openEncryptingStream(encrypted.outputStream(), key).use { it.write(byteArrayOf(1, 2, 3)) }
        val encryptedBytes = encrypted.readBytes()
        File(dir, "export_tmp_3.zip").writeText("RCE encrypted")
        File(dir, "keep.db").writeText("db")
        val exports = File(dir, "exports").apply { mkdirs() }
        File(exports, "3.rce").writeText("persisted")
        assertEquals(2, ExportTempCleaner.clean(dir))
        assertEquals(setOf("keep.db", "exports", "export_tmp_4.rce", "export_tmp_3.zip"), dir.list()!!.toSet())
        assertTrue(encryptedBytes.contentEquals(encrypted.readBytes()))
        assertTrue(File(exports, "3.rce").isFile)
    }

    @Test
    fun logRedactor_masksSecretsButKeepsNormalText() {
        assertEquals("hello world", LogRedactor.redact("hello world"))
        assertEquals("a ***", LogRedactor.redact("a $hex64"))
        assertEquals("x token=***", LogRedactor.redact("x token=abcdef"))
        assertEquals("auth_id: ***", LogRedactor.redact("auth_id: 99"))
    }
}
