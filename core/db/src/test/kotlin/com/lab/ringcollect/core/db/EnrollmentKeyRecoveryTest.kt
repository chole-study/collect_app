package com.lab.ringcollect.core.db

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.ParticipantEntity
import com.lab.ringcollect.core.db.entity.RawPacketEntity
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.security.AndroidResearchKeyStore
import com.lab.ringcollect.core.db.security.AndroidUploadTokenStore
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.EnrollFailure
import com.lab.ringcollect.core.model.repo.EnrollResult
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** D16 #3 / ARCH #4: recovery changes credentials only, never the existing enrollment. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class EnrollmentKeyRecoveryTest {
    private class MemKeyStore : ResearchKeyStore {
        val keys = mutableMapOf<Long, String>()
        val durableKeys = mutableMapOf<Long, String>()
        var failSave = false
        var failAfterCaching = false
        var lastRead: ByteArray? = null
        var entered: CompletableDeferred<Unit>? = null
        var release: CompletableDeferred<Unit>? = null
        var beforeSave: (suspend () -> Unit)? = null
        override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) {
            entered?.complete(Unit)
            beforeSave?.invoke()
            release?.await()
            check(!failSave) { "synthetic-storage-error" }
            keys[enrollmentId] = encoded
            check(!failAfterCaching) { "synthetic-storage-error" }
            durableKeys[enrollmentId] = encoded
        }
        override suspend fun getKeyBytes(enrollmentId: Long): ByteArray? =
            keys[enrollmentId]?.let { Base64.getUrlDecoder().decode(it) }.also { lastRead = it }
        override suspend fun clear(enrollmentId: Long) { keys.remove(enrollmentId) }
    }

    private class MemTokenStore : UploadTokenStore {
        val tokens = mutableMapOf<Long, String>()
        var failSave = false
        override suspend fun saveToken(enrollmentId: Long, token: String) {
            check(!failSave) { "synthetic-storage-error" }
            tokens[enrollmentId] = token
        }
        override suspend fun getToken(enrollmentId: Long): String? = tokens[enrollmentId]
        override suspend fun clear(enrollmentId: Long) { tokens.remove(enrollmentId) }
    }

    private lateinit var context: Context
    private lateinit var db: RingCollectDatabase
    private lateinit var keyStore: MemKeyStore
    private lateinit var tokenStore: MemTokenStore
    private lateinit var repo: RoomParticipantRepository
    private val expectedKey = ByteArray(32) { 11 }
    private val mac = "00:11:22:33:44:55"

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java)
            .allowMainThreadQueries().build()
        keyStore = MemKeyStore()
        tokenStore = MemTokenStore()
        repo = RoomParticipantRepository(db, tokenStore, keyStore)
    }

    @After fun tearDown() = db.close()

    private fun encodeJson(json: String) = "RINGCOLLECT2:" +
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())

    private fun qr(code: String = "FAKE01", server: String = "https://study.invalid",
        key: ByteArray = expectedKey, extra: String = ""): String {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        return encodeJson("""{"v":2,"participant":"$code","server":"$server","upload_token":"fake-token","research_key":"$encoded"$extra}""")
    }

    private suspend fun oldEnrollment(): ParticipantEntity {
        val old = ParticipantEntity(code = "FAKE01", consentAtUtcMs = 100,
            serverUrl = "https://study.invalid", enrolledAtUtcMs = 200,
            showCyclePrediction = true, enrollmentId = 0)
        db.participantDao().insert(old)
        val device = db.deviceDao().insert(DeviceEntity(ringType = RingType.XALGO, mac = mac,
            serial = null, model = null, firmware = null, adNamePrefix = null,
            deviceCode = "old", boundAtUtcMs = 200, unboundAtUtcMs = null))
        db.rawPacketDao().insertIgnore(RawPacketEntity(deviceId = device, sessionId = 1,
            hostUtcMs = 300, kind = "fake", deviceTs = "1", deviceTsUtcMs = 300,
            payload = byteArrayOf(1), decodedJson = null, decoderVersion = "test"))
        return old
    }

    @Test fun sameParticipantRestoresKeyWithoutReplacingEnrollment() = runBlocking {
        val before = oldEnrollment()
        val devices = db.deviceDao().getAll()
        val packets = db.rawPacketDao().listForExport(devices.single().id, 0, 1000)
        val recovered = repo.enroll(qr(extra = ""","xalgo":{"mac":"$mac","device_code":"new"}"""))
        assertTrue(recovered is EnrollResult.Success)
        assertEquals(before, db.participantDao().get())
        assertEquals(0, db.participantHistoryDao().all().size)
        assertEquals(devices, db.deviceDao().getAll())
        assertEquals(packets, db.rawPacketDao().listForExport(devices.single().id, 0, 1000))
        assertEquals(before.toModel(), (recovered as EnrollResult.Success).participant)
        assertTrue(recovered.showCyclePrediction)
        assertNull(recovered.xalgoDeviceCode)
        assertArrayEquals(expectedKey, keyStore.getKeyBytes(before.enrollmentId))
        assertEquals("fake-token", tokenStore.getToken(before.enrollmentId))
    }

    @Test fun differentParticipantCannotReplaceActiveEnrollment() = runBlocking {
        val before = oldEnrollment()
        val result = repo.enroll(qr(code = "FAKE02"))
        assertEquals(EnrollFailure.ALREADY_ENROLLED, (result as EnrollResult.Failure).reason)
        assertEquals(before, db.participantDao().get())
        assertEquals(0, db.participantHistoryDao().count())
        assertTrue(keyStore.keys.isEmpty())
        assertTrue(tokenStore.tokens.isEmpty())
    }

    @Test fun differentKeyCannotOverwriteExistingEnrollmentKey() = runBlocking {
        val before = oldEnrollment()
        keyStore.saveKeyBase64Url(0, Base64.getUrlEncoder().encodeToString(expectedKey))
        tokenStore.saveToken(0, "original-token")
        assertTrue(repo.enroll(qr(key = ByteArray(32) { 22 })) is EnrollResult.Failure)
        assertEquals(before, db.participantDao().get())
        assertArrayEquals(expectedKey, keyStore.getKeyBytes(0))
        assertEquals("original-token", tokenStore.getToken(0))
    }

    @Test fun sameKeyRecoveryIsIdempotentAndWipesTemporaryReadBuffer() = runBlocking {
        oldEnrollment()
        keyStore.saveKeyBase64Url(0, Base64.getUrlEncoder().encodeToString(expectedKey))
        assertTrue(repo.enroll(qr()) is EnrollResult.Success)
        assertArrayEquals(ByteArray(32), keyStore.lastRead)
        assertTrue(repo.enroll(qr()) is EnrollResult.Success)
        assertEquals(0, db.participantHistoryDao().count())
    }

    @Test fun differentServerCannotChangeExistingEnrollment() = runBlocking {
        val before = oldEnrollment()
        assertTrue(repo.enroll(qr(server = "https://other.invalid")) is EnrollResult.Failure)
        assertEquals(before, db.participantDao().get())
        assertTrue(keyStore.keys.isEmpty())
        assertTrue(tokenStore.tokens.isEmpty())
    }

    @Test fun malformedQrLeavesEnrollmentUntouched() = runBlocking {
        val before = oldEnrollment()
        val malformed = listOf("not-a-qr", encodeJson("[]"),
            encodeJson("""{"v":{},"participant":"FAKE01"}"""),
            qr(extra = ""","oura":{"serial":{},"device_code":"01"}"""),
            qr(extra = ""","xalgo":[]"""), qr(extra = ""","show_cycle_prediction":{}"""))
        for (payload in malformed) {
            val result = repo.enroll(payload) as EnrollResult.Failure
            assertEquals(EnrollFailure.INVALID_FORMAT, result.reason)
            assertFalse(result.message.contains(payload))
        }
        assertEquals(before, db.participantDao().get())
        assertTrue(keyStore.keys.isEmpty())
        assertTrue(tokenStore.tokens.isEmpty())
    }

    @Test fun malformedNestedDeviceCannotPartiallyPublishNewEnrollment() = runBlocking {
        assertTrue(repo.enroll(qr(extra = ""","oura":{"serial":{},"device_code":"01"}""")) is EnrollResult.Failure)
        assertNull(db.participantDao().get())
        assertTrue(db.deviceDao().getAll().isEmpty())
        assertTrue(keyStore.keys.isEmpty())
        assertTrue(tokenStore.tokens.isEmpty())
    }

    @Test fun keyStoreFailureDoesNotPublishNewEnrollment() = runBlocking {
        keyStore.failSave = true
        val result = repo.enroll(qr()) as EnrollResult.Failure
        assertFalse(result.message.contains("synthetic-storage-error"))
        assertNull(db.participantDao().get())
        assertTrue(db.deviceDao().getAll().isEmpty())
    }

    @Test fun tokenStoreFailureDoesNotPublishNewEnrollment() = runBlocking {
        tokenStore.failSave = true
        assertTrue(repo.enroll(qr()) is EnrollResult.Failure)
        assertNull(db.participantDao().get())
        assertTrue(db.deviceDao().getAll().isEmpty())
        tokenStore.failSave = false
        assertTrue(repo.enroll(qr()) is EnrollResult.Success)
    }

    @Test fun failedRecoveryLeavesBusinessDataUntouchedAndCanRetry() = runBlocking {
        val before = oldEnrollment()
        keyStore.failSave = true
        assertTrue(repo.enroll(qr()) is EnrollResult.Failure)
        assertEquals(before, db.participantDao().get())
        assertEquals(1, db.rawPacketDao().countAll())
        keyStore.failSave = false
        assertTrue(repo.enroll(qr()) is EnrollResult.Success)
        assertEquals(before, db.participantDao().get())
    }

    @Test fun recoveryRetryPersistsKeyEvenWhenFailedCommitLeftCachedValue() = runBlocking {
        val before = oldEnrollment()
        tokenStore.saveToken(0, "fake-token")
        keyStore.failAfterCaching = true
        assertTrue(repo.enroll(qr()) is EnrollResult.Failure)
        keyStore.failAfterCaching = false
        assertTrue(repo.enroll(qr()) is EnrollResult.Success)
        // Simulate process restart: values from an unsuccessful commit disappear.
        keyStore.keys.clear()
        keyStore.keys.putAll(keyStore.durableKeys)
        assertArrayEquals(expectedKey, keyStore.getKeyBytes(0))
        assertEquals(before, db.participantDao().get())
    }

    @Test fun partialRecoveryRetryUsesQrTokenInsteadOfStaleExistingToken() = runBlocking {
        val before = oldEnrollment()
        tokenStore.saveToken(0, "fake-stale-token")
        tokenStore.failSave = true
        assertTrue(repo.enroll(qr()) is EnrollResult.Failure)
        tokenStore.failSave = false
        assertTrue(repo.enroll(qr()) is EnrollResult.Success)
        assertEquals("fake-token", tokenStore.getToken(0))
        assertEquals(before, db.participantDao().get())
    }

    @Test fun databaseFailureRollsBackParticipantAndDevicePublication() = runBlocking {
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_device BEFORE INSERT ON device BEGIN SELECT RAISE(ABORT, 'synthetic-db-error'); END""")
        val result = repo.enroll(qr(extra = ""","xalgo":{"mac":"$mac","device_code":"01"}""")) as EnrollResult.Failure
        assertFalse(result.message.contains("synthetic-db-error"))
        assertNull(db.participantDao().get())
        assertTrue(db.deviceDao().getAll().isEmpty())
    }

    @Test fun concurrentNewEnrollmentsPublishOnlyOneIdentity() = runBlocking {
        keyStore.entered = CompletableDeferred()
        keyStore.release = CompletableDeferred()
        keyStore.beforeSave = { assertNull("credentials must be durable before publication", db.participantDao().get()) }
        val first = async(Dispatchers.Default) { repo.enroll(qr()) }
        keyStore.entered!!.await()
        val second = async(Dispatchers.Default) { repo.enroll(qr(code = "FAKE02", key = ByteArray(32) { 22 })) }
        keyStore.release!!.complete(Unit)
        val results = listOf(first, second).awaitAll()
        assertEquals(1, results.count { it is EnrollResult.Success })
        assertEquals("FAKE01", db.participantDao().get()!!.code)
        assertArrayEquals(expectedKey, keyStore.getKeyBytes(db.participantDao().get()!!.enrollmentId))
        assertEquals(0, db.participantHistoryDao().count())
    }

    @Test fun concurrentRecoveryCannotOverwriteFirstRecoveredKey() = runBlocking {
        val before = oldEnrollment()
        val results = listOf(expectedKey, ByteArray(32) { 22 }).map { key ->
            async(Dispatchers.Default) { repo.enroll(qr(key = key)) }
        }.awaitAll()
        assertEquals(1, results.count { it is EnrollResult.Success })
        assertEquals(before, db.participantDao().get())
        assertEquals(0, db.participantHistoryDao().count())
    }

    // Robolectric has no Android Keystore provider. Replace only encrypted preference creation;
    // execute the production store's real lookup/write methods against Android preferences.
    private fun injectPrefs(store: Any, prefs: SharedPreferences) {
        store.javaClass.getDeclaredField("prefs\$delegate").apply { isAccessible = true }
            .set(store, lazyOf(prefs))
    }

    @Test fun failedCredentialCommitIsReportedByBothAndroidStores() = runBlocking {
        val prefs = context.getSharedPreferences("fake-failed-commit", Context.MODE_PRIVATE)
        val failedPrefs = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val delegate = prefs.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        delegate.putString(key, value)
                        return this
                    }
                    override fun commit() = false
                }
            }
        }
        val keys = AndroidResearchKeyStore(context).also { injectPrefs(it, failedPrefs) }
        val tokens = AndroidUploadTokenStore(context).also { injectPrefs(it, failedPrefs) }
        var keyFailed = false
        var tokenFailed = false
        try { keys.saveKeyBase64Url(1, Base64.getUrlEncoder().encodeToString(expectedKey)) }
        catch (_: IllegalStateException) { keyFailed = true }
        try { tokens.saveToken(1, "fake-token") }
        catch (_: IllegalStateException) { tokenFailed = true }
        assertTrue("failed durable key save must throw", keyFailed)
        assertTrue("failed durable token save must throw", tokenFailed)
    }

    @Test fun legacyGlobalCredentialsAreNotUsedForAnotherEnrollment() = runBlocking {
        val prefs = context.getSharedPreferences("fake-legacy", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("research_key", Base64.getUrlEncoder().encodeToString(expectedKey))
            .putString("upload_token", "fake-legacy-token").commit()
        val keys = AndroidResearchKeyStore(context).also { injectPrefs(it, prefs) }
        val tokens = AndroidUploadTokenStore(context).also { injectPrefs(it, prefs) }
        assertNull(keys.getKeyBytes(99))
        assertNull(tokens.getToken(99))
        keys.saveKeyBase64Url(99, Base64.getUrlEncoder().encodeToString(expectedKey))
        tokens.saveToken(99, "fake-scoped-token")
        assertArrayEquals(expectedKey, keys.getKeyBytes(99))
        assertEquals("fake-scoped-token", tokens.getToken(99))
        assertNull(keys.getKeyBytes(100))
        assertNull(tokens.getToken(100))
    }
}
