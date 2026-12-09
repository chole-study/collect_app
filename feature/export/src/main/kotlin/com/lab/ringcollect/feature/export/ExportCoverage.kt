package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.feature.export.manifest.CoverageDoc
import java.time.Instant
import java.time.ZoneId

object ExportCoverage {
    fun compute(
        devices: List<DeviceEntity>,
        samples: List<SampleEntity>,
        rangeStartUtcMs: Long,
        rangeEndUtcMs: Long,
        zoneId: ZoneId,
    ): List<CoverageDoc> {
        val deviceType = devices.associate { it.id to it.ringType }
        val present = samples.asSequence()
            .filter {
                (it.metric == Metric.HR || it.metric == Metric.SKIN_TEMP) &&
                    it.tsUtcMs in rangeStartUtcMs until rangeEndUtcMs
            }
            .mapNotNull { s ->
                val rt = deviceType[s.deviceId] ?: return@mapNotNull null
                val zdt = Instant.ofEpochMilli(s.tsUtcMs).atZone(zoneId)
                Triple(rt, zdt.toLocalDate(), zdt.hour)
            }
            .toSet()
        val startDate = Instant.ofEpochMilli(rangeStartUtcMs).atZone(zoneId).toLocalDate()
        val endDate = Instant.ofEpochMilli(rangeEndUtcMs).atZone(zoneId).toLocalDate()
        return buildList {
            for (device in devices) {
                var d = startDate
                while (!d.isAfter(endDate)) {
                    val hours = (0 until 24).count { h ->
                        Triple(device.ringType, d, h) in present
                    }
                    add(
                        CoverageDoc(
                            ringType = device.ringType.name,
                            date = d.toString(),
                            hoursWithData = hours,
                        ),
                    )
                    d = d.plusDays(1)
                }
            }
        }
    }
}
