package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.entity.*
import com.lab.ringcollect.core.db.repo.RoomSyncIngestRepository
import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.core.model.repo.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class StaleEnrollmentWriteTest {
    @Test fun identicalRawAndSampleKeysAreIndependentAcrossOwners_andForeignRawParentIsRejected() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        try {
            val ingest = RoomSyncIngestRepository(db)
            val rawIds = mutableListOf<Long>()
            for (owner in listOf(1L, 2L)) {
                db.participantDao().deleteAll()
                db.participantDao().insert(ParticipantEntity(code="synthetic", consentAtUtcMs=300, serverUrl=null, enrolledAtUtcMs=300, enrollmentId=owner))
                val parent=db.syncSessionDao().insert(SyncSessionEntity(deviceId=1,trigger=SyncTrigger.MANUAL,startedUtcMs=350,endedUtcMs=null,stageReached=null,error=null,complete=false,rawCount=0,sampleCount=0,batteryPct=null,firmware=null,enrollmentId=owner))
                val result=ingest.ingestBatch(IngestBatchRequest(parent,1,
                    listOf(RawPacket(deviceId=1,hostUtcMs=350,kind="same",deviceTs="1",payload=byteArrayOf(7),decoderVersion="test")),
                    listOf(Sample(deviceId=1,metric=Metric.HR,tsUtcMs=150,rawIndex=0,value=71.0)),
                    hostUtcMs=350,enrollmentId=owner,
                ))
                rawIds += result.rawPacketIds.single()
                if (owner == 2L) {
                    val bad=runCatching { ingest.ingestBatch(IngestBatchRequest(parent,1,emptyList(),
                        listOf(Sample(deviceId=1,metric=Metric.HR,tsUtcMs=151,rawPacketId=rawIds.first())),hostUtcMs=350,enrollmentId=owner)) }
                    assertTrue("raw parents cannot cross enrollments", bad.isFailure)
                }
            }
            assertNotEquals(rawIds[0],rawIds[1])
            assertEquals(2,db.sampleDao().countAll())
            assertEquals(2,db.rawPacketDao().countAll())
            assertEquals(150L,db.sampleDao().owned(2).single().tsUtcMs)
        } finally { db.close() }
    }

    @Test fun unknownOwnerLabelCannotBeWrittenAsCurrentEnrollment() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.participantDao().insert(ParticipantEntity(code="B", consentAtUtcMs=300, serverUrl=null, enrolledAtUtcMs=300, enrollmentId=2))
            val result = runCatching { com.lab.ringcollect.core.db.repo.RoomLabelRepository(db).upsert(UserLabel(
                type=LabelType.LH_TEST, startUtcMs=150, valueJson="{}", createdUtcMs=350, updatedUtcMs=350,
            )) }
            assertTrue("unknown owner cannot silently become the current person", result.isFailure)
        } finally { db.close() }
    }

    @Test fun staleBatchCannotCommitAfterChangingEnrollment() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.participantDao().insert(ParticipantEntity(code="B", consentAtUtcMs=300, serverUrl=null, enrolledAtUtcMs=300, enrollmentId=2))
            val session = db.syncSessionDao().insert(SyncSessionEntity(deviceId=1, trigger=SyncTrigger.MANUAL, startedUtcMs=150, endedUtcMs=null, stageReached=null, error=null, complete=false, rawCount=0, sampleCount=0, batteryPct=null, firmware=null, enrollmentId=1))
            val result = runCatching { RoomSyncIngestRepository(db).ingestBatch(IngestBatchRequest(
                sessionId=session, deviceId=1, rawPackets=emptyList(),
                samples=listOf(Sample(deviceId=1, metric=Metric.HR, tsUtcMs=150, value=71.0)),
                hostUtcMs=350, enrollmentId=1,
            )) }
            assertTrue("old owner batch must be rejected before ACK", result.isFailure)
            assertEquals(0, db.sampleDao().countAll())
            assertEquals(1L, db.syncSessionDao().get(session)!!.enrollmentId)
        } finally { db.close() }
    }
}
