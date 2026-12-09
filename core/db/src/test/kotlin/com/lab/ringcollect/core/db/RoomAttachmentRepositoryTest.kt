package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.repo.PlainDirAttachmentFileStore
import com.lab.ringcollect.core.db.repo.AttachmentFileStore
import com.lab.ringcollect.core.db.repo.RoomAttachmentRepository
import com.lab.ringcollect.core.model.PrivacyAuditLog
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.core.model.session.AttachmentRetention
import com.lab.ringcollect.core.model.session.NewAttachment
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 附件仓库：sha256 取明文、随机路径、Q13 保留规则（导出前永不删除，导出后 7 天）。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RoomAttachmentRepositoryTest {
    private lateinit var db: RingCollectDatabase
    private lateinit var dir: File
    private lateinit var repo: RoomAttachmentRepository

    private val jpeg = ByteArray(2048) { (it * 7).toByte() }
    private val day = 24L * 3_600_000L

    @Before fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        runBlocking {
            db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(
                code = "SYNTHETIC", consentAtUtcMs = 1, serverUrl = null, enrolledAtUtcMs = 1, enrollmentId = 1,
            ))
            db.labelDao().upsert(com.lab.ringcollect.core.db.entity.UserLabelEntity(
                id = 1, type = com.lab.ringcollect.core.model.LabelType.LH_TEST,
                startUtcMs = 1000, endUtcMs = null, localDate = null, valueJson = "{}",
                createdUtcMs = 1000, updatedUtcMs = 1000, deleted = false, enrollmentId = 1,
            ))
        }
        dir = File(ctx.cacheDir, "att-test-${System.nanoTime()}").apply { mkdirs() }
        repo = RoomAttachmentRepository(db, PlainDirAttachmentFileStore(dir))
    }

    @After fun tearDown() { db.close(); dir.deleteRecursively() }

    private fun req(owner: Long = 1) = NewAttachment(
        enrollmentId = 1,
        ownerType = AttachmentOwnerType.LABEL, ownerId = owner, jpeg = jpeg, width = 640, height = 480, capturedUtcMs = 1_000,
    )

    @Test fun save_storesPlaintextHash_randomPath_andReadsBack() = runBlocking {
        val a = repo.save(req())
        assertEquals(MessageDigest.getInstance("SHA-256").digest(jpeg).joinToString("") { "%02x".format(it) }, a.sha256)
        assertEquals(2048L, a.bytes)
        assertTrue(a.exifStripped)
        assertFalse("路径不得含 id/日期等可识别信息", a.path.contains("2026") || a.path.contains("lh"))
        assertArrayEquals(jpeg, repo.readPlain(a.id))
        assertEquals(1, repo.forOwner(AttachmentOwnerType.LABEL, 1).size)
        assertEquals(0, repo.forOwner(AttachmentOwnerType.LABEL, 2).size)
        assertTrue(a.path != repo.save(req()).path)
    }

    @Test fun neverExported_isNeverPurged_evenAfterYears() = runBlocking {
        val a = repo.save(req())
        assertEquals(0, repo.purgeExpired(System.currentTimeMillis() + 3650 * day))
        assertNotNull(repo.readPlain(a.id))
        assertNull(AttachmentRetention.purgeDueAtUtcMs(a))
    }

    @Test fun afterExport_keptSevenDays_thenFileDeletedButRowStays() = runBlocking {
        val a = repo.save(req())
        repo.markExported(listOf(a.id), 10 * day)
        assertEquals(0, repo.purgeExpired(10 * day + 6 * day + 23 * 3_600_000L))
        assertNotNull(repo.readPlain(a.id))
        assertEquals(1, repo.purgeExpired(10 * day + 7 * day))
        assertNull(repo.readPlain(a.id))
        val row = repo.get(a.id)!!
        assertEquals(10 * day + 7 * day, row.purgedUtcMs)
        assertEquals(a.sha256, row.sha256) // 行与哈希保留，包里的照片仍可核对
        assertEquals(0, repo.purgeExpired(100 * day))
    }

    @Test fun markExported_isIdempotent_andKeepsFirstTime() = runBlocking {
        val a = repo.save(req())
        repo.markExported(listOf(a.id), 5 * day)
        repo.markExported(listOf(a.id), 9 * day)
        assertEquals(5 * day, repo.get(a.id)!!.exportedUtcMs)
    }

    @Test fun softDelete_keepsRowForExportAudit() = runBlocking {
        val a = repo.save(req())
        repo.softDelete(a.id)
        assertTrue(repo.get(a.id)!!.deleted)
        assertEquals(0, repo.forOwner(AttachmentOwnerType.LABEL, 1).size)
        assertEquals(1, repo.allForExport().size)
    }

    @Test fun purgeDeleteFalse_keepsPurgedNull_andRetriesNextStart() = runBlocking {
        val delegate = PlainDirAttachmentFileStore(dir)
        var fail = true
        val store = object : AttachmentFileStore by delegate {
            override fun delete(relPath: String): Boolean = if (fail) false else delegate.delete(relPath)
        }
        val subject = RoomAttachmentRepository(db, store)
        val a = subject.save(req())
        subject.markExported(listOf(a.id), 10 * day)
        assertEquals(0, subject.purgeExpired(17 * day))
        assertNull(subject.get(a.id)!!.purgedUtcMs)
        assertTrue(store.exists(a.path))
        fail = false
        assertEquals(1, subject.purgeExpired(18 * day))
        assertFalse(store.exists(a.path))
        assertEquals(18 * day, subject.get(a.id)!!.purgedUtcMs)
        assertEquals(0, subject.purgeExpired(19 * day))
    }

    @Test fun purgeDeleteThrows_continuesOtherFiles_andRetriesFailure() = runBlocking {
        val delegate = PlainDirAttachmentFileStore(dir)
        var blocked: String? = null
        val store = object : AttachmentFileStore by delegate {
            override fun delete(relPath: String): Boolean {
                if (relPath == blocked) throw java.io.IOException("synthetic failure")
                return delegate.delete(relPath)
            }
        }
        val subject = RoomAttachmentRepository(db, store)
        val a = subject.save(req())
        val b = subject.save(req())
        blocked = a.path
        subject.markExported(listOf(a.id, b.id), 10 * day)
        assertEquals(1, subject.purgeExpired(17 * day))
        assertNull(subject.get(a.id)!!.purgedUtcMs)
        assertNotNull(subject.get(b.id)!!.purgedUtcMs)
        blocked = null
        assertEquals(1, subject.purgeExpired(18 * day))
    }

    @Test fun purgeMissingFile_marksPurgedIdempotently() = runBlocking {
        val a = repo.save(req())
        repo.markExported(listOf(a.id), 10 * day)
        assertTrue(File(dir, a.path).delete())
        assertEquals(1, repo.purgeExpired(17 * day))
        assertNotNull(repo.get(a.id)!!.purgedUtcMs)
        assertEquals(0, repo.purgeExpired(18 * day))
    }

    @Test fun purgeDatabaseUpdateFailureDoesNotBlockOtherFilesAndRetries() = runBlocking {
        val a = repo.save(req())
        val b = repo.save(req())
        repo.markExported(listOf(a.id, b.id), 10 * day)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_one_purge BEFORE UPDATE OF purgedUtcMs ON attachment WHEN NEW.id = ${a.id} AND NEW.purgedUtcMs IS NOT NULL BEGIN SELECT RAISE(ABORT, 'synthetic DB fault'); END")
        assertEquals(1, repo.purgeExpired(17 * day))
        assertNull(repo.get(a.id)!!.purgedUtcMs)
        assertNotNull(repo.get(b.id)!!.purgedUtcMs)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_one_purge")
        assertEquals(1, repo.purgeExpired(18 * day))
        assertNotNull(repo.get(a.id)!!.purgedUtcMs)
    }

    @Test fun purgeFailureRecordsOnlyCountsForResearcher() = runBlocking {
        val delegate = PlainDirAttachmentFileStore(dir)
        val store = object : AttachmentFileStore by delegate {
            override fun delete(relPath: String): Boolean = false
        }
        val calls = mutableListOf<Triple<PrivacyAuditLog.Event, Int, Int>>()
        val log = object : PrivacyAuditLog {
            override fun record(event: PrivacyAuditLog.Event, attempted: Int, failed: Int) {
                calls += Triple(event, attempted, failed)
            }
        }
        val subject = RoomAttachmentRepository(db, store, log)
        val a = subject.save(req())
        subject.markExported(listOf(a.id), 10 * day)
        subject.purgeExpired(17 * day)
        assertEquals(listOf(Triple(PrivacyAuditLog.Event.ATTACHMENT_PURGE, 1, 1)), calls)
        assertNull(subject.get(a.id)!!.purgedUtcMs)
    }
}
