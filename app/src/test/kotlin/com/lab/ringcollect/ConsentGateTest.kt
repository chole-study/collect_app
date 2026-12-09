package com.lab.ringcollect

import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.ui.AppGateViewModel
import com.lab.ringcollect.ui.AppLaunchState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConsentGateTest {
    private class Pending : ParticipantRepository {
        override val participant = MutableStateFlow<Participant?>(Participant("LOCAL-SYNTHETIC", 0, null, 100, enrollmentId = 3))
        var prepares = 0
        override suspend fun ensureLocalWorkspace(): EnrollResult {
            prepares++
            return EnrollResult.Success(participant.value!!)
        }
        override suspend fun enroll(qrPayload: String): EnrollResult = error("unused")
    }
    @Test fun startupDoesNotGrantAccessOrInventConsent() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = Pending()
            val gate = AppGateViewModel(repository)
            runCurrent()
            assertFalse(gate.state.value is AppLaunchState.Ready)
            assertEquals(0L, repository.participant.value!!.consentAtUtcMs)
            assertEquals(0, repository.prepares)
        } finally { Dispatchers.resetMain() }
    }
}
