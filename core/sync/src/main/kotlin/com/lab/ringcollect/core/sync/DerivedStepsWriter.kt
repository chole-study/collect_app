package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.toModel
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.IngestBatchRequest
import com.lab.ringcollect.core.model.repo.SyncIngestRepository
import com.lab.ringcollect.feature.metrics.MetricsTime
import com.lab.ringcollect.feature.metrics.estimateOuraStepSamples
import java.time.Clock
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * D9 #1：把 WP7 的 Oura 步数估算（`source=DERIVED`）写进 `sample` 表，仅作与官方 stepcount 的对照，不进主计数。
 *
 * 只写**已经完整的** 30 分钟窗（终点取"最新数据时间"所在窗的起点），并用水位线保证每个窗只算一次；
 * 官方 stepcount（`source=RING`）已覆盖的窗由估算函数自己跳过。`seq` 固定为 [DERIVED_SEQ]，
 * 同一窗口永远是同一个主键，重复写入被 `INSERT OR IGNORE` 吸收。
 */
@Singleton
class DerivedStepsWriter @Inject constructor(
    private val db: RingCollectDatabase,
    private val ingest: SyncIngestRepository,
    private val prefs: SyncPreferences,
    private val zone: ZoneId,
    private val clock: Clock,
    private val log: ResearcherLog,
) {
    /** @return 新写入的样本数。 */
    suspend fun update(ouraDeviceId: Long, sessionId: Long, enrollmentId: Long): Int {
        require(enrollmentId > 0)
        val latest = db.sampleDao().owned(enrollmentId).filter { it.deviceId == ouraDeviceId }.maxOfOrNull { it.tsUtcMs } ?: return 0
        val to = MetricsTime.align30MinBucketStart(minOf(latest, clock.millis()), zone)
        val floor = to - LOOKBACK_MS
        val from = maxOf(prefs.ownedDerivedStepsWatermark(enrollmentId, ouraDeviceId) ?: floor, floor)
        if (to <= from) return 0

        val sampleDao = db.sampleDao()
        val activity = sampleDao.ownedForDevice(enrollmentId, ouraDeviceId, ACTIVITY_METRICS, from, to).map { it.toModel() }
        val ringSteps = sampleDao.ownedForDevice(enrollmentId, ouraDeviceId, listOf(Metric.STEPS), from, to)
            .map { it.toModel() }
            .filter { it.source == SampleSource.RING }
        val derived = estimateOuraStepSamples(
            activitySamples = activity,
            existingStepSamples = ringSteps,
            ouraDeviceId = ouraDeviceId,
            fromUtcMs = from,
            toUtcMs = to,
            zone = zone,
        ).map { it.copy(seq = DERIVED_SEQ, enrollmentId = enrollmentId) }

        var inserted = 0
        if (derived.isNotEmpty()) {
            inserted = ingest.ingestBatch(
                IngestBatchRequest(
                    sessionId = sessionId,
                    deviceId = ouraDeviceId,
                    rawPackets = emptyList(),
                    samples = derived,
                    hostUtcMs = clock.millis(),
                    enrollmentId = enrollmentId,
                ),
            ).insertedSampleCount
        }
        prefs.setOwnedDerivedStepsWatermark(enrollmentId, ouraDeviceId, to)
        log.info(
            "derived_steps",
            "windows written",
            mapOf("windows" to derived.size.toString(), "inserted" to inserted.toString()),
        )
        return inserted
    }

    companion object {
        const val DERIVED_SEQ = 10_000
        const val LOOKBACK_MS = 3 * 24 * 3_600_000L
        private val ACTIVITY_METRICS = listOf(Metric.MET, Metric.MOTION, Metric.ACM_MAD)
    }
}
