package com.lab.ringcollect.feature.export.crypto

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.feature.export.ExportBuildInput
import com.lab.ringcollect.feature.export.ExportZipBuilder
import java.io.File
import java.security.MessageDigest
import java.time.ZoneId
import java.util.zip.ZipFile
import javax.crypto.AEADBadTagException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExportEncryptorTest {

    private val key = ByteArray(32) { (it + 1).toByte() }
    private val wrongKey = ByteArray(32) { 0x99.toByte() }
    private val encryptor = ExportEncryptor()

    @Test
    fun ciphertextHidesPlaintextMarkers() {
        val built = miniZip()
        val rce = File(built.parentFile, "out.rce")
        try {
            encryptor.encryptZipToRce(built, rce, key)
            val blob = rce.readBytes()
            val ascii = blob.decodeToString()
            assertFalse(ascii.contains("manifest.json"))
            assertFalse(ascii.contains("samples_all"))
            assertFalse(ascii.contains("ring_type"))
            assertFalse(ascii.contains("\"schema_version\""))
        } finally {
            built.delete()
            rce.delete()
        }
    }

    @Test
    fun wrongKeyCannotDecrypt() {
        val built = miniZip()
        val rce = File(built.parentFile, "out.rce")
        val out = File(built.parentFile, "dec.zip")
        try {
            encryptor.encryptZipToRce(built, rce, key)
            val err = assertThrows(Exception::class.java) {
                encryptor.decryptRceToZip(rce, out, wrongKey)
            }
            var t: Throwable? = err
            var badTag = false
            while (t != null) {
                if (t is AEADBadTagException) {
                    badTag = true
                    break
                }
                t = t.cause
            }
            assertTrue(badTag, "expected AEADBadTagException, got $err")
        } finally {
            built.delete()
            rce.delete()
            out.delete()
        }
    }

    @Test
    fun roundTripMatchesOriginalZip() {
        val built = miniZip()
        val rce = File(built.parentFile, "out.rce")
        val plain = File(built.parentFile, "round.zip")
        try {
            val before = sha256File(built)
            encryptor.encryptZipToRce(built, rce, key)
            encryptor.decryptRceToZip(rce, plain, key)
            assertEquals(before, sha256File(plain))
            ZipFile(plain).use { z ->
                assertTrue(z.getEntry("manifest.json") != null)
                assertTrue(z.getEntry("samples_all.csv") != null)
            }
        } finally {
            built.delete()
            rce.delete()
            plain.delete()
        }
    }

    private fun miniZip(): File {
        val dir = File.createTempFile("enc", "").parentFile!!
        val builder = ExportZipBuilder(dir)
        val built = builder.build(
            ExportBuildInput(
                participant = Participant("P009", 1, "https://x", 1),
                exportId = 77,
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
                filesRoot = dir,
                appMeta = com.lab.ringcollect.feature.export.ExportAppMeta("0.1", 1),
                phoneMeta = com.lab.ringcollect.feature.export.PhoneMeta("test", 33),
                ouraCaptureMeta = com.lab.ringcollect.feature.export.OuraCaptureMeta(),
                zoneId = ZoneId.of("UTC"),
            ),
        ).zipFile
        return built
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { fis ->
            val buf = ByteArray(8192)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
