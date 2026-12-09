package com.lab.ringcollect.source.ouraextract

import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files

class CaptureSnapshotTest {
    @Test
    fun `folder snapshot matches the assistant archive rules`() {
        val root = Files.createTempDirectory("oura-snapshot").toFile()
        val ble = root.resolve("codex_ble").apply { mkdir() }
        ble.resolve("events.tsv").writeText("id\t1\n")
        ble.resolve("skip me.txt").writeText("no")
        root.resolve("codex_http").apply { mkdir() }.resolve("http.tsv").writeText("ok\n")

        val bytes = CaptureSnapshot().build(root, sample())
        val verified = CaptureArchiveVerifier().verify(bytes.inputStream())
        val success = verified as CaptureArchiveVerifier.Result.Success
        assertEquals(listOf("device/codex_ble/events.tsv", "device/codex_http/http.tsv"), success.dataFiles.map { it.relativePath })
        assertEquals(success.dataFiles.sumOf { it.bytes }, success.totalBytes)
    }

    @Test
    fun `empty capture folders are refused`() {
        val root = Files.createTempDirectory("oura-empty").toFile()
        root.resolve("codex_ble").mkdir()
        assertThrows<IllegalStateException> {
            CaptureSnapshot().build(root, sample())
        }
    }

    private fun sample() = ArchiveSpec(
        workflow = OuraWorkflow.MANUAL_SYNC_SNAPSHOT,
        requestId = "b0ace5c5-1140-4b17-8c33-8312b6face8b",
        boundaryEpochMs = 1794376879309,
        snapshotEpochMs = 1794376890086,
        scene = "数据快照",
        sceneId = "11111111-1111-1111-1111-111111111111",
        sceneStartEpochMs = 1794376800000,
        sceneEndEpochMs = 0,
        sceneActive = true,
        timezone = "Asia/Shanghai",
    )
}
