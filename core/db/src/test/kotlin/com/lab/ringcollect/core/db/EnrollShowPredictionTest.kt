package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.repo.EnrollResult
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 契约 §7：二维码 `show_cycle_prediction` 持久化到 participant（D6 WP6 第 3 条），缺省为 false。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class EnrollShowPredictionTest {

    private class MemTokenStore : UploadTokenStore {
        val tokens = mutableMapOf<Long, String>()
        override suspend fun saveToken(enrollmentId: Long, token: String) { tokens[enrollmentId] = token }
        override suspend fun getToken(enrollmentId: Long): String? = tokens[enrollmentId]
        override suspend fun clear(enrollmentId: Long) { tokens.remove(enrollmentId) }
    }

    private class MemResearchKeyStore : ResearchKeyStore {
        val keys = mutableMapOf<Long, String>()
        override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) { keys[enrollmentId] = encoded }
        override suspend fun getKeyBytes(enrollmentId: Long): ByteArray? =
            keys[enrollmentId]?.let { Base64.getUrlDecoder().decode(it) }
        override suspend fun clear(enrollmentId: Long) { keys.remove(enrollmentId) }
    }

    private lateinit var db: RingCollectDatabase
    private lateinit var repo: RoomParticipantRepository

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = RoomParticipantRepository(db, MemTokenStore(), MemResearchKeyStore())
    }

    private val testResearchKey: String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(ResearchKeyStore.AES_KEY_BYTES) { 1 })

    private fun qr(extra: String): String {
        val json = """{"v":2,"participant":"P023","server":"https://x","upload_token":"t","research_key":"$testResearchKey"$extra}"""
        return "RINGCOLLECT2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    @Test
    fun defaultsToFalseWhenFieldMissing() = runBlocking {
        val r = repo.enroll(qr("")) as EnrollResult.Success
        assertFalse(r.showCyclePrediction)
        assertFalse(repo.participant.first()!!.showCyclePrediction)
    }

    @Test
    fun persistsTrueFromQr() = runBlocking {
        val r = repo.enroll(qr(""","show_cycle_prediction":true""")) as EnrollResult.Success
        assertTrue(r.showCyclePrediction)
        assertTrue(repo.participant.first()!!.showCyclePrediction)
    }
}
