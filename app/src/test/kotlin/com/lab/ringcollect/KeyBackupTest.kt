package com.lab.ringcollect

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.viewmodel.KeyBackupViewModel
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class KeyBackupTest {
    private class Participants : ParticipantRepository {
        override val participant = MutableStateFlow<Participant?>(Participant("SYNTHETIC", 100, null, 100, enrollmentId = 3))
        var calls = 0
        var returned: ByteArray? = null
        override suspend fun enroll(qrPayload: String): EnrollResult = error("unused")
        override suspend fun researchKeyForBackup(expectedEnrollmentId: Long): ByteArray? {
            calls++
            if (participant.value?.enrollmentId != expectedEnrollmentId) return null
            return ByteArray(32) { (it + 1).toByte() }.also { returned = it }
        }
    }
    @Test fun copiesExactBase64UrlKeyOnlyOnConfirmationAndClearsOwnClipAfterTimeout() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard.clearPrimaryClip()
            val repo = Participants()
            val vm = KeyBackupViewModel(repo, context)
            runCurrent()
            assertEquals(0, repo.calls)
            assertFalse(clipboard.hasPrimaryClip())
            assertTrue(vm.copyConfirmed(3))
            val text = clipboard.primaryClip!!.getItemAt(0).text.toString()
            assertArrayEquals(ByteArray(32) { (it + 1).toByte() }, Base64.getUrlDecoder().decode(text))
            assertTrue(clipboard.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
            assertArrayEquals(ByteArray(32), repo.returned)
            advanceTimeBy(60_001); runCurrent()
            assertFalse(clipboard.hasPrimaryClip())
        } finally { Dispatchers.resetMain() }
    }
    @Test fun ownerChangeRevokesClipboardAndExpiryPreservesUserReplacement() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val repo = Participants()
            val vm = KeyBackupViewModel(repo, context)
            runCurrent()
            assertTrue(vm.copyConfirmed(3))
            repo.participant.value = null; runCurrent()
            assertFalse(clipboard.hasPrimaryClip())
            assertFalse(vm.copyConfirmed(3))
            repo.participant.value = Participant("SYNTHETIC-2", 200, null, 200, enrollmentId = 4)
            runCurrent()
            assertTrue(vm.copyConfirmed(4))
            clipboard.setPrimaryClip(ClipData.newPlainText("user", "unrelated"))
            advanceTimeBy(60_001); runCurrent()
            assertEquals("unrelated", clipboard.primaryClip!!.getItemAt(0).text.toString())
        } finally { Dispatchers.resetMain() }
    }
}
