package com.lab.ringcollect.core.db.repo

import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.toModel
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.repo.HourCoverage
import com.lab.ringcollect.core.model.repo.SampleRepository
import com.lab.ringcollect.core.model.Sample
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.ZoneId

@Singleton
class RoomSampleRepository @Inject constructor(
    private val db: RingCollectDatabase,
    private val zoneId: ZoneId,
) : SampleRepository {

    override fun collectionSignals(enrollmentId: Long, start: Long, end: Long) =
        db.sampleDao().observeCollectionSignals(enrollmentId, start, end)

    override fun samples(metric: Metric, fromUtcMs: Long, toUtcMs: Long, deviceId: Long?): Flow<List<Sample>> =
        db.sampleDao().observe(metric, fromUtcMs, toUtcMs, deviceId).map { list -> list.map { it.toModel() } }

    override fun hourlyCoverage(fromUtcMs: Long, toUtcMs: Long): Flow<List<HourCoverage>> =
        combine(
            db.deviceDao().observeBound(),
            db.sampleDao().observe(Metric.HR, fromUtcMs, toUtcMs, null),
            db.sampleDao().observe(Metric.SKIN_TEMP, fromUtcMs, toUtcMs, null),
        ) { devices, hr, temp ->
            val present = (hr + temp).asSequence()
                .filter { it.tsUtcMs in fromUtcMs until toUtcMs }
                .map { it.deviceId to floorHourUtc(it.tsUtcMs) }
                .toSet()
            buildList {
                for (device in devices) {
                    var h = floorHourUtc(fromUtcMs)
                    while (h < toUtcMs) {
                        add(
                            HourCoverage(
                                deviceId = device.id,
                                ringType = device.ringType,
                                hourStartUtcMs = h,
                                hasData = (device.id to h) in present,
                            ),
                        )
                        h += HOUR_MS
                    }
                }
            }
        }

    private fun floorHourUtc(ts: Long): Long {
        val zdt = Instant.ofEpochMilli(ts).atZone(zoneId)
        val floored = zdt.withMinute(0).withSecond(0).withNano(0)
        return floored.toInstant().toEpochMilli()
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
    }
}
