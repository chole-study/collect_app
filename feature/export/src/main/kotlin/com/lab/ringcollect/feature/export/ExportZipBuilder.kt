package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.CaptureFileEntity
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.ExportRecordEntity
import com.lab.ringcollect.core.db.entity.RawPacketEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.db.entity.SyncSessionEntity
import com.lab.ringcollect.core.db.entity.UserLabelEntity
import com.lab.ringcollect.core.db.entity.WaveformFileEntity
import com.lab.ringcollect.core.model.WaveformKind
import com.lab.ringcollect.feature.export.manifest.ActivityCatalogDoc
import com.lab.ringcollect.feature.export.manifest.ActivityTypeDoc
import com.lab.ringcollect.feature.export.manifest.AttachmentsSummaryDoc
import com.lab.ringcollect.feature.export.manifest.CoverageDoc
import com.lab.ringcollect.feature.export.manifest.DeviceDoc
import com.lab.ringcollect.feature.export.manifest.ExportAppDoc
import com.lab.ringcollect.feature.export.manifest.ExportManifestDoc
import com.lab.ringcollect.feature.export.manifest.ExportRangeDoc
import com.lab.ringcollect.feature.export.manifest.FileDoc
import com.lab.ringcollect.feature.export.manifest.OuraCaptureDoc
import com.lab.ringcollect.feature.export.manifest.PhoneDoc
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.feature.export.csv.CsvWriter
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import com.lab.ringcollect.core.model.repo.ReferenceBatch
import com.lab.ringcollect.core.model.repo.ReferenceUnavailableReason
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ExportBuildInput(
    val participant: Participant,
    val exportId: Long,
    val mode: ExportMode,
    val rangeStartUtcMs: Long,
    val rangeEndUtcMs: Long,
    val devices: List<DeviceEntity>,
    val samples: List<SampleEntity>,
    val labels: List<UserLabelEntity>,
    val sessions: List<SyncSessionEntity>,
    val xalgoPackets: List<RawPacketEntity>,
    val captureFiles: List<CaptureFileEntity>,
    val captureRoots: Map<String, File>,
    val waveformFiles: List<WaveformFileEntity> = emptyList(),
    val filesRoot: File,
    val appMeta: ExportAppMeta,
    val phoneMeta: PhoneMeta,
    val ouraCaptureMeta: OuraCaptureMeta,
    val zoneId: ZoneId,
    /** Legacy compatibility input; global logs have no ownership and are deliberately ignored. */
    val researcherLogDir: File? = null,
    /** D10 #2：这次导出属于哪次入组。 */
    val enrollmentId: Long = 0,
    /** D13：会话、戒指会话标记、附件与运动类型目录；缺省为空（表头与目录仍会写出）。 */
    val sessionBundle: SessionExportBundle = SessionExportBundle.EMPTY,
    val referenceBatch: ReferenceBatch? = null,
    val referenceUnavailableReason: ReferenceUnavailableReason? = null,
    val referenceOnly: Boolean = false,
    val ownOnly: Boolean = false,
    val omittedReferenceSampleTimes: List<Long>? = null,
)

data class ExportAppMeta(
    val versionName: String,
    val versionCode: Int,
    val parserOuraCapture: String = "0.1",
    val decoderXalgo: String = "xalgo-multi/apollo330p_r18_c5826745",
)

data class PhoneMeta(val model: String, val androidSdk: Int)

data class OuraCaptureMeta(
    val appVersion: String? = null,
    val build: String? = null,
    val status: Map<String, String> = emptyMap(),
)

/** 流式导出的结果：没有明文文件。
ecord.bytes/sha256 由调用方按加密后的 .rce 填写。 */
data class ExportBuildMeta(
    val record: ExportRecordEntity,
    val manifestJson: String,
    /** 图片真正进了包的附件 id；导出成功落盘后据此标记 `exportedUtcMs`（Q13 保留期起点）。 */
    val exportedAttachmentIds: List<Long> = emptyList(),
)

/** 仅测试用：明文 ZIP 文件版本。 */
data class BuiltExport(
    val zipFile: File,
    val record: ExportRecordEntity,
    val manifestJson: String,
)

class ExportZipBuilder(
    private val filesDir: File,
    private val json: Json = Json { prettyPrint = true; encodeDefaults = true },
) {

    /**
     * **仅供测试**：生成明文 ZIP 文件。生产代码一律用 [buildTo]（直接写进加密流），明文 ZIP 不落盘（D13 / D10）。
     */
    internal fun build(input: ExportBuildInput): BuiltExport {
        val temp = File(filesDir, "export_tmp_${input.exportId}.zip")
        val meta = try {
            FileOutputStream(temp).use { buildTo(input, it) }
        } catch (e: Throwable) {
            temp.delete()
            throw e
        }
        return BuiltExport(temp, meta.record.copy(bytes = temp.length(), sha256 = sha256File(temp)), meta.manifestJson)
    }

    /** 把导出内容作为 ZIP 写进 [out]（调用方传入加密流）。结束时关闭 [out]。 */
    fun buildTo(input: ExportBuildInput, out: java.io.OutputStream): ExportBuildMeta {
        val manifestFiles = mutableListOf<FileDoc>()
        var manifestJson = ""
        var sessionResult: SessionExportResult? = null
        ZipOutputStream(out).use { zip ->
            fun addBytes(path: String, bytes: ByteArray, rows: Int? = null) {
                val entry = ZipEntry(path)
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
                manifestFiles += FileDoc(path, rows, bytes.size.toLong(), sha256(bytes))
            }

            fun streamFile(zipPath: String, source: File, committedBytes: Long, rows: Int? = null) {
                require(committedBytes >= 0 && source.isFile && source.length() >= committedBytes) { "Committed waveform missing or truncated" }
                val entry = ZipEntry(zipPath)
                zip.putNextEntry(entry)
                val digest = MessageDigest.getInstance("SHA-256")
                FileInputStream(source).use { input ->
                    var remaining = committedBytes
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (remaining > 0) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        check(n > 0) { "Committed waveform truncated during export" }
                        zip.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        remaining -= n
                    }
                }
                zip.closeEntry()
                manifestFiles += FileDoc(zipPath, rows, committedBytes, digest.digest().joinToString("") { "%02x".format(it) })
            }

            fun putCsv(path: String, write: (CsvWriter) -> Unit): Int {
                val buf = java.io.ByteArrayOutputStream()
                val writer = CsvWriter(buf, input.zoneId)
                writer.use { csv -> write(csv) }
                val bytes = buf.toByteArray()
                val rows = (writer.recordCount - 1).coerceAtLeast(0)
                addBytes(path, bytes, rows)
                return rows
            }

            putCsv("samples_all.csv") { csv ->
                csv.writeHeader(
                    "ring_type", "device_serial", "metric", "ts_utc", "ts_local", "seq",
                    "value", "value2", "end_utc", "quality", "source", "extra_json",
                )
                val deviceMap = input.devices.associateBy { it.id }
                for (s in input.samples) {
                    val d = deviceMap[s.deviceId]
                    csv.writeRow(
                        listOf(
                            d?.ringType?.name,
                            d?.serial ?: d?.mac,
                            s.metric.name,
                            csv.tsUtc(s.tsUtcMs),
                            csv.tsLocal(s.tsUtcMs),
                            s.seq.toString(),
                            s.value?.toString(),
                            s.value2?.toString(),
                            s.endUtcMs?.let(csv::tsUtc),
                            s.quality?.toString(),
                            s.source.name,
                            s.extraJson,
                        ),
                    )
                }
            }

            sessionResult = SessionExportWriter(input).write(ZipSink(::putCsv, ::addBytes))
            putCsv("sync_sessions.csv") { csv ->
                csv.writeHeader(
                    "ring_type", "device_serial", "trigger", "started_utc", "ended_utc",
                    "stage_reached", "error", "complete", "raw_count", "sample_count",
                    "battery_pct", "firmware",
                )
                val deviceMap = input.devices.associateBy { it.id }
                for (s in input.sessions) {
                    val d = deviceMap[s.deviceId]
                    csv.writeRow(
                        listOf(
                            d?.ringType?.name,
                            d?.serial ?: d?.mac,
                            s.trigger.name,
                            csv.tsUtc(s.startedUtcMs),
                            s.endedUtcMs?.let(csv::tsUtc),
                            s.stageReached?.name,
                            s.error?.name,
                            s.complete.toString(),
                            s.rawCount.toString(),
                            s.sampleCount.toString(),
                            s.batteryPct?.toString(),
                            s.firmware,
                        ),
                    )
                }
            }

            putCsv("xalgo/raw_packets.csv") { csv ->
                csv.writeHeader("kind", "device_ts", "host_ts_utc", "ts_utc", "ts_local", "raw_hex", "decoded_json")
                for (p in input.xalgoPackets) {
                    csv.writeRow(
                        listOf(
                            p.kind,
                            p.deviceTs,
                            csv.tsUtc(p.hostUtcMs),
                            p.deviceTsUtcMs?.let(csv::tsUtc),
                            p.deviceTsUtcMs?.let(csv::tsLocal),
                            p.payload.joinToString("") { "%02x".format(it) },
                            p.decodedJson,
                        ),
                    )
                }
            }

            writeMetricCsvs(::putCsv, input)
            ApolloR18Export.write(input, ::putCsv)

            val xalgo = input.devices.firstOrNull { it.ringType == RingType.XALGO }
            if (xalgo != null) {
                val macClean = xalgo.mac.replace(":", "").uppercase()
                val code = xalgo.deviceCode ?: "01"
                val mergedPath = "xalgo/${macClean}_${code}_merged.csv"
                val mergedSamples = input.samples.filter { it.deviceId == xalgo.id }
                val mergedRows = XalgoMergedCsvBuilder.rowsFromSamples(mergedSamples)
                val buf = java.io.ByteArrayOutputStream()
                buf.writer(Charsets.UTF_8).use { writer ->
                    XalgoMergedCsvBuilder.writeCsv(mergedRows, input.zoneId, writer)
                }
                val bytes = buf.toByteArray()
                addBytes(mergedPath, bytes, mergedRows.size)
            }

            for (wf in input.waveformFiles) {
                val arcPrefix = when (wf.kind) {
                    WaveformKind.OURA_CVA_PPG -> "oura/waveform/cva_ppg"
                    WaveformKind.XALGO_PPG_RAW -> "xalgo/waveform/ppg_raw"
                    WaveformKind.XALGO_SLEEP_RAW -> "xalgo/waveform/sleep_raw"
                    WaveformKind.XALGO_SLEEP_FEATURE -> "xalgo/waveform/sleep_feature"
                }
                val name = wf.path.substringAfterLast('/')
                streamFile("$arcPrefix/$name", File(input.filesRoot, wf.path), wf.bytes.toLong())
            }

            val captureManifestLines = mutableListOf<String>()
            for (cf in input.captureFiles) {
                val root = input.captureRoots[cf.localPath] ?: continue
                if (!root.isFile) continue
                val arc = "oura/capture/${cf.relPath}"
                FileInputStream(root).use { fis ->
                    val entry = ZipEntry(arc)
                    zip.putNextEntry(entry)
                    fis.copyTo(zip)
                    zip.closeEntry()
                }
                captureManifestLines += "${cf.relPath}\t${cf.bytes}\t${cf.sha256}"
                manifestFiles += FileDoc(arc, null, cf.bytes, cf.sha256)
            }
            if (captureManifestLines.isEmpty()) {
                addBytes("oura/capture/manifest.tsv", "path\tbytes\tsha256\n".toByteArray(), 0)
            } else {
                val body = buildString {
                    append("path\tbytes\tsha256\n")
                    captureManifestLines.forEach { append(it).append('\n') }
                }
                addBytes("oura/capture/manifest.tsv", body.toByteArray(Charsets.UTF_8), captureManifestLines.size)
            }

            input.referenceBatch?.let { batch ->
                require(batch.enrollmentId == input.enrollmentId && batch.events.isNotEmpty())
                val csv = buildString {
                    append("enrollment_id,device_timestamp_ds,event_tag,payload_hex,ts_utc_ms,utc_alignment\n")
                    batch.events.forEach { event ->
                        require(event.deviceTimestamp >= batch.startCursor)
                        append(batch.enrollmentId).append(',').append(event.deviceTimestamp).append(',').append(event.tag).append(',')
                        event.payload.forEach { append("%02x".format(it)) }
                        append(",,unverified\n")
                    }
                }.encodeToByteArray()
                try { addBytes("reference/events.csv", csv, batch.events.size) } finally { csv.fill(0) }
            }

            ensureEmptyHeaders(::putCsv)
            // Global researcher logs can contain multiple enrollments and never enter participant exports.

            manifestJson = buildManifest(input, manifestFiles, sessionResult)
            addBytes("manifest.json", manifestJson.toByteArray(Charsets.UTF_8), null)
        }
        val record = ExportRecordEntity(
            id = input.exportId,
            createdUtcMs = System.currentTimeMillis(),
            rangeStartUtcMs = input.rangeStartUtcMs,
            rangeEndUtcMs = input.rangeEndUtcMs,
            fileName = fileName(input),
            bytes = 0,
            sha256 = "",
            savedPath = null,
            uploadId = null,
            uploadedUtcMs = null,
            uploadStatus = com.lab.ringcollect.core.model.repo.UploadStatus.NONE,
            enrollmentId = input.enrollmentId,
        )
        return ExportBuildMeta(record, manifestJson, sessionResult?.exportedAttachmentIds.orEmpty())
    }

    private fun writeMetricCsvs(addCsv: (String, (CsvWriter) -> Unit) -> Int, input: ExportBuildInput) {
        fun metricFile(metric: Metric, path: String, header: List<String>, include: (SampleEntity) -> Boolean = { true }, row: (SampleEntity, CsvWriter) -> List<String?>) {
            val rows = input.samples.filter { it.metric == metric && include(it) }
            addCsv(path) { csv ->
                csv.writeHeader(*header.toTypedArray())
                for (s in rows) csv.writeRow(row(s, csv))
            }
        }
        val ouraIds = input.devices.filter { it.ringType == RingType.OURA }.map { it.id }.toSet()
        metricFile(Metric.HR, "oura/hr_ibi.csv", listOf("ts_utc", "ts_local", "ibi_ms", "amplitude", "hr_bpm", "channel", "quality"), { it.deviceId in ouraIds }) { s, csv ->
            listOf(csv.tsUtc(s.tsUtcMs), csv.tsLocal(s.tsUtcMs), null, null, s.value?.toString(), null, s.quality?.toString())
        }
        metricFile(Metric.SKIN_TEMP, "oura/temperature.csv", listOf("ts_utc", "ts_local", "value"), { it.deviceId in ouraIds }) { s, csv ->
            listOf(csv.tsUtc(s.tsUtcMs), csv.tsLocal(s.tsUtcMs), s.value?.toString())
        }
        val xalgoIds = input.devices.filter { it.ringType == RingType.XALGO }.map { it.id }.toSet()
        for ((metric, name) in listOf(Metric.HR to "hr", Metric.SPO2_PCT to "spo2", Metric.SKIN_TEMP to "temperature")) {
            metricFile(metric, "xalgo/$name.csv", listOf("ts_utc", "ts_local", "value"), { it.deviceId in xalgoIds }) { s, csv ->
                listOf(csv.tsUtc(s.tsUtcMs), csv.tsLocal(s.tsUtcMs), s.value?.toString())
            }
        }
        metricFile(Metric.CORE_TEMP, "xalgo/core_temperature.csv", listOf("ts_utc", "ts_local", "estimated_core_temp_c"), { it.deviceId in xalgoIds }) { s, csv ->
            listOf(csv.tsUtc(s.tsUtcMs), csv.tsLocal(s.tsUtcMs), s.value?.toString())
        }
        metricFile(Metric.STEPS, "xalgo/steps.csv", listOf("ts_utc", "ts_local", "value"), { !isCurrentStepSnapshot(it.extraJson) }) { s, csv ->
            listOf(csv.tsUtc(s.tsUtcMs), csv.tsLocal(s.tsUtcMs), s.value?.toString())
        }
        metricFile(Metric.STEPS, "xalgo/step_counter_snapshots.csv", listOf("ts_utc", "ts_local", "cumulative_steps", "cumulative", "source", "extra_json"),
            { it.deviceId in xalgoIds && isCurrentStepSnapshot(it.extraJson) }) { s, csv ->
            listOf(csv.tsUtc(s.tsUtcMs), csv.tsLocal(s.tsUtcMs), s.value?.toString(), "true", "current_steps_snapshot", s.extraJson)
        }
    }

    private fun ensureEmptyHeaders(addCsv: (String, (CsvWriter) -> Unit) -> Int) {
        val empties = listOf(
            "oura/ble_events.csv" to listOf(
                "direction", "ts", "device_ts", "payload_offset", "len", "payload_hex",
            ),
            "oura/hrv.csv" to listOf("ts_utc", "ts_local", "value"),
            "oura/spo2_r.csv" to listOf("ts_utc", "ts_local", "value"),
            "oura/motion.csv" to listOf("ts_utc", "ts_local", "value"),
            "oura/sleep_windows.csv" to listOf("ts_utc", "ts_local", "value"),
            "oura/sleep_stage.csv" to listOf("ts_utc", "ts_local", "value"),
            "oura/steps.csv" to listOf("ts_utc", "ts_local", "value"),
            "xalgo/motion.csv" to listOf("ts_utc", "ts_local", "value"),
        )
        for ((path, header) in empties) {
            addCsv(path) { it.writeHeader(*header.toTypedArray()) }
        }
    }

    private fun buildManifest(input: ExportBuildInput, files: List<FileDoc>, sessionResult: SessionExportResult?): String {
        val coverage: List<CoverageDoc> = ExportCoverage.compute(
            input.devices,
            input.samples,
            input.rangeStartUtcMs,
            input.rangeEndUtcMs,
            input.zoneId,
        )
        val statusJson = JsonObject(
            input.ouraCaptureMeta.status.mapValues { JsonPrimitive(it.value) },
        )
        val doc = ExportManifestDoc(
            exportId = input.exportId,
            createdUtc = java.time.Instant.ofEpochMilli(System.currentTimeMillis()).toString(),
            timezone = input.zoneId.id,
            participant = input.participant.code,
            consent = com.lab.ringcollect.feature.export.manifest.ConsentDoc(input.participant.consentAtUtcMs, input.participant.consentVersion),
            reference = com.lab.ringcollect.feature.export.manifest.ReferenceExportDoc(
                enrollmentId = input.enrollmentId,
                status = if (input.referenceBatch != null) "cursor_bound_events" else if (input.referenceUnavailableReason != null) "unavailable" else "not_direct_read",
                startCursor = input.referenceBatch?.startCursor,
                lastCursor = input.referenceBatch?.lastCursor,
                unavailableReason = input.referenceUnavailableReason?.name,
            ),
            range = ExportRangeDoc(
                startUtc = java.time.Instant.ofEpochMilli(input.rangeStartUtcMs).toString(),
                endUtc = java.time.Instant.ofEpochMilli(input.rangeEndUtcMs).toString(),
                mode = input.mode.name,
            ),
            app = ExportAppDoc(
                version = input.appMeta.versionName,
                build = input.appMeta.versionCode,
                parserOuraCapture = input.appMeta.parserOuraCapture,
                decoderXalgo = input.appMeta.decoderXalgo,
            ),
            ouraCapture = OuraCaptureDoc(
                appVersion = input.ouraCaptureMeta.appVersion,
                build = input.ouraCaptureMeta.build,
                status = statusJson,
            ),
            phone = PhoneDoc(input.phoneMeta.model, input.phoneMeta.androidSdk),
            devices = input.devices.map {
                DeviceDoc(
                    ringType = it.ringType.name,
                    serial = it.serial,
                    model = it.model,
                    firmware = it.firmware,
                    deviceCode = it.deviceCode,
                    mac = if (it.ringType == RingType.XALGO) it.mac else null,
                )
            },
            files = files,
            coverage = coverage,
            layoutVersion = SessionExportWriter.LAYOUT_VERSION,
            activityCatalog = ActivityCatalogDoc(
                version = input.sessionBundle.catalog.maxOfOrNull { it.catalogVersion },
                types = input.sessionBundle.catalog.sortedBy { it.activityTypeId }.map {
                    ActivityTypeDoc(
                        catalogVersion = it.catalogVersion, id = it.activityTypeId, nameZh = it.nameZh, nameEn = it.nameEn, compendiumCode = it.compendiumCode,
                        metNominal = it.metNominal, v1Enabled = it.v1Enabled,
                    )
                },
            ),
            sessions = sessionResult?.sessions.orEmpty(),
            clockSync = sessionResult?.clockSync.orEmpty(),
            collectionChecks = collectionChecks(input),
            attachments = AttachmentsSummaryDoc(
                total = input.sessionBundle.attachments.size,
                inPackage = sessionResult?.exportedAttachmentIds?.size ?: 0,
                exifStripped = input.sessionBundle.attachments.all { it.exifStripped },
            ),
        )
        return json.encodeToString(doc)
    }

    private fun fileName(input: ExportBuildInput): String {
        fun d(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(input.zoneId).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
        return "${input.participant.code}_${d(input.rangeStartUtcMs)}-${d(input.rangeEndUtcMs)}_${input.exportId}.zip"
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
