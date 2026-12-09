package com.lab.ringcollect.core.model.repo

import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SyncCursor

/**
 * 编排层（WP4）在同一数据库事务内落库一批同步/导入数据（决策 D5）。
 * 先插 [rawPackets]，再按 [Sample.rawIndex] 回填 [Sample.rawPacketId] 并插 sample，最后更新游标。
 */
interface SyncIngestRepository {
    suspend fun ingestBatch(request: IngestBatchRequest): IngestBatchResult

    /** 同步完成后写入 acked 游标（D7）。 */
    suspend fun recordAckedCursors(cursors: List<SyncCursor>, hostUtcMs: Long, enrollmentId: Long = 0)
}

data class IngestBatchRequest(
    val sessionId: Long,
    val deviceId: Long,
    val rawPackets: List<RawPacket>,
    val samples: List<Sample>,
    val cursorUpdates: List<SyncCursor> = emptyList(),
    val hostUtcMs: Long,
    val enrollmentId: Long = 0,
)

data class IngestBatchResult(
    val insertedRawCount: Int,
    val insertedSampleCount: Int,
    val rawPacketIds: List<Long>,
)
