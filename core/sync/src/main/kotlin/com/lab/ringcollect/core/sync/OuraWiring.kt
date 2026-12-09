package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.db.RingCollectDatabase
import androidx.room.withTransaction
import com.lab.ringcollect.core.db.currentEnrollmentId
import com.lab.ringcollect.core.db.requireCurrentEnrollment
import com.lab.ringcollect.core.db.snapshot
import com.lab.ringcollect.core.db.entity.CaptureFileEntity
import com.lab.ringcollect.core.db.entity.CaptureManifestEntity
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.source.ouracapture.saf.OuraDeviceResolver
import com.lab.ringcollect.source.ouracapture.store.CaptureFileIndex
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

/**
 * 当前 Oura 设备的本地 ID（`device.id`）。没有 Oura 行（二维码里没带 Oura 信息）时按需创建占位行，
 * 占位 MAC 与 `RoomParticipantRepository` 保持一致（`00:00:00:00:00:00`，本 App 只有一个 Oura 行）。
 */
@Singleton
class RoomOuraDeviceResolver @Inject constructor(
    private val db: RingCollectDatabase,
) : OuraDeviceResolver {

    override suspend fun resolve(): Long = resolve(db.currentEnrollmentId())

    override suspend fun resolve(enrollmentId: Long): Long = db.withTransaction {
        db.requireCurrentEnrollment(enrollmentId)
        val dao = db.deviceDao()
        val ownedBindings = db.enrollmentDeviceDao().forEnrollment(enrollmentId)
        val bound = dao.findBoundByType(RingType.OURA)
        if (bound != null) {
            val own = ownedBindings.firstOrNull { it.deviceId == bound.id }
            val safe = bound.copy(serial=own?.serial,model=own?.model,firmware=own?.firmware,adNamePrefix=own?.adNamePrefix,deviceCode=own?.deviceCode)
            if (safe != bound) dao.update(safe)
            db.enrollmentDeviceDao().insert(safe.snapshot(enrollmentId))
            return@withTransaction bound.id
        }
        val existing = dao.findLatestByType(RingType.OURA)
        val now = System.currentTimeMillis()
        if (existing != null) {
            // 已解绑的旧行：用户又在导入数据，重新激活（数据与索引保留）
            val own = ownedBindings.firstOrNull { it.deviceId == existing.id }
            val updated = existing.copy(unboundAtUtcMs = null, boundAtUtcMs = now,
                serial=own?.serial,model=own?.model,firmware=own?.firmware,adNamePrefix=own?.adNamePrefix,deviceCode=own?.deviceCode)
            dao.update(updated)
            db.enrollmentDeviceDao().insert(updated.snapshot(enrollmentId))
            return@withTransaction existing.id
        }
        val id = dao.insert(
            DeviceEntity(
                ringType = RingType.OURA,
                mac = OURA_PLACEHOLDER_MAC,
                serial = null,
                model = null,
                firmware = null,
                adNamePrefix = null,
                deviceCode = null,
                boundAtUtcMs = now,
                unboundAtUtcMs = null,
            ),
        )
        db.enrollmentDeviceDao().insert(dao.getById(id)!!.snapshot(enrollmentId))
        id
    }

    companion object {
        const val OURA_PLACEHOLDER_MAC = "00:00:00:00:00:00"
    }
}

/**
 * WP1 的 `CaptureFileIndex` 的 Room 实现（D9 #1，取代 `JsonCaptureFileIndex`）：`capture_file` + `capture_manifest` 两张表。
 *
 * 接口是同步的（WP1 约定），这里用 `runBlocking` 桥接到 Room 的挂起 DAO；调用方都在 IO 线程的导入协程里。
 *
 * **路径约定**：WP1 的 `localPath` 相对 `filesDir/oura_capture/`，而导出器（WP5）按 `File(filesDir, localPath)` 读取，
 * 所以入库时统一加前缀 `oura_capture/`，读出时再去掉，两边都不用改。
 */
@Singleton
class RoomCaptureFileIndex @Inject constructor(
    private val db: RingCollectDatabase,
    private val ouraDevice: RoomOuraDeviceResolver,
) : CaptureFileIndex {

    override fun wasManifestImportedOwned(enrollmentId: Long, manifestSha256: String): Boolean = runBlocking {
        db.captureManifestDao().countOwned(enrollmentId, manifestSha256) > 0
    }

    override fun markManifestImportedOwned(enrollmentId: Long, manifestSha256: String) = runBlocking {
        db.withTransaction {
            db.requireCurrentEnrollment(enrollmentId)
            db.captureManifestDao().insert(CaptureManifestEntity(manifestSha256, System.currentTimeMillis(), enrollmentId))
        }
    }

    override fun canOwnSource(enrollmentId: Long, deviceId: Long): Boolean = runBlocking {
        db.requireCurrentEnrollment(enrollmentId)
        val foreignFiles = db.captureFileDao().all().any { it.enrollmentId != enrollmentId || !it.exportEligible }
        if (foreignFiles) return@runBlocking false
        val histories = db.participantHistoryDao().all()
        // The archive format authenticates neither an enrollment nor the QR device serial.
        // Re-enrollment therefore has no supported trustworthy fresh-source boundary.
        histories.isEmpty()
    }

    override fun wasManifestImported(manifestSha256: String): Boolean = runBlocking {
        db.captureManifestDao().count(manifestSha256) > 0
    }

    override fun markManifestImported(manifestSha256: String) = runBlocking {
        db.captureManifestDao().insert(CaptureManifestEntity(manifestSha256, System.currentTimeMillis()))
    }

    override fun latestVersion(relativePath: String): CaptureFileRef? = runBlocking {
        db.captureFileDao().latest(relativePath)?.toRef()
    }

    override fun findByPathAndSha256(relativePath: String, sha256: String): CaptureFileRef? = runBlocking {
        db.captureFileDao().findBySha(relativePath, sha256)?.toRef()
    }

    override fun recordFile(ref: CaptureFileRef, firstSeenUtcMs: Long) = runBlocking {
        db.withTransaction {
        db.requireCurrentEnrollment(ref.enrollmentId)
        require(db.enrollmentDeviceDao().forEnrollment(ref.enrollmentId).any { it.deviceId == ref.deviceId && it.ringType == RingType.OURA })
        db.captureFileDao().insert(
            CaptureFileEntity(
                relPath = ref.relativePath,
                version = ref.version,
                bytes = ref.bytes,
                sha256 = ref.sha256,
                localPath = STORE_DIR + ref.localPath,
                firstSeenUtcMs = firstSeenUtcMs,
                appendOfVersion = ref.appendOfVersion,
                parsed = false,
                exportedIn = null,
                enrollmentId = ref.enrollmentId,
                exportEligible = ref.exportEligible,
            ),
        )
        }
    }

    override fun allFiles(): List<CaptureFileRef> = runBlocking {
        db.captureFileDao().all().map { it.toRef() }
    }

    private fun CaptureFileEntity.toRef() = CaptureFileRef(
        deviceId = runBlocking { db.enrollmentDeviceDao().forEnrollment(enrollmentId).singleOrNull { it.ringType == RingType.OURA }?.deviceId ?: 0 },
        relativePath = relPath,
        version = version,
        localPath = localPath.removePrefix(STORE_DIR),
        bytes = bytes,
        sha256 = sha256,
        appendOfVersion = appendOfVersion,
        enrollmentId = enrollmentId,
        exportEligible = exportEligible,
    )

    companion object {
        const val STORE_DIR = "oura_capture/"
    }
}
