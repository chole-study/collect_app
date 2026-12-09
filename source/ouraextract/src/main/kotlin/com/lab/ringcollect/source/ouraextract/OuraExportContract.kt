package com.lab.ringcollect.source.ouraextract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class OuraWorkflow(val wire: String) {
    MANUAL_SYNC_ONLY("manual_sync_only"),
    MANUAL_SYNC_SNAPSHOT("manual_sync_snapshot"),
    SCENE_FINISH("scene_finish_fresh_sync_export"),
}

enum class SyncWait { Continue, Ready, Failed }

data class SyncRead(
    val kind: SyncWait,
    val message: String,
    val requestId: String? = null,
    val captureReadyEpochMs: Long? = null,
)

data class ArchiveSpec(
    val workflow: OuraWorkflow,
    val requestId: String,
    val boundaryEpochMs: Long,
    val snapshotEpochMs: Long,
    val scene: String,
    val sceneId: String,
    val sceneStartEpochMs: Long,
    val sceneEndEpochMs: Long,
    val sceneActive: Boolean,
    val timezone: String,
)

/**
 * 采集数据助手 0.2.1 与采集版 `v6-manual-sync` 之间的导出约定。
 * 戒指连接在采集版里完成；这里只描述怎么发起同步、怎么取出六类累计快照。
 */
object OuraExportContract {
    const val AUTHORITY = "content://com.ouraring.oura.codex.export"
    const val OURA_PACKAGE = "com.ouraring.oura"
    const val LAUNCHER_ACTIVITY = "com.ouraring.oura.launcher.LauncherActivity"
    const val PERMISSION = "com.ouraring.oura.permission.CAPTURE_EXPORT"
    const val STATUS_URI = "$AUTHORITY/status"
    const val ARCHIVE_URI = "$AUTHORITY/archive"
    const val EXPORTER_VERSION = "0.2.1"
    const val BUILD_MARKER = "v6-manual-sync"

    private val requestIdPattern = Regex("^[A-Za-z0-9_-]{8,80}$")
    private val scenePattern = Regex("^[\\p{L}\\p{N}_-]+$")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun isRequestId(id: String): Boolean = requestIdPattern.matches(id)

    fun supportsCapture(build: String): Boolean = BUILD_MARKER in build

    fun parseSync(body: String): SyncRead {
        val parsed = json.decodeFromString(SyncBody.serializer(), body)
        val kind = when {
            parsed.phase == "failed" -> SyncWait.Failed
            parsed.phase == "ready" && parsed.freshStartObserved && parsed.freshHistoryObserved -> SyncWait.Ready
            else -> SyncWait.Continue
        }
        return SyncRead(
            kind = kind,
            message = parsed.message,
            requestId = parsed.requestId,
            captureReadyEpochMs = parsed.captureReadyEpochMs,
        )
    }

    fun archiveParameters(spec: ArchiveSpec): Map<String, String> {
        require(isRequestId(spec.requestId)) { "sync request id" }
        if (spec.workflow == OuraWorkflow.SCENE_FINISH) {
            require(spec.sceneEndEpochMs > 0L) { "scene end is required" }
        }
        val context = json.encodeToString(ContextBody.serializer(), spec.toContext())
        return linkedMapOf(
            "workflow" to spec.workflow.wire,
            "require_fresh_sync" to "1",
            "sync_request_id" to spec.requestId,
            "sync_boundary_epoch_ms" to spec.boundaryEpochMs.toString(),
            "scene_end_epoch_ms" to spec.boundaryEpochMs.toString(),
            "snapshot_mode" to "consistent_append_prefix",
            "exporter_version" to EXPORTER_VERSION,
            "timezone" to spec.timezone,
            "context" to context,
        )
    }

    fun exportFileName(scene: String, stamp: String): String {
        val label = if (scenePattern.matches(scene)) scene else "未分类"
        return "Oura_${stamp}_$label.zip"
    }

    fun summarizeStatus(rows: List<Map<String, String>>): String {
        if (rows.isEmpty()) return "采集版还没有返回状态。"
        val build = rows.firstNotNullOfOrNull { it["build"] }.orEmpty()
        val folders = rows.mapNotNull { row ->
            val folder = row["folder"] ?: return@mapNotNull null
            val files = row["files"] ?: "?"
            val bytes = row["bytes"] ?: "?"
            "$folder · $files 个文件 · $bytes 字节"
        }
        return buildList {
            if (build.isNotEmpty()) add(build)
            addAll(folders)
        }.joinToString("\n")
    }
}

@Serializable
private data class SyncBody(
    val phase: String = "",
    val message: String = "",
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("capture_ready_epoch_ms") val captureReadyEpochMs: Long? = null,
    @SerialName("fresh_start_observed") val freshStartObserved: Boolean = false,
    @SerialName("fresh_history_request_observed") val freshHistoryObserved: Boolean = false,
)

@Serializable
private data class ContextBody(
    val scene: String,
    @SerialName("scene_id") val sceneId: String,
    @SerialName("scene_start_epoch_ms") val sceneStartEpochMs: Long,
    @SerialName("scene_end_epoch_ms") val sceneEndEpochMs: Long,
    @SerialName("scene_active_at_export") val sceneActiveAtExport: Boolean,
    @SerialName("scene_markers_are_snapshot_context") val sceneMarkersAreSnapshotContext: Boolean = true,
    @SerialName("markers_are_filter") val markersAreFilter: Boolean = false,
    @SerialName("exporter_version") val exporterVersion: String = OuraExportContract.EXPORTER_VERSION,
    val timezone: String,
    val workflow: String,
    @SerialName("require_fresh_sync") val requireFreshSync: Boolean = true,
    @SerialName("sync_request_id") val syncRequestId: String,
    @SerialName("sync_boundary_epoch_ms") val syncBoundaryEpochMs: Long,
    @SerialName("schema_version") val schemaVersion: Int = 1,
    val scope: String = "cumulative_six_capture_folders",
    @SerialName("snapshot_requested_epoch_ms") val snapshotRequestedEpochMs: Long,
    @SerialName("full_https_bodies_included") val fullHttpsBodiesIncluded: Boolean = false,
)

private fun ArchiveSpec.toContext() = ContextBody(
    scene = scene,
    sceneId = sceneId,
    sceneStartEpochMs = sceneStartEpochMs,
    sceneEndEpochMs = sceneEndEpochMs,
    sceneActiveAtExport = sceneActive,
    timezone = timezone,
    workflow = workflow.wire,
    syncRequestId = requestId,
    syncBoundaryEpochMs = boundaryEpochMs,
    snapshotRequestedEpochMs = snapshotEpochMs,
)
