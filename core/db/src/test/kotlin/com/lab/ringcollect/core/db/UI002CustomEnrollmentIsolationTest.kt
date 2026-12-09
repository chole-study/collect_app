package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.repo.RoomSessionRepository
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.repo.EndEnrollmentResult
import com.lab.ringcollect.core.model.repo.EnrollResult
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A/B are synthetic; this tests the same enroll/end/re-enroll path used by the app. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class UI002CustomEnrollmentIsolationTest {
    private class MemTokens : UploadTokenStore {
        private val rows = mutableMapOf<Long, String>()
        override suspend fun saveToken(enrollmentId: Long, token: String) { rows[enrollmentId] = token }
        override suspend fun getToken(enrollmentId: Long) = rows[enrollmentId]
        override suspend fun clear(enrollmentId: Long) { rows.remove(enrollmentId) }
    }
    private class MemKeys : ResearchKeyStore {
        private val rows = mutableMapOf<Long, String>()
        override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) { rows[enrollmentId] = encoded }
        override suspend fun getKeyBytes(enrollmentId: Long) = rows[enrollmentId]?.let { Base64.getUrlDecoder().decode(it) }
        override suspend fun clear(enrollmentId: Long) { rows.remove(enrollmentId) }
    }
    private lateinit var db: RingCollectDatabase
    private lateinit var sessions: RoomSessionRepository
    private lateinit var participants: RoomParticipantRepository

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        sessions = RoomSessionRepository(db)
        participants = RoomParticipantRepository(db, MemTokens(), MemKeys())
    }
    @After fun tearDown() = db.close()

    private fun qr(name: String): String {
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(ResearchKeyStore.AES_KEY_BYTES) { 7 })
        val json = """{"v":2,"participant":"$name","server":"https://synthetic.invalid","upload_token":"synthetic-only","research_key":"$key"}"""
        return "RINGCOLLECT2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    @Test fun customFromPriorEnrollmentIsNotListedForNewParticipant() = runBlocking {
        assertTrue(participants.enroll(qr("SYN_A")) is EnrollResult.Success)
        val a = sessions.saveCustomActivity("SYN_A_ONLY") ?: error("A custom was not saved")
        assertTrue(sessions.activityCatalog().any { it.activityTypeId == a.activityTypeId && it.nameZh == a.nameZh })
        assertEquals(EndEnrollmentResult.Ended, participants.endEnrollment(skipExportCheck = true))
        assertTrue(participants.enroll(qr("SYN_B")) is EnrollResult.Success)
        val visible = sessions.activityCatalog()
        assertFalse("B must not see A custom activity", visible.any {
            it.catalogVersion == a.catalogVersion && it.activityTypeId == a.activityTypeId
        })
        assertFalse(visible.any { it.nameZh == "SYN_A_ONLY" })
        assertTrue("Shared built-in types remain visible", visible.any { it.activityTypeId == 1 })
    }

    @Test fun newParticipantCannotRetireAnotherEnrollmentsCustom() = runBlocking {
        assertTrue(participants.enroll(qr("SYN_A")) is EnrollResult.Success)
        val a = sessions.saveCustomActivity("SYN_A_ONLY") ?: error("A custom was not saved")
        assertEquals(EndEnrollmentResult.Ended, participants.endEnrollment(skipExportCheck = true))
        assertTrue(participants.enroll(qr("SYN_B")) is EnrollResult.Success)
        assertFalse("B cannot mutate A custom through a known id", sessions.retireCustomActivity(a.activityTypeId))
        val stored = db.activityTypeDao().all().single {
            it.catalogVersion == a.catalogVersion && it.activityTypeId == a.activityTypeId
        }
        assertEquals("Foreign retirement must leave original history untouched", a.deprecatedInVersion, stored.deprecatedInVersion)
    }
}
