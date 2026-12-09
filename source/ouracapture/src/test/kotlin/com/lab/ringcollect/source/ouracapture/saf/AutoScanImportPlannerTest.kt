package com.lab.ringcollect.source.ouracapture.saf

import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import com.lab.ringcollect.source.ouracapture.verify.SyntheticCaptureZip
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class AutoScanImportPlannerTest {
    private val verifier = CaptureArchiveVerifier()

    @Test
    fun `orders oldest first and skips imported manifests`() {
        val zipA = SyntheticCaptureZip.build(
            SyntheticCaptureZip.Spec(
                dataFiles = mapOf("device/codex_ble/events.tsv" to "v1".toByteArray()),
            ),
        )
        val zipB = SyntheticCaptureZip.build(
            SyntheticCaptureZip.Spec(
                dataFiles = mapOf("device/codex_ble/events.tsv" to "v2".toByteArray()),
            ),
        )
        val zipC = SyntheticCaptureZip.build(
            SyntheticCaptureZip.Spec(
                dataFiles = mapOf("device/codex_ble/events.tsv" to "v3".toByteArray()),
            ),
        )
        val shaA = verifier.peekManifestSha256(ByteArrayInputStream(zipA))!!
        val shaB = verifier.peekManifestSha256(ByteArrayInputStream(zipB))!!
        val shaC = verifier.peekManifestSha256(ByteArrayInputStream(zipC))!!
        val imported = mutableSetOf(shaA)
        val docs = listOf(
            ZipDocument("content://zip/b", "b.zip", lastModified = 2000L),
            ZipDocument("content://zip/a", "a.zip", lastModified = 1000L),
            ZipDocument("content://zip/c", "c.zip", lastModified = 3000L),
        )
        val manifestFor = mapOf(
            docs[0] to shaB,
            docs[1] to shaA,
            docs[2] to shaC,
        )
        val pending = AutoScanImportPlanner.pendingZipsOldestFirst(
            zips = docs,
            manifestSha256ForZip = { manifestFor[it]!! },
            wasManifestImported = imported::contains,
        )
        assertEquals(listOf("b.zip", "c.zip"), pending.map { it.displayName })
    }
}
