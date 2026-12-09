package com.lab.ringcollect.core.db.dao

import com.lab.ringcollect.core.model.repo.OWN_RING_EXPORT_SUFFIX
import com.lab.ringcollect.core.model.repo.REFERENCE_RING_EXPORT_SUFFIX
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.lab.ringcollect.core.db.entity.CaptureFileEntity
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.ExportRecordEntity
import com.lab.ringcollect.core.db.entity.ParticipantEntity
import com.lab.ringcollect.core.db.entity.RawPacketEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.db.entity.SyncCursorEntity
import com.lab.ringcollect.core.db.entity.SyncSessionEntity
import com.lab.ringcollect.core.db.entity.UserLabelEntity
import com.lab.ringcollect.core.db.entity.WaveformFileEntity
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.repo.CollectionSignal

@Dao
interface ParticipantDao {
    @Query("SELECT * FROM participant WHERE id = 1")
    suspend fun get(): ParticipantEntity?

    @Query("SELECT * FROM participant WHERE id = 1")
    fun observe(): kotlinx.coroutines.flow.Flow<ParticipantEntity?>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: ParticipantEntity)

    @Query("UPDATE participant SET consentAtUtcMs = :at, consentVersion = :version WHERE id = 1 AND enrollmentId = :owner AND consentAtUtcMs = 0")
    suspend fun recordConsent(owner: Long, at: Long, version: String): Int

    /** 结束入组时移除当前行（已先复制进 `participant_history`）。 */
    @Query("DELETE FROM participant")
    suspend fun deleteAll()
}

@Dao
interface ParticipantHistoryDao {
    @Insert
    suspend fun insert(entity: com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity): Long

    @Query("SELECT COUNT(*) FROM participant_history")
    suspend fun count(): Int

    @Query("SELECT * FROM participant_history ORDER BY id")
    suspend fun all(): List<com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity>

    @Query("SELECT MAX(enrollmentId) FROM participant_history")
    suspend fun maxEnrollmentId(): Long?

    @Query("SELECT * FROM participant_history WHERE enrollmentId = :enrollmentId LIMIT 1")
    suspend fun byEnrollment(enrollmentId: Long): com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity?
}

@Dao
interface CaptureManifestDao {
    @Query("SELECT COUNT(*) FROM capture_manifest WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND sha256=:sha256")
    suspend fun countOwned(enrollmentId: Long, sha256: String): Int
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: com.lab.ringcollect.core.db.entity.CaptureManifestEntity)

    @Query("SELECT COUNT(*) FROM capture_manifest WHERE sha256 = :sha256")
    suspend fun count(sha256: String): Int
}

@Dao
interface DeviceDao {
    @Query("SELECT * FROM device WHERE unboundAtUtcMs IS NULL")
    fun observeBound(): kotlinx.coroutines.flow.Flow<List<DeviceEntity>>

    @Query("SELECT * FROM device WHERE unboundAtUtcMs IS NULL")
    suspend fun getBound(): List<DeviceEntity>

    /** 含已解绑设备（同步日志要能显示历史入组的设备类型）。 */
    @Query("SELECT * FROM device")
    fun observeAll(): kotlinx.coroutines.flow.Flow<List<DeviceEntity>>

    @Query("SELECT * FROM device")
    suspend fun getAll(): List<DeviceEntity>

    @Query("SELECT * FROM device WHERE id = :id")
    suspend fun getById(id: Long): DeviceEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: DeviceEntity): Long

    @Update
    suspend fun update(entity: DeviceEntity)

    @Query("UPDATE device SET deviceCode = :code WHERE id = :deviceId")
    suspend fun setDeviceCode(deviceId: Long, code: String)

    @Query("SELECT * FROM device WHERE mac = :mac LIMIT 1")
    suspend fun findByMac(mac: String): DeviceEntity?

    @Query("SELECT * FROM device WHERE ringType = :ringType ORDER BY (unboundAtUtcMs IS NULL) DESC, id DESC LIMIT 1")
    suspend fun findLatestByType(ringType: com.lab.ringcollect.core.model.RingType): DeviceEntity?

    @Query("SELECT * FROM device WHERE ringType = :ringType AND unboundAtUtcMs IS NULL ORDER BY id LIMIT 1")
    suspend fun findBoundByType(ringType: com.lab.ringcollect.core.model.RingType): DeviceEntity?

    @Query("UPDATE device SET unboundAtUtcMs = :now WHERE id = :id")
    suspend fun markUnbound(id: Long, now: Long)

    /** 结束入组：设备全部标记解绑，记录与数据都保留。 */
    @Query("UPDATE device SET unboundAtUtcMs = :now WHERE unboundAtUtcMs IS NULL")
    suspend fun unbindAll(now: Long)
}

@Dao
interface RawPacketDao {
    @Query("SELECT MIN(hostUtcMs) FROM raw_packet WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND hostUtcMs>:since")
    suspend fun minOwnedAfter(enrollmentId: Long, since: Long): Long?
    @Query("SELECT * FROM raw_packet WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 ORDER BY hostUtcMs,id")
    suspend fun owned(enrollmentId: Long): List<RawPacketEntity>
    @Query("SELECT * FROM raw_packet WHERE id = :id")
    suspend fun get(id: Long): RawPacketEntity?

    @Query("SELECT id FROM raw_packet WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND deviceId=:deviceId AND kind=:kind AND deviceTs IS :deviceTs AND payload=:payload LIMIT 1")
    suspend fun findOwnedId(enrollmentId: Long, deviceId: Long, kind: String, deviceTs: String?, payload: ByteArray): Long?
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: RawPacketEntity): Long

    @Query(
        """
        SELECT id FROM raw_packet
        WHERE deviceId = :deviceId AND kind = :kind AND deviceTs IS :deviceTs AND payload = :payload
        LIMIT 1
        """,
    )
    suspend fun findId(deviceId: Long, kind: String, deviceTs: String?, payload: ByteArray): Long?

    @Query("SELECT COUNT(*) FROM raw_packet")
    suspend fun countAll(): Int

    /** Oura 的"最新 BLE 事件时间"（契约 §4.2）：对齐到墙钟后的设备时间最大值。 */
    @Query("SELECT MAX(deviceTsUtcMs) FROM raw_packet WHERE deviceId = :deviceId")
    suspend fun maxDeviceTsUtcMs(deviceId: Long): Long?

    /** 入组以来是否有手机在 [sinceUtcMs] 之后收到的、尚未被导出覆盖的原始包；返回其中最早的收到时刻。 */
    @Query("SELECT MIN(hostUtcMs) FROM raw_packet WHERE hostUtcMs > :sinceUtcMs")
    suspend fun minHostUtcMsAfter(sinceUtcMs: Long): Long?

    @Query(
        """
        SELECT * FROM raw_packet
        WHERE deviceId = :deviceId AND hostUtcMs >= :from AND hostUtcMs < :to
        ORDER BY hostUtcMs
        """,
    )
    suspend fun listForExport(deviceId: Long, from: Long, to: Long): List<RawPacketEntity>
}

@Dao
interface SampleDao {
    @Query("""
        SELECT device.ringType AS ringType, sample.metric AS metric, COUNT(*) AS count,
               MIN(sample.tsUtcMs) AS firstUtcMs, MAX(sample.tsUtcMs) AS lastUtcMs
        FROM sample JOIN device ON device.id = sample.deviceId
        WHERE sample.enrollmentId = :enrollmentId
          AND :enrollmentId = (SELECT enrollmentId FROM participant WHERE id = 1)
          AND sample.tsUtcMs >= :start AND sample.tsUtcMs < :end
          AND sample.source = 'RING' AND sample.value IS NOT NULL
          AND sample.metric NOT IN ('BATTERY', 'WEAR')
        GROUP BY device.ringType, sample.metric
        ORDER BY device.ringType, sample.metric
    """)
    fun observeCollectionSignals(
        enrollmentId: Long, start: Long, end: Long,
    ): kotlinx.coroutines.flow.Flow<List<CollectionSignal>>

    @Query("SELECT * FROM sample WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 ORDER BY deviceId,metric,tsUtcMs,seq")
    suspend fun owned(enrollmentId: Long): List<SampleEntity>

    @Query("SELECT * FROM sample WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND deviceId=:deviceId AND metric IN (:metrics) AND tsUtcMs>=:from AND tsUtcMs<:to ORDER BY tsUtcMs,seq")
    suspend fun ownedForDevice(enrollmentId: Long, deviceId: Long, metrics: List<Metric>, from: Long, to: Long): List<SampleEntity>
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: SampleEntity): Long

    @Query("SELECT COUNT(*) FROM sample")
    suspend fun countAll(): Int

    /** 某设备某指标的最新样本时间（走主键前缀，O(log n)）。 */
    @Query("SELECT MAX(tsUtcMs) FROM sample WHERE deviceId = :deviceId AND metric = :metric")
    suspend fun maxTsUtcMs(deviceId: Long, metric: Metric): Long?

    @Query(
        """
        SELECT * FROM sample
        WHERE enrollmentId>0 AND enrollmentId=(SELECT enrollmentId FROM participant WHERE id=1) AND metric = :metric AND tsUtcMs >= :from AND tsUtcMs < :to
        AND (:deviceId IS NULL OR deviceId = :deviceId)
        ORDER BY tsUtcMs, seq
        """,
    )
    fun observe(metric: Metric, from: Long, to: Long, deviceId: Long?): kotlinx.coroutines.flow.Flow<List<SampleEntity>>

    @Query(
        """
        SELECT * FROM sample
        WHERE tsUtcMs >= :from AND tsUtcMs < :to
        ORDER BY deviceId, metric, tsUtcMs, seq
        """,
    )
    suspend fun listInRange(from: Long, to: Long): List<SampleEntity>

    /** 单设备、指定指标的区间样本（DERIVED 步数估算读 Oura 活动数据用，避免拉全库）。 */
    @Query(
        """
        SELECT * FROM sample
        WHERE deviceId = :deviceId AND metric IN (:metrics) AND tsUtcMs >= :from AND tsUtcMs < :to
        ORDER BY tsUtcMs, seq
        """,
    )
    suspend fun listForDevice(deviceId: Long, metrics: List<Metric>, from: Long, to: Long): List<SampleEntity>
}

@Dao
interface LabelDao {
    @Query("SELECT MIN(updatedUtcMs) FROM user_label WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND updatedUtcMs>:since")
    suspend fun minOwnedAfter(enrollmentId: Long, since: Long): Long?
    @Query("SELECT * FROM user_label WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 ORDER BY startUtcMs,id")
    suspend fun owned(enrollmentId: Long): List<UserLabelEntity>
    @Upsert
    suspend fun upsert(entity: UserLabelEntity): Long

    @Query(
        """
        SELECT * FROM user_label
        WHERE enrollmentId>0 AND enrollmentId=(SELECT enrollmentId FROM participant WHERE id=1) AND type = :type AND startUtcMs < :to
        AND (endUtcMs IS NULL OR endUtcMs >= :from)
        ORDER BY startUtcMs
        """,
    )
    fun observe(type: com.lab.ringcollect.core.model.LabelType, from: Long, to: Long): kotlinx.coroutines.flow.Flow<List<UserLabelEntity>>

    @Query("SELECT * FROM user_label WHERE enrollmentId>0 AND enrollmentId=(SELECT enrollmentId FROM participant WHERE id=1) AND sessionId = :sessionId AND deleted = 0 ORDER BY startUtcMs, id")
    fun observeForSession(sessionId: Long): kotlinx.coroutines.flow.Flow<List<UserLabelEntity>>

    @Query("SELECT * FROM user_label WHERE id = :id")
    suspend fun getById(id: Long): UserLabelEntity?

    @Query("SELECT MIN(updatedUtcMs) FROM user_label WHERE updatedUtcMs > :sinceUtcMs")
    suspend fun minUpdatedAfter(sinceUtcMs: Long): Long?

    @Query("UPDATE user_label SET deleted = 1, updatedUtcMs = :now WHERE id = :id")
    suspend fun softDelete(id: Long, now: Long)

    @Query(
        """
        SELECT * FROM user_label
        WHERE startUtcMs < :to AND (endUtcMs IS NULL OR endUtcMs >= :from)
        """,
    )
    suspend fun allInRange(from: Long, to: Long): List<UserLabelEntity>

    /** 导出用：挂在这些会话上的全部标签（含软删除）。 */
    @Query("SELECT * FROM user_label WHERE sessionId IN (:sessionIds)")
    suspend fun forSessions(sessionIds: List<Long>): List<UserLabelEntity>
}

@Dao
interface SyncCursorDao {
    @Query("UPDATE sync_cursor SET ackedValue=:ackedValue, updatedUtcMs=:updatedUtcMs WHERE deviceId=:deviceId AND stream=:stream AND enrollmentId=:enrollmentId AND :enrollmentId>0")
    suspend fun updateOwnedAcked(enrollmentId: Long, deviceId: Long, stream: String, ackedValue: String, updatedUtcMs: Long): Int
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SyncCursorEntity)

    @Query("SELECT * FROM sync_cursor WHERE deviceId = :deviceId")
    suspend fun forDevice(deviceId: Long): List<SyncCursorEntity>

    @Query("SELECT * FROM sync_cursor WHERE deviceId = :deviceId AND stream = :stream")
    suspend fun find(deviceId: Long, stream: String): SyncCursorEntity?

    /** 只更新 acked 列；行不存在（尚无 persisted 游标）时返回 0，不创建行。 */
    @Query("UPDATE sync_cursor SET ackedValue = :ackedValue, updatedUtcMs = :updatedUtcMs WHERE deviceId = :deviceId AND stream = :stream")
    suspend fun updateAcked(deviceId: Long, stream: String, ackedValue: String, updatedUtcMs: Long): Int
}

@Dao
interface SyncSessionDao {
    @Query("SELECT * FROM sync_session WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 ORDER BY startedUtcMs,id")
    suspend fun owned(enrollmentId: Long): List<SyncSessionEntity>
    @Insert
    suspend fun insert(entity: SyncSessionEntity): Long

    @Update
    suspend fun update(entity: SyncSessionEntity)

    @Query("SELECT * FROM sync_session WHERE id = :id")
    suspend fun get(id: Long): SyncSessionEntity?

    @Query("SELECT * FROM sync_session WHERE deviceId = :deviceId AND complete = 1 ORDER BY endedUtcMs DESC LIMIT 1")
    suspend fun lastComplete(deviceId: Long): SyncSessionEntity?

    @Query("SELECT COUNT(*) FROM sync_session")
    suspend fun count(): Int

    /** 定时导入没有新文件时撤销刚建的空会话（常态，不进同步日志）。 */
    @Query("DELETE FROM sync_session WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT * FROM sync_session ORDER BY startedUtcMs DESC LIMIT :limit")
    fun observeRecent(limit: Int): kotlinx.coroutines.flow.Flow<List<SyncSessionEntity>>

    @Query(
        """
        SELECT * FROM sync_session
        WHERE startedUtcMs >= :from AND startedUtcMs < :to
        ORDER BY startedUtcMs
        """,
    )
    suspend fun listInRange(from: Long, to: Long): List<SyncSessionEntity>
}

@Dao
interface CaptureFileDao {
    @Query("UPDATE capture_file SET parsed=1 WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND exportEligible=1 AND relPath=:relPath AND version=:version")
    suspend fun markOwnedParsed(enrollmentId: Long, relPath: String, version: Int): Int
    @Query("SELECT MIN(firstSeenUtcMs) FROM capture_file WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND firstSeenUtcMs>:since")
    suspend fun minOwnedAfter(enrollmentId: Long, since: Long): Long?
    @Query("SELECT * FROM capture_file WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND exportEligible=1 ORDER BY relPath,version")
    suspend fun owned(enrollmentId: Long): List<CaptureFileEntity>

    @Query("SELECT * FROM capture_file WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND exportEligible=1 AND parsed=0 ORDER BY relPath,version")
    suspend fun ownedPending(enrollmentId: Long): List<CaptureFileEntity>

    @Query("UPDATE capture_file SET exportedIn=:exportId WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 AND exportEligible=1 AND relPath=:relPath AND version=:version")
    suspend fun markOwnedExported(enrollmentId: Long, relPath: String, version: Int, exportId: Long): Int
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: CaptureFileEntity)

    @Query("SELECT * FROM capture_file WHERE relPath = :relPath ORDER BY version DESC LIMIT 1")
    suspend fun latest(relPath: String): CaptureFileEntity?

    @Query("SELECT * FROM capture_file WHERE relPath = :relPath AND sha256 = :sha256 LIMIT 1")
    suspend fun findBySha(relPath: String, sha256: String): CaptureFileEntity?

    @Query("SELECT * FROM capture_file WHERE relPath = :relPath AND version = :version")
    suspend fun get(relPath: String, version: Int): CaptureFileEntity?

    @Query("SELECT * FROM capture_file ORDER BY relPath, version")
    suspend fun all(): List<CaptureFileEntity>

    /** 尚未解析的文件（WP2 解析器未就绪或解析失败时保留，下次导入时重试）。 */
    @Query("SELECT * FROM capture_file WHERE parsed = 0 ORDER BY relPath, version")
    suspend fun unparsed(): List<CaptureFileEntity>

    @Query("UPDATE capture_file SET parsed = 1 WHERE relPath = :relPath AND version = :version")
    suspend fun markParsed(relPath: String, version: Int)

    @Query("SELECT MIN(firstSeenUtcMs) FROM capture_file WHERE firstSeenUtcMs > :sinceUtcMs")
    suspend fun minFirstSeenAfter(sinceUtcMs: Long): Long?

    @Query("SELECT * FROM capture_file WHERE exportedIn IS NULL ORDER BY relPath, version")
    suspend fun notYetExported(): List<CaptureFileEntity>

    @Query("SELECT * FROM capture_file ORDER BY relPath, version DESC")
    suspend fun allByPath(): List<CaptureFileEntity>

    @Query("UPDATE capture_file SET exportedIn = :exportId WHERE relPath = :relPath AND version = :version")
    suspend fun markExported(relPath: String, version: Int, exportId: Long)
}

@Dao
interface WaveformFileDao {
    @Query("SELECT * FROM waveform_file WHERE enrollmentId=:enrollmentId AND :enrollmentId>0 ORDER BY path")
    suspend fun owned(enrollmentId: Long): List<WaveformFileEntity>
    @Query("SELECT * FROM waveform_file WHERE path = :path")
    suspend fun byPath(path: String): WaveformFileEntity?

    @Insert
    suspend fun insert(entity: WaveformFileEntity): Long

    @Update
    suspend fun update(entity: WaveformFileEntity)

    @Query("SELECT COUNT(*) FROM waveform_file")
    suspend fun count(): Int

    @Query(
        """
        SELECT * FROM waveform_file
        WHERE deviceId = :deviceId AND kind = :kind
        AND startUtcMs < :to AND endUtcMs > :from
        """,
    )
    suspend fun list(deviceId: Long, kind: com.lab.ringcollect.core.model.WaveformKind, from: Long, to: Long): List<WaveformFileEntity>

    @Query(
        """
        SELECT * FROM waveform_file
        WHERE startUtcMs < :to AND endUtcMs > :from
        ORDER BY path
        """,
    )
    suspend fun inRange(from: Long, to: Long): List<WaveformFileEntity>
}

@Dao
interface ExportRecordDao {
    @Query("SELECT * FROM export_record ORDER BY id")
    suspend fun allRecords(): List<ExportRecordEntity>

    @Query("UPDATE export_record SET uploadStatus = 'NEEDS_REEXPORT' WHERE id = :id")
    suspend fun invalidate(id: Long): Int

    @Query("UPDATE export_record SET uploadStatus = :status, uploadedUtcMs = :uploadedUtcMs, uploadId = :uploadId WHERE id = :id AND uploadStatus != 'NEEDS_REEXPORT'")
    suspend fun updateUploadStateIfValid(id: Long, status: com.lab.ringcollect.core.model.repo.UploadStatus, uploadedUtcMs: Long?, uploadId: String?): Int
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: ExportRecordEntity): Long

    @Update
    suspend fun update(entity: ExportRecordEntity)

    @Query("SELECT * FROM export_record ORDER BY createdUtcMs DESC")
    fun observeAll(): kotlinx.coroutines.flow.Flow<List<ExportRecordEntity>>

    /** 某次入组上一次导出覆盖到的时间；增量导出与「结束入组」检查都按入组算（D10 #2）。 */
    @Query("SELECT MAX(rangeEndUtcMs) FROM export_record WHERE enrollmentId = :enrollmentId AND uploadStatus != 'NEEDS_REEXPORT' AND fileName NOT GLOB '*$OWN_RING_EXPORT_SUFFIX' AND fileName NOT GLOB '*$REFERENCE_RING_EXPORT_SUFFIX'")
    suspend fun lastRangeEndUtcMs(enrollmentId: Long): Long?

    @Query("SELECT COUNT(*) FROM export_record WHERE enrollmentId = :enrollmentId")
    suspend fun countByEnrollment(enrollmentId: Long): Int

    @Query("SELECT * FROM export_record WHERE id = :id")
    suspend fun getById(id: Long): ExportRecordEntity?

    @Query("SELECT * FROM export_record WHERE uploadStatus = :status")
    suspend fun byUploadStatus(status: com.lab.ringcollect.core.model.repo.UploadStatus): List<ExportRecordEntity>

    @Query(
        """
        SELECT * FROM export_record
        WHERE uploadStatus = 'VERIFIED' AND uploadedUtcMs IS NOT NULL
        ORDER BY createdUtcMs ASC
        """,
    )
    suspend fun verifiedUploads(): List<ExportRecordEntity>
}

@Dao
interface EnrollmentDeviceDao {
    @Query("SELECT COUNT(*) FROM enrollment_device WHERE deviceId=:deviceId AND enrollmentId!=:enrollmentId")
    suspend fun otherOwners(enrollmentId: Long, deviceId: Long): Int

    @Query("SELECT * FROM enrollment_device ORDER BY enrollmentId,deviceId")
    suspend fun all(): List<com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity>
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity)

    @Query("SELECT * FROM enrollment_device WHERE enrollmentId = :enrollmentId AND :enrollmentId > 0 ORDER BY deviceId")
    suspend fun forEnrollment(enrollmentId: Long): List<com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity>
}
