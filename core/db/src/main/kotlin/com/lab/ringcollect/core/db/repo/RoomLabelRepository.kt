package com.lab.ringcollect.core.db.repo

import com.lab.ringcollect.core.db.RingCollectDatabase
import androidx.room.withTransaction
import com.lab.ringcollect.core.db.currentEnrollmentId
import com.lab.ringcollect.core.db.requireCurrentEnrollment
import com.lab.ringcollect.core.db.toEntity
import com.lab.ringcollect.core.db.toModel
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.UserLabel
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Singleton
class RoomLabelRepository @Inject constructor(
    private val db: RingCollectDatabase,
) : LabelRepository {
    override suspend fun currentEnrollmentId(): Long = db.currentEnrollmentId()

    override fun labels(type: LabelType, fromUtcMs: Long, toUtcMs: Long): Flow<List<UserLabel>> =
        db.labelDao().observe(type, fromUtcMs, toUtcMs).map { list ->
            val owner = db.participantDao().get()?.enrollmentId
            list.filter { !it.deleted && it.enrollmentId > 0 && it.enrollmentId == owner }.map { it.toModel() }
        }

    override fun forSession(sessionId: Long): Flow<List<UserLabel>> =
        db.labelDao().observeForSession(sessionId).map { list ->
            val owner = db.participantDao().get()?.enrollmentId
            list.filter { it.enrollmentId > 0 && it.enrollmentId == owner }.map { it.toModel() }
        }

    override suspend fun upsert(label: UserLabel): Long = db.withTransaction { upsertInTransaction(label) }

    override suspend fun upsertAll(labels: List<UserLabel>): List<Long> = db.withTransaction {
        labels.map { upsertInTransaction(it) }
    }

    private suspend fun upsertInTransaction(label: UserLabel): Long {
        db.requireCurrentEnrollment(label.enrollmentId)
        val dao = db.labelDao()
        if (label.id != 0L) require(dao.getById(label.id)?.enrollmentId == label.enrollmentId) { "Label owner conflict" }
        label.sessionId?.let { require(db.collectionSessionDao().getById(it)?.enrollmentId == label.enrollmentId) { "Label parent owner conflict" } }
        val entity = if (label.id == 0L) {
            label.toEntity().copy(id = 0)
        } else {
            label.toEntity()
        }
        val id = dao.upsert(entity)
        return if (id > 0) id else label.id
    }

    override suspend fun softDelete(id: Long) = db.withTransaction {
        val existing = db.labelDao().getById(id) ?: return@withTransaction
        db.requireCurrentEnrollment(existing.enrollmentId)
        db.labelDao().softDelete(id, existing.updatedUtcMs)
    }
}
