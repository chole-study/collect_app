package com.lab.ringcollect.source.ouraextract

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.database.Cursor
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import java.io.File
import java.io.FileInputStream
import java.util.UUID

class OuraExtractException(message: String) : Exception(message)

/**
 * 另一只 App 用来连接采集版 Oura、发起一轮本地同步，并把六类采集文件提取成 ZIP。
 * 不直接连接戒指。采集版签名权限不匹配时，接口会拒绝读取。
 */
class OuraCaptureBridge(private val context: Context) {
    private val resolver get() = context.contentResolver
    private val authority = Uri.parse(OuraExportContract.AUTHORITY)
    private val verifier = CaptureArchiveVerifier()

    fun ouraInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(OuraExportContract.OURA_PACKAGE, 0)
    }.isSuccess

    fun permissionGranted(): Boolean =
        context.checkSelfPermission(OuraExportContract.PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun launchOura() {
        if (!ouraInstalled()) throw OuraExtractException("请先安装配套 Oura 采集版")
        val intent = Intent().setClassName(
            OuraExportContract.OURA_PACKAGE,
            OuraExportContract.LAUNCHER_ACTIVITY,
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun prepare(): String {
        val result = call("prepare_session", null, Bundle())
        return result.getString("protocol_version")
            ?: result.getString("build")
            ?: result.getString("prepare")
            ?: ""
    }

    fun statusText(): String {
        val uri = Uri.parse(OuraExportContract.STATUS_URI)
        val rows = mutableListOf<Map<String, String>>()
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            val names = cursor.columnNames
            while (cursor.moveToNext()) {
                rows += names.associateWith { name ->
                    val index = cursor.getColumnIndex(name)
                    if (index < 0 || cursor.isNull(index)) "" else cursor.cell(index)
                }
            }
        } ?: throw OuraExtractException("采集版读取接口未就绪")
        return OuraExportContract.summarizeStatus(rows)
    }

    fun captureBuild(): String {
        val text = statusText()
        return text.lineSequence().firstOrNull { OuraExportContract.supportsCapture(it) }.orEmpty()
    }

    fun requestSync(requestId: String, boundaryEpochMs: Long, protocolVersion: String) {
        require(OuraExportContract.isRequestId(requestId))
        val extras = Bundle().apply {
            putString("sync_request_id", requestId)
            putLong("scene_end_epoch_ms", boundaryEpochMs)
            putString("protocol_version", protocolVersion)
        }
        call("sync_request", null, extras)
    }

    fun readSync(): SyncRead {
        val result = call("sync_status", null, Bundle())
        val body = result.getString("json").orEmpty()
        if (body.isNotBlank()) return OuraExportContract.parseSync(body)
        val phase = result.getString("phase").orEmpty()
        val message = result.getString("message").orEmpty()
        val kind = when (phase) {
            "failed" -> SyncWait.Failed
            "ready" -> SyncWait.Ready
            else -> SyncWait.Continue
        }
        return SyncRead(kind, message, result.getString("request_id"), result.getLongOrNull("capture_ready_epoch_ms"))
    }

    fun folderSummary(): String {
        val root = captureRoot()
        if (!root.isDirectory) return "还没找到 Oura 采集目录。请先打开 Oura 采集版。"
        val lines = CaptureSnapshot.FOLDERS.map { folder ->
            val files = File(root, folder).listFiles()?.filter { it.isFile }
                ?: return "系统不允许读取采集目录。请允许「所有文件访问权限」。"
            "$folder · ${files.size} 个文件 · ${files.sumOf { it.length() }} 字节"
        }
        return lines.joinToString("\n")
    }

    fun requestBridgedSnapshot(spec: ArchiveSpec): VerifiedExport {
        val dir = context.filesDir
        File(dir, "extract.ready").delete()
        File(dir, "oura_live.tar").delete()
        File(dir, "extract.request").writeText("go")
        val ready = File(dir, "extract.ready")
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline && !ready.exists()) {
            Thread.sleep(300)
        }
        if (!ready.exists()) {
            throw OuraExtractException("采集目录还没送进来。请保持手机与电脑的调试连接后重试。")
        }
        val root = File(context.cacheDir, "oura-live").apply {
            deleteRecursively()
            mkdirs()
        }
        File(dir, "oura_live.tar").inputStream().use { TarArchive.extractFiles(it, root) }
        val bytes = try {
            CaptureSnapshot().build(root, spec)
        } catch (error: IllegalStateException) {
            throw OuraExtractException(error.message ?: "采集目录里还没有文件")
        }
        ready.delete()
        return verify(bytes)
    }

    fun snapshotInstalledCapture(spec: ArchiveSpec): VerifiedExport {
        val root = captureRoot()
        if (!root.isDirectory) throw OuraExtractException("还没找到 Oura 采集目录。请先打开 Oura 采集版。")
        if (CaptureSnapshot.FOLDERS.none { File(root, it).listFiles() != null }) {
            throw OuraExtractException("系统不允许读取采集目录。请允许「所有文件访问权限」后再提取。")
        }
        val bytes = try {
            CaptureSnapshot().build(root, spec)
        } catch (error: IllegalStateException) {
            throw OuraExtractException(error.message ?: "采集目录里还没有文件")
        }
        return verify(bytes)
    }

    fun extract(spec: ArchiveSpec): VerifiedExport {
        val params = OuraExportContract.archiveParameters(spec)
        val uri = Uri.parse(OuraExportContract.ARCHIVE_URI).buildUpon().apply {
            params.forEach { (key, value) -> appendQueryParameter(key, value) }
        }.build()
        val bytes = resolver.openFileDescriptor(uri, "r")?.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
        } ?: throw OuraExtractException("无法读取导出文件")
        return verify(bytes)
    }

    private fun verify(bytes: ByteArray): VerifiedExport {
        val verified = verifier.verify(bytes.inputStream())
        if (verified is CaptureArchiveVerifier.Result.Failure) {
            throw OuraExtractException(verified.error.userMessage)
        }
        val success = verified as CaptureArchiveVerifier.Result.Success
        return VerifiedExport(bytes, success.dataFiles.size, success.totalBytes)
    }

    private fun captureRoot(): File =
        File(Environment.getExternalStorageDirectory(), "Android/data/${OuraExportContract.OURA_PACKAGE}/files")

    fun publishToDownloads(displayName: String, bytes: ByteArray): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/OuraCapture")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw OuraExtractException("无法创建下载文件")
        resolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: throw OuraExtractException("无法写入下载文件")
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    fun newRequestId(): String = UUID.randomUUID().toString()

    private fun call(method: String, arg: String?, extras: Bundle): Bundle {
        if (!ouraInstalled()) throw OuraExtractException("请先安装配套 Oura 采集版")
        if (!permissionGranted()) {
            throw OuraExtractException("本 App 与 Oura 采集版签名不一致，无法读取采集数据")
        }
        return try {
            resolver.call(authority, method, arg, extras)
                ?: throw OuraExtractException("采集版读取接口未就绪")
        } catch (error: OuraExtractException) {
            throw error
        } catch (error: SecurityException) {
            throw OuraExtractException(
                error.message ?: "本 App 与 Oura 采集版签名不一致，无法读取采集数据",
            )
        } catch (error: IllegalArgumentException) {
            throw OuraExtractException(error.message ?: "采集版拒绝了这次读取")
        }
    }
}

data class VerifiedExport(val bytes: ByteArray, val fileCount: Int, val totalBytes: Long)

private fun Bundle.getLongOrNull(key: String): Long? =
    if (containsKey(key)) getLong(key) else null

private fun Cursor.cell(index: Int): String = when (getType(index)) {
    Cursor.FIELD_TYPE_INTEGER, Cursor.FIELD_TYPE_FLOAT -> getLong(index).toString()
    Cursor.FIELD_TYPE_STRING -> getString(index).orEmpty()
    else -> ""
}
