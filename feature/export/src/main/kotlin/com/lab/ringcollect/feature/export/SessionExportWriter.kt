package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.db.entity.UserLabelEntity
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.XalgoSampleIdentity
import com.lab.ringcollect.core.model.WaveformKind
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.Attachment
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.RingMarkKind
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.feature.export.csv.CsvWriter
import com.lab.ringcollect.feature.export.manifest.SessionStreamDoc
import com.lab.ringcollect.feature.export.manifest.SessionSummaryDoc
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 写入 ZIP 的两个原语（由 [ExportZipBuilder] 提供，写入同时登记到 manifest.files）。 */
internal class ZipSink(
    val putCsv: (String, (CsvWriter) -> Unit) -> Int,
    val addBytes: (String, ByteArray, Int?) -> Unit,
)

internal class SessionExportResult(
    val sessions: List<SessionSummaryDoc>,
    /** 真正把图片写进了包的附件 id。导出成功后据此标记 `exportedUtcMs`（Q13 保留期的起点）。 */
    val exportedAttachmentIds: List<Long>,
    val clockSync: List<com.lab.ringcollect.feature.export.manifest.ClockSyncDoc>,
)

/**
 * 会话分目录与标签表（PRD §8、§4.7、§5.8、§6.8）。
 *
 * - `sessions/index.csv`、`sessions/night_index.csv`、`sessions/<yyyyMMdd>_<kind>_<seq>/…`
 * - `labels/{period,period_daily,lh_test,not_tested,not_worn,sleep_diary,disturbance,exercise_rpe}.csv`、`labels/attachments.csv`、`labels/attachments/<id>.jpg`
 * - 没有数据时目录与表头仍保留。
 */
internal class SessionExportWriter(private val input: ExportBuildInput) {
    private val sessionsWithRawAccelerometer = mutableSetOf<Long>()
    private val rawAccelerometerVersions = mutableMapOf<Long,Set<Int>>()
    private val rawAccelerometer = RawAccelerometerExport(input, input.devices.filter { it.ringType == RingType.XALGO }.map { it.id }.toSet())
    private val zone = input.zoneId
    private val bundle = input.sessionBundle
    private val json = Json { prettyPrint = true; encodeDefaults = true }
    private val devices: Map<Long, DeviceEntity> = input.devices.associateBy { it.id }
    private val ownRingIds = input.devices.filter { it.ringType == RingType.XALGO }.map { it.id }.toSet()
    private val companionIds = input.devices.filter { it.ringType == RingType.OURA }.map { it.id }.toSet()
    private val catalogByKey = bundle.catalog.associateBy { it.catalogVersion to it.activityTypeId }
    private val liveLabels = input.labels
    private val labelsBySession = liveLabels.filter { it.sessionId != null }.groupBy { it.sessionId!! }
    private val uuidBySessionId = bundle.sessions.associate { it.id to it.sessionUuid }

    private fun utc(ms: Long) = Instant.ofEpochMilli(ms).toString()
    private fun local(ms: Long, tzMin: Int?): String {
        val offset = if (tzMin != null) ZoneOffset.ofTotalSeconds(tzMin * 60) else zone.rules.getOffset(Instant.ofEpochMilli(ms))
        return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(offset).format(Instant.ofEpochMilli(ms))
    }
    private fun localHm(ms: Long, tzMin: Int?): String {
        val offset = if (tzMin != null) ZoneOffset.ofTotalSeconds(tzMin * 60) else zone.rules.getOffset(Instant.ofEpochMilli(ms))
        return java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(offset).format(Instant.ofEpochMilli(ms))
    }

    fun write(sink: ZipSink): SessionExportResult {
        val dirs = assignDirs(bundle.sessions)
        val exportedAttachments = mutableListOf<Long>()
        val summaries = mutableListOf<SessionSummaryDoc>()
        val clockDocs = mutableListOf<com.lab.ringcollect.feature.export.manifest.ClockSyncDoc>()

        for (s in bundle.sessions.sortedBy { it.startUtcMs }) {
            val dir = "sessions/${dirs.getValue(s.id)}"
            val r = writeSession(sink, s, dir, exportedAttachments)
            summaries += r.first
            clockDocs += r.second
        }

        writeIndex(sink, dirs)
        writeNightIndex(sink)
        writeLabelTables(sink)
        writeAttachments(sink, exportedAttachments)
        return SessionExportResult(summaries, exportedAttachments.distinct(), clockDocs)
    }

    // ───────────────────────── 目录命名 ─────────────────────────

    /** `<开始日本地日期 yyyyMMdd>_<SLEEP|EXERCISE|OTHER>_<当天序号 3 位>`，序号按开始时间排。 */
    private fun assignDirs(sessions: List<CollectionSession>): Map<Long, String> {
        val perDay = HashMap<String, Int>()
        val out = LinkedHashMap<Long, String>()
        for (s in sessions.sortedBy { it.startUtcMs }) {
            val day = SessionDate.localDate(s.startUtcMs, s.startTzOffsetMin).replace("-", "")
            val seq = (perDay[day] ?: 0) + 1
            perDay[day] = seq
            out[s.id] = "${day}_${s.kind.name}_${seq.toString().padStart(3, '0')}"
        }
        return out
    }

    // ───────────────────────── 会话行（index.csv 与 session.json 共用） ─────────────────────────

    private fun windowEnd(s: CollectionSession): Long =
        s.endUtcMs ?: minOf(input.rangeEndUtcMs.coerceAtLeast(s.startUtcMs), s.startUtcMs + s.maxDurationMin * 60_000L)

    private fun padMs(s: CollectionSession): Long = if (s.kind == SessionKind.SLEEP) 30 * 60_000L else 120_000L

    private fun ownRingSamples(s: CollectionSession): List<SampleEntity> =
        input.samples.filter { it.deviceId in ownRingIds && it.tsUtcMs in (s.startUtcMs - padMs(s))..(windowEnd(s) + padMs(s)) }

    private fun sessionRow(s: CollectionSession, dir: String): LinkedHashMap<String, Any?> {
        val type = s.catalogVersion?.let { version -> s.activityTypeId?.let { id -> catalogByKey[version to id] } }
        val ownEnd = ownRingSamples(s).maxOfOrNull { it.tsUtcMs }
        val startMark = s.ringMarkStartRingTsS
        val endMark = s.ringMarkEndRingTsS
        val row = LinkedHashMap<String, Any?>()
        row["session_id"] = s.sessionUuid
        row["ring_session_id"] = s.ringSessionId
        row["kind"] = s.kind.name
        row["session_dir"] = dir
        row["night_local_date"] = s.nightLocalDate
        row["start_utc"] = utc(s.startUtcMs)
        row["start_local"] = local(s.startUtcMs, s.startTzOffsetMin)
        row["start_tz_offset_min"] = s.startTzOffsetMin
        row["end_utc"] = s.endUtcMs?.let(::utc)
        row["end_local"] = s.endUtcMs?.let { local(it, s.endTzOffsetMin) }
        row["end_tz_offset_min"] = s.endTzOffsetMin
        row["tib_min_by_taps"] = s.endUtcMs?.let { (it - s.startUtcMs) / 60_000L }
        row["source_start"] = s.sourceStart.name
        row["source_end"] = s.sourceEnd?.name
        row["status"] = s.status.name
        row["end_reason"] = s.endReason?.name
        row["ring_mark_start_state"] = s.ringMarkStartState.name
        row["ring_mark_end_state"] = s.ringMarkEndState.name
        row["ring_mark_start_ring_utc"] = startMark?.let { utc(it * 1000) }
        row["ring_mark_end_ring_utc"] = endMark?.let { utc(it * 1000) }
        row["mark_offset_start_s"] = startMark?.let { it - s.startUtcMs / 1000 }
        row["mark_offset_end_s"] = if (endMark != null && s.endUtcMs != null) endMark - s.endUtcMs!! / 1000 else null
        row["battery_start_pct"] = s.batteryStartPct
        row["battery_end_pct"] = s.batteryEndPct
        row["own_ring_data_end_utc"] = ownEnd?.let(::utc)
        row["flags"] = s.flags.sorted()
        row["activity_type_id"] = s.activityTypeId
        row["catalog_version"] = s.catalogVersion
        row["compendium_code"] = type?.compendiumCode
        row["met_nominal"] = type?.metNominal
        row["name_zh"] = type?.nameZh
        row["name_en"] = type?.nameEn
        row["custom_name"] = type?.takeIf { it.activityTypeId >= ActivityCatalogV2.CUSTOM_ID_MIN }?.nameZh
        row["rpe_scale"] = s.rpeScale
        row["rpe"] = s.rpe
        row["ring_profile"] = s.ringProfile.name
        row["raw_acc_source"] = if (s.id in sessionsWithRawAccelerometer) "REALTIME_RAW_25HZ" else "NONE"
        row["raw_acc_packet_version"] = rawAccelerometerVersions[s.id]?.singleOrNull()
        row["raw_acc_packet_versions"] = rawAccelerometerVersions[s.id]?.sorted() ?: emptyList<Int>()
        row["raw_acc_sample_hz"] = if (s.id in sessionsWithRawAccelerometer) 25 else null
        row["raw_acc_axis_unit"] = if (s.id in sessionsWithRawAccelerometer) "signed_int16_counts" else null
        row["ring_worn_confirmed"] = ownRingSamples(s).any { it.metric == Metric.HR && it.tsUtcMs in s.startUtcMs..windowEnd(s) }
        row["note"] = s.note
        row["deleted"] = s.deleted
        row["updated_utc"] = utc(s.updatedUtcMs)
        return row
    }

    private fun csvCell(v: Any?): String? = when (v) {
        null -> null
        is Collection<*> -> v.joinToString("|")
        else -> v.toString()
    }

    private fun toJson(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Collection<*> -> JsonArray(v.map { toJson(it) })
        else -> JsonPrimitive(v.toString())
    }

    private fun writeIndex(sink: ZipSink, dirs: Map<Long, String>) {
        val sorted = bundle.sessions.sortedBy { it.startUtcMs }
        val cols = sessionRow(
            sorted.firstOrNull() ?: emptyDummy(),
            "",
        ).keys.toList()
        sink.putCsv("sessions/index.csv") { csv ->
            csv.writeHeader(*cols.toTypedArray())
            for (s in sorted) {
                val row = sessionRow(s, "sessions/${dirs.getValue(s.id)}")
                csv.writeRow(cols.map { csvCell(row[it]) })
            }
        }
    }

    private fun emptyDummy() = CollectionSession(
        sessionUuid = "", ringSessionId = 0, kind = SessionKind.SLEEP, startUtcMs = 0, startTzOffsetMin = 0,
        maxDurationMin = 0, createdUtcMs = 0, updatedUtcMs = 0,
    )

    // ───────────────────────── 单个会话目录 ─────────────────────────

    private class StreamStat(val file: String, val rows: Int, val inSession: Int, val coveragePct: Double?)

    private fun writeSession(
        sink: ZipSink,
        s: CollectionSession,
        dir: String,
        exportedAttachments: MutableList<Long>,
    ): Pair<SessionSummaryDoc, List<com.lab.ringcollect.feature.export.manifest.ClockSyncDoc>> {
        val pad = padMs(s)
        val winStart = s.startUtcMs - pad
        val winEnd = windowEnd(s) + pad
        val inEnd = windowEnd(s)
        val stats = mutableListOf<StreamStat>()

        fun samplesCsv(path: String, ids: Set<Long>, metrics: Set<Metric>, valueName: String, value2Name: String? = null, include: (SampleEntity) -> Boolean = { true }) {
            val rows = input.samples.filter { it.deviceId in ids && it.metric in metrics && it.tsUtcMs in winStart..winEnd && include(it) }
                .sortedBy { it.tsUtcMs }
            val n = sink.putCsv(path) { csv ->
                csv.writeHeader("metric", "ts_utc", "ts_local", valueName, value2Name ?: "value2", "quality", "in_session")
                for (x in rows) {
                    csv.writeRow(
                        listOf(
                            x.metric.name, csv.tsUtc(x.tsUtcMs), csv.tsLocal(x.tsUtcMs), x.value?.toString(), x.value2?.toString(),
                            x.quality?.toString(), (x.tsUtcMs in s.startUtcMs..inEnd).toString(),
                        ),
                    )
                }
            }
            val inside = rows.filter { it.tsUtcMs in s.startUtcMs..inEnd }
            stats += StreamStat(path.removePrefix("$dir/"), n, inside.size, coverage(inside.map { it.tsUtcMs }, s.startUtcMs, s.endUtcMs))
        }

        val own = "$dir/own_ring"
        samplesCsv("$own/hr.csv", ownRingIds, setOf(Metric.HR), "hr_bpm")
        samplesCsv("$own/spo2.csv", ownRingIds, setOf(Metric.SPO2_PCT), "spo2_pct")
        // Historical 0x50 and realtime FEATURE 0x10 both persist as HR with this stable seq.
        // Do not infer 1 Hz from timestamp spacing or duplicate ordinary HR into this stream.
        samplesCsv("$own/hr_1hz.csv", ownRingIds, setOf(Metric.HR), "hr_bpm") {
            it.seq == XalgoSampleIdentity.HR_1HZ_SEQ
        }
        samplesCsv("$own/ibi.csv", ownRingIds, setOf(Metric.IBI), "ibi_ms", "amplitude")
        samplesCsv("$own/skin_temp.csv", ownRingIds, setOf(Metric.SKIN_TEMP), "temp_c")
        samplesCsv("$own/core_temp.csv", ownRingIds, setOf(Metric.CORE_TEMP), "estimated_core_temp_c")
        samplesCsv("$own/motion_features.csv", ownRingIds, setOf(Metric.MOTION, Metric.ACM_MAD, Metric.ANGLEZ), "value")
        samplesCsv("$own/steps.csv", ownRingIds, setOf(Metric.STEPS), "steps") { !isCurrentStepSnapshot(it.extraJson) }
        val snapshotRows = input.samples.filter { it.deviceId in ownRingIds && it.metric == Metric.STEPS &&
            it.tsUtcMs in winStart..winEnd && isCurrentStepSnapshot(it.extraJson) }.sortedBy { it.tsUtcMs }
        val nSnapshot = sink.putCsv("$own/step_counter_snapshots.csv") { csv ->
            csv.writeHeader("ts_utc", "ts_local", "cumulative_steps", "cumulative", "source", "extra_json", "in_session")
            for (x in snapshotRows) csv.writeRow(listOf(csv.tsUtc(x.tsUtcMs), csv.tsLocal(x.tsUtcMs), x.value?.toString(),
                "true", "current_steps_snapshot", x.extraJson, (x.tsUtcMs in s.startUtcMs..inEnd).toString()))
        }
        stats += StreamStat("own_ring/step_counter_snapshots.csv", nSnapshot, snapshotRows.count { it.tsUtcMs in s.startUtcMs..inEnd }, null)
        samplesCsv("$own/wear_events.csv", ownRingIds, setOf(Metric.WEAR), "wear")

        val marks = bundle.ringMarks.filter { it.ringSessionId == s.ringSessionId }.sortedBy { it.recordSeq }
        val nMarks = sink.putCsv("$own/ring_session_marks.csv") { csv ->
            csv.writeHeader("record_seq", "mark_kind", "ring_ts_utc", "user_ts_utc", "session_kind", "ring_session_id", "activity_type_id", "end_reason", "flags")
            for (m in marks) {
                csv.writeRow(
                    listOf(
                        m.recordSeq.toString(), m.markKind.name, utc(m.ringTsS * 1000), m.userTsS?.let { utc(it * 1000) },
                        m.sessionKind.name, m.ringSessionId.toString(), m.activityTypeId?.toString(), m.endReason?.toString(), m.flags.toString(),
                    ),
                )
            }
        }
        stats += StreamStat("own_ring/ring_session_marks.csv", nMarks, nMarks, null)

        // Realtime RAW bodies are already persisted byte-exact in framed waveform files.
        // Decode source-defined 495/695-byte realtime layouts; no fabricated offline ACC capability.
        var accelerometerInSession = 0
        val packetVersions=mutableSetOf<Int>()
        val nAcc = sink.putCsv("$own/acc_raw.csv") { csv ->
            csv.writeHeader("ts_utc", "ts_local", "x", "y", "z", "in_session")
            for (point in rawAccelerometer.points(winStart, winEnd)) {
                if (point.tsUtcMs in s.startUtcMs..inEnd) { accelerometerInSession++;packetVersions+=point.version }
                csv.writeRow(listOf(csv.tsUtc(point.tsUtcMs), csv.tsLocal(point.tsUtcMs),
                    point.x.toString(), point.y.toString(), point.z.toString(),
                    (point.tsUtcMs in s.startUtcMs..inEnd).toString()))
            }
        }
        if (accelerometerInSession > 0) sessionsWithRawAccelerometer += s.id
        rawAccelerometerVersions[s.id]=packetVersions.toSet()
        stats += StreamStat("own_ring/acc_raw.csv", nAcc, accelerometerInSession, null)

        val refs = input.waveformFiles.filter { it.deviceId in ownRingIds && it.endUtcMs >= winStart && it.startUtcMs <= winEnd }
        val nRefs = sink.putCsv("$own/waveform_refs.csv") { csv ->
            csv.writeHeader("kind", "file", "bytes", "record_count", "start_utc", "end_utc", "byte_offset_start", "byte_offset_end")
            for (w in refs) {
                csv.writeRow(
                    listOf(
                        w.kind.name, waveformArcPath(w.kind, w.path), w.bytes.toString(), w.recordCount.toString(),
                        csv.tsUtc(w.startUtcMs), csv.tsUtc(w.endUtcMs), "0", w.bytes.toString(),
                    ),
                )
            }
        }
        stats += StreamStat("own_ring/waveform_refs.csv", nRefs, nRefs, null)

        val oura = "$dir/oura"
        samplesCsv("$oura/hr_ibi.csv", companionIds, setOf(Metric.HR, Metric.IBI), "value", "amplitude")
        samplesCsv("$oura/temperature.csv", companionIds, setOf(Metric.SKIN_TEMP), "temp_c")
        samplesCsv("$oura/motion.csv", companionIds, setOf(Metric.MOTION, Metric.ACM_MAD), "value")
        samplesCsv("$oura/sleep_stage.csv", companionIds, setOf(Metric.SLEEP_STAGE), "stage")
        samplesCsv("$oura/steps.csv", companionIds, setOf(Metric.STEPS), "steps")

        // 手机时间 ↔ 戒指时间
        val clock = mutableListOf<com.lab.ringcollect.feature.export.manifest.ClockSyncDoc>()
        val nClock = sink.putCsv("$dir/clock_sync.csv") { csv ->
            csv.writeHeader("event", "phone_utc", "phone_local", "ring_utc", "offset_s", "source")
            fun row(event: String, phoneMs: Long, ringS: Long, source: String) {
                csv.writeRow(listOf(event, utc(phoneMs), local(phoneMs, s.startTzOffsetMin), utc(ringS * 1000), (ringS - phoneMs / 1000).toString(), source))
                clock += com.lab.ringcollect.feature.export.manifest.ClockSyncDoc(s.sessionUuid, event, utc(phoneMs), utc(ringS * 1000), ringS - phoneMs / 1000)
            }
            val startMark = marks.firstOrNull { it.markKind == RingMarkKind.START || it.markKind == RingMarkKind.BACKFILL_START }
            val endMark = marks.firstOrNull { it.markKind == RingMarkKind.END || it.markKind == RingMarkKind.BACKFILL_END }
            when {
                startMark?.userTsS != null -> row("SESSION_START", startMark.userTsS!! * 1000, startMark.ringTsS, "ring_mark")
                s.ringMarkStartRingTsS != null -> row("SESSION_START", s.startUtcMs, s.ringMarkStartRingTsS!!, "session")
            }
            when {
                endMark?.userTsS != null -> row("SESSION_END", endMark.userTsS!! * 1000, endMark.ringTsS, "ring_mark")
                s.ringMarkEndRingTsS != null && s.endUtcMs != null -> row("SESSION_END", s.endUtcMs!!, s.ringMarkEndRingTsS!!, "session")
            }
        }
        stats += StreamStat("clock_sync.csv", nClock, nClock, null)

        // 本会话标签
        val sessionLabels = labelsBySession[s.id].orEmpty()
        val nLabels = sink.putCsv("$dir/labels.csv") { csv ->
            csv.writeHeader(
                "id", "type", "start_utc", "start_local", "end_utc", "end_local", "local_date", "tz_offset_min",
                "value_json", "source", "deleted", "updated_utc",
            )
            for (l in sessionLabels.sortedBy { it.id }) {
                csv.writeRow(
                    listOf(
                        l.id.toString(), l.type.name, csv.tsUtc(l.startUtcMs), local(l.startUtcMs, l.tzOffsetMin),
                        l.endUtcMs?.let(csv::tsUtc), l.endUtcMs?.let { local(it, l.tzOffsetMin) }, l.localDate, l.tzOffsetMin?.toString(),
                        l.valueJson, l.source.name, l.deleted.toString(), csv.tsUtc(l.updatedUtcMs),
                    ),
                )
            }
        }
        stats += StreamStat("labels.csv", nLabels, nLabels, null)

        // 挂在会话上的附件
        val attachments = bundle.attachments.filter { it.ownerType == AttachmentOwnerType.SESSION && it.ownerId == s.id }
        for (a in attachments) writeAttachmentFile(sink, "$dir/attachments/${a.id}.jpg", a, exportedAttachments)

        val row = sessionRow(s, dir)
        val sessionJson = JsonObject(
            mapOf(
                "layout_version" to JsonPrimitive(LAYOUT_VERSION),
                "session" to JsonObject(row.mapValues { toJson(it.value) }),
                "labels" to JsonArray(
                    sessionLabels.sortedBy { it.id }.map { l ->
                        JsonObject(
                            mapOf(
                                "id" to JsonPrimitive(l.id), "type" to JsonPrimitive(l.type.name),
                                "local_date" to (l.localDate?.let(::JsonPrimitive) ?: JsonNull),
                                "source" to JsonPrimitive(l.source.name), "deleted" to JsonPrimitive(l.deleted),
                                "value" to (runCatching { Json.parseToJsonElement(l.valueJson) }.getOrNull() ?: JsonPrimitive(l.valueJson)),
                            ),
                        )
                    },
                ),
                "attachments" to JsonArray(attachments.map { JsonPrimitive(it.id) }),
            ),
        )
        sink.addBytes("$dir/session.json", json.encodeToString(JsonElement.serializer(), sessionJson).toByteArray(Charsets.UTF_8), null)

        val streamMap = stats.associate { it.file to SessionStreamDoc(it.rows, it.inSession, it.coveragePct) }
        val sliceManifest = JsonObject(
            mapOf(
                "layout_version" to JsonPrimitive(LAYOUT_VERSION),
                "session_id" to JsonPrimitive(s.sessionUuid),
                "pad_s" to JsonPrimitive(pad / 1000),
                "window_start_utc" to JsonPrimitive(utc(winStart)),
                "window_end_utc" to JsonPrimitive(utc(winEnd)),
                "session_start_utc" to JsonPrimitive(utc(s.startUtcMs)),
                "session_end_utc" to (s.endUtcMs?.let { JsonPrimitive(utc(it)) } ?: JsonNull),
                "unavailable_streams" to JsonObject(buildMap {
                    if (stats.first { it.file == "own_ring/hr_1hz.csv" }.rows == 0) {
                        put("own_ring/hr_1hz.csv", JsonPrimitive("NO_SAMPLES_IN_WINDOW"))
                    }
                    if (nAcc == 0) {
                        put("own_ring/acc_raw.csv", JsonPrimitive(if (rawAccelerometer.hadUnsupportedPacket)
                            "UNSUPPORTED_RAW_PACKET" else "NO_REALTIME_RAW_DATA_IN_WINDOW"))
                    }
                }),
                "streams" to JsonObject(
                    streamMap.mapValues { (_, d) ->
                        JsonObject(
                            mapOf(
                                "rows" to JsonPrimitive(d.rows), "rows_in_session" to JsonPrimitive(d.rowsInSession),
                                "coverage_pct" to (d.coveragePct?.let(::JsonPrimitive) ?: JsonNull),
                            ),
                        )
                    },
                ),
                "references" to JsonArray(
                    listOf(JsonPrimitive("samples_all.csv")) + refs.map { JsonPrimitive(waveformArcPath(it.kind, it.path)) },
                ),
            ),
        )
        sink.addBytes("$dir/slice_manifest.json", json.encodeToString(JsonElement.serializer(), sliceManifest).toByteArray(Charsets.UTF_8), null)

        val doc = SessionSummaryDoc(
            sessionId = s.sessionUuid, ringSessionId = s.ringSessionId, kind = s.kind.name, dir = dir, status = s.status.name,
            startUtc = utc(s.startUtcMs), endUtc = s.endUtcMs?.let(::utc), nightLocalDate = s.nightLocalDate,
            activityTypeId = s.activityTypeId, padS = pad / 1000, streams = streamMap,
        )
        return doc to clock
    }

    private fun waveformArcPath(kind: WaveformKind, path: String): String {
        val prefix = when (kind) {
            WaveformKind.OURA_CVA_PPG -> "oura/waveform/cva_ppg"
            WaveformKind.XALGO_PPG_RAW -> "xalgo/waveform/ppg_raw"
            WaveformKind.XALGO_SLEEP_RAW -> "xalgo/waveform/sleep_raw"
            WaveformKind.XALGO_SLEEP_FEATURE -> "xalgo/waveform/sleep_feature"
        }
        return "$prefix/${path.substringAfterLast('/')}"
    }

    /** 1 分钟桶覆盖率：会话时段内有至少一个样本的分钟数 / 总分钟数（百分比，一位小数）；结束时间未知返回 null。 */
    private fun coverage(tsMs: List<Long>, startMs: Long, endMs: Long?): Double? {
        if (endMs == null || endMs <= startMs) return null
        val total = ((endMs - startMs) / 60_000L).coerceAtLeast(1)
        val covered = tsMs.filter { it in startMs..endMs }.map { (it - startMs) / 60_000L }.toSet().size.coerceAtMost(total.toInt())
        return Math.round(covered * 1000.0 / total) / 10.0
    }

    // ───────────────────────── night_index ─────────────────────────

    private fun writeNightIndex(sink: ZipSink) {
        sink.putCsv("sessions/night_index.csv") { csv ->
            csv.writeHeader("night_local_date", "session_id", "session_status", "own_ring_coverage_pct", "companion_coverage_pct", "has_diary", "no_session_fallback")
            val sleeps = bundle.sessions.filter { it.kind == SessionKind.SLEEP }.sortedBy { it.startUtcMs }
            val diaryDates = liveLabels.filter { it.type == LabelType.SLEEP_DIARY && !it.deleted }.mapNotNull { it.localDate }.toSet()
            val withSessionDates = HashSet<String>()
            for (s in sleeps) {
                val date = s.nightLocalDate ?: SessionDate.localDate(s.startUtcMs, s.startTzOffsetMin)
                withSessionDates += date
                val end = windowEnd(s)
                val own = input.samples.filter { it.deviceId in ownRingIds && it.tsUtcMs in s.startUtcMs..end }.map { it.tsUtcMs }
                val comp = input.samples.filter { it.deviceId in companionIds && it.tsUtcMs in s.startUtcMs..end }.map { it.tsUtcMs }
                val hasDiary = labelsBySession[s.id].orEmpty().any { it.type == LabelType.SLEEP_DIARY && !it.deleted }
                csv.writeRow(
                    listOf(
                        date, s.sessionUuid, s.status.name, coverage(own, s.startUtcMs, s.endUtcMs ?: end)?.toString(),
                        coverage(comp, s.startUtcMs, s.endUtcMs ?: end)?.toString(), hasDiary.toString(), "false",
                    ),
                )
            }
            // 范围内没有睡眠会话、但有数据的夜晚：按 22:00–次日 08:00 兜底窗口给出覆盖，便于分析端发现"漏记会话"
            var d = LocalDate.ofInstant(Instant.ofEpochMilli(input.rangeStartUtcMs), zone)
            val last = LocalDate.ofInstant(Instant.ofEpochMilli(input.rangeEndUtcMs), zone)
            var guard = 0
            while (!d.isAfter(last) && guard++ < 400) {
                val key = d.toString()
                if (key !in withSessionDates) {
                    val from = d.minusDays(1).atTime(22, 0).atZone(zone).toInstant().toEpochMilli()
                    val to = d.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
                    val own = input.samples.filter { it.deviceId in ownRingIds && it.tsUtcMs in from..to }.map { it.tsUtcMs }
                    val comp = input.samples.filter { it.deviceId in companionIds && it.tsUtcMs in from..to }.map { it.tsUtcMs }
                    if (own.isNotEmpty() || comp.isNotEmpty()) {
                        csv.writeRow(
                            listOf(
                                key, null, "NO_SESSION", coverage(own, from, to)?.toString(), coverage(comp, from, to)?.toString(),
                                (key in diaryDates).toString(), "true",
                            ),
                        )
                    }
                }
                d = d.plusDays(1)
            }
        }
    }

    // ───────────────────────── 标签表（PRD §4.7 / §5.8 / §6.8） ─────────────────────────

    private fun field(json: String, key: String): String? = runCatching {
        Json.parseToJsonElement(json).jsonObject[key]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
    }.getOrNull()

    private fun boolField(json: String, key: String): Boolean? = runCatching {
        Json.parseToJsonElement(json).jsonObject[key]?.jsonPrimitive?.booleanOrNull
    }.getOrNull()

    private fun items(json: String): List<String> = runCatching {
        Json.parseToJsonElement(json).jsonObject["items"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
    }.getOrDefault(emptyList())

    private fun writeLabelTables(sink: ZipSink) {
        fun byType(t: LabelType) = liveLabels.filter { it.type == t }.sortedBy { it.id }

        sink.putCsv("labels/period.csv") { csv ->
            csv.writeHeader("id", "period_start_local_date", "period_end_local_date", "tz_offset_min", "source", "deleted", "updated_utc", "flow")
            for (l in byType(LabelType.PERIOD)) {
                csv.writeRow(
                    listOf(
                        l.id.toString(), field(l.valueJson, "start_local_date") ?: l.localDate, field(l.valueJson, "end_local_date"),
                        l.tzOffsetMin?.toString(), l.source.name, l.deleted.toString(), csv.tsUtc(l.updatedUtcMs), field(l.valueJson, "flow"),
                    ),
                )
            }
        }
        sink.putCsv("labels/period_daily.csv") { csv ->
            csv.writeHeader("id", "local_date", "is_period", "flow", "source", "deleted")
            for (l in byType(LabelType.PERIOD_DAILY_CHECK)) {
                csv.writeRow(
                    listOf(l.id.toString(), l.localDate, boolField(l.valueJson, "is_period")?.toString(), field(l.valueJson, "flow"), l.source.name, l.deleted.toString()),
                )
            }
        }
        sink.putCsv("labels/lh_test.csv") { csv ->
            csv.writeHeader(
                "id", "test_utc", "test_local", "local_date", "tz_offset_min", "self_read", "attachment_id", "no_photo",
                "quality_flag", "note", "source", "deleted",
            )
            for (l in byType(LabelType.LH_TEST)) {
                csv.writeRow(
                    listOf(
                        l.id.toString(), csv.tsUtc(l.startUtcMs), local(l.startUtcMs, l.tzOffsetMin), l.localDate, l.tzOffsetMin?.toString(),
                        field(l.valueJson, "self_read"), field(l.valueJson, "attachment_id"), boolField(l.valueJson, "no_photo")?.toString(),
                        field(l.valueJson, "quality_flag"), field(l.valueJson, "note"), l.source.name, l.deleted.toString(),
                    ),
                )
            }
        }
        sink.putCsv("labels/not_tested.csv") { csv ->
            csv.writeHeader("id", "local_date", "reason", "source", "deleted")
            for (l in byType(LabelType.NOT_TESTED)) {
                csv.writeRow(listOf(l.id.toString(), l.localDate, field(l.valueJson, "reason"), l.source.name, l.deleted.toString()))
            }
        }
        sink.putCsv("labels/not_worn.csv") { csv ->
            csv.writeHeader(
                "id", "start_utc", "start_local", "end_utc", "end_local", "local_date", "tz_offset_min", "reason", "ring",
                "source", "deleted", "updated_utc",
            )
            for (l in byType(LabelType.NOT_WORN)) {
                csv.writeRow(
                    listOf(
                        l.id.toString(), csv.tsUtc(l.startUtcMs), local(l.startUtcMs, l.tzOffsetMin), l.endUtcMs?.let(csv::tsUtc),
                        l.endUtcMs?.let { local(it, l.tzOffsetMin) }, l.localDate, l.tzOffsetMin?.toString(),
                        field(l.valueJson, "reason"), field(l.valueJson, "ring"), l.source.name, l.deleted.toString(), csv.tsUtc(l.updatedUtcMs),
                    ),
                )
            }
        }
        sink.putCsv("labels/sleep_diary.csv") { csv ->
            csv.writeHeader(
                "id", "session_id", "night_local_date", "filled_utc", "bed_time_local", "try_sleep_time_local", "sol_min", "awakenings_n",
                "waso_min", "final_wake_time_local", "out_of_bed_time_local", "quality_1to5", "caffeine_pm", "alcohol", "note", "source", "deleted",
            )
            val sessionById = bundle.sessions.associateBy { it.id }
            for (l in byType(LabelType.SLEEP_DIARY)) {
                val sess = l.sessionId?.let(sessionById::get)
                val dist = l.sessionId?.let { sid -> labelsBySession[sid].orEmpty().firstOrNull { it.type == LabelType.DISTURBANCE && !it.deleted } }
                csv.writeRow(
                    listOf(
                        l.id.toString(), sess?.sessionUuid, sess?.nightLocalDate ?: l.localDate, csv.tsUtc(l.createdUtcMs),
                        sess?.let { localHm(it.startUtcMs, it.startTzOffsetMin) } ?: field(l.valueJson, "bed_time"),
                        null, null, field(l.valueJson, "awakenings"), null,
                        sess?.endUtcMs?.let { localHm(it, sess.endTzOffsetMin) } ?: field(l.valueJson, "wake_time"),
                        null, field(l.valueJson, "quality"), null,
                        dist?.let { ("alcohol" in items(it.valueJson)).toString() },
                        field(l.valueJson, "note"), l.source.name, l.deleted.toString(),
                    ),
                )
            }
        }
        sink.putCsv("labels/disturbance.csv") { csv ->
            csv.writeHeader("id", "session_id", "local_date", "items", "source", "deleted")
            for (l in byType(LabelType.DISTURBANCE)) {
                csv.writeRow(listOf(l.id.toString(), l.sessionId?.let(uuidBySessionId::get), l.localDate, items(l.valueJson).joinToString("|"), l.source.name, l.deleted.toString()))
            }
        }
        sink.putCsv("labels/exercise_rpe.csv") { csv ->
            csv.writeHeader("id", "session_id", "local_date", "scale", "rpe", "source", "deleted")
            for (l in byType(LabelType.EXERCISE_RPE)) {
                csv.writeRow(
                    listOf(l.id.toString(), l.sessionId?.let(uuidBySessionId::get), l.localDate, field(l.valueJson, "scale"), field(l.valueJson, "rpe"), l.source.name, l.deleted.toString()),
                )
            }
        }
        // 兼容旧版本的两类标签（症状、旧的运动标签），沿用通用列
        for ((type, path) in mapOf(LabelType.SYMPTOM to "labels/symptom.csv", LabelType.EXERCISE to "labels/exercise.csv")) {
            sink.putCsv(path) { csv ->
                csv.writeHeader("id", "start_utc", "start_local", "end_utc", "end_local", "local_date", "value_json", "deleted", "updated_utc")
                for (l in byType(type)) {
                    csv.writeRow(
                        listOf(
                            l.id.toString(), csv.tsUtc(l.startUtcMs), csv.tsLocal(l.startUtcMs), l.endUtcMs?.let(csv::tsUtc),
                            l.endUtcMs?.let(csv::tsLocal), l.localDate, l.valueJson, l.deleted.toString(), csv.tsUtc(l.updatedUtcMs),
                        ),
                    )
                }
            }
        }
    }

    // ───────────────────────── 附件 ─────────────────────────

    private fun writeAttachmentFile(sink: ZipSink, zipPath: String, a: Attachment, exported: MutableList<Long>): Boolean {
        if (a.deleted || a.purgedUtcMs != null) return false
        val bytes = bundle.attachmentBytes(a) ?: return false
        sink.addBytes(zipPath, bytes, null)
        exported += a.id
        return true
    }

    private fun writeAttachments(sink: ZipSink, exported: MutableList<Long>) {
        val labelOwned = bundle.attachments.filter { it.ownerType == AttachmentOwnerType.LABEL }
        val inZip = HashSet<Long>()
        for (a in labelOwned) {
            if (writeAttachmentFile(sink, "labels/attachments/${a.id}.jpg", a, exported)) inZip += a.id
        }
        val sessionDirs = assignDirs(bundle.sessions)
        val sessionUuid = bundle.sessions.associate { it.id to it.sessionUuid }
        sink.putCsv("labels/attachments.csv") { csv ->
            csv.writeHeader(
                "attachment_id", "owner_label_id", "sha256", "bytes", "width", "height", "exif_stripped", "captured_utc",
                "owner_type", "owner_session_id", "zip_path", "purged", "deleted",
            )
            for (a in bundle.attachments.sortedBy { it.id }) {
                val isLabel = a.ownerType == AttachmentOwnerType.LABEL
                val path = when {
                    isLabel && a.id in inZip -> "labels/attachments/${a.id}.jpg"
                    !isLabel && a.id in exported -> "sessions/${sessionDirs[a.ownerId]}/attachments/${a.id}.jpg"
                    else -> null
                }
                csv.writeRow(
                    listOf(
                        a.id.toString(), if (isLabel) a.ownerId.toString() else null, a.sha256, a.bytes.toString(), a.width.toString(),
                        a.height.toString(), a.exifStripped.toString(), csv.tsUtc(a.capturedUtcMs), a.ownerType.name,
                        if (!isLabel) sessionUuid[a.ownerId] else null, path, (path == null && !a.deleted).toString(), a.deleted.toString(),
                    ),
                )
            }
        }
    }

    companion object {
        const val LAYOUT_VERSION = 2
    }
}

internal object SessionDate {
    fun localDate(utcMs: Long, tzOffsetMin: Int): String =
        Instant.ofEpochMilli(utcMs).atOffset(ZoneOffset.ofTotalSeconds(tzOffsetMin * 60)).toLocalDate().toString()
}
