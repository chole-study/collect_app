package com.lab.ringcollect

import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.testing.replay.FakeDeviceRepository
import com.lab.ringcollect.testing.replay.FakeSyncController
import com.lab.ringcollect.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MainExportKeyGateTest {
    private val dispatcher = StandardTestDispatcher()
    @BeforeEach fun setup() { Dispatchers.setMain(dispatcher) }
    @AfterEach fun reset() { Dispatchers.resetMain() }
    private class Repo : ParticipantRepository {
        override val participant = MutableStateFlow<Participant?>(Participant("A", 1, "https://study.invalid", 1, enrollmentId = 1))
        override suspend fun enroll(qrPayload: String): EnrollResult = error("unused")
    }
    private class Export : ExportController {
        val keys = mutableSetOf<Long>()
        val calls = mutableListOf<Long>()
        override suspend fun hasResearchKey(enrollmentId: Long) = enrollmentId in keys
        override suspend fun export(mode: ExportMode, upload: Boolean): Flow<ExportProgress> { calls += 1; return emptyFlow() }
        override suspend fun exportEnrollment(enrollmentId: Long, upload: Boolean): Flow<ExportProgress> { calls += enrollmentId; return emptyFlow() }
        override fun history() = flowOf(emptyList<ExportRow>())
        override suspend fun retryUpload(exportId: Long) = Unit
        override suspend fun pingServer() = false
    }
    private fun TestScope.subject(repo: Repo, export: Export): MainViewModel {
        val data = FakeData(days = 1)
        return MainViewModel(repo, FakeDeviceRepository(data), FakeSyncController(data, backgroundScope), export).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }
    }
    @Test fun missingCurrentKeyDoesNotStartPackingAndShowsRecoveryInstruction() = runTest(dispatcher) {
        val export = Export(); val vm = subject(Repo(), export)
        vm.startExport(ExportMode.FULL, true); advanceUntilIdle()
        assertTrue(export.calls.isEmpty())
        assertEquals("请联系研究人员重新扫码", (vm.uiState.value.exportProgress as? ExportProgress.Failed)?.message)
    }
    @Test fun oldEnrollmentCannotBorrowCurrentKey() = runTest(dispatcher) {
        val export = Export().apply { keys += 1L }; val vm = subject(Repo(), export)
        vm.exportEnrollment(7, false); advanceUntilIdle()
        assertTrue(export.calls.isEmpty())
        assertTrue(vm.uiState.value.exportProgress is ExportProgress.Failed)
    }
    @Test fun recheckingKeyAllowsExportAfterSameEnrollmentRepair() = runTest(dispatcher) {
        val export = Export(); val vm = subject(Repo(), export)
        vm.startExport(ExportMode.FULL, false); advanceUntilIdle()
        assertEquals(0, export.calls.size)
        export.keys += 1L
        vm.startExport(ExportMode.FULL, false); advanceUntilIdle()
        assertEquals(listOf(1L), export.calls)
    }
}
