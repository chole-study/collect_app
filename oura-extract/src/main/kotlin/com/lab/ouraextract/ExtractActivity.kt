package com.lab.ouraextract

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.lab.ringcollect.source.ouraextract.ArchiveSpec
import com.lab.ringcollect.source.ouraextract.OuraCaptureBridge
import com.lab.ringcollect.source.ouraextract.OuraExportContract
import com.lab.ringcollect.source.ouraextract.OuraExtractException
import com.lab.ringcollect.source.ouraextract.OuraWorkflow
import com.lab.ringcollect.source.ouraextract.SyncWait
import com.lab.ringcollect.source.ouraextract.VerifiedExport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

class ExtractActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var running: Job? = null
    private val sceneId = UUID.randomUUID().toString()
    private var sceneStartEpochMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_extract)
        val bridge = OuraCaptureBridge(this)
        val status = findViewById<TextView>(R.id.status)
        val scene = findViewById<EditText>(R.id.scene)
        findViewById<Button>(R.id.open_oura).setOnClickListener {
            run("正在打开 Oura 采集版…", status) { bridge.launchOura(); "已打开 Oura 采集版。连接戒指后回到这里提取。" }
        }
        findViewById<Button>(R.id.refresh).setOnClickListener {
            run("正在读取…", status) {
                if (bridge.permissionGranted()) bridge.statusText() else "提取会打包采集版已经落盘的六类文件。戒指同步仍在 Oura 采集版里完成。"
            }
        }
        findViewById<Button>(R.id.sync_only).setOnClickListener {
            if (bridge.permissionGranted()) {
                run("正在请求本轮本地同步…", status) { sync(bridge, export = false, scene.text.toString()) }
            } else {
                bridge.launchOura()
                status.text = "已打开 Oura 采集版。请在里面同步戒指，再回到这里提取。"
            }
        }
        findViewById<Button>(R.id.extract).setOnClickListener {
            if (bridge.permissionGranted()) {
                run("正在同步并提取…", status) { sync(bridge, export = true, scene.text.toString()) }
                return@setOnClickListener
            }
            run("正在从采集目录提取…", status) { publishSnapshot(bridge, scene.text.toString()) }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun run(start: String, status: TextView, block: suspend () -> String) {
        if (running?.isActive == true) return
        status.text = start
        running = scope.launch {
            val text = try {
                withContext(Dispatchers.IO) { block() }
            } catch (error: OuraExtractException) {
                error.message ?: "这次没有完成"
            } catch (error: Exception) {
                error.message ?: "这次没有完成"
            }
            status.text = text
        }
    }

    private suspend fun sync(bridge: OuraCaptureBridge, export: Boolean, sceneName: String): String {
        val protocol = bridge.prepare()
        val build = runCatching { bridge.captureBuild() }.getOrDefault("")
        if (listOf(protocol, build).any { "capture-" in it && !OuraExportContract.supportsCapture(it) }) {
            throw OuraExtractException("请同时升级配套 Oura 采集版，再使用最新数据快照。")
        }
        val requestId = bridge.newRequestId()
        val boundary = System.currentTimeMillis()
        if (sceneStartEpochMs == 0L) sceneStartEpochMs = boundary
        bridge.requestSync(requestId, boundary, protocol.ifBlank { OuraExportContract.BUILD_MARKER })
        val deadline = System.currentTimeMillis() + WAIT_MS
        var latest = "正在补同步…"
        while (System.currentTimeMillis() < deadline) {
            val read = bridge.readSync()
            latest = read.message.ifBlank { latest }
            if (read.requestId != null && read.requestId != requestId) {
                throw OuraExtractException("本轮同步凭据不匹配，请重新同步。")
            }
            when (read.kind) {
                SyncWait.Ready -> {
                    if (!export) return "戒指本地同步完成。当前 ZIP 不会自动更新。"
                    return publish(bridge, requestId, boundary, sceneName)
                }
                SyncWait.Failed -> throw OuraExtractException(read.message.ifBlank { "本轮操作未完成。" })
                SyncWait.Continue -> delay(500)
            }
        }
        throw OuraExtractException("本轮同步等待超时，可重试。$latest")
    }

    private fun publishSnapshot(bridge: OuraCaptureBridge, sceneName: String): String {
        val boundary = System.currentTimeMillis()
        if (sceneStartEpochMs == 0L) sceneStartEpochMs = boundary
        val extracted = bridge.requestBridgedSnapshot(
            spec(sceneName, bridge.newRequestId(), boundary, OuraWorkflow.MANUAL_SYNC_SNAPSHOT),
        )
        return save(bridge, sceneName, extracted, "已从采集目录提取，已校验 ${extracted.fileCount} 个文件。")
    }

    private fun publish(bridge: OuraCaptureBridge, requestId: String, boundary: Long, sceneName: String): String {
        val extracted = bridge.extract(
            spec(sceneName, requestId, boundary, OuraWorkflow.MANUAL_SYNC_SNAPSHOT),
        )
        return save(bridge, sceneName, extracted, "同步并提取完成，已校验 ${extracted.fileCount} 个文件。")
    }

    private fun spec(sceneName: String, requestId: String, boundary: Long, workflow: OuraWorkflow): ArchiveSpec {
        val scene = sceneName.trim().ifEmpty { "数据快照" }
        return ArchiveSpec(
            workflow = workflow,
            requestId = requestId,
            boundaryEpochMs = boundary,
            snapshotEpochMs = System.currentTimeMillis(),
            scene = scene,
            sceneId = sceneId,
            sceneStartEpochMs = sceneStartEpochMs,
            sceneEndEpochMs = 0L,
            sceneActive = true,
            timezone = TimeZone.getDefault().id,
        )
    }

    private fun save(bridge: OuraCaptureBridge, sceneName: String, extracted: VerifiedExport, lead: String): String {
        val scene = sceneName.trim().ifEmpty { "数据快照" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date())
        val name = OuraExportContract.exportFileName(scene, stamp)
        bridge.publishToDownloads(name, extracted.bytes)
        return "$lead\n下载 / OuraCapture / $name"
    }

    private companion object {
        const val WAIT_MS = 120_000L
    }
}
