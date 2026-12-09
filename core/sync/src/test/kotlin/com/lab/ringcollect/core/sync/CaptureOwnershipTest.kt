package com.lab.ringcollect.source.ouracapture.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class CaptureOwnershipTest {
    @Test fun newQrSerialDoesNotAuthenticateAnOldZipSource() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val db=androidx.room.Room.inMemoryDatabaseBuilder(context,com.lab.ringcollect.core.db.RingCollectDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="B",consentAtUtcMs=300,serverUrl=null,enrolledAtUtcMs=300,enrollmentId=2))
            db.participantHistoryDao().insert(com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity(code="A",consentAtUtcMs=100,serverUrl=null,enrolledAtUtcMs=100,showCyclePrediction=false,endedAtUtcMs=200,endReason="END",enrollmentId=1))
            val id=db.deviceDao().insert(com.lab.ringcollect.core.db.entity.DeviceEntity(ringType=com.lab.ringcollect.core.model.RingType.OURA,mac="00:00:00:00:00:00",serial="B-new-serial",model=null,firmware=null,adNamePrefix=null,deviceCode="B-code",boundAtUtcMs=300,unboundAtUtcMs=null))
            for ((owner,serial) in listOf(1L to "A-old-serial",2L to "B-new-serial")) db.enrollmentDeviceDao().insert(com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity(owner,id,com.lab.ringcollect.core.model.RingType.OURA,"00:00:00:00:00:00",serial,null,null,null,null,100,null))
            val index=com.lab.ringcollect.core.sync.RoomCaptureFileIndex(db,com.lab.ringcollect.core.sync.RoomOuraDeviceResolver(db))
            val oldZip=CaptureArchiveVerifier.Result.Success("old-A-manifest",listOf(CaptureArchiveVerifier.VerifiedFile("device/codex_ble/events.tsv",9,"old-A-sha","A-private".toByteArray())),9)
            val result=FileCaptureStore(context,index).saveIncremental(id,"old-A-manifest",oldZip,2)
            assertFalse("QR identity does not authenticate ZIP ownership",result.newFiles.single().exportEligible)
        } finally { db.close() }
    }

    @Test fun reactivatingOldPhysicalDeviceWithoutCurrentQrHintsDoesNotCopyOldIdentity() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val db=androidx.room.Room.inMemoryDatabaseBuilder(context,com.lab.ringcollect.core.db.RingCollectDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="B",consentAtUtcMs=300,serverUrl=null,enrolledAtUtcMs=300,enrollmentId=2))
            val id=db.deviceDao().insert(com.lab.ringcollect.core.db.entity.DeviceEntity(ringType=com.lab.ringcollect.core.model.RingType.OURA,mac="00:00:00:00:00:00",serial="A-private-serial",model=null,firmware=null,adNamePrefix=null,deviceCode="A-private-code",boundAtUtcMs=100,unboundAtUtcMs=200))
            val resolved=com.lab.ringcollect.core.sync.RoomOuraDeviceResolver(db).resolve(2)
            assertEquals(id,resolved)
            val snapshot=db.enrollmentDeviceDao().forEnrollment(2).single()
            assertNull("old serial is not a B binding hint",snapshot.serial)
            assertNull("old device code is not a B binding hint",snapshot.deviceCode)
        } finally { db.close() }
    }

    @Test fun cumulativeSourceFromAnotherOwnerIsPreservedButIneligible() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val index = InMemoryCaptureFileIndex()
        val store = FileCaptureStore(context, index)
        fun archive(content: String, sha: String) = CaptureArchiveVerifier.Result.Success(
            manifestSha256=sha, dataFiles=listOf(CaptureArchiveVerifier.VerifiedFile("device/codex_ble/events.tsv", content.toByteArray().size.toLong(), sha, content.toByteArray())),
            totalBytes=content.toByteArray().size.toLong(),
        )
        val a = store.saveIncremental(1, "ma", archive("A-private\n", "sa"), 1).newFiles.single()
        val b = store.saveIncremental(1, "mb", archive("A-private\nB-new\n", "sb"), 2).newFiles.single()
        assertEquals(1L, a.enrollmentId)
        assertTrue(a.exportEligible)
        assertEquals(2L, b.enrollmentId)
        assertFalse("A cumulative prefix must never be parsed/exported for B", b.exportEligible)
        assertNotEquals(a.localPath, b.localPath)
        assertEquals(2, index.allFiles().size)
    }
}
