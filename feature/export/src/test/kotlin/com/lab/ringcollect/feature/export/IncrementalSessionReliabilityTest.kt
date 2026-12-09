package com.lab.ringcollect.feature.export

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.*
import com.lab.ringcollect.core.db.entity.*
import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.core.model.session.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[33])
class IncrementalSessionReliabilityTest {
    private fun database(): RingCollectDatabase {
        val ctx: Context=ApplicationProvider.getApplicationContext()
        return Room.inMemoryDatabaseBuilder(ctx,RingCollectDatabase::class.java).allowMainThreadQueries().build()
    }
    private suspend fun prepare(db: RingCollectDatabase) {
        db.participantDao().insert(ParticipantEntity(code="SYNTHETIC",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,enrollmentId=1))
        db.enrollmentDeviceDao().insert(EnrollmentDeviceEntity(1,1,RingType.XALGO,"synthetic",null,null,null,null,null,1,null))
        db.exportRecordDao().insert(ExportRecordEntity(createdUtcMs=10_000_000,rangeStartUtcMs=0,rangeEndUtcMs=10_000_000,
            fileName="test.rce",bytes=1,sha256="x",savedPath=null,uploadId=null,uploadedUtcMs=null,uploadStatus=UploadStatus.NONE,enrollmentId=1))
    }
    private fun session()=CollectionSession(sessionUuid="historical",ringSessionId=1,kind=SessionKind.SLEEP,startUtcMs=2_000_000,
        endUtcMs=5_000_000,startTzOffsetMin=0,status=SessionStatus.ENDED,maxDurationMin=840,createdUtcMs=11_000_000,updatedUtcMs=11_000_000,enrollmentId=1)
    private suspend fun snapshot(db: RingCollectDatabase)=db.ownedExportSnapshot(Participant("SYNTHETIC",1,null,1,enrollmentId=1),null,ExportMode.INCREMENTAL,20_000_000)
    @Test fun backfilledCorrectedAndDeletedHistoricalSessionsFollowModificationWatermark() = runBlocking {
        val db=database()
        try {
            prepare(db)
            val s=session(); val id=db.collectionSessionDao().insert(s.toEntity())
            assertEquals(listOf("historical"),snapshot(db).sessions.map { it.sessionUuid })
            db.collectionSessionDao().update(s.copy(id=id,createdUtcMs=1,updatedUtcMs=12_000_000,note="corrected",deleted=true).toEntity())
            val deleted=snapshot(db).sessions.single()
            assertTrue(deleted.deleted);assertEquals("corrected",deleted.note)
        } finally { db.close() }
    }
    @Test fun incrementalSessionIncludesCompleteSamplesAndBothPadsBeforeWatermark() = runBlocking {
        val db=database()
        try {
            prepare(db);db.collectionSessionDao().insert(session().toEntity())
            val times=listOf(1_000_000L,3_000_000L,6_000_000L)
            for (t in times) db.sampleDao().insertIgnore(SampleEntity(1,Metric.HR,t,0,60.0,null,null,null,SampleSource.RING,null,null,1))
            assertEquals(times,snapshot(db).samples.map { it.tsUtcMs }.sorted())
            assertTrue(snapshot(db).sessions.isNotEmpty())
        } finally { db.close() }
    }
}
