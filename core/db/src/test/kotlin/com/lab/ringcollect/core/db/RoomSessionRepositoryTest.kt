package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.repo.RoomSessionRepository
import com.lab.ringcollect.core.model.repo.InsertSessionResult
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.RingProfile
import com.lab.ringcollect.core.model.session.NewSession
import com.lab.ringcollect.core.model.session.RingMarkKind
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import com.lab.ringcollect.core.model.session.SessionFlags
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionStatus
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RoomSessionRepositoryTest {
    private lateinit var db: RingCollectDatabase
    private lateinit var repo: RoomSessionRepository

    private val h = 3_600_000L

    @Before fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        repo = RoomSessionRepository(db)
        runBlocking {
            db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="SYNTHETIC",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,enrollmentId=1))
            db.enrollmentDeviceDao().insert(com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity(1,1,com.lab.ringcollect.core.model.RingType.XALGO,"synthetic",null,null,null,null,null,1,null))
        }
    }

    @After fun tearDown() = db.close()

    private fun sleep(start: Long) = NewSession(
        enrollmentId = 1,
        kind = SessionKind.SLEEP, startUtcMs = start, startTzOffsetMin = 480, maxDurationMin = 840,
        flags = setOf(SessionFlags.RING_MARK_UNSUPPORTED),
    )

    @Test fun insertActive_assignsDistinctNonzeroU32RingSessionIds_andUuid() = runBlocking {
        val a = (repo.insertActive(sleep(1000)) as InsertSessionResult.Inserted).session
        assertTrue(a.ringSessionId >= 1)
        assertTrue(a.sessionUuid.length >= 32)
        assertEquals(SessionStatus.ACTIVE, a.status)
        assertEquals(setOf(SessionFlags.RING_MARK_UNSUPPORTED), repo.get(a.id)!!.flags)
        repo.update(a.copy(status = SessionStatus.ENDED, endUtcMs = 2000))
        val b = (repo.insertActive(sleep(3000)) as InsertSessionResult.Inserted).session
        assertTrue(b.ringSessionId in 1..0xffffffffL)
        assertTrue(a.ringSessionId != b.ringSessionId)
    }

    @Test fun onlyOneActiveAtATime() = runBlocking {
        repo.insertActive(sleep(1000))
        val second = repo.insertActive(sleep(2000))
        assertTrue(second is InsertSessionResult.ActiveExists)
        assertEquals(1, repo.allForExport().size)
    }

    @Test fun observeActive_followsLifecycle() = runBlocking {
        assertNull(repo.observeActive().first())
        val a = (repo.insertActive(sleep(1000)) as InsertSessionResult.Inserted).session
        assertEquals(a.id, repo.observeActive().first()?.id)
        repo.update(a.copy(status = SessionStatus.ENDED, endUtcMs = 5000))
        assertNull(repo.observeActive().first())
        assertEquals(1, repo.observeRecent(10).first().size)
    }

    @Test fun insertFinished_rejectsOverlap() = runBlocking {
        val a = (repo.insertActive(sleep(10 * h)) as InsertSessionResult.Inserted).session
        repo.update(a.copy(status = SessionStatus.ENDED, endUtcMs = 18 * h))
        val ended = repo.get(a.id)!!
        val overlapping = ended.copy(id = 0, ringSessionId = 0, sessionUuid = "x", startUtcMs = 15 * h, endUtcMs = 20 * h)
        assertTrue(repo.insertFinished(overlapping) is InsertSessionResult.Overlaps)
        val free = ended.copy(id = 0, ringSessionId = 0, sessionUuid = "y", startUtcMs = 20 * h, endUtcMs = 22 * h)
        val ok = repo.insertFinished(free)
        assertTrue(ok is InsertSessionResult.Inserted)
        assertEquals(2, repo.allForExport().size)
    }

    @Test fun ringMarks_upsertIsIdempotentByDeviceAndSeq() = runBlocking {
        val m = RingSessionMarkRecord(
            enrollmentId = 1,
            deviceId = 1, recordSeq = 10, ringTsS = 1000, markKind = RingMarkKind.START, sessionKind = SessionKind.SLEEP,
            ringSessionId = 7, activityTypeId = null, userTsS = 990, endReason = null, flags = 0,
        )
        repo.upsertRingMarks(listOf(m))
        repo.upsertRingMarks(listOf(m.copy(ringTsS = 1001)))
        repo.upsertRingMarks(listOf(m.copy(recordSeq = 11, markKind = RingMarkKind.END, endReason = 0)))
        val all = repo.ringMarks()
        assertEquals(2, all.size)
        assertEquals(1001L, all.first { it.recordSeq == 10L }.ringTsS)
    }

    @Test fun pendingMarkSessions_listsOnlyThoseWaitingForTheRing() = runBlocking {
        val a = (repo.insertActive(sleep(1000)) as InsertSessionResult.Inserted).session
        repo.update(a.copy(ringMarkStartState = RingMarkState.PENDING))
        assertEquals(listOf(a.id), repo.pendingMarkSessions().map { it.id })
        repo.update(a.copy(ringMarkStartState = RingMarkState.ACKED))
        assertEquals(0, repo.pendingMarkSessions().size)
    }

    @Test fun activityCatalog_isSeededOnce_andMatchesBuiltIn() = runBlocking {
        val first = repo.activityCatalog()
        val second = repo.activityCatalog()
        assertEquals(ActivityCatalogV1.all.size + ActivityCatalogV2.all.size, first.size)
        assertEquals(first.size, second.size)
        val walk = first.first { it.catalogVersion == ActivityCatalogV1.VERSION && it.activityTypeId == 1 }
        assertEquals(ActivityCatalogV1.find(1)!!.nameZh, walk.nameZh)
        assertEquals(ActivityCatalogV1.VERSION, walk.catalogVersion)
        val v2 = first.filter { it.catalogVersion == ActivityCatalogV2.VERSION && it.activityTypeId <= 34 }
        assertEquals(34, v2.size)
        for (id in 1..12) {
            assertEquals(ActivityCatalogV1.find(id)!!.nameZh, v2.first { it.activityTypeId == id }.nameZh)
        }
        assertEquals(false, v2.first { it.activityTypeId == 12 }.v1Enabled)
        assertEquals(false, v2.first { it.activityTypeId == 6 }.pickerListed)
    }

    @Test fun customActivity_roundTrips_andRetireKeepsTheSession() = runBlocking {
        val saved = repo.saveCustomActivity("夜跑") ?: error("自定义活动没有写入")
        assertEquals(ActivityCatalogV2.CUSTOM_ID_MIN, saved.activityTypeId)
        assertEquals(ActivityCatalogV2.VERSION, saved.catalogVersion)
        val session = (repo.insertActive(
            NewSession(
                enrollmentId = 1,
                kind = SessionKind.EXERCISE, activityTypeId = saved.activityTypeId, catalogVersion = saved.catalogVersion,
                startUtcMs = 1_000, startTzOffsetMin = 480, ringProfile = RingProfile.EXERCISE_V1, maxDurationMin = 180,
            ),
        ) as InsertSessionResult.Inserted).session
        assertTrue(repo.retireCustomActivity(saved.activityTypeId))
        assertEquals(false, repo.retireCustomActivity(1))
        assertEquals(saved.activityTypeId, repo.get(session.id)!!.activityTypeId)
        val row = repo.activityCatalog().first { it.activityTypeId == saved.activityTypeId }
        assertEquals("夜跑", row.nameZh)
        assertEquals(ActivityCatalogV2.VERSION, row.deprecatedInVersion)
        assertEquals(null, repo.saveCustomActivity("  "))
        val next = repo.saveCustomActivity("夜跑") ?: error("第二条自定义活动没有写入")
        assertEquals(saved.activityTypeId + 1, next.activityTypeId)
        assertEquals(ActivityCatalogV1.all.size + ActivityCatalogV2.all.size + 2, repo.activityCatalog().size)
    }
    @Test fun endedUnknownSleepStopsBlockingAtFourteenHours() = runBlocking {
        val a = (repo.insertActive(sleep(10 * h)) as InsertSessionResult.Inserted).session
        repo.update(a.copy(status = SessionStatus.ENDED_ASSUMED))
        val within = a.copy(id=0, ringSessionId=0, sessionUuid="within", startUtcMs=23*h, endUtcMs=24*h, status=SessionStatus.ENDED)
        assertTrue(repo.insertFinished(within) is InsertSessionResult.Overlaps)
        val after = within.copy(sessionUuid="after", startUtcMs=24*h, endUtcMs=25*h)
        assertTrue(repo.insertFinished(after) is InsertSessionResult.Inserted)
        assertTrue("end_window_capped" in repo.get(a.id)!!.flags)
    }
    @Test fun endedUnknownExerciseStopsBlockingAtSixHoursButActiveDoesNot() = runBlocking {
        val a = (repo.insertActive(sleep(10*h).copy(kind=SessionKind.EXERCISE, maxDurationMin=360)) as InsertSessionResult.Inserted).session
        val later = a.copy(id=0, ringSessionId=0, sessionUuid="later", startUtcMs=20*h, endUtcMs=21*h, status=SessionStatus.ENDED)
        assertTrue(repo.insertFinished(later) is InsertSessionResult.Overlaps)
        repo.update(a.copy(status=SessionStatus.ENDED_ASSUMED))
        assertTrue(repo.insertFinished(later) is InsertSessionResult.Inserted)
    }
    @Test fun endedUnknownCandidateUsesItsBoundedWindowForOverlap() = runBlocking {
        val later = (repo.insertActive(sleep(20*h)) as InsertSessionResult.Inserted).session
        repo.update(later.copy(status=SessionStatus.ENDED,endUtcMs=21*h))
        val unknown=later.copy(id=0,ringSessionId=0,sessionUuid="unknown-candidate",status=SessionStatus.ENDED_ASSUMED,startUtcMs=10*h,endUtcMs=null)
        assertTrue(repo.insertFinished(unknown) is InsertSessionResult.Overlaps)
    }

}
