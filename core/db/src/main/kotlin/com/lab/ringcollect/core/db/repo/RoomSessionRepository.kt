package com.lab.ringcollect.core.db.repo

import androidx.room.withTransaction
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.currentEnrollmentId
import com.lab.ringcollect.core.db.requireCurrentEnrollment
import com.lab.ringcollect.core.db.toEntity
import com.lab.ringcollect.core.db.toModel
import com.lab.ringcollect.core.model.repo.InsertSessionResult
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.NewSession
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** [SessionRepository] 的 Room 实现。"同一时刻只有一个 ACTIVE"与 `ringSessionId` 分配都在事务内完成。 */
@Singleton
class RoomSessionRepository @Inject constructor(
    private val db: RingCollectDatabase,
) : SessionRepository {
    private val dao get() = db.collectionSessionDao()
    override suspend fun currentEnrollmentId(): Long = db.currentEnrollmentId()

    override fun observeActive(): Flow<CollectionSession?> = dao.observeActive().map { it?.toModel() }

    override fun observeRecent(limit: Int): Flow<List<CollectionSession>> =
        dao.observeRecent(limit).map { l -> l.map { it.toModel() } }

    override suspend fun get(id: Long): CollectionSession? = dao.getById(id)?.takeIf { it.enrollmentId > 0 && it.enrollmentId == db.participantDao().get()?.enrollmentId }?.toModel()
    override suspend fun active(): CollectionSession? = dao.active()?.toModel()
    override suspend fun byRingSessionId(ringSessionId: Long): CollectionSession? =
        dao.byRingSessionId(ringSessionId)?.takeIf { it.enrollmentId > 0 && it.enrollmentId == db.participantDao().get()?.enrollmentId }?.toModel()

    override suspend fun insertActive(new: NewSession): InsertSessionResult = db.withTransaction {
        db.requireCurrentEnrollment(new.enrollmentId)
        dao.active()?.let { return@withTransaction InsertSessionResult.ActiveExists(it.toModel()) }
        val session = CollectionSession(
            enrollmentId = new.enrollmentId,
            sessionUuid = UUID.randomUUID().toString(),
            ringSessionId = com.lab.ringcollect.core.model.session.RandomRingSessionId.allocate({ dao.byRingSessionId(it) != null }),
            kind = new.kind,
            activityTypeId = new.activityTypeId,
            catalogVersion = new.catalogVersion,
            startUtcMs = new.startUtcMs,
            startTzOffsetMin = new.startTzOffsetMin,
            sourceStart = new.sourceStart,
            ringProfile = new.ringProfile,
            maxDurationMin = new.maxDurationMin,
            batteryStartPct = new.batteryStartPct,
            flags = new.flags,
            createdUtcMs = new.startUtcMs,
            updatedUtcMs = new.startUtcMs,
        )
        val id = dao.insert(session.toEntity().copy(id = 0))
        InsertSessionResult.Inserted(session.copy(id = id))
    }

    override suspend fun insertFinished(session: CollectionSession): InsertSessionResult = db.withTransaction {
        db.requireCurrentEnrollment(session.enrollmentId)
        if (session.ringSessionId != 0L) {
            dao.byRingSessionId(session.ringSessionId)?.let { return@withTransaction InsertSessionResult.Overlaps(it.toModel()) }
        }
        val end = session.endUtcMs ?: session.startUtcMs + (if (session.kind == com.lab.ringcollect.core.model.session.SessionKind.SLEEP) 840L else 360L) * 60_000L
        dao.firstOwnedOverlapping(session.enrollmentId, session.startUtcMs, end)?.let { return@withTransaction InsertSessionResult.Overlaps(it.toModel()) }
        val ringId = if (session.ringSessionId == 0L) com.lab.ringcollect.core.model.session.RandomRingSessionId.allocate({ dao.byRingSessionId(it) != null }) else session.ringSessionId
        val toInsert = session.copy(id = 0, ringSessionId = ringId, flags = if (session.endUtcMs == null) session.flags + "end_window_capped" else session.flags)
        val id = dao.insert(toInsert.toEntity())
        InsertSessionResult.Inserted(toInsert.copy(id = id))
    }

    override suspend fun update(session: CollectionSession) = db.withTransaction {
        db.requireCurrentEnrollment(session.enrollmentId)
        require(dao.getById(session.id)?.enrollmentId == session.enrollmentId) { "Session owner conflict" }
        dao.update(session.copy(flags = if (session.endUtcMs == null && !session.isActive) session.flags + "end_window_capped" else session.flags).toEntity())
    }

    override suspend fun pendingMarkSessions(): List<CollectionSession> = dao.pendingMarks().map { it.toModel() }

    override suspend fun allForExport(): List<CollectionSession> = dao.allForExport().map { it.toModel() }

    override suspend fun upsertRingMarks(marks: List<RingSessionMarkRecord>) = db.withTransaction {
        for (mark in marks) {
            db.requireCurrentEnrollment(mark.enrollmentId)
            require(db.enrollmentDeviceDao().forEnrollment(mark.enrollmentId).any { it.deviceId == mark.deviceId })
        }
        db.ringSessionMarkDao().upsertAll(marks.map { it.toEntity() })
    }

    override suspend fun ringMarks(): List<RingSessionMarkRecord> = db.ringSessionMarkDao().all().map { it.toModel() }

    /** 运动类型目录：缺内置行时补 v1 与 v2。自定义行另存，退役只标记不删除。 */
    override suspend fun activityCatalog(): List<ActivityType> = db.withTransaction {
        val owner = db.currentEnrollmentId()
        ensureBuiltinCatalog()
        db.activityTypeDao().all().filter {
            it.activityTypeId < ActivityCatalogV2.CUSTOM_ID_MIN || it.enrollmentId == owner
        }.map { it.toModel() }
    }

    override suspend fun saveCustomActivity(nameZh: String): ActivityType? = db.withTransaction {
        val owner = db.currentEnrollmentId()
        val name = ActivityCatalogV2.normalizeCustomName(nameZh) ?: return@withTransaction null
        ensureBuiltinCatalog()
        val typeDao = db.activityTypeDao()
        val next = ActivityCatalogV2.nextCustomId(typeDao.all().map { it.activityTypeId })
        val type = ActivityCatalogV2.custom(next, name)
        typeDao.upsertAll(listOf(type.toEntity().copy(enrollmentId = owner)))
        type
    }

    override suspend fun retireCustomActivity(activityTypeId: Int): Boolean = db.withTransaction {
        if (activityTypeId < ActivityCatalogV2.CUSTOM_ID_MIN) return@withTransaction false
        val owner = db.currentEnrollmentId()
        val typeDao = db.activityTypeDao()
        val row = typeDao.all().firstOrNull {
            it.catalogVersion == ActivityCatalogV2.VERSION && it.activityTypeId == activityTypeId &&
                it.enrollmentId == owner
        } ?: return@withTransaction false
        if (row.deprecatedInVersion == null) {
            typeDao.upsertAll(listOf(row.copy(deprecatedInVersion = ActivityCatalogV2.VERSION)))
        }
        true
    }

    private suspend fun ensureBuiltinCatalog() {
        val typeDao = db.activityTypeDao()
        val have = typeDao.all().map { it.catalogVersion to it.activityTypeId }.toSet()
        val missing = (ActivityCatalogV1.all + ActivityCatalogV2.all).filter { (it.catalogVersion to it.activityTypeId) !in have }
        if (missing.isNotEmpty()) typeDao.upsertAll(missing.map { it.toEntity() })
    }
}
