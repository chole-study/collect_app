package com.lab.ringcollect.core.db.repo

import com.lab.ringcollect.core.db.RingCollectDatabase
import androidx.room.withTransaction
import com.lab.ringcollect.core.db.requireCurrentEnrollment
import com.lab.ringcollect.core.db.toEntity
import com.lab.ringcollect.core.db.toModel
import com.lab.ringcollect.core.model.PrivacyAuditLog
import com.lab.ringcollect.core.model.repo.AttachmentRepository
import com.lab.ringcollect.core.model.session.Attachment
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.core.model.session.AttachmentRetention
import com.lab.ringcollect.core.model.session.NewAttachment
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * 附件仓库（Room + [AttachmentFileStore]）。
 * - 保存：明文 JPEG 的 sha256 先算好，再加密落盘，最后写库行（文件在先，库行在后：库里不会有指向不存在文件的新行）。
 * - 清理（D13 Q13）：只清理"已导出/上传校验"且超过保留期的文件；从未导出的永不删除。
 */
@Singleton
class RoomAttachmentRepository @Inject constructor(
    private val db: RingCollectDatabase,
    private val files: AttachmentFileStore,
    private val privacyAudit: PrivacyAuditLog = PrivacyAuditLog.None,
) : AttachmentRepository {
    private val dao get() = db.attachmentDao()

    override suspend fun save(request: NewAttachment): Attachment {
        db.requireCurrentEnrollment(request.enrollmentId)
        val sha = MessageDigest.getInstance("SHA-256").digest(request.jpeg).joinToString("") { "%02x".format(it) }
        val path = files.newPath()
        files.write(path, request.jpeg)
        val draft = Attachment(
            enrollmentId = request.enrollmentId,
            ownerType = request.ownerType, ownerId = request.ownerId, kind = request.kind, path = path, sha256 = sha,
            bytes = request.jpeg.size.toLong(), width = request.width, height = request.height,
            capturedUtcMs = request.capturedUtcMs, qualityFlag = request.qualityFlag,
            createdUtcMs = System.currentTimeMillis(),
        )
        return try {
            db.withTransaction {
                db.requireCurrentEnrollment(request.enrollmentId)
                val parentOwner = when (request.ownerType) {
                    AttachmentOwnerType.LABEL -> db.labelDao().getById(request.ownerId)?.enrollmentId
                    AttachmentOwnerType.SESSION -> db.collectionSessionDao().getById(request.ownerId)?.enrollmentId
                }
                require(parentOwner == request.enrollmentId) { "Attachment parent owner conflict" }
                draft.copy(id = dao.insert(draft.toEntity().copy(id = 0)))
            }
        } catch (t: Throwable) {
            files.delete(path)
            throw t
        }
    }

    override suspend fun get(id: Long): Attachment? = dao.getById(id)?.takeIf { it.enrollmentId > 0 && it.enrollmentId == db.participantDao().get()?.enrollmentId }?.toModel()

    override suspend fun forOwner(ownerType: AttachmentOwnerType, ownerId: Long): List<Attachment> =
        dao.forOwner(ownerType.name, ownerId).filter { it.enrollmentId > 0 && it.enrollmentId == db.participantDao().get()?.enrollmentId }.map { it.toModel() }

    override suspend fun allForExport(): List<Attachment> = dao.all().map { it.toModel() }

    override suspend fun readPlain(id: Long): ByteArray? {
        val owner = db.participantDao().get()?.enrollmentId ?: return null
        return readPlainOwned(id, owner)
    }

    override suspend fun readPlainOwned(id: Long, enrollmentId: Long): ByteArray? {
        val a = dao.getById(id) ?: return null
        if (enrollmentId <= 0 || a.enrollmentId != enrollmentId) return null
        if (a.purgedUtcMs != null) return null
        return files.read(a.path)
    }

    override suspend fun markExported(ids: List<Long>, exportedUtcMs: Long) {
        for (id in ids) {
            val a = dao.getById(id) ?: continue
            if (a.exportedUtcMs == null) dao.update(a.copy(exportedUtcMs = exportedUtcMs))
        }
    }

    override suspend fun purgeExpired(nowUtcMs: Long): Int {
        var n = 0
        var attempted = 0
        try {
          for (e in dao.dueForPurge(AttachmentRetention.RETAIN_AFTER_EXPORT_MS, nowUtcMs)) {
            if (!AttachmentRetention.isDue(e.toModel(), nowUtcMs)) continue
            attempted++
            // delete=false is not success. Leave the row eligible for the next startup.
            // A missing file can be the result of a previous deletion whose DB update failed.
            val removed = try {
                !files.exists(e.path) || (files.delete(e.path) && !files.exists(e.path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (removed) {
                try {
                    dao.update(e.copy(purgedUtcMs = nowUtcMs))
                    n++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep purged=NULL; the next startup can finish this missing-file row.
                    // A single database write failure must not block the remaining files.
                }
            }
          }
        } finally {
            if (attempted > 0) privacyAudit.record(PrivacyAuditLog.Event.ATTACHMENT_PURGE, attempted, attempted - n)
        }
        return n
    }

    override suspend fun softDelete(id: Long) = db.withTransaction {
        val a = dao.getById(id) ?: return@withTransaction
        db.requireCurrentEnrollment(a.enrollmentId)
        dao.update(a.copy(deleted = true))
    }
}
