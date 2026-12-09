package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.entity.ParticipantEntity
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.repo.EndEnrollmentResult
import com.lab.ringcollect.core.model.repo.EnrollResult
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LocalEnrollmentTest {
    private class Keys : ResearchKeyStore {
        val saved = mutableMapOf<Long, String>()
        var writes = 0
        var reads = 0
        var fail = false
        var cancel = false
        var entered: CompletableDeferred<Unit>? = null
        var release: CompletableDeferred<Unit>? = null
        override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) {
            writes++
            entered?.complete(Unit)
            release?.await()
            if (cancel) throw CancellationException("synthetic cancellation")
            check(!fail) { "synthetic persistence failure" }
            saved[enrollmentId] = encoded
        }
        override suspend fun getKeyBytes(enrollmentId: Long): ByteArray? {
            reads++
            return saved[enrollmentId]?.let { Base64.getUrlDecoder().decode(it) }
        }
        override suspend fun clear(enrollmentId: Long) { saved.remove(enrollmentId) }
    }
    private class Tokens : UploadTokenStore {
        var writes = 0
        override suspend fun saveToken(enrollmentId: Long, token: String) { writes++; error("No local upload credentials") }
        override suspend fun getToken(enrollmentId: Long): String? = null
        override suspend fun clear(enrollmentId: Long) = Unit
    }
    private lateinit var db: RingCollectDatabase
    private lateinit var keys: Keys
    private lateinit var tokens: Tokens
    private lateinit var repo: RoomParticipantRepository

    @Before fun setup() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java)
            .allowMainThreadQueries().build()
        keys = Keys(); tokens = Tokens(); repo = RoomParticipantRepository(db, tokens, keys)
    }
    @After fun close() = db.close()

    @Test fun firstLocalEnrollmentCreatesOwnedEncryptedStorageWithoutServerTokenOrDevice() = runBlocking {
        val result = repo.ensureLocalEnrollment() as EnrollResult.Success
        val current = db.participantDao().get()!!
        assertEquals(result.participant.enrollmentId, current.enrollmentId)
        assertTrue(current.enrollmentId > 0)
        assertTrue(current.code.startsWith("LOCAL-"))
        assertNull(current.serverUrl)
        assertFalse(current.showCyclePrediction)
        assertTrue(current.consentAtUtcMs > 0)
        assertEquals(current.consentAtUtcMs, current.enrolledAtUtcMs)
        assertEquals(ResearchKeyStore.AES_KEY_BYTES, Base64.getUrlDecoder().decode(keys.saved.getValue(current.enrollmentId)).size)
        assertEquals(1, keys.writes)
        assertEquals(0, tokens.writes)
        assertTrue(db.deviceDao().getBound().isEmpty())
        assertTrue(db.enrollmentDeviceDao().forEnrollment(current.enrollmentId).isEmpty())
    }

    @Test fun directLaunchCreatesLocalWorkspaceWithoutRecordingConsentOrBinding() = runBlocking {
        val first = repo.ensureLocalWorkspace() as EnrollResult.Success
        val repeated = repo.ensureLocalWorkspace() as EnrollResult.Success
        val owner = db.participantDao().get()!!
        assertEquals(first.participant, repeated.participant)
        assertEquals(0L, owner.consentAtUtcMs)
        assertNull(owner.serverUrl)
        assertEquals(1, keys.writes)
        assertEquals(0, tokens.writes)
        assertTrue(db.deviceDao().getBound().isEmpty())
    }

    @Test fun existingResearchOwnerAndKeyAreRetainedWithoutCredentialReadsOrWrites() = runBlocking {
        val original = ParticipantEntity(code = "SYNTHETIC-OLD", consentAtUtcMs = 100,
            serverUrl = "https://study.invalid", enrolledAtUtcMs = 200,
            showCyclePrediction = true, enrollmentId = 9)
        db.participantDao().insert(original)
        val originalKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 17 })
        keys.saved[9] = originalKey
        val result = repo.ensureLocalWorkspace() as EnrollResult.Success
        assertEquals(original, db.participantDao().get())
        assertEquals(9L, result.participant.enrollmentId)
        assertEquals(originalKey, keys.saved[9])
        assertTrue(result.showCyclePrediction)
        assertEquals(0, keys.reads)
        assertEquals(0, keys.writes)
        assertEquals(0, tokens.writes)
    }

    @Test fun existingOwnerWithUnavailableKeyIsNotResetOrGivenANewKey() = runBlocking {
        val original = ParticipantEntity(code = "SYNTHETIC-OLD", consentAtUtcMs = 100,
            serverUrl = null, enrolledAtUtcMs = 200, enrollmentId = 7)
        db.participantDao().insert(original)
        assertTrue(repo.ensureLocalEnrollment() is EnrollResult.Success)
        assertEquals(original, db.participantDao().get())
        assertTrue(keys.saved.isEmpty())
        assertEquals(0, keys.writes)
        assertEquals(0, keys.reads)
    }

    @Test fun failedKeyPersistenceDoesNotPublishParticipantAndRetryCanSucceed() = runBlocking {
        keys.fail = true
        assertTrue(repo.ensureLocalEnrollment() is EnrollResult.Failure)
        assertNull(db.participantDao().get())
        assertTrue(db.deviceDao().getBound().isEmpty())
        assertTrue(keys.saved.isEmpty())
        keys.fail = false
        assertTrue(repo.ensureLocalEnrollment() is EnrollResult.Success)
        assertNotNull(db.participantDao().get())
        assertEquals(2, keys.writes)
        assertEquals(1, keys.saved.size)
    }

    @Test fun simultaneousAttemptsWaitForDurableKeyAndPublishOneOwner() = runBlocking {
        keys.entered = CompletableDeferred(); keys.release = CompletableDeferred()
        val first = async(Dispatchers.Default) { repo.ensureLocalEnrollment() }
        keys.entered!!.await()
        val second = async(Dispatchers.Default) { repo.ensureLocalEnrollment() }
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        assertTrue(keys.saved.isEmpty())
        keys.release!!.complete(Unit)
        val a = first.await() as EnrollResult.Success
        val b = second.await() as EnrollResult.Success
        assertEquals(a.participant, b.participant)
        assertEquals(1, keys.writes)
        assertEquals(1, keys.saved.size)
        assertEquals(a.participant.enrollmentId, db.participantDao().get()!!.enrollmentId)
    }

    @Test fun endingLocalOwnerAndStartingAgainRetainsOldKeyAndUsesNewOwnerAndKey() = runBlocking {
        val first = (repo.ensureLocalEnrollment() as EnrollResult.Success).participant
        val firstKey = keys.saved.getValue(first.enrollmentId)
        assertEquals(EndEnrollmentResult.Ended, repo.endEnrollment())
        val second = (repo.ensureLocalEnrollment() as EnrollResult.Success).participant
        assertTrue(second.enrollmentId > first.enrollmentId)
        assertNotEquals(first.code, second.code)
        assertTrue(firstKey == keys.saved[first.enrollmentId])
        assertTrue(firstKey != keys.saved[second.enrollmentId])
        assertNotNull(db.participantHistoryDao().byEnrollment(first.enrollmentId))
    }

    @Test fun cancellationDoesNotBecomeSuccessOrPublishOwner() = runBlocking {
        keys.cancel = true
        try {
            repo.ensureLocalEnrollment()
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
        assertNull(db.participantDao().get())
        assertTrue(keys.saved.isEmpty())
    }
    @Test fun explicitConsentUpgradesPendingWorkspaceWithoutReplacingOwnerOrKey() = runBlocking {
        val pending = (repo.ensureLocalWorkspace() as EnrollResult.Success).participant
        val originalKey = keys.saved.getValue(pending.enrollmentId)
        val accepted = (repo.ensureLocalEnrollment() as EnrollResult.Success).participant
        assertTrue("Only the explicit confirmation may record consent", accepted.consentAtUtcMs > 0L)
        assertEquals(pending.enrollmentId, accepted.enrollmentId)
        assertEquals(pending.enrolledAtUtcMs, accepted.enrolledAtUtcMs)
        assertEquals(originalKey, keys.saved.getValue(pending.enrollmentId))
        assertEquals(1, keys.writes)
        assertEquals(accepted.consentAtUtcMs, (repo.ensureLocalEnrollment() as EnrollResult.Success).participant.consentAtUtcMs)
    }

    @Test fun pendingConsentCannotPassRepositoryWriteGuards() = runBlocking {
        val pending = (repo.ensureLocalWorkspace() as EnrollResult.Success).participant
        assertTrue(runCatching { db.currentEnrollmentId() }.isFailure)
        assertTrue(runCatching { db.requireCurrentEnrollment(pending.enrollmentId) }.isFailure)
    }

    @Test fun keyBackupReturnsOnlyCurrentConsentingOwnersExactKey() = runBlocking {
        val p = (repo.ensureLocalEnrollment() as EnrollResult.Success).participant
        val expected = Base64.getUrlDecoder().decode(keys.saved.getValue(p.enrollmentId))
        val actual = repo.researchKeyForBackup(p.enrollmentId)
        assertArrayEquals(expected, actual)
        actual?.fill(0)
        assertNull(repo.researchKeyForBackup(p.enrollmentId + 1))
        repo.endEnrollment(skipExportCheck = true)
        assertNull(repo.researchKeyForBackup(p.enrollmentId))
    }

    @Test fun keyBackupRefusesPendingConsent() = runBlocking {
        val p = (repo.ensureLocalWorkspace() as EnrollResult.Success).participant
        assertNull(repo.researchKeyForBackup(p.enrollmentId))
    }

    @Test fun endEnrollmentRevokesOwnerBeforeRemovingOnlyThatOwnersReferenceKeys() = runBlocking {
        val cleared = mutableListOf<Long>()
        val store = object : com.lab.ringcollect.core.model.repo.ReferencePairingStore by com.lab.ringcollect.core.model.repo.ReferencePairingStore.Unavailable {
            override suspend fun clearEnrollment(enrollmentId: Long) {
                assertNull(db.participantDao().get())
                cleared += enrollmentId
            }
        }
        val subject = RoomParticipantRepository(db, tokens, keys, store)
        val owner = (subject.acceptConsent(null) as EnrollResult.Success).participant
        assertEquals(com.lab.ringcollect.core.model.repo.ConsentNotice.VERSION, owner.consentVersion)
        subject.endEnrollment(skipExportCheck = true)
        assertEquals(listOf(owner.enrollmentId), cleared)
        assertNull(subject.researchKeyForBackup(owner.enrollmentId))
        assertNotNull(keys.saved[owner.enrollmentId]) // Historical encrypted files remain decryptable.
    }

    @Test fun staleConfirmationDoesNotConsentANewerPendingOwner() = runBlocking {
        val old = (repo.ensureLocalWorkspace() as EnrollResult.Success).participant
        repo.endEnrollment(skipExportCheck = true)
        val next = (repo.ensureLocalWorkspace() as EnrollResult.Success).participant
        assertTrue(repo.acceptConsent(old.enrollmentId) is EnrollResult.Failure)
        assertEquals(0L, db.participantDao().get()!!.consentAtUtcMs)
        assertTrue(repo.acceptConsent(next.enrollmentId) is EnrollResult.Success)
    }

}
