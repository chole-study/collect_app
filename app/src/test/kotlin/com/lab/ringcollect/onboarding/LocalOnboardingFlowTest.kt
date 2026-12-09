package com.lab.ringcollect.onboarding

import com.lab.ringcollect.core.model.BindResult
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.testing.replay.FakeDeviceRepository
import com.lab.ringcollect.ui.onboarding.OnboardStep
import com.lab.ringcollect.ui.onboarding.restoredOnboardingStep
import com.lab.ringcollect.viewmodel.OnboardingViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LocalOnboardingFlowTest {
    private val dispatcher = StandardTestDispatcher()
    @BeforeEach fun setup() { Dispatchers.setMain(dispatcher) }
    @AfterEach fun reset() { Dispatchers.resetMain() }

    private class LocalParticipant(existing: Participant? = null) : ParticipantRepository {
        override val participant = MutableStateFlow(existing)
        var localCalls = 0
        var qrCalls = 0
        var createdOwners = 0
        var fail = false
        var publish = true
        var wait = CompletableDeferred<Unit>()
        override suspend fun enroll(qrPayload: String): EnrollResult {
            qrCalls++
            error("Normal onboarding must not invoke the QR API")
        }
        override suspend fun ensureLocalEnrollment(): EnrollResult {
            localCalls++
            wait.await()
            if (fail) return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "本机采集初始化未完成，请重试")
            val current = participant.value ?: Participant("LOCAL-SYNTHETIC", 1, null, 1, enrollmentId = 7).also { createdOwners++ }
            if (publish) participant.value = current
            return EnrollResult.Success(current)
        }
    }
    private class Devices : DeviceRepository by FakeDeviceRepository(FakeData()) {
        private val delegate = FakeDeviceRepository(FakeData())
        var binds = 0
        override suspend fun bindXalgo(mac: String): BindResult { binds++; return delegate.bindXalgo(mac) }
    }

    @Test fun failedLocalSetupStaysUnreadyAndRetryDoesNotQueueDuplicateWork() = runTest(dispatcher) {
        val p = LocalParticipant(); val d = Devices(); val vm = OnboardingViewModel(p, d)
        vm.setConsent(true); runCurrent(); p.fail = true
        vm.prepareLocalEnrollment(); vm.prepareLocalEnrollment()
        assertTrue(vm.uiState.value.enrolling)
        runCurrent(); assertEquals(1, p.localCalls)
        p.wait.complete(Unit); advanceUntilIdle()
        assertFalse(vm.uiState.value.enrolling); assertFalse(vm.uiState.value.localEnrollmentReady)
        assertFalse(vm.uiState.value.bound); assertNotNull(vm.uiState.value.enrollError)
        assertEquals(0, d.binds); assertEquals(0, p.qrCalls)
        p.fail = false; p.wait = CompletableDeferred()
        vm.prepareLocalEnrollment(); runCurrent(); assertFalse(vm.uiState.value.localEnrollmentReady)
        p.wait.complete(Unit); advanceUntilIdle()
        assertTrue(vm.uiState.value.localEnrollmentReady); assertNull(vm.uiState.value.enrollError)
        assertFalse(vm.uiState.value.bound); assertEquals(2, p.localCalls); assertEquals(0, p.qrCalls)
    }

    @Test fun existingOwnerAndConsentAreReusedAndStillRequireActualBindSuccess() = runTest(dispatcher) {
        val old = Participant("EXISTING-SYNTHETIC", 1, null, 1, enrollmentId = 12)
        val p = LocalParticipant(old); p.wait.complete(Unit)
        val d = Devices(); val vm = OnboardingViewModel(p, d); runCurrent()
        vm.prepareLocalEnrollment(); advanceUntilIdle()
        assertSame(old, p.participant.value); assertEquals(0, p.createdOwners)
        assertTrue(vm.uiState.value.localEnrollmentReady); assertEquals(12L, vm.uiState.value.localEnrollmentOwner)
        assertFalse(vm.uiState.value.bound)
        vm.bindXalgo("SYNTHETIC"); advanceUntilIdle()
        assertTrue(vm.uiState.value.bound); assertEquals(1, d.binds); assertEquals(0, p.qrCalls)
    }

    @Test fun processRecoveryWithoutConsentCannotCreateAnOwner() = runTest(dispatcher) {
        val p = LocalParticipant(); p.wait.complete(Unit)
        val vm = OnboardingViewModel(p, Devices()); runCurrent()
        vm.prepareLocalEnrollment(); advanceUntilIdle()
        assertEquals(0, p.localCalls); assertNull(p.participant.value)
        assertFalse(vm.uiState.value.localEnrollmentReady); assertFalse(vm.uiState.value.enrolling)
        assertEquals("请先确认知情同意", vm.uiState.value.enrollError)
    }

    @Test fun aSuccessResultWithoutPublishedOwnerCannotAdvanceToBinding() = runTest(dispatcher) {
        val p = LocalParticipant(); p.wait.complete(Unit); p.publish = false
        val d = Devices(); val vm = OnboardingViewModel(p, d); vm.setConsent(true); runCurrent()
        vm.prepareLocalEnrollment(); advanceUntilIdle()
        assertFalse(vm.uiState.value.localEnrollmentReady); assertNotNull(vm.uiState.value.enrollError)
        assertEquals(0, d.binds); assertEquals(0, p.qrCalls)
    }

    @Test fun removedSavedRoutesRequireConsentAndPermissionsAgain() {
        for (old in listOf(OnboardStep.Qr, OnboardStep.CompanionGuide)) {
            assertEquals(OnboardStep.Consent, restoredOnboardingStep(old, false, false, false, false))
            assertEquals(OnboardStep.Permissions, restoredOnboardingStep(old, true, false, false, false))
            assertEquals(OnboardStep.Permissions, restoredOnboardingStep(old, false, true, false, false))
        }
    }

    @Test fun savedDoneDoesNotPretendTheNewProcessHasCompletedBinding() {
        assertEquals(OnboardStep.Consent, restoredOnboardingStep(OnboardStep.Done, false, false, false, false))
        assertEquals(OnboardStep.Permissions, restoredOnboardingStep(OnboardStep.Ring, false, true, false, false))
        assertEquals(OnboardStep.Ring, restoredOnboardingStep(OnboardStep.Done, true, true, true, false))
        assertEquals(OnboardStep.Done, restoredOnboardingStep(OnboardStep.Done, true, true, true, true))
    }
}
