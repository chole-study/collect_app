package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.repo.RoomSyncIngestRepository
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.repo.EndEnrollmentResult
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.IngestBatchRequest
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** D9 第 3 条：重新扫码前结束入组，**绝不删除已采集的数据**；有未导出数据要先导出或由研究员确认跳过。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class EndEnrollmentTest {

    private class MemTokenStore : UploadTokenStore {
        val tokens = mutableMapOf<Long, String>()
        override suspend fun saveToken(enrollmentId: Long, token: String) { tokens[enrollmentId] = token }
        override suspend fun getToken(enrollmentId: Long): String? = tokens[enrollmentId]
        override suspend fun clear(enrollmentId: Long) { tokens.remove(enrollmentId) }
    }

    private class MemResearchKeyStore : ResearchKeyStore {
        val keys = mutableMapOf<Long, String>()
        override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) { keys[enrollmentId] = encoded }
        override suspend fun getKeyBytes(enrollmentId: Long): ByteArray? = keys[enrollmentId]?.let { Base64.getUrlDecoder().decode(it) }
        override suspend fun clear(enrollmentId: Long) { keys.remove(enrollmentId) }
    }

    private val testResearchKey: String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(ResearchKeyStore.AES_KEY_BYTES) { 1 })

    private val mac = "C0:2E:84:32:05:65"
    private lateinit var db: RingCollectDatabase
    private lateinit var repo: RoomParticipantRepository
    private lateinit var ingest: RoomSyncIngestRepository

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        repo = RoomParticipantRepository(db, MemTokenStore(), MemResearchKeyStore())
        ingest = RoomSyncIngestRepository(db)
    }

    @After
    fun tearDown() = db.close()

    private fun qr(code: String = "P023"): String {
        val json = """{"v":2,"participant":"$code","server":"https://x","upload_token":"t","research_key":"$testResearchKey",""" +
            """"xalgo":{"mac":"$mac","device_code":"X1"},"oura":{"serial":"OURA1","device_code":"O1"}}"""
        return "RINGCOLLECT2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    private suspend fun ingestAfterEnrollment(deviceId: Long) {
        val ts = System.currentTimeMillis() + 5_000
        val owner=db.participantDao().get()!!.enrollmentId
        val sessionId=db.syncSessionDao().insert(com.lab.ringcollect.core.db.entity.SyncSessionEntity(
            deviceId=deviceId,trigger=com.lab.ringcollect.core.model.repo.SyncTrigger.MANUAL,startedUtcMs=ts,endedUtcMs=null,
            stageReached=null,error=null,complete=false,rawCount=0,sampleCount=0,batteryPct=null,firmware=null,enrollmentId=owner,
        ))
        ingest.ingestBatch(
            IngestBatchRequest(
                sessionId = sessionId, deviceId = deviceId, enrollmentId = owner,
                rawPackets = listOf(RawPacket(deviceId = deviceId, hostUtcMs = ts, kind = "k", deviceTs = "1", payload = byteArrayOf(1), decoderVersion = "t")),
                samples = listOf(Sample(deviceId = deviceId, metric = Metric.HR, tsUtcMs = ts, value = 60.0, rawIndex = 0)),
                cursorUpdates = listOf(SyncCursor(deviceId, "history_0", "9")),
                hostUtcMs = ts,
            ),
        )
    }

    @Test
    fun notEnrolled() = runBlocking {
        assertEquals(EndEnrollmentResult.NotEnrolled, repo.endEnrollment())
    }

    @Test
    fun unexportedDataBlocksEndingUntilResearcherSkips_andNothingIsDeleted() = runBlocking {
        assertTrue(repo.enroll(qr()) is EnrollResult.Success)
        val xalgoId = db.deviceDao().findByMac(mac)!!.id
        ingestAfterEnrollment(xalgoId)

        val blocked = repo.endEnrollment()
        assertTrue(blocked is EndEnrollmentResult.ExportRequired)
        assertNotNull((blocked as EndEnrollmentResult.ExportRequired).unexportedSinceUtcMs)
        assertNotNull("enrollment still active", repo.participant.first())
        assertEquals(0, db.participantHistoryDao().count())
        assertNull(db.deviceDao().findByMac(mac)!!.unboundAtUtcMs)

        val ended = repo.endEnrollment(skipExportCheck = true)
        assertEquals(EndEnrollmentResult.Ended, ended)
        assertNull(repo.participant.first())
        val history = db.participantHistoryDao().all().single()
        assertEquals("P023", history.code)
        assertEquals("SKIPPED_BY_RESEARCHER", history.endReason)
        assertTrue(history.endedAtUtcMs >= history.enrolledAtUtcMs)
        // 设备被解绑但行还在；所有采集数据与游标一个不少
        assertTrue(db.deviceDao().getBound().isEmpty())
        assertNotNull(db.deviceDao().findByMac(mac)!!.unboundAtUtcMs)
        assertEquals(1, db.rawPacketDao().countAll())
        assertEquals(1, db.sampleDao().countAll())
        assertEquals("9", db.syncCursorDao().find(xalgoId, "history_0")!!.value)
    }

    @Test
    fun endingWithoutUnexportedDataNeedsNoConfirmation() = runBlocking {
        repo.enroll(qr())
        assertEquals(EndEnrollmentResult.Ended, repo.endEnrollment())
        assertEquals("NO_UNEXPORTED_DATA", db.participantHistoryDao().all().single().endReason)
    }

    @Test
    fun reEnrollingTheSameRingReusesTheDeviceRowAndKeepsOldData() = runBlocking {
        repo.enroll(qr("P023"))
        val firstId = db.deviceDao().findByMac(mac)!!.id
        ingestAfterEnrollment(firstId)
        repo.endEnrollment(skipExportCheck = true)

        assertTrue(repo.enroll(qr("P024")) is EnrollResult.Success)

        val again = db.deviceDao().findByMac(mac)!!
        assertEquals("同一枚戒指沿用原设备行（设备 ID 不变，旧游标与数据仍然挂在它名下）", firstId, again.id)
        assertNull(again.unboundAtUtcMs)
        assertEquals(1, db.deviceDao().getBound().count { it.mac == mac })
        assertEquals(1, db.sampleDao().countAll())
        assertEquals("9", db.syncCursorDao().find(firstId, "history_0")!!.value)
        assertEquals("P024", repo.participant.first()!!.code)
        assertEquals(1, db.participantHistoryDao().count())
    }
}
