package com.lab.ringcollect.feature.export

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.entity.ExportRecordEntity
import com.lab.ringcollect.core.model.PrivacyAuditLog
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import com.lab.ringcollect.feature.export.upload.DefaultUploadPreferences
import com.lab.ringcollect.feature.export.upload.ExportUploadWorker
import com.lab.ringcollect.feature.export.upload.UploadWorkScheduler
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LegacyPlainExportCleanerTest {
    private lateinit var context: Context
    private lateinit var db: RingCollectDatabase
    private lateinit var scheduler: UploadWorkScheduler
    private lateinit var root: File
    private val media = object : LegacyPublicExports {
        val files = mutableSetOf<String>()
        var reject = false
        var unavailable = false
        override fun zipCandidates(): List<String> {
            if (unavailable) throw SecurityException()
            return files.toList()
        }
        override fun removeZip(uri: String): Boolean {
            if (reject) return false
            files.remove(uri)
            return true
        }
    }
    private val logs = mutableListOf<Triple<PrivacyAuditLog.Event, Int, Int>>()
    private val audit = object : PrivacyAuditLog {
        override fun record(event: PrivacyAuditLog.Event, attempted: Int, failed: Int) { logs += Triple(event, attempted, failed) }
    }

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        root = File(context.filesDir, "cleanup-fixture").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        scheduler = UploadWorkScheduler(context, DefaultUploadPreferences(context))
    }
    @After fun close() { db.close() }
    private fun file(path: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText("synthetic source") }
    private suspend fun record(name: String, status: UploadStatus) = db.exportRecordDao().insert(ExportRecordEntity(
        createdUtcMs = 1, rangeStartUtcMs = 0, rangeEndUtcMs = 1, fileName = name,
        bytes = 1, sha256 = "unused", savedPath = "content://media/external/downloads/19",
        uploadId = null, uploadedUtcMs = null, uploadStatus = status, enrollmentId = 1,
    ))

    @Test fun removesLegacyCopiesAndOrphansCancelsUploadPreservesSourceAndRce() = runBlocking {
        val zip = file("exports/1.zip")
        val orphan = file("exports/orphan.ZIP")
        val source = file("capture/keep.zip")
        val rce = file("exports/2.rce")
        val pending = file("exports/pending_3.rce")
        val temp = file("export_tmp_crashed.zip")
        val id = record("1.zip", UploadStatus.PENDING)
        val oldRceId = record("2.rce", UploadStatus.NEEDS_REEXPORT)
        scheduler.enqueue(id, zip.absolutePath, "{}")
        scheduler.enqueue(oldRceId, rce.absolutePath, "{}")
        media.files += "content://media/external/downloads/19"
        val cleaner = LegacyPlainExportCleaner(db, scheduler, media, root, audit)
        assertEquals(0, cleaner.clean().failed)
        assertFalse(zip.exists()); assertFalse(orphan.exists()); assertFalse(temp.exists())
        assertTrue(source.exists()); assertTrue(rce.exists()); assertTrue(pending.exists())
        assertTrue(media.files.isEmpty())
        assertEquals(UploadStatus.NEEDS_REEXPORT, db.exportRecordDao().getById(id)!!.uploadStatus)
        for (exportId in listOf(id, oldRceId)) {
            val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork("${ExportUploadWorker.UNIQUE_PREFIX}$exportId").get().single()
            assertEquals(WorkInfo.State.CANCELLED, work.state)
        }
        assertEquals(0, cleaner.clean().failed)
        assertEquals(2, db.exportRecordDao().allRecords().size)
    }

    @Test fun failedDeletesRemainPresentAndRetryWithoutRestoringUploadEligibility() = runBlocking {
        val zip = file("exports/1.zip")
        val id = record("1.zip", UploadStatus.PENDING)
        media.files += "content://media/external/downloads/19"
        media.reject = true
        var reject = true
        val cleaner = LegacyPlainExportCleaner(db, scheduler, media, root, audit, delete = { if (reject) false else it.delete() })
        assertEquals(2, cleaner.clean().failed)
        assertTrue(zip.exists()); assertEquals(1, media.files.size)
        assertEquals(UploadStatus.NEEDS_REEXPORT, db.exportRecordDao().getById(id)!!.uploadStatus)
        assertEquals(2, logs.last().third)
        reject = false; media.reject = false
        assertEquals(0, cleaner.clean().failed)
        assertFalse(zip.exists()); assertTrue(media.files.isEmpty())
    }

    @Test fun inaccessiblePublicStoreIsReportedAndRetried() = runBlocking {
        media.unavailable = true
        val cleaner = LegacyPlainExportCleaner(db, scheduler, media, root, audit)
        assertEquals(1, cleaner.clean().failed)
        media.unavailable = false
        assertEquals(0, cleaner.clean().failed)
    }

    @Test fun startupCleanupWaitsForActiveExportBeforeInspectingTemporaryFiles() = runBlocking {
        val active = file("export_tmp_active.rce")
        val saved = File(root, "exports/active.rce").apply { parentFile!!.mkdirs() }
        val cleaner = LegacyPlainExportCleaner(db, scheduler, media, root, audit)
        val owner = Any()
        ExportFileGate.mutex.lock(owner)
        try {
            val task = kotlinx.coroutines.CoroutineScope(coroutineContext).async(kotlinx.coroutines.Dispatchers.IO) { cleaner.clean() }
            try {
                assertNull("cleanup must wait while export owns the temporary file", kotlinx.coroutines.withTimeoutOrNull(500) { task.await() })
                assertTrue(active.exists())
                assertTrue(active.renameTo(saved))
            } finally { ExportFileGate.mutex.unlock(owner) }
            assertEquals(0, task.await().failed)
            assertTrue(saved.exists())
        } finally { if (ExportFileGate.mutex.holdsLock(owner)) ExportFileGate.mutex.unlock(owner) }
    }

    @Test fun encryptedFileWithOldZipExtensionIsRetainedButInvalidated() = runBlocking {
        val renamed = file("exports/1.zip")
        ExportEncryptor().openEncryptingStream(renamed.outputStream(), ByteArray(32) { 2 }).use { it.write(byteArrayOf(1, 2, 3)) }
        val bytes = renamed.readBytes()
        val id = record("1.zip", UploadStatus.PENDING)
        LegacyPlainExportCleaner(db, scheduler, media, root, audit).clean()
        assertArrayEquals(bytes, renamed.readBytes())
        assertEquals(UploadStatus.NEEDS_REEXPORT, db.exportRecordDao().getById(id)!!.uploadStatus)
    }

    @Test fun plaintextWithEncryptedExtensionIsReportedOnFailedDeleteAndRetried() = runBlocking {
        val plaintext = file("export_tmp_plaintext.rce")
        var reject = true
        val cleaner = LegacyPlainExportCleaner(db, scheduler, media, root, audit,
            delete = { if (reject) false else it.delete() })
        assertEquals(1, cleaner.clean().failed)
        assertTrue(plaintext.exists())
        assertEquals(1, logs.last().third)
        reject = false
        assertEquals(0, cleaner.clean().failed)
        assertFalse(plaintext.exists())
        assertEquals(0, cleaner.clean().failed)
    }

    @Test fun interruptedEncryptedTemporaryFilesAreRetainedIncludingLegacyNames() = runBlocking {
        val rce = file("export_tmp_interrupted.rce")
        ExportEncryptor().openEncryptingStream(rce.outputStream(), ByteArray(32) { 7 }).use { it.write(byteArrayOf(6, 7)) }
        val renamed = file("export_tmp_interrupted.zip")
        ExportEncryptor().openEncryptingStream(renamed.outputStream(), ByteArray(32) { 3 }).use { it.write(byteArrayOf(4, 5)) }
        val rceBytes = rce.readBytes()
        val renamedBytes = renamed.readBytes()
        assertEquals(0, LegacyPlainExportCleaner(db, scheduler, media, root, audit).clean().failed)
        assertTrue(rce.exists()); assertTrue(renamed.exists())
        assertArrayEquals(rceBytes, rce.readBytes()); assertArrayEquals(renamedBytes, renamed.readBytes())
    }
}
