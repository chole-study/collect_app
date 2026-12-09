package com.lab.ringcollect.core.model.repo

import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.Attachment
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.NewAttachment
import com.lab.ringcollect.core.model.session.NewSession
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import kotlinx.coroutines.flow.Flow

/** [SessionRepository.insertActive] / [SessionRepository.insertFinished] 的结果。 */
sealed interface InsertSessionResult {
    data class Inserted(val session: CollectionSession) : InsertSessionResult

    /** 已有一个进行中的会话（业务约束：同一时刻只允许一个 ACTIVE）。 */
    data class ActiveExists(val active: CollectionSession) : InsertSessionResult

    /** 补录的区间与已有会话重叠。 */
    data class Overlaps(val other: CollectionSession) : InsertSessionResult
}

/**
 * 采集会话仓库（Room 实现在 `:core:db`，演示变体用内存实现）。
 * 所有写入必须先落库再返回——"先落库再确认"的约束同样适用于会话（杀 App 后可恢复）。
 */
interface SessionRepository {
    suspend fun currentEnrollmentId(): Long = error("Enrollment unavailable")
    fun observeActive(): Flow<CollectionSession?>

    /** 新到旧；含 DISCARDED，不含软删除。 */
    fun observeRecent(limit: Int = 200): Flow<List<CollectionSession>>

    suspend fun get(id: Long): CollectionSession?
    suspend fun active(): CollectionSession?
    suspend fun byRingSessionId(ringSessionId: Long): CollectionSession?

    /** 在一个事务内：检查没有其他 ACTIVE → 分配 `ringSessionId`（自增）与 UUID → 插入。 */
    suspend fun insertActive(new: NewSession): InsertSessionResult

    /** 补录一段已结束的会话（`session.id == 0`，来源 BACKFILL / RING_MARK）；不允许与已有会话重叠。
     * 
ingSessionId == 0 时由仓库分配（现有最大值 + 1）；非 0（来自戒指标记）时保持，且已存在则返回 [InsertSessionResult.Overlaps]。 */
    suspend fun insertFinished(session: CollectionSession): InsertSessionResult

    suspend fun update(session: CollectionSession)

    /** 起点或终点标记仍待发送（PENDING）的会话，用于后台重试补发。 */
    suspend fun pendingMarkSessions(): List<CollectionSession>

    /** 导出用：全部会话（含 DISCARDED 与软删除，带 [CollectionSession.deleted] 标记），按开始时间升序。 */
    suspend fun allForExport(): List<CollectionSession>

    suspend fun upsertRingMarks(marks: List<RingSessionMarkRecord>)
    suspend fun ringMarks(): List<RingSessionMarkRecord>

    /** 当前种子写入的运动类型目录（含废弃项）。 */
    suspend fun activityCatalog(): List<ActivityType>

    /**
     * 保存一条自定义活动到 `activity_type_catalog`（目录 v2，id 从 35 起）。
     * 名称为空或超过 20 字时返回 null，不写库。
     */
    suspend fun saveCustomActivity(nameZh: String): ActivityType?

    /**
     * 自定义活动从选择器退役：行保留，[ActivityType.deprecatedInVersion] 记为目录 v2。
     * 已有会话的类型 id 不动。内置 id 返回 false。
     */
    suspend fun retireCustomActivity(activityTypeId: Int): Boolean
}

/**
 * 附件仓库。保存时：加密写入私有目录 → 记录明文 sha256 → 返回行。
 * [readPlain] 仅供导出打包使用；界面不得展示照片（PRD §6.6 #5）。
 */
interface AttachmentRepository {
    suspend fun save(request: NewAttachment): Attachment
    suspend fun get(id: Long): Attachment?
    suspend fun forOwner(ownerType: AttachmentOwnerType, ownerId: Long): List<Attachment>

    /** 导出用：全部行（含已清理文件的，行保留）。 */
    suspend fun allForExport(): List<Attachment>

    /** 解密后的 JPEG；文件已被清理或损坏返回 null。 */
    suspend fun readPlain(id: Long): ByteArray?
    suspend fun readPlainOwned(id: Long, enrollmentId: Long): ByteArray? =
        if (enrollmentId > 0 && get(id)?.enrollmentId == enrollmentId) readPlain(id) else null

    /** 加密包成功导出（或上传校验通过）后调用；只对 `exportedUtcMs == null` 的行写入。 */
    suspend fun markExported(ids: List<Long>, exportedUtcMs: Long)

    /** 删除已过保留期的本地文件（行保留，写 `purgedUtcMs`）。返回清理数量。 */
    suspend fun purgeExpired(nowUtcMs: Long): Int

    suspend fun softDelete(id: Long)
}
