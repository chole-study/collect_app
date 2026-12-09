package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.model.repo.*
import android.content.Context
import android.os.Build
import androidx.room.withTransaction
import com.lab.ringcollect.core.model.PrivacyAuditLog
import com.lab.ringcollect.feature.export.crypto.RceUploadSafety
import kotlinx.coroutines.sync.withLock
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.db.toModel
import com.lab.ringcollect.core.db.toRow
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.EnrollmentSummary
import com.lab.ringcollect.core.model.repo.ExportController
import com.lab.ringcollect.core.model.repo.RingExportSelection
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.ExportRow
import com.lab.ringcollect.core.model.repo.ExportStage
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.repo.PreExportSync
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.core.model.repo.AttachmentRepository
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import com.lab.ringcollect.feature.export.upload.UploadApiClient
import com.lab.ringcollect.feature.export.upload.UploadWorkScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * 导出控制器。要点：
 * - **只产出加密的 `.rce`**：ZIP 直接写进 AES-GCM 加密流，明文 ZIP 不落盘；任何失败路径都删除半成品；
 *   每次导出前、App 启动时清理 `export_tmp_*` 遗留。
 * - **按入组导出**（D10 #2）：研究密钥与上传令牌按入组 id 取；结束的入组范围 = 入组时间 ~ 结束时间。
 * - 全局研究员日志留在手机；归属排除只记录固定事件与计数。
 */
@Singleton
class RoomExportController @Inject constructor(
    private val db: RingCollectDatabase,
    private val tokenStore: UploadTokenStore,
    private val researchKeyStore: ResearchKeyStore,
    private val encryptor: ExportEncryptor,
    private val saver: ExportSaver,
    private val uploadClient: UploadApiClient,
    private val uploadScheduler: UploadWorkScheduler,
    @ApplicationContext private val context: Context,
    private val zoneId: ZoneId,
    /** Retained constructor compatibility; local export no longer waits for Bluetooth sync. */
    private val preExportSync: PreExportSync,
    /** D13：会话与附件（会话分目录导出）。 */
    private val sessionRepo: SessionRepository,
    private val attachmentRepo: AttachmentRepository,
    private val privacyAudit: PrivacyAuditLog = PrivacyAuditLog.None,
) : ExportController {
    override suspend fun hasResearchKey(enrollmentId: Long): Boolean {
        if (enrollmentId <= 0) return false
        val current = db.participantDao().get()
        val consent = if (current?.enrollmentId == enrollmentId) current.consentAtUtcMs
            else db.participantHistoryDao().byEnrollment(enrollmentId)?.consentAtUtcMs ?: return false
        if (consent <= 0) return false
        val key = researchKeyStore.getKeyBytes(enrollmentId) ?: return false
        return try { key.size == ResearchKeyStore.AES_KEY_BYTES } finally { key.fill(0) }
    }

    private var referenceFailure: Pair<Long, ReferenceUnavailableReason>? = null

    private val zipBuilder by lazy { ExportZipBuilder(context.filesDir) }

    /** 一次导出针对的入组。 */
    private data class EnrollmentCtx(
        val participant: Participant,
        /** null = 当前入组。 */
        val endedAtUtcMs: Long?,
    ) {
        val enrollmentId: Long get() = participant.enrollmentId
        val isCurrent: Boolean get() = endedAtUtcMs == null
    }

    override suspend fun export(mode: ExportMode, upload: Boolean): Flow<ExportProgress> = flow {
        val participant = db.participantDao().get()?.toModel()
            ?: return@flow emit(ExportProgress.Failed("尚未入组，无法导出"))
        emitAll(runExport(EnrollmentCtx(participant, null), mode, upload))
    }

    override suspend fun exportRings(
        selection: RingExportSelection,
        upload: Boolean,
        readReference: (suspend (ReferenceReadRequest) -> ReferenceReadResult)?,
    ): Flow<ExportProgress> = flow {
        val participant = db.participantDao().get()?.toModel()
            ?: return@flow emit(ExportProgress.Failed("尚未入组，无法导出"))
        emitAll(runExport(EnrollmentCtx(participant, null), ExportMode.FULL, upload, selection, readReference))
    }

    override suspend fun enrollments(): List<EnrollmentSummary> {
        val ended = db.participantHistoryDao().all().map {
            EnrollmentSummary(
                enrollmentId = it.enrollmentId,
                participantCode = it.code,
                enrolledAtUtcMs = it.enrolledAtUtcMs,
                endedAtUtcMs = it.endedAtUtcMs,
                exportCount = db.exportRecordDao().countByEnrollment(it.enrollmentId),
            )
        }
        val current = db.participantDao().get()?.let {
            EnrollmentSummary(it.enrollmentId, it.code, it.enrolledAtUtcMs, null, db.exportRecordDao().countByEnrollment(it.enrollmentId))
        }
        return (listOfNotNull(current) + ended.sortedByDescending { it.enrolledAtUtcMs })
    }

    override suspend fun exportEnrollment(enrollmentId: Long, upload: Boolean): Flow<ExportProgress> = flow {
        val current = db.participantDao().get()
        if (current != null && current.enrollmentId == enrollmentId) {
            return@flow emitAll(runExport(EnrollmentCtx(current.toModel(), null), ExportMode.FULL, upload))
        }
        val h = db.participantHistoryDao().byEnrollment(enrollmentId)
            ?: return@flow emit(ExportProgress.Failed("找不到这次入组"))
        val p = Participant(
            code = h.code,
            consentAtUtcMs = h.consentAtUtcMs,
            consentVersion = h.consentVersion,
            serverUrl = h.serverUrl,
            enrolledAtUtcMs = h.enrolledAtUtcMs,
            showCyclePrediction = h.showCyclePrediction,
            enrollmentId = h.enrollmentId,
        )
        emitAll(runExport(EnrollmentCtx(p, h.endedAtUtcMs), ExportMode.FULL, upload))
    }

    private fun runExport(
        ctx: EnrollmentCtx, mode: ExportMode, upload: Boolean, selection: RingExportSelection? = null,
        readReference: (suspend (ReferenceReadRequest) -> ReferenceReadResult)? = null,
    ): Flow<ExportProgress> = flow {
        if (ctx.participant.consentAtUtcMs <= 0) {
            return@flow emit(ExportProgress.Failed("本次入组尚未确认知情同意，无法导出"))
        }
        if (upload && !uploadConfigured(ctx.enrollmentId)) {
            return@flow emit(ExportProgress.Failed("未配置上传，请使用本地导出"))
        }
        ExportFileGate.mutex.withLock { emitAll(runExportLocked(ctx, mode, upload, selection, readReference)) }
    }

    private fun runExportLocked(
        ctx: EnrollmentCtx, mode: ExportMode, upload: Boolean, selection: RingExportSelection?,
        readReference: (suspend (ReferenceReadRequest) -> ReferenceReadResult)?,
    ): Flow<ExportProgress> = flow {
        withContext(Dispatchers.IO) { ExportTempCleaner.clean(context.filesDir) }
        // 密钥先查：没有就别白白打包。
        val key = researchKeyStore.getKeyBytes(ctx.enrollmentId)
            ?: return@flow emit(ExportProgress.Failed("请联系研究人员重新扫码"))

        var directReference: ReferenceBatch? = null
        try {
        if (ctx.isCurrent && db.participantDao().get()?.let { it.enrollmentId == ctx.enrollmentId && it.consentAtUtcMs > 0 } != true)
            return@flow emit(ExportProgress.Failed("入组已变化，请重新导出。"))
        val participant = ctx.participant
        // Export the durable phone snapshot. A separate explicit sync obtains newer ring data;
        // an unavailable ring must not hold a local file export for the 150-second sync timeout.
        emit(ExportProgress.Running(ExportStage.COLLECTING, 0.05f, "正在整理手机中已保存的数据"))
        val now = System.currentTimeMillis()
        val owned = db.ownedExportSnapshot(participant, ctx.endedAtUtcMs, mode, now)
        val ownIds = owned.devices.filter { it.ringType == RingType.XALGO }.map { it.id }.toSet()
        var unavailableReason = referenceFailure?.takeIf { it.first == ctx.enrollmentId && selection == RingExportSelection.OWN_ONLY }?.second
        if (selection != null) {
            val referenceIds = owned.devices.filter { it.ringType == RingType.OURA }.map { it.id }.toSet()
            fun hasSignals(ids: Set<Long>) = owned.samples.any { it.deviceId in ids } || owned.waveforms.any { it.deviceId in ids && it.bytes > 0 }
            if (selection != RingExportSelection.REFERENCE_ONLY && !hasSignals(ownIds) && owned.raw.none { it.deviceId in ownIds }) {
                return@flow emit(ExportProgress.Failed("当前入组没有已保存的自研戒指数据。请先连接并同步，或单独导出参考戒指。"))
            }
            val imported = hasSignals(referenceIds) || withContext(Dispatchers.IO) {
                owned.captures.any { it.bytes > 0 && File(context.filesDir, it.localPath).let { file -> file.isFile && file.length() >= it.bytes } }
            }
            if (selection != RingExportSelection.OWN_ONLY && !imported) {
                if (readReference == null || upload) return@flow emit(ExportProgress.Failed("当前入组没有已导入的参考戒指数据。请先连接并读取，或单独导出自研戒指。"))
                emit(ExportProgress.Running(ExportStage.SYNCING, null, "正在读取当前入组的参考戒指数据…"))
                val result = try { readReference(ReferenceReadRequest(ctx.enrollmentId, now)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: ReferenceUnavailableException) { ReferenceReadResult.Unavailable(failure.reason) }
                catch (_: Exception) { ReferenceReadResult.Unavailable(ReferenceUnavailableReason.READ_FAILED) }
                if (result is ReferenceReadResult.Unavailable) {
                    referenceFailure = ctx.enrollmentId to result.reason
                    return@flow emit(ExportProgress.Failed("参考戒指数据暂不可用，请重新关联设备后重试；也可以单独导出自研戒指。", reasonCode = result.reason.name))
                }
                val batch = (result as ReferenceReadResult.Available).batch
                try {
                    if (batch.enrollmentId != ctx.enrollmentId) return@flow emit(ExportProgress.Failed("入组已变化，请重新导出。"))
                    directReference = validateReferenceBatch(ReferenceReadScope(ctx.enrollmentId, batch.startCursor), batch.events)
                } finally { batch.events.forEach { it.payload.fill(0) } }
                if (db.participantDao().get()?.let { it.enrollmentId == ctx.enrollmentId && it.consentAtUtcMs > 0 } != true)
                    return@flow emit(ExportProgress.Failed("入组已变化，请重新导出。"))
                referenceFailure = null; unavailableReason = null
            }
        }
        val selectedIds = when (selection) {
            RingExportSelection.OWN_ONLY -> ownIds
            RingExportSelection.REFERENCE_ONLY -> owned.devices.filter { it.ringType == RingType.OURA }.map { it.id }.toSet()
            else -> null
        }
        val snapshot = if (selectedIds != null) owned.copy(
            devices = owned.devices.filter { it.id in selectedIds },
            samples = owned.samples.filter { it.deviceId in selectedIds },
            raw = owned.raw.filter { it.deviceId in selectedIds },
            syncs = owned.syncs.filter { it.deviceId in selectedIds },
            marks = owned.marks.filter { it.deviceId in selectedIds },
            waveforms = owned.waveforms.filter { it.deviceId in selectedIds },
            captures = if (selection == RingExportSelection.OWN_ONLY) emptyList() else owned.captures,
        ) else owned
        if (snapshot.excluded > 0) privacyAudit.record(PrivacyAuditLog.Event.OWNERSHIP_EXCLUDED, snapshot.excluded, snapshot.excluded)
        val rangeStart = snapshot.from
        val rangeEnd = snapshot.to
        val devices = snapshot.devices
        val samples = snapshot.samples
        val sessionList = snapshot.sessions
        val labelEntities = snapshot.labels
        val attachmentList = snapshot.attachments
        val attachmentById = attachmentList.associateBy { it.id }
        val attachmentPlain = HashMap<Long, ByteArray>()
        for (a in attachmentList) {
            if (a.deleted || a.purgedUtcMs != null) continue
            attachmentRepo.readPlainOwned(a.id, ctx.enrollmentId)?.let { attachmentPlain[a.id] = it.copyOf() }
        }
        val sessionBundle = SessionExportBundle(
            sessions = sessionList,
            ringMarks = snapshot.marks,
            attachments = attachmentList,
            attachmentBytes = { a -> attachmentPlain[a.id].takeIf { attachmentById.containsKey(a.id) } },
            catalog = ActivityCatalogV1.all +
                ActivityCatalogV2.all +
                db.activityTypeDao().all().filter {
                    it.activityTypeId >= ActivityCatalogV2.CUSTOM_ID_MIN &&
                        it.enrollmentId == ctx.enrollmentId
                }.map { it.toModel() },
        )
        val sessions = snapshot.syncs
        val xalgoIds = devices.filter { it.ringType == RingType.XALGO }.map { it.id }.toSet()
        val xalgoPackets = snapshot.raw.filter { it.deviceId in xalgoIds }
        val waveformFiles = snapshot.waveforms
        val captureFiles = snapshot.captures
        val captureRoots = captureFiles.associate { cf -> cf.localPath to File(context.filesDir, cf.localPath) }

        emit(ExportProgress.Running(ExportStage.PACKING, 0.4f, "正在打包并加密"))
        val exportId = System.currentTimeMillis()
        val input = ExportBuildInput(
            ownOnly = selection == RingExportSelection.OWN_ONLY,
            referenceOnly = selection == RingExportSelection.REFERENCE_ONLY,
            referenceUnavailableReason = unavailableReason,
            omittedReferenceSampleTimes = if (selection == RingExportSelection.OWN_ONLY) {
                val referenceIds = owned.devices.filter { it.ringType == RingType.OURA }.map { it.id }.toSet()
                owned.samples.asSequence().filter { it.deviceId in referenceIds && it.isCollectionSignal() }
                    .map { it.tsUtcMs }.sorted().toList()
            } else null,
            participant = participant,
            exportId = exportId,
            mode = snapshot.mode,
            rangeStartUtcMs = rangeStart,
            rangeEndUtcMs = rangeEnd,
            devices = devices,
            samples = samples,
            labels = labelEntities,
            sessions = sessions,
            xalgoPackets = xalgoPackets,
            captureFiles = captureFiles,
            captureRoots = captureRoots,
            waveformFiles = waveformFiles,
            filesRoot = context.filesDir,
            appMeta = ExportAppMeta(versionName = "0.1.0", versionCode = 1),
            phoneMeta = PhoneMeta(model = Build.MODEL ?: "unknown", androidSdk = Build.VERSION.SDK_INT),
            ouraCaptureMeta = OuraCaptureMeta(),
            referenceBatch = directReference,
            zoneId = zoneId,
            researcherLogDir = null,
            enrollmentId = ctx.enrollmentId,
            sessionBundle = sessionBundle,
        )
        // ZIP 直接写进加密流 → export_tmp_<id>.rce；磁盘上从头到尾没有明文 ZIP。失败则删除半成品。
        val rceTemp = File(context.filesDir, "export_tmp_$exportId.rce")
        val built = try {
            withContext(Dispatchers.IO) {
                val sink = encryptor.openEncryptingStream(FileOutputStream(rceTemp), key)
                zipBuilder.buildTo(input, sink)
            }
        } catch (t: Throwable) {
            rceTemp.delete()
            throw t
        } finally {
            key.fill(0)
        }
        val suffix = when (selection) {
            RingExportSelection.OWN_ONLY -> OWN_RING_EXPORT_SUFFIX
            RingExportSelection.REFERENCE_ONLY -> REFERENCE_RING_EXPORT_SUFFIX
            else -> ".rce"
        }
        val rceName = "collection-${ctx.enrollmentId}-$exportId$suffix"
        if (ctx.isCurrent && db.participantDao().get()?.let { it.enrollmentId == ctx.enrollmentId && it.consentAtUtcMs > 0 } != true) {
            rceTemp.delete()
            return@flow emit(ExportProgress.Failed("入组已变化，请重新导出。"))
        }

        emit(ExportProgress.Running(ExportStage.SAVING, 0.75f, "正在保存到 Download/RingCollect"))
        val savedUri = try {
            withContext(Dispatchers.IO) { saver.saveZip(rceTemp, rceName) }
        } catch (t: Throwable) {
            rceTemp.delete()
            throw t
        }
        val exportDir = File(context.filesDir, "exports").apply { mkdirs() }
        // 先落成 pending_<exportId>.rce（只含密文），拿到库里 id 后改名为 <id>.rce（重传、上传 Worker 都按这个名字找）。
        var persistentRce = File(exportDir, "pending_$exportId.rce")
        withContext(Dispatchers.IO) {
            rceTemp.copyTo(persistentRce, overwrite = true)
            rceTemp.delete()
        }
        var rowEntity = built.record.copy(
            fileName = rceName,
            bytes = persistentRce.length(),
            sha256 = withContext(Dispatchers.IO) { sha256File(persistentRce) },
            savedPath = savedUri,
            uploadStatus = if (upload) UploadStatus.PENDING else UploadStatus.NONE,
        )
        val insertedId = db.exportRecordDao().insert(rowEntity.copy(id = 0))
        rowEntity = rowEntity.copy(id = insertedId)
        withContext(Dispatchers.IO) {
            val finalFile = File(exportDir, "$insertedId.rce")
            if (persistentRce.renameTo(finalFile)) persistentRce = finalFile
        }
        for (cf in captureFiles) {
            db.captureFileDao().markOwnedExported(ctx.enrollmentId, cf.relPath, cf.version, insertedId)
        }
        // Q13：照片的本地保留期从"已成功导出"起算；图片没进包（或没保存成功）的不标记，更不会被清理。
        if (built.exportedAttachmentIds.isNotEmpty()) {
            attachmentRepo.markExported(built.exportedAttachmentIds, System.currentTimeMillis())
        }
        emit(ExportProgress.Saved(rowEntity.toRow()))

        if (upload) {
            emit(ExportProgress.Running(ExportStage.UPLOADING, 0.85f, "已加入上传队列"))
            uploadScheduler.enqueue(insertedId, persistentRce.absolutePath, built.manifestJson)
            rowEntity = rowEntity.copy(uploadStatus = UploadStatus.PENDING)
            db.exportRecordDao().updateUploadStateIfValid(insertedId, UploadStatus.PENDING, rowEntity.uploadedUtcMs, rowEntity.uploadId)
        }
        emit(ExportProgress.Done(rowEntity.toRow()))
        } finally {
            key.fill(0)
            directReference?.events?.forEach { it.payload.fill(0) }
        }
    }

    private fun recordFileName(zipName: String): String = zipName.removeSuffix(".zip") + ".rce"

    override fun history(): Flow<List<ExportRow>> =
        db.exportRecordDao().observeAll().map { list -> list.map { it.toRow() } }

    override suspend fun retryUpload(exportId: Long) {
        val record = db.exportRecordDao().getById(exportId) ?: return
        if (!uploadConfigured(record.enrollmentId)) return
        val rce = File(context.filesDir, "exports/$exportId.rce")
        if (!RceUploadSafety.accepts(record, rce, context.filesDir)) return
        db.withTransaction {
            val current = db.exportRecordDao().getById(exportId) ?: return@withTransaction
            if (current.uploadStatus == UploadStatus.NEEDS_REEXPORT) return@withTransaction
            if (db.exportRecordDao().updateUploadStateIfValid(exportId, UploadStatus.PENDING, current.uploadedUtcMs, current.uploadId) > 0) {
                uploadScheduler.enqueue(exportId, rce.absolutePath, "{}")
            }
        }
    }

    override suspend fun pingServer(): Boolean = withContext(Dispatchers.IO) {
        val participant = db.participantDao().get()?.toModel() ?: return@withContext false
        val server = participant.serverUrl ?: return@withContext false
        val token = tokenStore.getToken(participant.enrollmentId) ?: return@withContext false
        uploadClient.ping(server.trimEnd('/'), token)
    }

    private suspend fun uploadConfigured(enrollmentId: Long): Boolean = withContext(Dispatchers.IO) {
        try {
            if (enrollmentId <= 0) return@withContext false
            val current = db.participantDao().get()
            val server = if (current?.enrollmentId == enrollmentId) current.serverUrl
                else db.participantHistoryDao().byEnrollment(enrollmentId)?.serverUrl
            if (server.isNullOrBlank()) return@withContext false
            !tokenStore.getToken(enrollmentId).isNullOrBlank()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        java.io.FileInputStream(file).use { fis ->
            val buf = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
