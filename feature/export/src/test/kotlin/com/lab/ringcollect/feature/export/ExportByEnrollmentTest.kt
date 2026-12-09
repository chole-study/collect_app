package com.lab.ringcollect.feature.export

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.repo.EndEnrollmentResult
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.PreExportSync
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import com.lab.ringcollect.feature.export.upload.DefaultUploadPreferences
import com.lab.ringcollect.feature.export.upload.UploadApiClient
import com.lab.ringcollect.feature.export.upload.UploadWorkScheduler
import java.io.File
import java.time.ZoneId
import java.util.Base64
import java.util.zip.ZipFile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D10 #2：旧入组可单独导出；令牌/研究密钥按入组 id 分开存，新入组不覆盖旧的。
 * D13 / D10：导出只产出加密 `.rce`，filesDir 里不留 `export_tmp_*`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ExportByEnrollmentTest {

    private class MemTokens : UploadTokenStore {
        val m = mutableMapOf<Long, String>()
        override suspend fun saveToken(enrollmentId: Long, token: String) { m[enrollmentId] = token }
        override suspend fun getToken(enrollmentId: Long) = m[enrollmentId]
        override suspend fun clear(enrollmentId: Long) { m.remove(enrollmentId) }
    }

    private class MemKeys : ResearchKeyStore {
        val m = mutableMapOf<Long, String>()
        override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) { m[enrollmentId] = encoded }
        override suspend fun getKeyBytes(enrollmentId: Long) = m[enrollmentId]?.let { Base64.getUrlDecoder().decode(it) }
        override suspend fun clear(enrollmentId: Long) { m.remove(enrollmentId) }
    }

    private lateinit var context: Context
    private lateinit var db: RingCollectDatabase
    private val tokens = MemTokens()
    private val keys = MemKeys()
    private lateinit var participants: RoomParticipantRepository
    private lateinit var controller: RoomExportController
    private val saved = mutableListOf<String>()

    private fun keyB64(fill: Int) =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(ResearchKeyStore.AES_KEY_BYTES) { fill.toByte() })

    private fun qr(code: String, token: String, keyFill: Int): String {
        val json = """{"v":2,"participant":"$code","server":"https://$code.example","upload_token":"$token","research_key":"${keyB64(keyFill)}"}"""
        return "RINGCOLLECT2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        participants = RoomParticipantRepository(db, tokens, keys)
        controller = RoomExportController(
            db = db,
            tokenStore = tokens,
            researchKeyStore = keys,
            encryptor = ExportEncryptor(),
            saver = object : ExportSaver {
                override suspend fun saveZip(zipFile: File, displayName: String): String {
                    saved += displayName
                    return "content://test/$displayName"
                }
            },
            uploadClient = UploadApiClient(),
            uploadScheduler = UploadWorkScheduler(context, DefaultUploadPreferences(context)),
            context = context,
            zoneId = ZoneId.of("Asia/Shanghai"),
            sessionRepo = com.lab.ringcollect.core.db.repo.RoomSessionRepository(db),
            attachmentRepo = com.lab.ringcollect.core.db.repo.RoomAttachmentRepository(db, com.lab.ringcollect.core.db.repo.PlainDirAttachmentFileStore(context.cacheDir)),
            preExportSync = object : PreExportSync {
                override suspend fun syncBeforeExport() {}
            },
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun decrypt(rce: File, keyFill: Int): ZipFile {
        val out = File(context.cacheDir, "dec_${System.nanoTime()}.zip")
        ExportEncryptor().decryptRceToZip(rce, out, ByteArray(32) { keyFill.toByte() })
        return ZipFile(out)
    }

    private fun runExport(flow: kotlinx.coroutines.flow.Flow<ExportProgress>): ExportProgress =
        runBlocking { flow.toList().last() }

    @Test
    fun twoEnrollmentsWithLhPhotosAndActiveSessions_haveDisjointDecryptedContents() = runBlocking {
        val labelRepo = com.lab.ringcollect.core.db.repo.RoomLabelRepository(db)
        val sessionRepo = com.lab.ringcollect.core.db.repo.RoomSessionRepository(db)
        val attachments = com.lab.ringcollect.core.db.repo.RoomAttachmentRepository(
            db, com.lab.ringcollect.core.db.repo.PlainDirAttachmentFileStore(context.cacheDir),
        )
        val now = System.currentTimeMillis()
        suspend fun seed(code: String, token: String, fill: Int) {
            participants.enroll(qr(code, token, fill))
            val device = com.lab.ringcollect.core.db.entity.DeviceEntity(
                ringType=com.lab.ringcollect.core.model.RingType.XALGO, mac="00:00:00:00:00:0$fill",
                serial="$code-serial", model=null, firmware=null, adNamePrefix=null,
                deviceCode="$code-device-code", boundAtUtcMs=now, unboundAtUtcMs=null,
            )
            val deviceId = db.deviceDao().insert(device)
            db.enrollmentDeviceDao().insert(com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity(
                fill.toLong(),deviceId,device.ringType,device.mac,device.serial,null,null,null,device.deviceCode,now,null,
            ))
            val syncId=db.syncSessionDao().insert(com.lab.ringcollect.core.db.entity.SyncSessionEntity(
                deviceId=deviceId,trigger=com.lab.ringcollect.core.model.repo.SyncTrigger.MANUAL,
                startedUtcMs=now,endedUtcMs=null,stageReached=null,error=null,complete=false,
                rawCount=1,sampleCount=1,batteryPct=null,firmware="$code-sync",enrollmentId=fill.toLong(),
            ))
            val rawId=db.rawPacketDao().insertIgnore(com.lab.ringcollect.core.db.entity.RawPacketEntity(
                deviceId=deviceId,sessionId=syncId,hostUtcMs=now,kind="$code-raw",deviceTs="1",deviceTsUtcMs=now,
                payload="$code-raw-secret".toByteArray(),decodedJson="$code-decoded",decoderVersion="test",enrollmentId=fill.toLong(),
            ))
            db.sampleDao().insertIgnore(com.lab.ringcollect.core.db.entity.SampleEntity(
                deviceId=deviceId,metric=com.lab.ringcollect.core.model.Metric.HR,tsUtcMs=now,
                value=70.0+fill,value2=null,endUtcMs=null,quality=null,source=com.lab.ringcollect.core.model.SampleSource.RING,
                rawPacketId=rawId,extraJson="$code-sample-secret",enrollmentId=fill.toLong(),
            ))
            val wavePath="waveform/$fill/xalgo/$deviceId/$code-test.bin"
            File(context.filesDir,wavePath).apply { parentFile!!.mkdirs(); writeText("$code-wave-secretUNCOMMITTED-$code") }
            db.waveformFileDao().insert(com.lab.ringcollect.core.db.entity.WaveformFileEntity(
                deviceId=deviceId,kind=com.lab.ringcollect.core.model.WaveformKind.XALGO_PPG_RAW,path=wavePath,
                startUtcMs=now,endUtcMs=now+1,recordCount=1,bytes="$code-wave-secret".toByteArray().size,enrollmentId=fill.toLong(),
            ))
            val capturePath="oura_capture/$fill/capture-test"
            File(context.filesDir,capturePath).apply { parentFile!!.mkdirs(); writeText("$code-capture-secret") }
            db.captureFileDao().insert(com.lab.ringcollect.core.db.entity.CaptureFileEntity(
                relPath="device/test.tsv",version=fill,bytes=19,sha256="$code-capture-hash",localPath=capturePath,
                firstSeenUtcMs=now,appendOfVersion=null,parsed=true,exportedIn=null,enrollmentId=fill.toLong(),exportEligible=true,
            ))
            val id = labelRepo.upsert(com.lab.ringcollect.core.model.repo.UserLabel(
                enrollmentId = fill.toLong(),
                type = com.lab.ringcollect.core.model.LabelType.LH_TEST,
                startUtcMs = now, valueJson = "{\"note\":\"$code-only\"}",
                createdUtcMs = now, updatedUtcMs = now,
            ))
            attachments.save(com.lab.ringcollect.core.model.session.NewAttachment(
                enrollmentId = fill.toLong(),
                ownerType = com.lab.ringcollect.core.model.session.AttachmentOwnerType.LABEL,
                ownerId = id, jpeg = "$code-private-photo".toByteArray(),
                width = 10, height = 10, capturedUtcMs = now,
            ))
            val session = (sessionRepo.insertActive(com.lab.ringcollect.core.model.session.NewSession(
                enrollmentId = fill.toLong(),
                kind = com.lab.ringcollect.core.model.session.SessionKind.SLEEP,
                startUtcMs = now, startTzOffsetMin = 480, maxDurationMin = 840,
            )) as com.lab.ringcollect.core.model.repo.InsertSessionResult.Inserted).session
            db.ringSessionMarkDao().upsertAll(listOf(com.lab.ringcollect.core.db.entity.RingSessionMarkEntity(
                deviceId=deviceId,recordSeq=fill.toLong(),ringTsS=now/1000,markKind=com.lab.ringcollect.core.model.session.RingMarkKind.START,
                sessionKind=session.kind,ringSessionId=session.ringSessionId,activityTypeId=null,userTsS=null,endReason=null,flags=0,enrollmentId=fill.toLong(),
            )))
        }
        seed("P001", "tok-1", 1)
        participants.endEnrollment(skipExportCheck = true)
        seed("P002", "tok-2", 2)
        val aLabel=db.labelDao().owned(1).single()
        val aSession=db.collectionSessionDao().owned(1).single()
        db.labelDao().upsert(aLabel.copy(id=0,enrollmentId=2,sessionId=aSession.id,valueJson="{\"note\":\"foreign-parent-secret\"}"))
        val suspicious="oura_capture/2/suspicious"
        File(context.filesDir,suspicious).apply { parentFile!!.mkdirs(); writeText("A-cumulative-private-prefix") }
        db.captureFileDao().insert(db.captureFileDao().owned(1).single().copy(version=3,enrollmentId=2,exportEligible=false,localPath=suspicious))
        File(context.filesDir,"researcher_log/researcher_global.log").apply { parentFile!!.mkdirs(); writeText("GLOBAL-P001-PRIVATE") }
        for ((owner, own, other) in listOf(Triple(2L, "P002", "P001"), Triple(1L, "P001", "P002"))) {
            val done = runExport(controller.exportEnrollment(owner, upload = false)) as ExportProgress.Done
            decrypt(File(context.filesDir, "exports/${done.row.id}.rce"), owner.toInt()).use { zip ->
                val texts = zip.entries().asSequence().filterNot { it.isDirectory }.map {
                    zip.getInputStream(it).use { stream -> stream.readBytes().decodeToString() }
                }.joinToString("\n")
                assertTrue("own LH content missing", texts.contains("$own-only"))
                assertTrue("own photo missing", texts.contains("$own-private-photo"))
                assertFalse("another enrollment's LH/photo leaked", texts.contains("$other-only") || texts.contains("$other-private-photo"))
                for (kind in listOf("raw", "sample", "wave", "capture")) assertFalse("another owner's $kind leaked", texts.contains("$other-$kind"))
                assertFalse(texts.contains("$other-serial") || texts.contains("$other-device-code") || texts.contains("$other-sync"))
                assertFalse("uncommitted waveform suffix leaked", texts.contains("UNCOMMITTED"))
                assertFalse("global logs have no enrollment provenance", texts.contains("GLOBAL-P001-PRIVATE"))
                assertFalse(texts.contains("foreign-parent-secret") || texts.contains("A-cumulative-private-prefix"))
            }
        }
    }

    @Test
    fun fullAndFirstIncrementalAfterInvalidationIncludeBBackfillAtATime() = runBlocking {
        participants.enroll(qr("P001","tok-1",1))
        val atA=db.participantDao().get()!!.enrolledAtUtcMs-24L*3_600_000L
        db.openHelper.writableDatabase.execSQL("UPDATE participant SET enrolledAtUtcMs=$atA WHERE id=1")
        participants.endEnrollment(skipExportCheck=true)
        participants.enroll(qr("P002","tok-2",2))
        val now=System.currentTimeMillis()
        com.lab.ringcollect.core.db.repo.RoomLabelRepository(db).upsert(com.lab.ringcollect.core.model.repo.UserLabel(
            enrollmentId=2,type=com.lab.ringcollect.core.model.LabelType.LH_TEST,startUtcMs=atA,
            valueJson="{\"note\":\"B-backfill-at-A-time\"}",createdUtcMs=now,updatedUtcMs=now,
        ))
        val ended=com.lab.ringcollect.core.model.session.CollectionSession(
            enrollmentId=2,sessionUuid="B-backfilled-session",ringSessionId=0,
            kind=com.lab.ringcollect.core.model.session.SessionKind.SLEEP,
            startUtcMs=atA,endUtcMs=atA+1,startTzOffsetMin=480,
            sourceStart=com.lab.ringcollect.core.model.session.SessionSource.BACKFILL,
            status=com.lab.ringcollect.core.model.session.SessionStatus.ENDED,
            maxDurationMin=840,createdUtcMs=now,updatedUtcMs=now,
        )
        com.lab.ringcollect.core.db.repo.RoomSessionRepository(db).insertFinished(ended)
        db.exportRecordDao().insert(com.lab.ringcollect.core.db.entity.ExportRecordEntity(
            createdUtcMs=now,rangeStartUtcMs=atA,rangeEndUtcMs=now,fileName="legacy.rce",bytes=1,sha256="legacy",
            savedPath="legacy.rce",uploadId=null,uploadedUtcMs=null,
            uploadStatus=com.lab.ringcollect.core.model.repo.UploadStatus.NEEDS_REEXPORT,enrollmentId=2,
        ))
        for (requested in listOf(ExportMode.INCREMENTAL,ExportMode.FULL)) {
            val done=runExport(controller.export(requested,false)) as ExportProgress.Done
            assertTrue(done.row.rangeStartUtcMs<=atA)
            decrypt(File(context.filesDir,"exports/${done.row.id}.rce"),2).use { zip ->
                val all=zip.entries().asSequence().filterNot { it.isDirectory }.joinToString("\n") { zip.getInputStream(it).use { stream -> stream.readBytes().decodeToString() } }
                assertTrue(all.contains("B-backfill-at-A-time"))
                assertTrue(all.contains("B-backfilled-session"))
                assertTrue(all.contains("\"mode\": \"FULL\""))
            }
        }
        val incremental=runExport(controller.export(ExportMode.INCREMENTAL,false)) as ExportProgress.Done
        decrypt(File(context.filesDir,"exports/${incremental.row.id}.rce"),2).use { zip ->
            assertTrue(zip.getInputStream(zip.getEntry("manifest.json")).readBytes().decodeToString().contains("\"mode\": \"INCREMENTAL\""))
        }
    }

    @Test
    fun tokensAndKeysAreKeptPerEnrollment_reEnrollDoesNotOverwrite() = runBlocking {
        assertTrue(participants.enroll(qr("P001", "tok-1", 1)) is EnrollResult.Success)
        assertEquals(1L, db.participantDao().get()!!.enrollmentId)
        assertEquals(EndEnrollmentResult.Ended, participants.endEnrollment(skipExportCheck = true))
        // 结束入组不清除令牌/密钥
        assertEquals("tok-1", tokens.getToken(1))
        assertNotNull(keys.getKeyBytes(1))

        assertTrue(participants.enroll(qr("P002", "tok-2", 2)) is EnrollResult.Success)
        assertEquals(2L, db.participantDao().get()!!.enrollmentId)
        assertEquals("tok-1", tokens.getToken(1))
        assertEquals("tok-2", tokens.getToken(2))
        assertEquals(1, keys.getKeyBytes(1)!![0].toInt())
        assertEquals(2, keys.getKeyBytes(2)!![0].toInt())
        assertEquals(1L, db.participantHistoryDao().all().single().enrollmentId)
    }

    @Test
    fun oldEnrollmentExportsWithItsOwnKey_andRangeEndsAtEnrollmentEnd() = runBlocking {
        participants.enroll(qr("P001", "tok-1", 1))
        File(context.filesDir, "researcher_log").apply { mkdirs() }
        File(context.filesDir, "researcher_log/researcher_20261110.log").writeText("INFO test line\n")
        participants.endEnrollment(skipExportCheck = true)
        val endedAt = db.participantHistoryDao().all().single().endedAtUtcMs
        participants.enroll(qr("P002", "tok-2", 2))

        val list = controller.enrollments()
        assertEquals(listOf(2L, 1L), list.map { it.enrollmentId })
        assertTrue(list[0].isCurrent)
        assertFalse(list[1].isCurrent)

        val done = runExport(controller.exportEnrollment(1, upload = false))
        assertTrue("expected Done but was $done", done is ExportProgress.Done)
        done as ExportProgress.Done
        assertEquals(1L, done.row.enrollmentId)
        assertTrue(Regex("collection-1-[0-9]+\\.rce").matches(done.row.fileName))
        assertFalse(done.row.fileName.contains("P001"))
        assertFalse(Regex("oura|xalgo", RegexOption.IGNORE_CASE).containsMatchIn(done.row.fileName))
        assertEquals(endedAt, done.row.rangeEndUtcMs)

        val rce = File(context.filesDir, "exports/${done.row.id}.rce")
        assertTrue(rce.isFile)
        // 只有旧入组自己的密钥能解开，新入组的密钥不行
        try {
            decrypt(rce, 2)
            fail("should not decrypt with the new enrollment's key")
        } catch (_: Exception) {
        }
        decrypt(rce, 1).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("manifest.json")).readBytes().decodeToString()
            assertTrue(manifest.contains("\"participant\": \"P001\""))
            assertNull(zip.getEntry("logs/researcher_20261110.log"))
        }
        // filesDir 里没有明文 ZIP / 临时文件
        assertTrue(context.filesDir.list()!!.none { it.startsWith("export_tmp_") || it.endsWith(".zip") })
        assertEquals(listOf(done.row.fileName), saved)
    }

    @Test
    fun currentEnrollmentExport_usesCurrentKey_andIsAttributed() = runBlocking {
        participants.enroll(qr("P001", "tok-1", 1))
        participants.endEnrollment(skipExportCheck = true)
        participants.enroll(qr("P002", "tok-2", 2))

        val done = runExport(controller.export(ExportMode.FULL, upload = false)) as ExportProgress.Done
        assertEquals(2L, done.row.enrollmentId)
        decrypt(File(context.filesDir, "exports/${done.row.id}.rce"), 2).use { assertNotNull(it.getEntry("manifest.json")) }
        assertNull(context.filesDir.list()!!.firstOrNull { it.startsWith("export_tmp_") })
        // 增量基线按入组算：旧入组的导出不影响新入组
        assertEquals(done.row.rangeEndUtcMs, db.exportRecordDao().lastRangeEndUtcMs(2))
        assertNull(db.exportRecordDao().lastRangeEndUtcMs(1))
    }

    @Test
    fun missingKey_failsBeforeBuildingAnything() = runBlocking {
        participants.enroll(qr("P001", "tok-1", 1))
        keys.m.clear()
        val last = runExport(controller.export(ExportMode.FULL, upload = false))
        assertTrue(last is ExportProgress.Failed)
        assertTrue(context.filesDir.list()!!.none { it.startsWith("export_tmp_") })
        assertEquals(0, db.exportRecordDao().countByEnrollment(1))
    }
    @Test
    fun customActivityCatalogIsIsolatedForBothCurrentAndHistoricalEnrollment() = runBlocking {
        val sessions = com.lab.ringcollect.core.db.repo.RoomSessionRepository(db)
        suspend fun recordCustom(name: String): com.lab.ringcollect.core.model.session.ActivityType {
            val activity = sessions.saveCustomActivity(name) ?: error("Synthetic custom activity not saved")
            val start = System.currentTimeMillis()
            val session = (sessions.insertActive(com.lab.ringcollect.core.model.session.NewSession(
                enrollmentId = db.participantDao().get()!!.enrollmentId,
                kind = com.lab.ringcollect.core.model.session.SessionKind.EXERCISE,
                activityTypeId = activity.activityTypeId,
                catalogVersion = activity.catalogVersion,
                startUtcMs = start, startTzOffsetMin = 480,
                ringProfile = com.lab.ringcollect.core.model.session.RingProfile.EXERCISE_V1,
                maxDurationMin = 180,
            )) as com.lab.ringcollect.core.model.repo.InsertSessionResult.Inserted).session
            sessions.update(session.copy(
                status = com.lab.ringcollect.core.model.session.SessionStatus.ENDED,
                endUtcMs = start + 1,
            ))
            return activity
        }
        assertTrue(participants.enroll(qr("SYN_A", "synthetic-token-A", 1)) is EnrollResult.Success)
        val ownerA = db.participantDao().get()!!.enrollmentId
        val a = recordCustom("SYN_A_ONLY")
        assertEquals(EndEnrollmentResult.Ended, participants.endEnrollment(skipExportCheck = true))
        assertTrue(participants.enroll(qr("SYN_B", "synthetic-token-B", 2)) is EnrollResult.Success)
        val ownerB = db.participantDao().get()!!.enrollmentId
        val b = recordCustom("SYN_B_ONLY")

        val missingOwn = mutableListOf<String>()
        val foreignLeaks = mutableListOf<String>()
        val decryptedOwners = mutableListOf<Long>()
        for ((owner, own, other) in listOf(Triple(ownerB, b, a), Triple(ownerA, a, b))) {
            val progress = controller.exportEnrollment(owner, upload = false).toList().last()
            assertTrue("Expected encrypted export Done, got $progress", progress is ExportProgress.Done)
            val done = progress as ExportProgress.Done
            decrypt(File(context.filesDir, "exports/${done.row.id}.rce"), if (owner == ownerA) 1 else 2).use { zip ->
                decryptedOwners += owner
                val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() }
                if (!manifest.contains(own.nameZh)) missingOwn += "$owner:manifest"
                if (manifest.contains(other.nameZh)) foreignLeaks += "$owner:manifest"
                val sessionDocs = zip.entries().asSequence().filter { it.name.endsWith("/session.json") }.map { entry ->
                    zip.getInputStream(entry).bufferedReader().use { it.readText() }
                }.joinToString("\n")
                if (!sessionDocs.contains(own.nameZh)) missingOwn += "$owner:session"
                if (sessionDocs.contains(other.nameZh)) foreignLeaks += "$owner:session"
            }
        }
        assertEquals("Both current B and historical A must be encrypted and decrypted", listOf(ownerB, ownerA), decryptedOwners)
        assertTrue("Own referenced custom name and history must remain exportable: $missingOwn", missingOwn.isEmpty())
        assertTrue("Another enrollment's custom name leaked in catalog or session metadata: $foreignLeaks", foreignLeaks.isEmpty())
    }
}
