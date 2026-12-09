package com.lab.ringcollect.source.ouracapture.verify

import com.lab.ringcollect.core.model.SyncError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.io.path.exists

class CaptureArchiveVerifierTest {
    private val verifier = CaptureArchiveVerifier()

    @Test
    fun `valid synthetic zip passes`() {
        val zip = SyntheticCaptureZip.build()
        val result = verifier.verify(ByteArrayInputStream(zip))
        assertTrue(result is CaptureArchiveVerifier.Result.Success)
        val ok = result as CaptureArchiveVerifier.Result.Success
        assertEquals(1, ok.dataFiles.size)
    }

    @Test
    fun `rejects seven corruption cases`() {
        val cases = listOf(
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(complete = false),
            ) to SyncError.OURA_CAPTURE_ZIP_INCOMPLETE,
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(fileCountOverride = 99),
            ) to SyncError.OURA_CAPTURE_ZIP_INCOMPLETE,
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(corruptShaFor = "device/codex_ble/events.tsv"),
            ) to SyncError.OURA_CAPTURE_INVALID_ARCHIVE,
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(
                    dataFiles = mapOf("device/codex_ble/events.tsv" to ByteArray(3)),
                    manifestOverride = "path\tbytes\tsha256\ndevice/codex_ble/events.tsv\t5\t" + "a".repeat(64) + "\n",
                ),
            ) to SyncError.OURA_CAPTURE_INVALID_ARCHIVE,
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(
                    dataFiles = mapOf("evil/../x" to byteArrayOf(1)),
                ),
            ) to SyncError.OURA_CAPTURE_INVALID_ARCHIVE,
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(omitExportCompleted = true),
            ) to SyncError.OURA_CAPTURE_ZIP_INCOMPLETE,
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(extraTrailingEntry = "trailing.txt"),
            ) to SyncError.OURA_CAPTURE_ZIP_INCOMPLETE,
        )
        for ((bytes, expected) in cases) {
            val r = verifier.verify(ByteArrayInputStream(bytes))
            assertTrue(r is CaptureArchiveVerifier.Result.Failure, "expected failure for $expected")
            assertEquals(expected, (r as CaptureArchiveVerifier.Result.Failure).error)
        }
    }

    @Test
    fun `real capture zip passes when present on workstation`() {
        val dir = Paths.get("E:/ring_collect_app/docs/refs/captures/oura_capture")
        if (!dir.exists()) return
        val zip = Files.list(dir).filter { it.toString().endsWith(".zip") }.findFirst().orElse(null)
            ?: return
        Files.newInputStream(zip).use { stream ->
            val result = verifier.verify(stream)
            assertTrue(
                result is CaptureArchiveVerifier.Result.Success,
                "real zip should pass: $zip",
            )
        }
    }
}
