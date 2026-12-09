package com.lab.ringcollect.feature.export

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.entity.ParticipantEntity
import com.lab.ringcollect.core.db.repo.PlainDirAttachmentFileStore
import com.lab.ringcollect.core.db.repo.RoomAttachmentRepository
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.repo.RoomSessionRepository
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.PreExportSync
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import com.lab.ringcollect.feature.export.upload.DefaultUploadPreferences
import com.lab.ringcollect.feature.export.upload.ExportUploadWorker
import com.lab.ringcollect.feature.export.upload.UploadApiClient
import com.lab.ringcollect.feature.export.upload.UploadWorkScheduler
import java.io.File
import java.time.ZoneId
import java.util.Base64
import java.util.zip.ZipFile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LocalOnlyExportTest {
    private class Keys : ResearchKeyStore {
        val saved = mutableMapOf<Long, String>()
        override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) { saved[enrollmentId] = encoded }
        override suspend fun getKeyBytes(enrollmentId: Long) = saved[enrollmentId]?.let { Base64.getUrlDecoder().decode(it) }
        override suspend fun clear(enrollmentId: Long) { saved.remove(enrollmentId) }
    }
    private class Tokens : UploadTokenStore {
        val saved = mutableMapOf<Long, String>()
        var failRead = false
        override suspend fun saveToken(enrollmentId: Long, token: String) { saved[enrollmentId] = token }
        override suspend fun getToken(enrollmentId: Long): String? {
            check(!failRead) { "synthetic token read failure" }
            return saved[enrollmentId]
        }
        override suspend fun clear(enrollmentId: Long) { saved.remove(enrollmentId) }
    }
    private lateinit var context: Context
    private lateinit var db: RingCollectDatabase
    private lateinit var keys: Keys
    private lateinit var tokens: Tokens
    private lateinit var participants: RoomParticipantRepository
    private lateinit var controller: RoomExportController
    private var saves = 0
    private var syncCalls = 0
    private var blockSync = false

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        keys = Keys(); tokens = Tokens(); participants = RoomParticipantRepository(db, tokens, keys)
        controller = RoomExportController(db, tokens, keys, ExportEncryptor(), object : ExportSaver {
            override suspend fun saveZip(zipFile: File, displayName: String): String {
                saves++
                assertTrue(zipFile.readBytes().take(3).toByteArray().contentEquals("RCE".toByteArray()))
                return "content://synthetic/$displayName"
            }
        }, UploadApiClient(), UploadWorkScheduler(context, DefaultUploadPreferences(context)), context,
            ZoneId.of("UTC"), object : PreExportSync { override suspend fun syncBeforeExport() {
                syncCalls++
                if (blockSync) kotlinx.coroutines.delay(150_000)
            } },
            RoomSessionRepository(db), RoomAttachmentRepository(db, PlainDirAttachmentFileStore(context.cacheDir)))
    }
    @After fun close() = db.close()

    private fun work(exportId: Long) = WorkManager.getInstance(context)
        .getWorkInfosForUniqueWork("${ExportUploadWorker.UNIQUE_PREFIX}$exportId").get()

    private suspend fun local() = (participants.ensureLocalEnrollment() as EnrollResult.Success).participant
    private fun configureCurrentServer() {
        db.openHelper.writableDatabase.execSQL("UPDATE participant SET serverUrl = 'https://study.invalid' WHERE id = 1")
    }
    private suspend fun exportLocally() = controller.export(ExportMode.FULL, false).toList().last() as ExportProgress.Done
    private suspend fun assertRejected() {
        val result = controller.export(ExportMode.FULL, true).toList().single() as ExportProgress.Failed
        assertEquals("未配置上传，请使用本地导出", result.message)
        assertEquals(0, saves)
        val owner = db.participantDao().get()!!.enrollmentId
        assertEquals(0, db.exportRecordDao().countByEnrollment(owner))
        assertTrue(WorkManager.getInstance(context).getWorkInfosByTag(ExportUploadWorker::class.java.name).get().isEmpty())
    }

    @Test fun combinedExportRequiresBothSourcesAndSeparateExportDoesNotAdvanceSharedCursor() = runBlocking {
        val participant = local()
        val now = System.currentTimeMillis()
        suspend fun seed(type: RingType, mac: String) {
            val device = DeviceEntity(
                ringType = type, mac = mac, serial = null, model = null, firmware = null,
                adNamePrefix = null, deviceCode = null, boundAtUtcMs = now, unboundAtUtcMs = null,
            )
            val id = db.deviceDao().insert(device)
            db.enrollmentDeviceDao().insert(
                EnrollmentDeviceEntity(participant.enrollmentId, id, type, mac, null, null, null, null, null, now, null),
            )
            db.sampleDao().insertIgnore(SampleEntity(
                deviceId = id, metric = Metric.HR, tsUtcMs = now, value = 70.0,
                value2 = null, endUtcMs = null, quality = null, source = SampleSource.RING,
                rawPacketId = null, extraJson = null, enrollmentId = participant.enrollmentId,
            ))
        }
        suspend fun samples(selection: RingExportSelection): List<String> {
            val done = controller.exportRings(selection, false).toList().last() as ExportProgress.Done
            val decoded = File(context.cacheDir, "ring-selection-$selection.zip")
            ExportEncryptor().decryptRceToZip(
                File(context.filesDir, "exports/${done.row.id}.rce"),
                decoded,
                keys.getKeyBytes(participant.enrollmentId)!!,
            )
            return ZipFile(decoded).use { zip ->
                zip.getInputStream(zip.getEntry("samples_all.csv")).bufferedReader().use { it.readLines().drop(1) }
            }
        }

        seed(RingType.XALGO, "00:00:00:00:00:01")
        val missing = controller.exportRings(RingExportSelection.BOTH, false).toList().last() as ExportProgress.Failed
        assertTrue(missing.message.contains("没有已导入的参考戒指"))
        assertEquals(0, saves)
        val unavailable = controller.exportRings(RingExportSelection.BOTH, false) {
            ReferenceReadResult.Unavailable(ReferenceUnavailableReason.RING_BUFFER_UNALIGNED_OR_RESET)
        }.toList().last() as ExportProgress.Failed
        assertEquals("RING_BUFFER_UNALIGNED_OR_RESET", unavailable.reasonCode)
        assertEquals(0, saves)
        val fallback = controller.exportRings(RingExportSelection.OWN_ONLY, false).toList().last() as ExportProgress.Done
        val decodedFallback = File(context.cacheDir, "fallback-manifest.zip")
        ExportEncryptor().decryptRceToZip(File(context.filesDir, "exports/${fallback.row.id}.rce"), decodedFallback, keys.getKeyBytes(participant.enrollmentId)!!)
        ZipFile(decodedFallback).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() }
            assertTrue(manifest.contains("RING_BUFFER_UNALIGNED_OR_RESET"))
            assertTrue(manifest.contains("unavailable"))
            assertNull(zip.getEntry("reference/events.csv"))
        }
        assertNull(db.exportRecordDao().lastRangeEndUtcMs(participant.enrollmentId))
        val direct = ReferenceReadResult.Available(validateReferenceBatch(ReferenceReadScope(participant.enrollmentId, 1),
            listOf(ReferenceEvent(1, 65, byteArrayOf(0)))))
        val directResult = controller.exportRings(RingExportSelection.BOTH, false) { direct }.toList().last() as ExportProgress.Done
        val decodedDirect = File(context.cacheDir, "ring-selection-direct.zip")
        ExportEncryptor().decryptRceToZip(
            File(context.filesDir, "exports/${directResult.row.id}.rce"),
            decodedDirect,
            keys.getKeyBytes(participant.enrollmentId)!!,
        )
        ZipFile(decodedDirect).use { zip ->
            val entry = zip.getEntry("reference/events.csv")
            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
            assertTrue(text.contains(",1,65,00,,unverified"))
            assertNull(zip.getEntry("oura/direct/oura_ring_events.zip"))
        }
        val jointCursor = db.exportRecordDao().lastRangeEndUtcMs(participant.enrollmentId)
        seed(RingType.OURA, "00:00:00:00:00:02")
        assertEquals(listOf("XALGO"), samples(RingExportSelection.OWN_ONLY).map { it.substringBefore(',') })
        assertEquals(jointCursor, db.exportRecordDao().lastRangeEndUtcMs(participant.enrollmentId))
        assertEquals(setOf("XALGO", "OURA"), samples(RingExportSelection.BOTH).map { it.substringBefore(',') }.toSet())
        assertNotNull(db.exportRecordDao().lastRangeEndUtcMs(participant.enrollmentId))
    }

    @Test fun uploadRequestWithoutServerIsRejectedBeforeSavingOrCreatingPendingRecord() = runBlocking {
        local()
        assertRejected()
    }

    @Test fun serverWithoutUsableUploadCredentialDoesNotCreatePendingExport() = runBlocking {
        val owner = local()
        configureCurrentServer()
        for (token in listOf(null, "", " ")) {
            if (token == null) tokens.saved.remove(owner.enrollmentId) else tokens.saved[owner.enrollmentId] = token
            assertRejected()
        }
    }

    @Test fun unavailableCredentialStoreFailsClosedWithoutQueueing() = runBlocking {
        local()
        configureCurrentServer()
        tokens.failRead = true
        assertRejected()
    }

    @Test fun localExportRemainsEncryptedAndDecryptsWithOnlyItsOwnLocallyStoredKey() = runBlocking {
        val owner = local()
        val done = exportLocally()
        assertEquals(UploadStatus.NONE, done.row.uploadStatus)
        assertEquals(owner.enrollmentId, done.row.enrollmentId)
        assertEquals(1, saves)
        assertTrue(work(done.row.id).isEmpty())
        val rce = File(context.filesDir, "exports/${done.row.id}.rce")
        val decoded = File(context.cacheDir, "synthetic-local-decoded.zip")
        val key = keys.getKeyBytes(owner.enrollmentId)!!
        try {
            ExportEncryptor().decryptRceToZip(rce, decoded, key)
            ZipFile(decoded).use { zip ->
                val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() }
                assertTrue(manifest.contains(owner.code))
                assertFalse(manifest.contains(keys.saved.getValue(owner.enrollmentId)))
            }
        } finally { key.fill(0); decoded.delete() }
    }

    @Test fun historicalLocalExportCannotBorrowCurrentOwnersUploadConfiguration() = runBlocking {
        val a = local()
        val done = exportLocally()
        participants.endEnrollment()
        db.participantDao().insert(ParticipantEntity(code = "SYNTHETIC-B", consentAtUtcMs = 1,
            serverUrl = "https://study.invalid", enrolledAtUtcMs = 1, enrollmentId = a.enrollmentId + 1))
        tokens.saved[a.enrollmentId + 1] = "synthetic-token-B"
        controller.retryUpload(done.row.id)
        assertEquals(UploadStatus.NONE, db.exportRecordDao().getById(done.row.id)!!.uploadStatus)
        assertTrue(work(done.row.id).isEmpty())
    }

    @Test fun historicalConfiguredOwnerCanRetryEvenWhenCurrentOwnerIsLocalOnly() = runBlocking {
        val a = local()
        configureCurrentServer()
        tokens.saved[a.enrollmentId] = "synthetic-token-A"
        val done = exportLocally()
        participants.endEnrollment()
        local()
        controller.retryUpload(done.row.id)
        assertEquals(UploadStatus.PENDING, db.exportRecordDao().getById(done.row.id)!!.uploadStatus)
        assertEquals(1, work(done.row.id).size)
    }
    @Test fun localExportDoesNotWaitForUnavailableRing() = runBlocking {
        local()
        blockSync = true
        val progress = kotlinx.coroutines.withTimeout(10_000) {
            controller.export(ExportMode.FULL, false).toList()
        }
        assertTrue(progress.last() is ExportProgress.Done)
        assertEquals(0, syncCalls)
        assertTrue(progress.none { it is ExportProgress.Running && it.stage == com.lab.ringcollect.core.model.repo.ExportStage.SYNCING })
        assertEquals(1, saves)
    }

    @Test fun referenceOnlyDoesNotRequireOwnSamplesAndDoesNotAdvanceSharedWatermark() = runBlocking {
        val owner = local()
        val now = System.currentTimeMillis()
        val id = db.deviceDao().insert(DeviceEntity(ringType = RingType.OURA, mac = "00:00:00:00:00:22", serial = null,
            model = null, firmware = null, adNamePrefix = null, deviceCode = null, boundAtUtcMs = now, unboundAtUtcMs = null))
        db.enrollmentDeviceDao().insert(EnrollmentDeviceEntity(owner.enrollmentId, id, RingType.OURA,
            "00:00:00:00:00:22", null, null, null, null, null, now, null))
        db.sampleDao().insertIgnore(SampleEntity(deviceId = id, metric = Metric.HR, tsUtcMs = now, value = 70.0,
            value2 = null, endUtcMs = null, quality = null, source = SampleSource.RING, rawPacketId = null,
            extraJson = null, enrollmentId = owner.enrollmentId))
        val result = controller.exportRings(RingExportSelection.REFERENCE_ONLY, false).toList().last()
        assertTrue("Reference-only export must not demand self-ring samples", result is ExportProgress.Done)
        val done = result as ExportProgress.Done
        assertTrue(done.row.fileName.endsWith(".rce"))
        assertNull(db.exportRecordDao().lastRangeEndUtcMs(owner.enrollmentId))
    }

    @Test fun unavailableReferenceProducesNoEmptySuccessAndNoFiles() = runBlocking {
        local()
        for (reason in ReferenceUnavailableReason.entries) {
            val result = controller.exportRings(RingExportSelection.REFERENCE_ONLY, false) {
                ReferenceReadResult.Unavailable(reason)
            }.toList().last()
            assertTrue(result is ExportProgress.Failed)
            assertEquals(reason.name, (result as ExportProgress.Failed).reasonCode)
            assertEquals(0, saves)
        }
    }

    @Test fun changedOwnerDuringReferenceReadCannotExportEitherOwnersData() = runBlocking {
        val old = local()
        val result = controller.exportRings(RingExportSelection.REFERENCE_ONLY, false) {
            participants.endEnrollment(skipExportCheck = true)
            local()
            ReferenceReadResult.Available(validateReferenceBatch(ReferenceReadScope(old.enrollmentId, 10),
                listOf(ReferenceEvent(10, 65, byteArrayOf(1)))))
        }.toList().last()
        assertTrue(result is ExportProgress.Failed)
        assertEquals(0, saves)
    }

    @Test fun historicalZeroConsentStaysSealedAndCurrentZeroCannotExport() = runBlocking {
        val pending = (participants.ensureLocalWorkspace() as EnrollResult.Success).participant
        assertTrue(controller.export(ExportMode.FULL, false).toList().last() is ExportProgress.Failed)
        participants.endEnrollment(skipExportCheck = true)
        local()
        assertTrue(controller.exportEnrollment(pending.enrollmentId, false).toList().last() is ExportProgress.Failed)
        assertEquals(0L, db.participantHistoryDao().byEnrollment(pending.enrollmentId)!!.consentAtUtcMs)
        assertEquals(0, saves)
    }

}
