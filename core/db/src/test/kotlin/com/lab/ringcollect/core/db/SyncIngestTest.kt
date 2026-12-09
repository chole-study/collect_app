package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.repo.RoomSyncIngestRepository
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.repo.IngestBatchRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SyncIngestTest {

    private lateinit var db: RingCollectDatabase
    private lateinit var ingest: RoomSyncIngestRepository

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ingest = RoomSyncIngestRepository(db)
        runBlocking {
            db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="SYNTHETIC",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,enrollmentId=1))
            for (id in listOf(1L,10L)) db.syncSessionDao().insert(com.lab.ringcollect.core.db.entity.SyncSessionEntity(
                id=id,deviceId=1,trigger=com.lab.ringcollect.core.model.repo.SyncTrigger.MANUAL,startedUtcMs=1,endedUtcMs=null,
                stageReached=null,error=null,complete=false,rawCount=0,sampleCount=0,batteryPct=null,firmware=null,enrollmentId=1,
            ))
        }
    }

    @Test
    fun duplicateIngestIsIdempotent() = runBlocking {
        val request = batchRequest()
        val first = ingest.ingestBatch(request)
        val second = ingest.ingestBatch(request)
        assertEquals(1, first.insertedRawCount)
        assertEquals(1, first.insertedSampleCount)
        assertEquals(0, second.insertedRawCount)
        assertEquals(0, second.insertedSampleCount)
        assertEquals(1, db.rawPacketDao().countAll())
        assertEquals(1, db.sampleDao().countAll())
    }

    @Test
    fun rawIndexBackfillsSampleForeignKey() = runBlocking {
        val result = ingest.ingestBatch(batchRequest())
        assertEquals(1, result.rawPacketIds.size)
        val samples = db.sampleDao().listInRange(0, Long.MAX_VALUE)
        assertEquals(1, samples.size)
        assertEquals(result.rawPacketIds[0], samples[0].rawPacketId)
    }

    @Test
    fun transactionRollsBackOnFailure() {
        val raw = RawPacket(
            deviceId = 1, hostUtcMs = 1, kind = "k", payload = byteArrayOf(1),
            decoderVersion = "t",
        )
        val badSample = Sample(deviceId = 1, metric = Metric.HR, tsUtcMs = 1, seq = 0, rawIndex = 99)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                ingest.ingestBatch(
                    IngestBatchRequest(
                        sessionId = 1, deviceId = 1, rawPackets = listOf(raw),
                        samples = listOf(badSample), hostUtcMs = 1,
                        enrollmentId = 1,
                    ),
                )
            }
        }
        runBlocking {
            assertEquals(0, db.rawPacketDao().countAll())
        }
    }

    @Test
    fun cursorUpdatedInSameBatch() = runBlocking {
        ingest.ingestBatch(
            batchRequest().copy(
                cursorUpdates = listOf(SyncCursor(1, "history_hr", "42")),
            ),
        )
        val cursors = db.syncCursorDao().forDevice(1)
        assertEquals(1, cursors.size)
        assertEquals("42", cursors[0].value)
    }

    @Test
    fun ackedCursorIsKeptAndRecordedSeparately() = runBlocking {
        // 首批：persisted=42，尚未确认
        ingest.ingestBatch(batchRequest().copy(cursorUpdates = listOf(SyncCursor(1, "history_hr", "42"))))
        assertEquals(null, db.syncCursorDao().find(1, "history_hr")!!.ackedValue)
        // 同步完成后记录 acked=42
        ingest.recordAckedCursors(listOf(SyncCursor(1, "history_hr", "42", ackedValue = "42")), 200, 1)
        // 下一批 persisted=60、未携带 acked：acked 保持 42，不被清空，persisted 前进
        ingest.ingestBatch(batchRequest().copy(cursorUpdates = listOf(SyncCursor(1, "history_hr", "60"))))
        val c = db.syncCursorDao().find(1, "history_hr")!!
        assertEquals("60", c.value)
        assertEquals("42", c.ackedValue)
    }

    @Test
    fun ackedForUnknownCursorDoesNotCreateRow() = runBlocking {
        ingest.recordAckedCursors(listOf(SyncCursor(1, "history_x", "5", ackedValue = "5")), 1, 1)
        assertEquals(0, db.syncCursorDao().forDevice(1).size)
    }

    private fun batchRequest() = IngestBatchRequest(
        enrollmentId = 1,
        sessionId = 10,
        deviceId = 1,
        rawPackets = listOf(
            RawPacket(deviceId = 1, hostUtcMs = 100, kind = "cmd", deviceTs = "1", payload = byteArrayOf(9, 9), decoderVersion = "v1"),
        ),
        samples = listOf(
            Sample(deviceId = 1, metric = Metric.HR, tsUtcMs = 100, value = 72.0, rawIndex = 0),
        ),
        hostUtcMs = 100,
    )
}
