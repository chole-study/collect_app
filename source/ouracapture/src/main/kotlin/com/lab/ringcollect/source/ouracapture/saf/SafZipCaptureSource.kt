package com.lab.ringcollect.source.ouracapture.saf

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.lab.ringcollect.core.model.BatchToken
import com.lab.ringcollect.core.model.CaptureSource
import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.OuraImportMode
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.SyncSummary
import com.lab.ringcollect.source.ouracapture.config.OuraImportPreferences
import com.lab.ringcollect.source.ouracapture.store.CaptureStore
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import com.lab.ringcollect.source.ouracapture.zipimport.CaptureZipImporter
import com.lab.ringcollect.source.ouracapture.zipimport.ZipRejectedException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 契约 §10.0 主路径：SAF 选手动 ZIP + 可选目录自动扫描。
 */
@Singleton
class SafZipCaptureSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: OuraImportPreferences,
    private val zipImporter: CaptureZipImporter,
    private val safLauncher: SafImportLauncher,
    private val treeScanner: DocumentTreeZipScanner,
    private val store: CaptureStore,
    private val verifier: CaptureArchiveVerifier,
    /** WP4（D9 #1）：Oura 设备本地 ID 由编排层的 Room 实现提供，不再写死。 */
    private val deviceResolver: OuraDeviceResolver,
) : CaptureSource {
    private var pendingCommit: CompletableDeferred<Unit>? = null

    override suspend fun probe(): CaptureStatus {
        val installed = isOuraInstalled()
        val version = if (installed) readOuraVersion() else null
        val tree = preferences.treeUri()
        val autoOn = preferences.isAutoScanEnabled()
        val raw = buildMap {
            put("import_mode", preferences.importMode().name)
            put("auto_scan_enabled", autoOn.toString())
            put("tree_authorized", (tree != null).toString())
            preferences.lastSuccessfulImportUtcMs()?.let { put("last_import_utc_ms", it.toString()) }
        }
        return CaptureStatus(
            installed = installed,
            versionName = version,
            signatureMatches = false,
            providerReady = false,
            rawStatus = raw,
            latestBleEventUtcMs = null,
        )
    }

    override fun import(): Flow<SyncEvent> = error("Enrollment context required")
    override fun import(enrollmentId: Long): Flow<SyncEvent> = importInternal(ImportTrigger.AUTO_OR_MANUAL, enrollmentId)

    /** 用户点【导入 Oura 数据】时调用。 */
    fun importManual(enrollmentId: Long): Flow<SyncEvent> = importInternal(ImportTrigger.MANUAL_ONLY, enrollmentId)

    private enum class ImportTrigger { AUTO_OR_MANUAL, MANUAL_ONLY }

    /**
     * 导入界面已选好的单个 ZIP（D9 #1，经 `DeviceRepository.importOuraZip` 到编排层）。
     * 坏包不抛异常，以 `Completed(complete=false, error=…)` 结束（D6 WP1 第 8 条）。
     */
    override fun importZip(contentUri: String): Flow<SyncEvent> = error("Enrollment context required")
    override fun importZip(contentUri: String, enrollmentId: Long): Flow<SyncEvent> = importFromUris(enrollmentId) { listOf(Uri.parse(contentUri)) }

    private fun importInternal(trigger: ImportTrigger, enrollmentId: Long): Flow<SyncEvent> = importFromUris(enrollmentId) {
        val zipUris = resolveZipUris(trigger)
        if (zipUris.isEmpty()) {
            throw RingException(SyncError.OURA_CAPTURE_IMPORT_CANCELLED)
        }
        zipUris
    }

    /**
     * 逐个 ZIP 导入。某个 ZIP 校验失败/读不开时发出 `Completed(complete=false, error)` 后继续处理下一个，
     * 不让一个坏包拖垮整批（`catch` 只捕获上游异常，下游落库失败仍会原样抛出，不会被吞）。
     */
    private fun importFromUris(enrollmentId: Long, resolve: suspend () -> List<Uri>): Flow<SyncEvent> = flow {
        require(enrollmentId > 0)
        val zipUris = resolve()
        val deviceId = deviceResolver.resolve(enrollmentId)
        for (zipUri in zipUris) {
            zipImporter.importFromUri(deviceId, zipUri, enrollmentId)
                .catch { e ->
                    val error = when (e) {
                        is RingException -> e.error
                        is java.io.IOException, is SecurityException -> SyncError.OURA_CAPTURE_INVALID_ARCHIVE
                        else -> throw e
                    }
                    val reasonCode = when (e) {
                        is ZipRejectedException -> e.reasonCode
                        is SecurityException -> "NO_PERMISSION"
                        is java.io.IOException -> "UNREADABLE_OR_NOT_ZIP"
                        else -> "UNKNOWN"
                    }
                    emit(
                        SyncEvent.Completed(
                            SyncSummary(
                                deviceId = deviceId,
                                complete = false,
                                stageReached = SyncStage.DOWNLOADING,
                                error = error,
                                reasonCode = reasonCode,
                                reasonFile = displayName(zipUri),
                            ),
                        ),
                    )
                }
                .collect { event ->
                    when (event) {
                        is SyncEvent.Batch -> {
                            pendingCommit = CompletableDeferred()
                            emit(event)
                            pendingCommit?.await()
                            pendingCommit = null
                            preferences.setLastSuccessfulImportUtcMs(System.currentTimeMillis())
                            emit(
                                SyncEvent.Completed(
                                    SyncSummary(
                                        deviceId = deviceId,
                                        complete = zipImporter.lastSessionError != SyncError.OWNER_BOUNDARY_REQUIRED,
                                        rawCount = 0,
                                        sampleCount = 0,
                                        stageReached = SyncStage.FINISHING,
                                        error = zipImporter.lastSessionError,
                                    ),
                                ),
                            )
                        }
                        is SyncEvent.Completed -> emit(
                            event.copy(
                                summary = event.summary.copy(error = zipImporter.lastSessionError ?: event.summary.error),
                            ),
                        )
                        else -> emit(event)
                    }
                }
        }
    }

    /** 被选 ZIP 的文件名（只取名字，不含目录/Uri）；读不到则为 null。 */
    private fun displayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    private suspend fun resolveZipUris(trigger: ImportTrigger): List<Uri> {
        if (trigger != ImportTrigger.MANUAL_ONLY && preferences.isAutoScanEnabled()) {
            val tree = preferences.treeUri()
            if (tree != null) {
                val pending = AutoScanImportPlanner.pendingZipsOldestFirst(
                    zips = treeScanner.listZipFiles(tree),
                    manifestSha256ForZip = { doc ->
                        context.contentResolver.openInputStream(doc.uri)?.use { input ->
                            verifier.peekManifestSha256(input)
                        }
                    },
                    wasManifestImported = store::wasManifestImported,
                )
                if (pending.isNotEmpty()) {
                    return pending.map { it.uri }
                }
            }
            if (
                preferences.importMode() == OuraImportMode.AUTO_SCAN &&
                trigger == ImportTrigger.AUTO_OR_MANUAL
            ) {
                throw RingException(SyncError.OURA_CAPTURE_NO_NEW_ZIP)
            }
        }
        val manual = safLauncher.openZipDocument()
        return if (manual != null) listOf(manual) else emptyList()
    }

    override suspend fun commit(token: BatchToken) {
        pendingCommit?.complete(Unit)
    }

    override fun launchOura() {
        if (!isOuraInstalled()) {
            throw RingException(SyncError.OURA_CAPTURE_NOT_INSTALLED)
        }
        val intent = Intent().setClassName(OURA_PACKAGE, LAUNCHER_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** 首次引导：请求 `OPEN_DOCUMENT_TREE` 授权，成功后写入 [OuraImportPreferences]。 */
    suspend fun requestTreeAccessAndEnableAutoScan() {
        val uri = safLauncher.openOuraCaptureTree()
        if (uri != null) {
            preferences.setTreeUri(uri)
            preferences.setImportMode(OuraImportMode.AUTO_SCAN)
        }
    }

    private fun isOuraInstalled(): Boolean =
        runCatching {
            context.packageManager.getPackageInfo(OURA_PACKAGE, 0)
            true
        }.getOrDefault(false)

    private fun readOuraVersion(): String? =
        runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(OURA_PACKAGE, 0)
            info.versionName
        }.getOrNull()

    companion object {
        const val OURA_PACKAGE = "com.ouraring.oura"
        const val LAUNCHER_ACTIVITY = "com.ouraring.oura.launcher.LauncherActivity"
    }
}

