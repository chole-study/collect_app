package com.lab.ringcollect.onboarding

import com.lab.ringcollect.core.model.BindResult
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.testing.replay.FakeDeviceRepository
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
class OnboardingBindFlowTest {
    private val dispatcher = StandardTestDispatcher()
    @BeforeEach fun setup() { Dispatchers.setMain(dispatcher) }
    @AfterEach fun reset() { Dispatchers.resetMain() }
    private class ParticipantRepo : ParticipantRepository {
        override val participant = MutableStateFlow<Participant?>(Participant("A", 1, "https://study.invalid", 1, enrollmentId=7))
        override suspend fun enroll(qrPayload: String): EnrollResult = EnrollResult.Success(participant.value!!)
    }
    private class Devices : DeviceRepository by FakeDeviceRepository(FakeData()) {
        private val delegate = FakeDeviceRepository(FakeData())
        var calls = 0
        var wait = CompletableDeferred<Unit>()
        var fail = false
        override suspend fun bindXalgo(mac: String): BindResult {
            calls++
            wait.await()
            if (fail) error("synthetic bind failure")
            return delegate.bindXalgo(mac)
        }
    }
    @Test fun asyncFailureStaysUnboundAndRetryOnlyCompletesAfterSuccess() = runTest(dispatcher) {
        val p=ParticipantRepo();val d=Devices();val vm=OnboardingViewModel(p,d)
        runCurrent()
        d.fail=true
        vm.bindXalgo("SYNTHETIC");vm.bindXalgo("SYNTHETIC")
        assertTrue(vm.uiState.value.bindInProgress);assertFalse(vm.uiState.value.bound)
        runCurrent();assertEquals(1,d.calls)
        d.wait.complete(Unit);advanceUntilIdle()
        assertFalse(vm.uiState.value.bound);assertFalse(vm.uiState.value.bindInProgress)
        assertNotNull(vm.uiState.value.enrollError)
        d.fail=false;d.wait=CompletableDeferred()
        vm.bindXalgo("SYNTHETIC");runCurrent()
        assertFalse(vm.uiState.value.bound);assertNull(vm.uiState.value.enrollError)
        d.wait.complete(Unit);advanceUntilIdle()
        assertTrue(vm.uiState.value.bound);assertFalse(vm.uiState.value.bindInProgress)
        assertEquals(2,d.calls)
    }
    @Test fun changingOwnerDuringBindCannotPublishDoneForNewOwner() = runTest(dispatcher) {
        val p=ParticipantRepo();val d=Devices();val vm=OnboardingViewModel(p,d)
        runCurrent();vm.bindXalgo("SYNTHETIC");runCurrent()
        p.participant.value=p.participant.value!!.copy(enrollmentId=8)
        runCurrent();d.wait.complete(Unit);advanceUntilIdle()
        assertFalse(vm.uiState.value.bound);assertNotNull(vm.uiState.value.enrollError)
    }
    @Test fun noParticipantNeverStartsBindingAndOwnerSwitchClearsOldSuccess() = runTest(dispatcher) {
        val p=ParticipantRepo();val d=Devices();d.wait.complete(Unit)
        val vm=OnboardingViewModel(p,d);runCurrent()
        vm.bindXalgo("SYNTHETIC");advanceUntilIdle();assertTrue(vm.uiState.value.bound)
        p.participant.value=null;runCurrent();assertFalse(vm.uiState.value.bound)
        vm.bindXalgo("SYNTHETIC");advanceUntilIdle();assertEquals(1,d.calls)
        assertFalse(vm.uiState.value.bound)
    }

    @Test fun bindXalgoStopsActiveLowLatencyScanBeforeConnecting() = runTest(dispatcher) {
        val p = ParticipantRepo()
        var scanCancelled = false
        var scanCancelledBeforeBind = false
        val delegate = FakeDeviceRepository(FakeData())
        val d = object : DeviceRepository by delegate {
            override fun scanXalgo(): kotlinx.coroutines.flow.Flow<List<ScannedRing>> = kotlinx.coroutines.flow.flow {
                emit(listOf(ScannedRing("AA:BB:CC:DD:EE:FF", "XALGO_RING", -55, false)))
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    scanCancelled = true
                }
            }

            override suspend fun bindXalgo(mac: String): BindResult {
                scanCancelledBeforeBind = scanCancelled
                return delegate.bindXalgo(mac)
            }
        }
        val vm = OnboardingViewModel(p, d)
        runCurrent()
        vm.startScan()
        runCurrent()
        assertEquals(1, vm.uiState.value.scannedRings.size)
        assertFalse(scanCancelled)

        vm.bindXalgo("AA:BB:CC:DD:EE:FF")
        advanceUntilIdle()

        assertTrue(scanCancelled)
        assertTrue(scanCancelledBeforeBind)
        assertTrue(vm.uiState.value.bound)
    }
}
