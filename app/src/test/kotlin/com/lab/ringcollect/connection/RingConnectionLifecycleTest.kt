package com.lab.ringcollect.connection

import com.lab.ringcollect.core.model.BindResult
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.testing.replay.FakeDeviceRepository
import com.lab.ringcollect.viewmodel.RingConnectionViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RingConnectionLifecycleTest {
    private val dispatcher = StandardTestDispatcher()
    @BeforeEach fun setup() { Dispatchers.setMain(dispatcher) }
    @AfterEach fun reset() { Dispatchers.resetMain() }
    private class Owner(existing: Boolean = true) : ParticipantRepository {
        override val participant = MutableStateFlow<Participant?>(
            if (existing) Participant("SYNTHETIC", 1, null, 1, enrollmentId = 7) else null)
        override suspend fun enroll(qrPayload: String): EnrollResult = error("Management must not invoke enrollment")
        override suspend fun ensureLocalEnrollment(): EnrollResult = error("Management must not initialize an owner")
        override suspend fun resetEnrollment(): Unit = error("Management must not reset an owner")
        override suspend fun endEnrollment(skipExportCheck: Boolean): EndEnrollmentResult = error("Management must not end an owner")
    }
    private class Devices : DeviceRepository by FakeDeviceRepository(FakeData()) {
        private val delegate = FakeDeviceRepository(FakeData())
        var scanCalls = 0
        var activeScans = 0
        var maxScans = 0
        var scanStops = 0
        var binds = 0
        var bindCancelled = 0
        var activeBinds = 0
        var maxBinds = 0
        var bindCleanupMs = 0L
        var bindGate = CompletableDeferred<Unit>()
        var failure: SyncError? = null
        var unsafeFailure = false
        override fun scanXalgo() = flow {
            scanCalls++; activeScans++; maxScans = maxOf(maxScans, activeScans)
            try {
                emit(listOf(ScannedRing("SYNTHETIC", "Synthetic ring", -30)))
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { delay(50); activeScans--; scanStops++ }
            }
        }
        override suspend fun bindXalgo(mac: String): BindResult {
            assertEquals(0, activeScans, "Binding must wait until scanner cleanup finishes")
            binds++; activeBinds++; maxBinds = maxOf(maxBinds, activeBinds)
            try {
                try { bindGate.await() }
                catch (cancelled: CancellationException) { bindCancelled++; throw cancelled }
                failure?.let { throw RingException(it, IllegalStateException("SECRET-AUTH-TOKEN")) }
                if (unsafeFailure) error("SECRET-AUTH-TOKEN")
                return delegate.bindXalgo(mac)
            } finally {
                withContext(NonCancellable) { delay(bindCleanupMs); activeBinds-- }
            }
        }
    }

    @Test fun repeatedScansNeverOverlapAndLeavingStopsTheScanner() = runTest(dispatcher) {
        val p = Owner(); val d = Devices(); val vm = RingConnectionViewModel(p, d); runCurrent()
        vm.enter(); vm.startScan(); runCurrent(); assertEquals(1, d.activeScans)
        vm.startScan(); vm.startScan(); advanceUntilIdle()
        assertEquals(1, d.maxScans); assertEquals(1, d.activeScans)
        vm.leave(); advanceUntilIdle()
        assertEquals(0, d.activeScans); assertFalse(vm.state.value.scanning)
        val calls = d.scanCalls; vm.startScan(); advanceUntilIdle(); assertEquals(calls, d.scanCalls)
    }

    @Test fun bindWaitsForScanStopAndFailureCanRetryWithoutDuplicateBinding() = runTest(dispatcher) {
        val p = Owner(); val d = Devices(); d.failure = SyncError.TIMEOUT
        val vm = RingConnectionViewModel(p, d); runCurrent(); vm.enter(); vm.startScan(); runCurrent()
        vm.bind("SYNTHETIC"); vm.bind("SYNTHETIC"); runCurrent()
        assertTrue(vm.state.value.binding); assertEquals(0, d.binds)
        advanceUntilIdle(); assertEquals(1, d.binds); assertFalse(vm.state.value.bound)
        d.bindGate.complete(Unit); advanceUntilIdle()
        assertFalse(vm.state.value.binding); assertFalse(vm.state.value.bound); assertNotNull(vm.state.value.message)
        d.failure = null; d.bindGate = CompletableDeferred()
        vm.bind("SYNTHETIC"); runCurrent(); assertEquals(2, d.binds); assertFalse(vm.state.value.bound)
        d.bindGate.complete(Unit); advanceUntilIdle()
        assertTrue(vm.state.value.bound); assertFalse(vm.state.value.binding)
        assertEquals(7L, p.participant.value!!.enrollmentId)
        vm.leave()
    }

    @Test fun leavingOrOwnerChangeCancelsThePendingBindAndCannotPublishSuccess() = runTest(dispatcher) {
        val p = Owner(); val d = Devices(); val vm = RingConnectionViewModel(p, d)
        runCurrent(); vm.enter(); vm.bind("SYNTHETIC"); runCurrent(); assertEquals(1, d.binds)
        p.participant.value = p.participant.value!!.copy(enrollmentId = 8); runCurrent()
        assertEquals(1, d.bindCancelled); assertFalse(vm.state.value.bound); assertFalse(vm.state.value.binding)
        assertEquals("采集记录已变化，请返回后重试", vm.state.value.message)
        vm.enter(); d.bindGate = CompletableDeferred(); vm.bind("SYNTHETIC"); runCurrent()
        vm.leave(); d.bindGate.complete(Unit); advanceUntilIdle()
        assertEquals(2, d.bindCancelled); assertFalse(vm.state.value.bound)
    }

    @Test fun noOwnerDoesNotStartHardwareOrCreateEnrollment() = runTest(dispatcher) {
        val p = Owner(existing = false); val d = Devices(); val vm = RingConnectionViewModel(p, d)
        runCurrent(); vm.enter(); vm.startScan(); advanceUntilIdle()
        vm.bind("SYNTHETIC"); advanceUntilIdle()
        assertEquals(0, d.scanCalls); assertEquals(0, d.binds); assertNull(p.participant.value)
        assertFalse(vm.state.value.bound); assertFalse(vm.state.value.binding); vm.leave()
    }

    @Test fun reentryResetsOldSuccessAndErrorsNeverExposeExceptionPayload() = runTest(dispatcher) {
        val p = Owner(); val d = Devices(); val vm = RingConnectionViewModel(p, d)
        runCurrent(); vm.enter(); d.unsafeFailure = true; d.bindGate.complete(Unit)
        vm.bind("SYNTHETIC"); advanceUntilIdle()
        assertFalse(vm.state.value.message.orEmpty().contains("SECRET")); assertFalse(vm.state.value.bound)
        d.unsafeFailure = false; vm.bind("SYNTHETIC"); advanceUntilIdle(); assertTrue(vm.state.value.bound)
        vm.leave(); vm.enter()
        assertFalse(vm.state.value.bound); assertTrue(vm.state.value.rings.isEmpty()); assertNull(vm.state.value.message)
        vm.leave()
    }

    @Test fun backgroundCancelsWorkAndLatePermissionResultCannotRestartScanning() = runTest(dispatcher) {
        val p = Owner(); val d = Devices(); val vm = RingConnectionViewModel(p, d)
        runCurrent(); vm.enter(); vm.startScan(); runCurrent()
        vm.pause(); vm.startScan(); advanceUntilIdle()
        assertEquals(0, d.activeScans); assertEquals(1, d.scanCalls)
        vm.resume(); vm.startScan(); runCurrent(); assertEquals(1, d.activeScans)
        vm.leave(); advanceUntilIdle(); assertEquals(0, d.activeScans)
    }

    @Test fun reenterAndBindWaitsForCancelledGattCleanupBeforeStartingAnotherBind() = runTest(dispatcher) {
        val p = Owner(); val d = Devices(); d.bindCleanupMs = 1_000
        val vm = RingConnectionViewModel(p, d); runCurrent()
        vm.enter(); vm.bind("SYNTHETIC"); runCurrent(); assertEquals(1, d.activeBinds)
        vm.leave(); runCurrent(); assertEquals(1, d.bindCancelled); assertEquals(1, d.activeBinds)
        vm.enter(); d.bindGate = CompletableDeferred(); vm.bind("SYNTHETIC"); runCurrent()
        assertEquals(1, d.binds); assertTrue(vm.state.value.binding); assertFalse(vm.state.value.bound)
        advanceTimeBy(999); runCurrent(); assertEquals(1, d.binds)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, d.binds); assertEquals(1, d.maxBinds); assertEquals(1, d.activeBinds)
        d.bindGate.complete(Unit); advanceUntilIdle()
        assertEquals(0, d.activeBinds); assertTrue(vm.state.value.bound); vm.leave()
    }

    @Test fun reenterAndScanAlsoWaitsForCancelledGattCleanup() = runTest(dispatcher) {
        val p = Owner(); val d = Devices(); d.bindCleanupMs = 1_000
        val vm = RingConnectionViewModel(p, d); runCurrent()
        vm.enter(); vm.bind("SYNTHETIC"); runCurrent()
        vm.leave(); runCurrent(); vm.enter(); vm.startScan(); runCurrent()
        assertEquals(1, d.activeBinds); assertEquals(0, d.scanCalls)
        advanceTimeBy(999); runCurrent(); assertEquals(0, d.scanCalls)
        advanceTimeBy(1); runCurrent()
        assertEquals(0, d.activeBinds); assertEquals(1, d.scanCalls); assertEquals(1, d.activeScans)
        vm.leave(); advanceUntilIdle(); assertEquals(0, d.activeScans)
    }
}
