package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.feature.export.manifest.CollectionCheckDoc
import com.lab.ringcollect.feature.export.manifest.CollectionCheckRingDoc
import com.lab.ringcollect.feature.export.manifest.CollectionCheckSignalDoc
import java.time.LocalDate

internal fun SampleEntity.isCollectionSignal(): Boolean =
    source == SampleSource.RING && value != null && metric != Metric.BATTERY && metric != Metric.WEAR

/** Summarizes packaged physiological samples by timestamp, without inferring continuity or clock alignment. */
internal fun collectionChecks(input: ExportBuildInput): List<CollectionCheckDoc> {
    val deviceTypes = input.devices.associate { it.id to it.ringType }
    val timestamps = input.samples.asSequence()
        .filter { it.isCollectionSignal() }
        .filter { it.tsUtcMs >= input.rangeStartUtcMs && it.tsUtcMs < input.rangeEndUtcMs }
        .groupBy({ deviceTypes[it.deviceId] to it.metric }, { it.tsUtcMs })
        .mapValues { (_, times) -> times.sorted() }

    fun check(start: Long, end: Long?, sessionId: String? = null, localDate: String? = null): CollectionCheckDoc {
        val validWindow = end != null && end > start
        val exportCoversWindow = end != null && end > start &&
            start >= input.rangeStartUtcMs && end <= input.rangeEndUtcMs
        val rings = listOf(RingType.XALGO, RingType.OURA).map { ring ->
            val signals = if (!validWindow) emptyList() else timestamps.mapNotNull { (key, times) ->
                val (type, metric) = key
                if (type != ring) return@mapNotNull null
                val first = times.lowerBound(start)
                val afterLast = times.lowerBound(end)
                if (afterLast == first) null else CollectionCheckSignalDoc(metric.name, afterLast - first, times[first], times[afterLast - 1])
            }.sortedBy { it.metric }
            val status = when {
                ring == RingType.OURA && input.ownOnly -> "not_in_export"
                ring == RingType.XALGO && input.referenceOnly -> "not_in_export"
                !validWindow -> "unknown_window"
                signals.isNotEmpty() -> "samples_present"
                ring == RingType.OURA && input.referenceBatch != null -> "cursor_bound_events"
                !exportCoversWindow -> "export_range_incomplete"
                else -> "no_standard_samples_in_window"
            }
            val observedBeforeExclusion = input.omittedReferenceSampleTimes
                ?.takeIf { ring == RingType.OURA && input.ownOnly && exportCoversWindow }
                ?.let { times -> end?.let { times.lowerBound(start) < times.lowerBound(it) } }
            CollectionCheckRingDoc(ring.name, status, signals, observedBeforeExclusion)
        }
        return CollectionCheckDoc(sessionId, localDate, start, end, exportCoversWindow, rings = rings)
    }

    val sessions = input.sessionBundle.sessions.filter {
        !it.deleted && it.status != SessionStatus.ACTIVE && it.status != SessionStatus.DISCARDED
    }.map { check(it.startUtcMs, it.endUtcMs, sessionId = it.sessionUuid) }
    val cycleTypes = setOf(LabelType.PERIOD, LabelType.PERIOD_DAILY_CHECK, LabelType.LH_TEST, LabelType.NOT_TESTED)
    val days = input.labels.asSequence()
        .filter { !it.deleted && it.type in cycleTypes }
        .mapNotNull { it.localDate }
        .distinct()
        .mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }
        .sorted()
        .map { day ->
            val start = day.atStartOfDay(input.zoneId).toInstant().toEpochMilli()
            val end = day.plusDays(1).atStartOfDay(input.zoneId).toInstant().toEpochMilli()
            check(start, end, localDate = day.toString())
        }.toList()
    return sessions + days
}

private fun List<Long>.lowerBound(target: Long): Int {
    var from = 0
    var to = size
    while (from < to) {
        val middle = from + (to - from) / 2
        if (this[middle] < target) from = middle + 1 else to = middle
    }
    return from
}
