package com.lab.ringcollect.source.ouraextract

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class OuraExportContractTest {
    @Test
    fun `uuid request ids are accepted and short ids are not`() {
        assertTrue(OuraExportContract.isRequestId("b0ace5c5-1140-4b17-8c33-8312b6face8b"))
        assertFalse(OuraExportContract.isRequestId("short"))
        assertFalse(OuraExportContract.isRequestId("has space!!"))
    }

    @Test
    fun `snapshot is ready only after a fresh sync proof`() {
        val waiting = OuraExportContract.parseSync(
            """{"phase":"syncing","message":"正在补同步戒指数据","request_id":"b0ace5c5-1140-4b17-8c33-8312b6face8b","fresh_start_observed":false,"fresh_history_request_observed":false}""",
        )
        assertEquals(SyncWait.Continue, waiting.kind)

        val ready = OuraExportContract.parseSync(
            """{"phase":"ready","message":"本轮同步及记录落盘完成","request_id":"b0ace5c5-1140-4b17-8c33-8312b6face8b","capture_ready_epoch_ms":1794376890086,"fresh_start_observed":true,"fresh_history_request_observed":true}""",
        )
        assertEquals(SyncWait.Ready, ready.kind)
        assertEquals(1794376890086L, ready.captureReadyEpochMs)

        val failed = OuraExportContract.parseSync(
            """{"phase":"failed","message":"无法启动本轮同步","request_id":"b0ace5c5-1140-4b17-8c33-8312b6face8b"}""",
        )
        assertEquals(SyncWait.Failed, failed.kind)
        assertEquals("无法启动本轮同步", failed.message)
    }

    @Test
    fun `snapshot archive carries the fresh sync and does not filter by scene`() {
        val params = OuraExportContract.archiveParameters(
            ArchiveSpec(
                workflow = OuraWorkflow.MANUAL_SYNC_SNAPSHOT,
                requestId = "b0ace5c5-1140-4b17-8c33-8312b6face8b",
                boundaryEpochMs = 1794376879309L,
                snapshotEpochMs = 1794376890634L,
                scene = "数据快照",
                sceneId = "ebb9cc92-fa02-4c3e-81c6-295cf11bb628",
                sceneStartEpochMs = 0L,
                sceneEndEpochMs = 0L,
                sceneActive = false,
                timezone = "Asia/Shanghai",
            ),
        )
        assertEquals("manual_sync_snapshot", params.getValue("workflow"))
        assertEquals("1", params.getValue("require_fresh_sync"))
        assertEquals("b0ace5c5-1140-4b17-8c33-8312b6face8b", params.getValue("sync_request_id"))
        assertEquals("1794376879309", params.getValue("sync_boundary_epoch_ms"))
        assertEquals("consistent_append_prefix", params.getValue("snapshot_mode"))
        assertTrue(params.getValue("context").contains("\"markers_are_filter\":false"))
        assertTrue(params.getValue("context").contains("\"full_https_bodies_included\":false"))
        assertTrue(params.getValue("context").contains("\"scene\":\"数据快照\""))
    }

    @Test
    fun `ending a scene requires a scene end time`() {
        assertThrows<IllegalArgumentException> {
            OuraExportContract.archiveParameters(
                ArchiveSpec(
                    workflow = OuraWorkflow.SCENE_FINISH,
                    requestId = "b0ace5c5-1140-4b17-8c33-8312b6face8b",
                    boundaryEpochMs = 10L,
                    snapshotEpochMs = 11L,
                    scene = "办公",
                    sceneId = "ebb9cc92-fa02-4c3e-81c6-295cf11bb628",
                    sceneStartEpochMs = 1L,
                    sceneEndEpochMs = 0L,
                    sceneActive = true,
                    timezone = "Asia/Shanghai",
                ),
            )
        }
    }

    @Test
    fun `capture build must be the manual sync release`() {
        assertTrue(OuraExportContract.supportsCapture("oura-7.18.1-capture-20261111-v6-manual-sync"))
        assertFalse(OuraExportContract.supportsCapture("oura-7.18.1-capture-20261110-v4-snapshot"))
    }

    @Test
    fun `export file name keeps the scene label`() {
        assertEquals(
            "Oura_20261112_111500_数据快照.zip",
            OuraExportContract.exportFileName("数据快照", "20261112_111500"),
        )
        assertEquals(
            "Oura_20261112_111500_未分类.zip",
            OuraExportContract.exportFileName("a/b", "20261112_111500"),
        )
    }
}
