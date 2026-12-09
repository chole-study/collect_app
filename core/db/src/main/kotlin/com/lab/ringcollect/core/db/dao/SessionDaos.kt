package com.lab.ringcollect.core.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.lab.ringcollect.core.db.entity.ActivityTypeEntity
import com.lab.ringcollect.core.db.entity.AttachmentEntity
import com.lab.ringcollect.core.db.entity.CollectionSessionEntity
import com.lab.ringcollect.core.db.entity.RingSessionMarkEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface CollectionSessionDao {
    @Query("SELECT * FROM collection_session WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 ORDER BY startUtcMs,id")
    suspend fun owned(enrollmentId: Long): List<CollectionSessionEntity>
    @Query("SELECT * FROM collection_session WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND deleted=0 AND status!='DISCARDED' AND startUtcMs<:endUtcMs AND COALESCE(endUtcMs, CASE WHEN status='ACTIVE' THEN 9223372036854775807 ELSE startUtcMs + CASE WHEN kind='SLEEP' THEN 50400000 ELSE 21600000 END END)>:startUtcMs ORDER BY startUtcMs LIMIT 1")
    suspend fun firstOwnedOverlapping(enrollmentId: Long, startUtcMs: Long, endUtcMs: Long): CollectionSessionEntity?
    @Insert
    suspend fun insert(entity: CollectionSessionEntity): Long

    @Update
    suspend fun update(entity: CollectionSessionEntity)

    @Query("SELECT * FROM collection_session WHERE id = :id")
    suspend fun getById(id: Long): CollectionSessionEntity?

    @Query("SELECT * FROM collection_session WHERE enrollmentId>0 AND enrollmentId=(SELECT enrollmentId FROM participant WHERE id=1) AND status = 'ACTIVE' AND deleted = 0 ORDER BY startUtcMs DESC LIMIT 1")
    suspend fun active(): CollectionSessionEntity?

    @Query("SELECT * FROM collection_session WHERE enrollmentId>0 AND enrollmentId=(SELECT enrollmentId FROM participant WHERE id=1) AND status = 'ACTIVE' AND deleted = 0 ORDER BY startUtcMs DESC LIMIT 1")
    fun observeActive(): Flow<CollectionSessionEntity?>

    @Query("SELECT * FROM collection_session WHERE enrollmentId>0 AND enrollmentId=(SELECT enrollmentId FROM participant WHERE id=1) AND deleted = 0 ORDER BY startUtcMs DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<CollectionSessionEntity>>

    @Query("SELECT * FROM collection_session WHERE ringSessionId = :ringSessionId LIMIT 1")
    suspend fun byRingSessionId(ringSessionId: Long): CollectionSessionEntity?

    @Query("SELECT MAX(ringSessionId) FROM collection_session")
    suspend fun maxRingSessionId(): Long?

    /** 与 [startUtcMs, endUtcMs) 重叠的未删除会话；进行中的会话视为无限长。 */
    @Query(
        """
        SELECT * FROM collection_session
        WHERE deleted = 0 AND status != 'DISCARDED'
        AND startUtcMs < :endUtcMs AND COALESCE(endUtcMs, CASE WHEN status='ACTIVE' THEN 9223372036854775807 ELSE startUtcMs + CASE WHEN kind='SLEEP' THEN 50400000 ELSE 21600000 END END) > :startUtcMs
        ORDER BY startUtcMs LIMIT 1
        """,
    )
    suspend fun firstOverlapping(startUtcMs: Long, endUtcMs: Long): CollectionSessionEntity?

    @Query(
        """
        SELECT * FROM collection_session
        WHERE enrollmentId>0 AND enrollmentId=(SELECT enrollmentId FROM participant WHERE id=1) AND deleted = 0 AND (ringMarkStartState = 'PENDING' OR ringMarkEndState = 'PENDING')
        ORDER BY startUtcMs
        """,
    )
    suspend fun pendingMarks(): List<CollectionSessionEntity>

    @Query("SELECT * FROM collection_session ORDER BY startUtcMs, id")
    suspend fun allForExport(): List<CollectionSessionEntity>
}

@Dao
interface RingSessionMarkDao {
    @Query("SELECT * FROM ring_session_mark WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 ORDER BY deviceId,recordSeq")
    suspend fun owned(enrollmentId: Long): List<RingSessionMarkEntity>
    @Upsert
    suspend fun upsertAll(entities: List<RingSessionMarkEntity>)

    @Query("SELECT * FROM ring_session_mark ORDER BY deviceId, recordSeq")
    suspend fun all(): List<RingSessionMarkEntity>
}

@Dao
interface ActivityTypeDao {
    @Upsert
    suspend fun upsertAll(entities: List<ActivityTypeEntity>)

    @Query("SELECT * FROM activity_type_catalog ORDER BY catalogVersion, activityTypeId")
    suspend fun all(): List<ActivityTypeEntity>

    @Query("SELECT COUNT(*) FROM activity_type_catalog WHERE catalogVersion = :version")
    suspend fun countForVersion(version: Int): Int
}

@Dao
interface AttachmentDao {
    @Query("SELECT * FROM attachment WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 ORDER BY id")
    suspend fun owned(enrollmentId: Long): List<AttachmentEntity>
    @Insert
    suspend fun insert(entity: AttachmentEntity): Long

    @Update
    suspend fun update(entity: AttachmentEntity)

    @Query("SELECT * FROM attachment WHERE id = :id")
    suspend fun getById(id: Long): AttachmentEntity?

    @Query("SELECT * FROM attachment WHERE ownerType = :ownerType AND ownerId = :ownerId AND deleted = 0 ORDER BY id")
    suspend fun forOwner(ownerType: String, ownerId: Long): List<AttachmentEntity>

    @Query("SELECT * FROM attachment ORDER BY id")
    suspend fun all(): List<AttachmentEntity>

    @Query("SELECT * FROM attachment WHERE exportedUtcMs IS NOT NULL AND purgedUtcMs IS NULL AND exportedUtcMs + :retainMs <= :nowUtcMs")
    suspend fun dueForPurge(retainMs: Long, nowUtcMs: Long): List<AttachmentEntity>
}
