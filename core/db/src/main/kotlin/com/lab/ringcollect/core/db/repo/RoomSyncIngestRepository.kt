package com.lab.ringcollect.core.db.repo

import androidx.room.withTransaction
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.requireCurrentEnrollment
import com.lab.ringcollect.core.db.entity.SyncCursorEntity
import com.lab.ringcollect.core.db.toEntity
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.repo.IngestBatchRequest
import com.lab.ringcollect.core.model.repo.IngestBatchResult
import com.lab.ringcollect.core.model.repo.SyncIngestRepository
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomSyncIngestRepository @Inject constructor(
    private val db: RingCollectDatabase,
) : SyncIngestRepository {

    override suspend fun recordAckedCursors(cursors: List<SyncCursor>, hostUtcMs: Long, enrollmentId: Long) {
        db.withTransaction {
            val dao = db.syncCursorDao()
            for (c in cursors) {
                require(!c.stream.startsWith("app_stream_tail_")) { "Reserved local cursor namespace" }
                val acked = c.ackedValue ?: continue
                dao.updateOwnedAcked(enrollmentId, c.deviceId, c.stream, acked, hostUtcMs)
            }
        }
    }

    override suspend fun ingestBatch(request: IngestBatchRequest): IngestBatchResult =
        db.withTransaction {
            db.requireCurrentEnrollment(request.enrollmentId)
            val parent = db.syncSessionDao().get(request.sessionId)
            require(parent?.enrollmentId == request.enrollmentId && parent.deviceId == request.deviceId) { "Sync parent owner conflict" }
            val rawDao = db.rawPacketDao()
            val sampleDao = db.sampleDao()
            val cursorDao = db.syncCursorDao()
            // 用 INSERT OR IGNORE 的返回值计数，避免每批两次全表 COUNT(*)（夜间流每几秒一批，表会很大）
            var insertedRaw = 0
            var insertedSample = 0
            val resolvedIds = ArrayList<Long>(request.rawPackets.size)

            for (raw in request.rawPackets) {
                require(raw.deviceId == request.deviceId && (raw.enrollmentId == 0L || raw.enrollmentId == request.enrollmentId))
                val entity = raw.toEntity(request.sessionId).copy(enrollmentId = request.enrollmentId)
                val rowId = rawDao.insertIgnore(entity)
                val id = if (rowId > 0) {
                    insertedRaw++
                    rowId
                } else {
                    rawDao.findOwnedId(request.enrollmentId, entity.deviceId, entity.kind, entity.deviceTs, entity.payload)
                        ?: error("raw_packet conflict without existing row")
                }
                resolvedIds.add(id)
            }

            for (sample in request.samples) {
                require(sample.deviceId == request.deviceId && (sample.enrollmentId == 0L || sample.enrollmentId == request.enrollmentId))
                val idx = sample.rawIndex
                val rawId = when {
                    idx != null -> resolvedIds.getOrNull(idx)
                        ?: error("rawIndex $idx out of range for batch")
                    else -> sample.rawPacketId
                }
                if (rawId != null) {
                    val raw = rawDao.get(rawId)
                    require(raw?.enrollmentId == request.enrollmentId && raw.deviceId == request.deviceId) { "Sample raw parent conflict" }
                }
                if (sampleDao.insertIgnore(sample.toEntity(rawId).copy(enrollmentId = request.enrollmentId)) > 0) insertedSample++
            }

            for (cursor in request.cursorUpdates) {
                require(!cursor.stream.startsWith("app_stream_tail_")) { "Reserved local cursor namespace" }
                require(cursor.deviceId == request.deviceId)
                // persisted（value）随本批数据同一事务写入；acked 只前进不清空：
                // 本批没带 acked 时保留库里已有的值（D7）。
                val keptAcked = cursor.ackedValue
                    ?: cursorDao.find(cursor.deviceId, cursor.stream)?.takeIf { it.enrollmentId == request.enrollmentId }?.ackedValue
                cursorDao.upsert(
                    SyncCursorEntity(
                        deviceId = cursor.deviceId,
                        stream = cursor.stream,
                        value = cursor.value,
                        updatedUtcMs = request.hostUtcMs,
                        ackedValue = keptAcked,
                        enrollmentId = request.enrollmentId,
                    ),
                )
            }

            IngestBatchResult(
                insertedRawCount = insertedRaw,
                insertedSampleCount = insertedSample,
                rawPacketIds = resolvedIds,
            )
        }
}
