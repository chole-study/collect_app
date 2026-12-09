package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.db.entity.UserLabelEntity
import com.lab.ringcollect.core.model.LabelSource
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.Attachment
import com.lab.ringcollect.core.model.session.AttachmentKind
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.RingMarkKind
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import com.lab.ringcollect.core.model.session.SessionEndReason
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.model.session.SessionStatus
import java.io.File
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** D13 / PRD §8：会话分目录导出。用明文 ZIP 版本（仅测试用）检查目录结构、列、切片与附件哈希。 */
class SessionExportTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun utc(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    private val bed = utc(2026, 11, 10, 23, 0)
    private val wake = utc(2026, 11, 11, 7, 0)
    private val exStart = utc(2026, 11, 11, 18, 0)
    private val exEnd = utc(2026, 11, 11, 18, 30)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private val sleep = CollectionSession(
        id = 1, sessionUuid = "uuid-sleep", ringSessionId = 1, kind = SessionKind.SLEEP,
        startUtcMs = bed, endUtcMs = wake, startTzOffsetMin = 480, endTzOffsetMin = 480, nightLocalDate = "2026-11-11",
        sourceStart = SessionSource.USER, sourceEnd = SessionSource.USER, status = SessionStatus.ENDED,
        endReason = SessionEndReason.USER, ringMarkStartState = RingMarkState.CONFIRMED, ringMarkEndState = RingMarkState.CONFIRMED,
        ringMarkStartRingTsS = bed / 1000 + 3, ringMarkEndRingTsS = wake / 1000 + 3,
        maxDurationMin = 840, createdUtcMs = bed, updatedUtcMs = wake,
    )
    private val walk = ActivityCatalogV1.selectable().first()
    private val exercise = CollectionSession(
        id = 2, sessionUuid = "uuid-ex", ringSessionId = 2, kind = SessionKind.EXERCISE,
        activityTypeId = walk.activityTypeId, catalogVersion = 1, startUtcMs = exStart, endUtcMs = exEnd,
        startTzOffsetMin = 480, endTzOffsetMin = 480, sourceStart = SessionSource.USER, sourceEnd = SessionSource.USER,
        status = SessionStatus.ENDED, endReason = SessionEndReason.USER, maxDurationMin = 180,
        rpeScale = "CR10", rpe = 4, createdUtcMs = exStart, updatedUtcMs = exEnd,
    )

    private val own = DeviceEntity(
        id = 1, ringType = RingType.XALGO, mac = "AA:BB:CC:DD:EE:FF", serial = "S1", model = null, firmware = null,
        adNamePrefix = null, deviceCode = "02", boundAtUtcMs = 0, unboundAtUtcMs = null,
    )
    private val companion = own.copy(id = 2, ringType = RingType.OURA, mac = "11:11:11:11:11:11", serial = "S2", deviceCode = "01")

    private fun hr(deviceId: Long, ts: Long, v: Double) =
        SampleEntity(deviceId, Metric.HR, ts, 0, v, null, null, null, SampleSource.RING, null, null)

    private fun label(id: Long, type: LabelType, start: Long, json: String, sessionId: Long? = null, date: String? = null) =
        UserLabelEntity(
            id = id, type = type, startUtcMs = start, endUtcMs = null, localDate = date, valueJson = json,
            createdUtcMs = start, updatedUtcMs = start, deleted = false, sessionId = sessionId,
            source = LabelSource.USER, tzOffsetMin = 480,
        )

    private val lhAttachment = Attachment(
        id = 7, ownerType = AttachmentOwnerType.LABEL, ownerId = 30, kind = AttachmentKind.LH_PHOTO, path = "x", sha256 = sha(jpeg),
        bytes = jpeg.size.toLong(), width = 100, height = 80, capturedUtcMs = exStart, createdUtcMs = exStart,
    )

    private fun input(bundle: SessionExportBundle, samples: List<SampleEntity>, labels: List<UserLabelEntity>): ExportBuildInput {
        val dir = File.createTempFile("sexp", "").parentFile!!
        return ExportBuildInput(
            participant = Participant("P009", 1, "https://x", 1), exportId = 11, mode = ExportMode.FULL,
            rangeStartUtcMs = bed - 3_600_000, rangeEndUtcMs = exEnd + 3_600_000,
            devices = listOf(own, companion), samples = samples, labels = labels, sessions = emptyList(), xalgoPackets = emptyList(),
            captureFiles = emptyList(), captureRoots = emptyMap(), waveformFiles = emptyList(), filesRoot = dir,
            appMeta = ExportAppMeta("0.1.0", 1), phoneMeta = PhoneMeta("m", 32), ouraCaptureMeta = OuraCaptureMeta(),
            zoneId = zone, sessionBundle = bundle,
        )
    }

    private fun build(input: ExportBuildInput, sampleName: String? = null): ZipFile {
        val built = ExportZipBuilder(input.filesRoot).build(input)
        built.zipFile.deleteOnExit()
        // 合成数据的样例包留在 build/ 下，供 tools/check_export.py 与交付文档的目录样例使用（不含任何真实被试数据）
        if (sampleName != null) {
            File("build/sample_export").also { it.mkdirs() }.let { built.zipFile.copyTo(File(it, sampleName), overwrite = true) }
        }
        return ZipFile(built.zipFile)
    }

    private fun ZipFile.text(path: String): String =
        getInputStream(getEntry(path) ?: error("缺少 $path")).readBytes().toString(Charsets.UTF_8).removePrefix("\uFEFF")

    private fun ZipFile.lines(path: String) = text(path).trim().lines()

    @Test
    fun sessionsAreExportedIntoDirectoriesWithSlicesPadsAndLabels() {
        val samples = buildList {
            add(hr(1, bed - 20 * 60_000, 60.0)) // 睡前 20 分钟：在 ±30 分钟 pad 内，in_session=false
            add(hr(1, bed + 60_000, 58.0))
            add(hr(1, bed + 10 * 60_000, 57.0))
            add(hr(1, wake + 10 * 60_000, 65.0)) // 起床后 10 分钟：pad
            add(hr(1, bed - 3 * 3_600_000, 80.0)) // 窗口外：不进切片
            add(hr(1, exStart + 30_000, 90.0))
            add(hr(2, bed + 5 * 60_000, 59.0)) // 配套采集
        }
        val labels = listOf(
            label(10, LabelType.SLEEP_DIARY, wake, """{"quality":4,"awakenings":1,"note":"ok"}""", sessionId = 1, date = "2026-11-11"),
            label(11, LabelType.DISTURBANCE, wake, """{"items":["alcohol"]}""", sessionId = 1, date = "2026-11-11"),
            label(12, LabelType.EXERCISE_RPE, exEnd, """{"scale":"CR10","rpe":4}""", sessionId = 2, date = "2026-11-11"),
            label(20, LabelType.PERIOD, bed, """{"start_local_date":"2026-11-10","flow":"MEDIUM"}""", date = "2026-11-10"),
            label(30, LabelType.LH_TEST, exStart, """{"self_read":"NEG","attachment_id":7,"no_photo":false}""", date = "2026-11-11"),
            label(31, LabelType.NOT_TESTED, exStart, """{"reason":"travel"}""", date = "2026-11-12"),
        )
        val marks = listOf(
            RingSessionMarkRecord(1, 5, bed / 1000 + 3, RingMarkKind.START, SessionKind.SLEEP, 1, null, bed / 1000, null, 0),
            RingSessionMarkRecord(1, 6, wake / 1000 + 3, RingMarkKind.END, SessionKind.SLEEP, 1, null, wake / 1000, 0, 0),
        )
        val bundle = SessionExportBundle(
            sessions = listOf(sleep, exercise), ringMarks = marks, attachments = listOf(lhAttachment),
            attachmentBytes = { if (it.id == 7L) jpeg else null }, catalog = ActivityCatalogV1.all,
        )
        val zip = build(input(bundle, samples, labels), sampleName = "export_sample.zip")
        zip.use {
            val sleepDir = "sessions/20261110_SLEEP_001"
            val exDir = "sessions/20261111_EXERCISE_001"
            val names = zip.entries().asSequence().map { it.name }.toSet()
            for (d in listOf(sleepDir, exDir)) {
                for (f in listOf("session.json", "slice_manifest.json", "clock_sync.csv", "labels.csv")) assertTrue("$d/$f" in names, "$d/$f")
                for (f in listOf("hr", "hr_1hz", "ibi", "skin_temp", "motion_features", "steps", "wear_events", "ring_session_marks", "acc_raw", "waveform_refs")) {
                    assertTrue("$d/own_ring/$f.csv" in names, "$d/own_ring/$f.csv")
                }
                for (f in listOf("hr_ibi", "temperature", "motion", "sleep_stage", "steps")) assertTrue("$d/oura/$f.csv" in names, "$d/oura/$f.csv")
            }
            assertTrue("sessions/index.csv" in names && "sessions/night_index.csv" in names)

            // index.csv：两行，列含 PRD 要求的字段
            val index = zip.lines("sessions/index.csv")
            assertEquals(3, index.size)
            val cols = index[0].split(",")
            for (c in listOf("session_id", "kind", "start_utc", "end_utc", "source_start", "status", "ring_mark_start_state", "activity_type_id", "rpe", "flags")) {
                assertTrue(c in cols, "index.csv 缺列 $c")
            }
            assertTrue(index[1].contains("20261110_SLEEP_001") && index[2].contains("20261111_EXERCISE_001"))

            // 睡眠切片：窗口内 3 条（±30 分钟 pad），窗口外的不进来；in_session 区分
            val hrRows = zip.lines("$sleepDir/own_ring/hr.csv")
            assertEquals(1 + 4, hrRows.size, hrRows.joinToString("\n"))
            assertEquals(2, hrRows.drop(1).count { it.endsWith(",true") })
            assertEquals(2, hrRows.drop(1).count { it.endsWith(",false") })
            // 运动切片只有运动时段附近的样本
            assertEquals(2, zip.lines("$exDir/own_ring/hr.csv").size)
            // 配套采集样本进 oura/，不混进 own_ring
            assertEquals(2, zip.lines("$sleepDir/oura/hr_ibi.csv").size)
            // 没有数据的流只有表头
            assertEquals(1, zip.lines("$sleepDir/own_ring/ibi.csv").size)

            // 戒指标记 + 时钟对齐
            assertEquals(3, zip.lines("$sleepDir/own_ring/ring_session_marks.csv").size)
            val clock = zip.lines("$sleepDir/clock_sync.csv")
            assertEquals(3, clock.size)
            assertTrue(clock[1].startsWith("SESSION_START") && clock[1].endsWith(",3,ring_mark"))

            // 会话标签：日记、干扰、RPE 各归各的会话
            assertEquals(3, zip.lines("$sleepDir/labels.csv").size)
            assertEquals(2, zip.lines("$exDir/labels.csv").size)

            // session.json
            val sj = Json.parseToJsonElement(zip.text("$sleepDir/session.json")).jsonObject
            assertEquals("uuid-sleep", sj["session"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
            assertEquals("2026-11-11", sj["session"]!!.jsonObject["night_local_date"]!!.jsonPrimitive.content)
            val slice = Json.parseToJsonElement(zip.text("$sleepDir/slice_manifest.json")).jsonObject
            assertEquals(1800L, slice["pad_s"]!!.jsonPrimitive.content.toLong())
            val hrStat = slice["streams"]!!.jsonObject["own_ring/hr.csv"]!!.jsonObject
            assertEquals(4, hrStat["rows"]!!.jsonPrimitive.content.toInt())
            assertEquals(2, hrStat["rows_in_session"]!!.jsonPrimitive.content.toInt())
            assertEquals(120L, Json.parseToJsonElement(zip.text("$exDir/slice_manifest.json")).jsonObject["pad_s"]!!.jsonPrimitive.content.toLong())

            // 运动：类型、目录版本、RPE 在 index 里
            val exSession = Json.parseToJsonElement(zip.text("$exDir/session.json")).jsonObject["session"]!!.jsonObject
            assertEquals(walk.activityTypeId.toString(), exSession["activity_type_id"]!!.jsonPrimitive.content)
            assertEquals("4", exSession["rpe"]!!.jsonPrimitive.content)
            assertEquals(walk.compendiumCode, exSession["compendium_code"]!!.jsonPrimitive.content)

            // night_index：睡眠会话一行，有日记
            val night = zip.lines("sessions/night_index.csv")
            assertTrue(night[1].startsWith("2026-11-11,uuid-sleep,ENDED,"))
            assertTrue(night[1].contains(",true,false"), night[1])

            // 标签表（PRD 列）
            assertTrue(zip.lines("labels/period.csv")[0].startsWith("id,period_start_local_date,period_end_local_date"))
            assertTrue(zip.lines("labels/period.csv")[1].contains("2026-11-10"))
            assertEquals("id,test_utc,test_local,local_date,tz_offset_min,self_read,attachment_id,no_photo,quality_flag,note,source,deleted", zip.lines("labels/lh_test.csv")[0])
            assertTrue(zip.lines("labels/lh_test.csv")[1].contains(",NEG,7,false,"))
            assertEquals(2, zip.lines("labels/not_tested.csv").size)
            assertEquals(2, zip.lines("labels/sleep_diary.csv").size)
            assertTrue(zip.lines("labels/sleep_diary.csv")[1].contains("uuid-sleep,2026-11-11"))
            assertTrue(zip.lines("labels/sleep_diary.csv")[1].contains(",true,")) // alcohol
            for (f in listOf("period_daily", "not_worn")) assertTrue("labels/$f.csv" in names)

            // 附件：解密后的 JPEG 与记录哈希一致；attachments.csv 列齐全
            val bytes = zip.getInputStream(zip.getEntry("labels/attachments/7.jpg")).readBytes()
            assertTrue(bytes.contentEquals(jpeg))
            val att = zip.lines("labels/attachments.csv")
            assertTrue(att[0].startsWith("attachment_id,owner_label_id,sha256,bytes,width,height,exif_stripped,captured_utc"))
            assertTrue(att[1].startsWith("7,30,${sha(jpeg)},${jpeg.size},100,80,true,"))

            // manifest：目录版本、会话摘要、附件摘要，且 files 里每个文件的 sha256 与实际一致
            val manifest = Json.parseToJsonElement(zip.text("manifest.json")).jsonObject
            assertEquals(2, manifest["layout_version"]!!.jsonPrimitive.content.toInt())
            assertEquals(2, manifest["sessions"]!!.jsonArray.size)
            assertEquals("1", manifest["attachments"]!!.jsonObject["in_package"]!!.jsonPrimitive.content)
            assertEquals(12, manifest["activity_catalog"]!!.jsonObject["types"]!!.jsonArray.size)
            for (f in manifest["files"]!!.jsonArray) {
                val p = f.jsonObject["path"]!!.jsonPrimitive.content
                if (p == "manifest.json") continue
                val data = zip.getInputStream(zip.getEntry(p)).readBytes()
                assertEquals(f.jsonObject["sha256"]!!.jsonPrimitive.content, sha(data), "sha256 不一致：$p")
            }
        }
    }

    @Test
    fun collectionCheckUsesExactWindowAndKeepsMissingReferenceVisible() {
        val input = input(
            SessionExportBundle(sessions = listOf(sleep)),
            listOf(hr(1, bed, 70.0), hr(1, wake, 71.0), hr(2, bed - 1, 72.0),
                hr(2, bed, 73.0).copy(source = SampleSource.DERIVED)),
            emptyList(),
        )
        build(input).use { zip ->
            val check = Json.parseToJsonElement(zip.text("manifest.json")).jsonObject
                .getValue("collection_checks").jsonArray.single().jsonObject
            assertEquals("uuid-sleep", check.getValue("session_id").jsonPrimitive.content)
            assertEquals("unverified", check.getValue("alignment").jsonPrimitive.content)
            val rings = check.getValue("rings").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("ring_type").jsonPrimitive.content }
            val signal = rings.getValue("XALGO").getValue("signals").jsonArray.single().jsonObject
            assertEquals("1", signal.getValue("count").jsonPrimitive.content)
            assertEquals(bed.toString(), signal.getValue("last_utc_ms").jsonPrimitive.content)
            assertEquals("no_standard_samples_in_window", rings.getValue("OURA").getValue("status").jsonPrimitive.content)
        }
        val ownOnly = collectionChecks(input.copy(ownOnly = true, omittedReferenceSampleTimes = listOf(bed - 1))).single()
        val omitted = ownOnly.rings.single { it.ringType == "OURA" }
        assertEquals("not_in_export", omitted.status)
        assertEquals(false, omitted.observedBeforeExclusion)
        val rawOnly = collectionChecks(input.copy(referenceBatch = com.lab.ringcollect.core.model.repo.validateReferenceBatch(com.lab.ringcollect.core.model.repo.ReferenceReadScope(1, 0), listOf(com.lab.ringcollect.core.model.repo.ReferenceEvent(1, 65, byteArrayOf(1)))))).single()
        assertEquals("cursor_bound_events", rawOnly.rings.single { it.ringType == "OURA" }.status)
    }

    @Test
    fun emptyBundleStillWritesHeaderFilesAndDirectories() {
        val zip = build(input(SessionExportBundle.EMPTY, emptyList(), emptyList()))
        zip.use {
            assertEquals(1, zip.lines("sessions/index.csv").size)
            assertEquals(1, zip.lines("sessions/night_index.csv").size)
            for (f in listOf("period", "period_daily", "lh_test", "not_tested", "not_worn", "sleep_diary", "disturbance", "exercise_rpe")) {
                assertEquals(1, zip.lines("labels/$f.csv").size, f)
            }
            assertEquals(1, zip.lines("labels/attachments.csv").size)
            val manifest = Json.parseToJsonElement(zip.text("manifest.json")).jsonObject
            assertEquals(0, manifest["sessions"]!!.jsonArray.size)
        }
    }

    @Test
    fun purgedOrDeletedAttachmentKeepsRowButNoFile() {
        val purged = lhAttachment.copy(purgedUtcMs = 5L)
        val bundle = SessionExportBundle(
            sessions = emptyList(), attachments = listOf(purged), attachmentBytes = { jpeg },
        )
        val zip = build(input(bundle, emptyList(), listOf(label(30, LabelType.LH_TEST, exStart, """{"self_read":"POS","attachment_id":7}"""))))
        zip.use {
            assertTrue(zip.getEntry("labels/attachments/7.jpg") == null)
            val row = zip.lines("labels/attachments.csv")[1]
            assertTrue(row.endsWith(",true,false"), row) // purged=true, deleted=false
            assertFalse(zip.entries().asSequence().any { it.name.endsWith(".jpg") })
        }
    }

    @Test
    fun customSession_recordsCatalogVersionTypeIdAndName() {
        val custom = ActivityCatalogV2.custom(35, "夜跑")
        val session = exercise.copy(
            id = 9, sessionUuid = "uuid-custom", ringSessionId = 9,
            activityTypeId = custom.activityTypeId, catalogVersion = custom.catalogVersion,
        )
        val bundle = SessionExportBundle(sessions = listOf(session), catalog = listOf(custom))
        val zip = build(input(bundle, emptyList(), emptyList()))
        zip.use {
            val row = Json.parseToJsonElement(zip.text("sessions/20261111_EXERCISE_001/session.json")).jsonObject["session"]!!.jsonObject
            assertEquals("2", row["catalog_version"]!!.jsonPrimitive.content)
            assertEquals("35", row["activity_type_id"]!!.jsonPrimitive.content)
            assertEquals("夜跑", row["name_zh"]!!.jsonPrimitive.content)
            assertEquals("夜跑", row["custom_name"]!!.jsonPrimitive.content)
        }
    }
    @Test
    fun mixedCatalogManifest_preservesEveryVersionAndLegacySessionName() {
        val catalog = ActivityCatalogV1.all + ActivityCatalogV2.all
        build(input(SessionExportBundle(sessions = listOf(exercise), catalog = catalog), emptyList(), emptyList())).use { zip ->
            val rows = Json.parseToJsonElement(zip.text("manifest.json")).jsonObject["activity_catalog"]!!.jsonObject["types"]!!.jsonArray
            val identities = rows.map { row ->
                val obj = row.jsonObject
                obj["catalog_version"]!!.jsonPrimitive.content.toInt() to obj["id"]!!.jsonPrimitive.content.toInt()
            }
            assertEquals(catalog.map { it.catalogVersion to it.activityTypeId }.toSet(), identities.toSet())
            assertEquals(catalog.size, identities.size)
            for (row in rows) {
                val obj = row.jsonObject
                val type = catalog.single { it.catalogVersion == obj["catalog_version"]!!.jsonPrimitive.content.toInt() && it.activityTypeId == obj["id"]!!.jsonPrimitive.content.toInt() }
                assertEquals(type.nameZh, obj["name_zh"]!!.jsonPrimitive.content)
            }
            val session = Json.parseToJsonElement(zip.text("sessions/20261111_EXERCISE_001/session.json")).jsonObject["session"]!!.jsonObject
            assertEquals("1", session["catalog_version"]!!.jsonPrimitive.content)
            assertEquals(walk.nameZh, session["name_zh"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun unversionedSession_doesNotGuessLegacyName() {
        val unknown = exercise.copy(catalogVersion = null)
        build(input(SessionExportBundle(sessions = listOf(unknown), catalog = ActivityCatalogV1.all + ActivityCatalogV2.all), emptyList(), emptyList())).use { zip ->
            val row = Json.parseToJsonElement(zip.text("sessions/20261111_EXERCISE_001/session.json")).jsonObject["session"]!!.jsonObject
            assertEquals("null", row["catalog_version"].toString())
            assertEquals("null", row["name_zh"].toString())
            assertEquals(exercise.activityTypeId.toString(), row["activity_type_id"]!!.jsonPrimitive.content)
        }
    }

    @Test fun manifestCountsCsvRecordsRatherThanPhysicalNewlines() {
        val s = sleep.copy(note="first line\nsecond \"quoted\" line\r\nthird")
        val built = input(SessionExportBundle(sessions=listOf(s)), emptyList(), emptyList())
        build(built).use { zip ->
            val files=Json.parseToJsonElement(zip.text("manifest.json")).jsonObject.getValue("files").jsonArray
            val index=files.first { it.jsonObject.getValue("path").jsonPrimitive.content=="sessions/index.csv" }.jsonObject
            assertEquals("1", index.getValue("rows").jsonPrimitive.content)
            assertTrue(zip.text("sessions/index.csv").contains("second"))
        }
    }

}
