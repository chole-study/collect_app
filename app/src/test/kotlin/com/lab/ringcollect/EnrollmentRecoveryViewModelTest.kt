package com.lab.ringcollect

import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.viewmodel.EnrollmentRecoveryViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class EnrollmentRecoveryViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @BeforeEach fun setup() { Dispatchers.setMain(dispatcher) }
    @AfterEach fun reset() { Dispatchers.resetMain() }
    private class Repo : ParticipantRepository {
        val original = Participant("A", 1, "https://study.invalid", 1, enrollmentId = 7)
        override val participant = MutableStateFlow<Participant?>(original)
        var result: EnrollResult = EnrollResult.Success(original)
        var ends = 0
        var scans = 0
        var blockEnd = false
        override suspend fun enroll(qrPayload: String): EnrollResult { scans++; return result }
        override suspend fun endEnrollment(skipExportCheck: Boolean): EndEnrollmentResult {
            check(!skipExportCheck)
            ends++
            return if (blockEnd) EndEnrollmentResult.ExportRequired(1) else {
                participant.value = null
                EndEnrollmentResult.Ended
            }
        }
    }

    @Test fun sameParticipantReplenishesWithoutEndingOrResetting() = runTest(dispatcher) {
        val repo = Repo(); val vm = EnrollmentRecoveryViewModel(repo)
        vm.submit("synthetic same QR"); advanceUntilIdle()
        assertEquals(1, repo.scans); assertEquals(0, repo.ends)
        assertEquals(7L, repo.participant.value!!.enrollmentId)
        assertFalse(vm.state.value.confirmSwitch)
        assertNotNull(vm.state.value.message)
    }
    @Test fun differentParticipantNeedsExplicitConfirmationAndDoesNotRetainQr() = runTest(dispatcher) {
        val repo = Repo().apply { result = EnrollResult.Failure(EnrollFailure.ALREADY_ENROLLED, "different") }
        val vm = EnrollmentRecoveryViewModel(repo)
        vm.submit("sensitive new QR"); advanceUntilIdle()
        assertTrue(vm.state.value.confirmSwitch); assertEquals(0, repo.ends)
        vm.confirmEnd(); advanceUntilIdle()
        assertEquals(1, repo.ends); assertEquals(1, repo.scans)
        assertNull(repo.participant.value)
        assertFalse(vm.state.value.toString().contains("sensitive"))
    }
    @Test fun invalidQrNeverEndsEnrollmentOrOffersSwitch() = runTest(dispatcher) {
        val repo = Repo().apply { result = EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码无效") }
        val vm = EnrollmentRecoveryViewModel(repo)
        vm.submit("bad"); advanceUntilIdle()
        assertEquals("二维码无效", vm.state.value.message)
        assertFalse(vm.state.value.confirmSwitch)
        vm.confirmEnd(); advanceUntilIdle()
        assertEquals(0, repo.ends)
    }
    @Test fun exportRequiredCannotBeBypassedByConfirmingSwitch() = runTest(dispatcher) {
        val repo = Repo().apply { result = EnrollResult.Failure(EnrollFailure.ALREADY_ENROLLED, "different"); blockEnd = true }
        val vm = EnrollmentRecoveryViewModel(repo)
        vm.submit("new"); advanceUntilIdle(); vm.confirmEnd(); advanceUntilIdle()
        assertEquals(repo.original, repo.participant.value)
        assertTrue(vm.state.value.message!!.contains("导出"))
        assertEquals(1, repo.scans)
    }
    @Test fun doubleTapDoesNotScheduleConcurrentCredentialWrites() = runTest(dispatcher) {
        val repo = Repo(); val vm = EnrollmentRecoveryViewModel(repo)
        vm.submit("first"); vm.submit("second"); advanceUntilIdle()
        assertEquals(1, repo.scans)
    }
}
