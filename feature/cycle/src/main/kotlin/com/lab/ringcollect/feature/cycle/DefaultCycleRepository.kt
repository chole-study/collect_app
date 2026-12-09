package com.lab.ringcollect.feature.cycle

import com.lab.ringcollect.core.model.LabelSource
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.repo.AttachmentRepository
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.UserLabel
import com.lab.ringcollect.core.model.session.AttachmentKind
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.core.model.session.NewAttachment
import com.lab.ringcollect.core.model.session.TimeSource
import java.time.Instant
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

@Singleton
class DefaultCycleRepository @Inject constructor(
    private val labels: LabelRepository,
    private val attachments: AttachmentRepository,
    private val time: TimeSource,
) : CycleRepository {
    private val periodWrites = Mutex()

    override suspend fun currentEnrollmentId(): Long = labels.currentEnrollmentId()

    override fun observe(days: Int): Flow<CycleSnapshot> {
        val now = time.nowUtcMs()
        val from = startOfDay(LocalDate.ofInstant(Instant.ofEpochMilli(now), time.zone()).minusDays(days.toLong()).toString())
        val to = now + 3 * DAY_MS
        return combine(
            labels.labels(LabelType.PERIOD, 0L, to),
            labels.labels(LabelType.PERIOD_DAILY_CHECK, 0L, to),
            labels.labels(LabelType.LH_TEST, from, to),
            labels.labels(LabelType.NOT_TESTED, from, to),
        ) { period, daily, lh, notTested ->
            CycleSnapshot(
                periods = period.mapNotNull(::toPeriod).sortedByDescending { it.startLocalDate },
                dailyFlow = daily.mapNotNull(::toDaily).sortedByDescending { it.localDate },
                lhTests = lh.mapNotNull(::toLh).sortedByDescending { it.testUtcMs },
                notTested = notTested.mapNotNull(::toNotTested).sortedByDescending { it.localDate },
            )
        }
    }

    override suspend fun startPeriod(localDate: String, flow: PeriodFlow, endLocalDate: String?): Long? = periodWrites.withLock {
        if (endLocalDate != null && endLocalDate < localDate) return@withLock null
        val owner = labels.currentEnrollmentId()
        val periods = labels.labels(LabelType.PERIOD, 0L, Long.MAX_VALUE).first()
            .filter { it.enrollmentId == owner }.mapNotNull(::toPeriod)
        if (periods.any { period ->
                (period.endLocalDate == null || period.endLocalDate >= localDate) &&
                    (endLocalDate == null || period.startLocalDate <= endLocalDate)
            }
        ) return@withLock null
        val now = time.nowUtcMs()
        val start = startOfDay(localDate)
        labels.upsert(
            UserLabel(
                type = LabelType.PERIOD, startUtcMs = start, endUtcMs = endLocalDate?.let(::startOfDay), localDate = localDate,
                enrollmentId = owner,
                valueJson = buildJsonObject {
                    put("flow", flow.name.lowercase())
                    put("start_local_date", localDate)
                    put("start_basis", "reported_period_start")
                    endLocalDate?.let {
                        put("end_local_date", it)
                        put("end_recorded_utc_ms", now)
                    }
                }.toString(),
                createdUtcMs = now, updatedUtcMs = now, source = sourceFor(localDate, now), tzOffsetMin = time.offsetMinutesAt(start),
            ),
        )
    }

    override suspend fun endPeriod(labelId: Long, endLocalDate: String): Boolean = periodWrites.withLock {
        val owner = labels.currentEnrollmentId()
        val label = labels.labels(LabelType.PERIOD, 0L, Long.MAX_VALUE).first().firstOrNull { it.id == labelId && it.enrollmentId == owner } ?: return@withLock false
        val p = toPeriod(label) ?: return@withLock false
        if (endLocalDate < p.startLocalDate) return@withLock false
        val now = time.nowUtcMs()
        val json = buildJsonObject {
            obj(label.valueJson).forEach { (key, value) -> put(key, value) }
            put("end_local_date", endLocalDate)
            put("end_recorded_utc_ms", now)
        }.toString()
        labels.upsert(label.copy(endUtcMs = startOfDay(endLocalDate), valueJson = json, updatedUtcMs = now))
        return@withLock true
    }

    override suspend fun setDailyFlow(localDate: String, isPeriod: Boolean, flow: PeriodFlow?): Long = periodWrites.withLock {
        val owner = labels.currentEnrollmentId()
        val now = time.nowUtcMs()
        val daily = dailyLabel(owner, localDate, isPeriod, flow, now)
        if (!isPeriod || flow == null) return@withLock labels.upsert(daily)

        val periods = labels.labels(LabelType.PERIOD, 0L, Long.MAX_VALUE).first()
            .filter { it.enrollmentId == owner }
            .mapNotNull { label -> toPeriod(label)?.let { label to it } }
        val (openLabel, open) = periods.firstOrNull { it.second.isOpen } ?: return@withLock labels.upsert(daily)
        if (localDate > open.startLocalDate || periods.any { (_, period) ->
                period.endLocalDate?.let { end ->
                    localDate <= end && (end < open.startLocalDate || localDate >= period.startLocalDate)
                } == true
            }
        ) return@withLock labels.upsert(daily)

        val writes = mutableListOf(daily)
        if (localDate < open.startLocalDate && dailyRecord(owner, open.startLocalDate) == null) {
            // Older installs may have kept the former first day's flow only on the period label.
            writes += dailyLabel(owner, open.startLocalDate, true, open.flow, now)
        }
        writes += openLabel.copy(
            startUtcMs = daily.startUtcMs,
            localDate = localDate,
            valueJson = buildJsonObject {
                obj(openLabel.valueJson).forEach { (key, value) -> put(key, value) }
                put("flow", flow.name.lowercase())
                put("start_local_date", localDate)
                if (localDate < open.startLocalDate) put("start_basis", "daily_flow_backfill")
            }.toString(),
            updatedUtcMs = now,
            source = if (localDate == open.startLocalDate) openLabel.source else sourceFor(localDate, now),
            tzOffsetMin = daily.tzOffsetMin,
        )
        labels.upsertAll(writes).first()
    }

    private suspend fun dailyRecord(owner: Long, date: String): UserLabel? =
        labels.labels(LabelType.PERIOD_DAILY_CHECK, startOfDay(date), startOfDay(LocalDate.parse(date).plusDays(1).toString()))
            .first().firstOrNull { it.localDate == date && it.enrollmentId == owner }

    private suspend fun dailyLabel(owner: Long, date: String, isPeriod: Boolean, flow: PeriodFlow?, now: Long): UserLabel {
        val start = startOfDay(date)
        val json = buildJsonObject {
            put("is_period", isPeriod)
            if (isPeriod && flow != null) put("flow", flow.name.lowercase())
        }.toString()
        return (dailyRecord(owner, date) ?: UserLabel(
            type = LabelType.PERIOD_DAILY_CHECK, startUtcMs = start, localDate = date, valueJson = json,
            enrollmentId = owner, createdUtcMs = now, updatedUtcMs = now,
            source = sourceFor(date, now), tzOffsetMin = time.offsetMinutesAt(start),
        )).copy(valueJson = json, updatedUtcMs = now)
    }

    override suspend fun recordLhTest(
        read: LhRead,
        testUtcMs: Long,
        photo: SanitizedPhoto?,
        qualityFlag: String?,
        note: String?,
        expectedEnrollmentId: Long?,
    ): LhTestRecord {
        val owner = expectedEnrollmentId ?: labels.currentEnrollmentId()
        require(owner > 0 && owner == labels.currentEnrollmentId()) { "Enrollment changed" }
        val now = time.nowUtcMs()
        val tz = time.offsetMinutesAt(testUtcMs)
        val localDate = LocalDate.ofInstant(Instant.ofEpochMilli(testUtcMs), time.zone()).toString()
        val base = UserLabel(
                enrollmentId = owner,
                type = LabelType.LH_TEST, startUtcMs = testUtcMs, localDate = localDate,
                valueJson = lhJson(read, testUtcMs, null, true, qualityFlag, note),
                createdUtcMs = now, updatedUtcMs = now,
                source = if (now - testUtcMs > BACKFILL_AFTER_MS) LabelSource.BACKFILL else LabelSource.USER, tzOffsetMin = tz,
        )
        val labelId = labels.upsert(base)
        var attachmentId: Long? = null
        if (photo != null) {
            attachmentId = runCatching {
                attachments.save(
                    NewAttachment(
                        enrollmentId = owner,
                        ownerType = AttachmentOwnerType.LABEL, ownerId = labelId, kind = AttachmentKind.LH_PHOTO,
                        jpeg = photo.jpeg, width = photo.width, height = photo.height, capturedUtcMs = testUtcMs, qualityFlag = qualityFlag,
                    ),
                ).id
            }.getOrNull()
        }
        val noPhoto = attachmentId == null
        val json = lhJson(read, testUtcMs, attachmentId, noPhoto, qualityFlag, note)
        labels.upsert(base.copy(id = labelId, valueJson = json, updatedUtcMs = time.nowUtcMs()))
        return LhTestRecord(labelId, testUtcMs, localDate, read, attachmentId, noPhoto, qualityFlag, note)
    }

    override suspend fun deleteLhTest(labelId: Long) {
        val owner = labels.currentEnrollmentId()
        val label = labels.labels(LabelType.LH_TEST, 0L, Long.MAX_VALUE).first().firstOrNull { it.id == labelId && it.enrollmentId == owner } ?: return
        toLh(label)?.attachmentId?.let { attachments.softDelete(it) }
        labels.softDelete(labelId)
    }

    override suspend fun markNotTested(localDate: String, reason: String?): Long {
        val owner = labels.currentEnrollmentId()
        val now = time.nowUtcMs()
        val start = startOfDay(localDate)
        val existing = labels.labels(LabelType.NOT_TESTED, start, start + DAY_MS).first().firstOrNull { it.localDate == localDate && it.enrollmentId == owner }
        val json = buildJsonObject { reason?.takeIf { it.isNotBlank() }?.let { put("reason", it) } }.toString()
        return labels.upsert(
            (existing ?: UserLabel(
                type = LabelType.NOT_TESTED, startUtcMs = start, localDate = localDate, valueJson = json,
                enrollmentId = owner,
                createdUtcMs = now, updatedUtcMs = now, source = sourceFor(localDate, now), tzOffsetMin = time.offsetMinutesAt(start),
            )).copy(valueJson = json, updatedUtcMs = now),
        )
    }

    override suspend fun markNotWorn(fromUtcMs: Long, toUtcMs: Long, reason: String, ring: String): Long {
        val owner = labels.currentEnrollmentId()
        require(toUtcMs > fromUtcMs) { "结束时间必须晚于开始时间" }
        val now = time.nowUtcMs()
        val localDate = LocalDate.ofInstant(Instant.ofEpochMilli(fromUtcMs), time.zone()).toString()
        return labels.upsert(
            UserLabel(
                type = LabelType.NOT_WORN, startUtcMs = fromUtcMs, endUtcMs = toUtcMs, localDate = localDate,
                enrollmentId = owner,
                valueJson = buildJsonObject { put("reason", reason); put("ring", ring) }.toString(),
                createdUtcMs = now, updatedUtcMs = now,
                source = if (now - toUtcMs > BACKFILL_AFTER_MS) LabelSource.BACKFILL else LabelSource.USER,
                tzOffsetMin = time.offsetMinutesAt(fromUtcMs),
            ),
        )
    }

    // ───────────────────────── 映射 ─────────────────────────

    private fun startOfDay(localDate: String): Long =
        LocalDate.parse(localDate).atStartOfDay(time.zone()).toInstant().toEpochMilli()

    /** 记录的日期早于今天算事后补录。 */
    private fun sourceFor(localDate: String, nowUtcMs: Long): LabelSource {
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(nowUtcMs), time.zone()).toString()
        return if (localDate < today) LabelSource.BACKFILL else LabelSource.USER
    }

    private fun obj(json: String): JsonObject = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrDefault(JsonObject(emptyMap()))

    private fun toPeriod(l: UserLabel): PeriodRecord? {
        val o = obj(l.valueJson)
        val start = l.localDate ?: return null
        return PeriodRecord(
            labelId = l.id,
            startLocalDate = start,
            endLocalDate = o["end_local_date"]?.jsonPrimitive?.contentOrNull,
            flow = parseFlow(o["flow"]?.jsonPrimitive?.contentOrNull) ?: PeriodFlow.MEDIUM,
        )
    }

    private fun toDaily(l: UserLabel): DailyFlowRecord? {
        val o = obj(l.valueJson)
        return DailyFlowRecord(
            l.id, l.localDate ?: return null,
            o["is_period"]?.jsonPrimitive?.booleanOrNull ?: false,
            parseFlow(o["flow"]?.jsonPrimitive?.contentOrNull),
        )
    }

    private fun toLh(l: UserLabel): LhTestRecord? {
        val o = obj(l.valueJson)
        val read = runCatching { LhRead.valueOf(o["self_read"]?.jsonPrimitive?.contentOrNull ?: return null) }.getOrNull() ?: return null
        return LhTestRecord(
            labelId = l.id, testUtcMs = l.startUtcMs, localDate = l.localDate ?: return null, read = read,
            attachmentId = o["attachment_id"]?.jsonPrimitive?.longOrNull,
            noPhoto = o["no_photo"]?.jsonPrimitive?.booleanOrNull ?: true,
            qualityFlag = o["quality_flag"]?.jsonPrimitive?.contentOrNull,
            note = o["note"]?.jsonPrimitive?.contentOrNull,
        )
    }

    private fun toNotTested(l: UserLabel): NotTestedRecord? =
        NotTestedRecord(l.id, l.localDate ?: return null, obj(l.valueJson)["reason"]?.jsonPrimitive?.contentOrNull)

    private fun parseFlow(s: String?): PeriodFlow? = s?.let { v -> PeriodFlow.entries.firstOrNull { it.name.equals(v, true) } }

    private fun lhJson(read: LhRead, testUtcMs: Long, attachmentId: Long?, noPhoto: Boolean, quality: String?, note: String?): String =
        buildJsonObject {
            put("self_read", read.name)
            put("test_utc_ms", testUtcMs)
            attachmentId?.let { put("attachment_id", it) }
            put("no_photo", noPhoto)
            quality?.let { put("quality_flag", it) }
            note?.takeIf { it.isNotBlank() }?.let { put("note", it) }
        }.toString()

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val BACKFILL_AFTER_MS = 6L * 60 * 60 * 1000
    }
}
