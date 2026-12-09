package com.lab.ringcollect

import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.testing.replay.FakeDeviceRepository
import com.lab.ringcollect.testing.replay.FakeSyncController
import com.lab.ringcollect.viewmodel.MainViewModel
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MainExportFailureTest {
    private val dispatcher = StandardTestDispatcher()
    @BeforeEach fun setup() { Dispatchers.setMain(dispatcher) }
    @AfterEach fun reset() { Dispatchers.resetMain() }

    private class Repo : ParticipantRepository {
        override val participant = MutableStateFlow<Participant?>(
            Participant("SYNTHETIC", 1, null, 1, enrollmentId = 1),
        )
        override suspend fun enroll(qrPayload: String): EnrollResult = error("unused")
    }

    private class Export(val next: suspend (Int) -> Flow<ExportProgress>) : ExportController {
        var calls = 0
        override suspend fun hasResearchKey(enrollmentId: Long) = true
        override suspend fun export(mode: ExportMode, upload: Boolean) = next(++calls)
        override suspend fun exportEnrollment(enrollmentId: Long, upload: Boolean) = next(++calls)
        override fun history() = flowOf(emptyList<ExportRow>())
        override suspend fun retryUpload(exportId: Long) = Unit
        override suspend fun pingServer() = false
    }

    private fun TestScope.subject(export: Export): MainViewModel {
        val data = FakeData(days = 1)
        return MainViewModel(Repo(), FakeDeviceRepository(data), FakeSyncController(data, backgroundScope), export).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }
    }

    @Test fun suspendingFlowConstructionFailureShowsOnlySafeMessage() = runTest(dispatcher) {
        val export = Export { delay(1); throw IOException("SYNTHETIC_PRIVATE_KEY_AND_OWNER") }
        val vm = subject(export)
        vm.startExport(ExportMode.FULL, false)
        advanceUntilIdle()
        assertEquals(1, export.calls)
        assertEquals(ExportProgress.Failed("导出失败，请稍后重试"), vm.uiState.value.exportProgress)
    }

    @Test fun collectionFailureReplacesRunningWithDismissibleSafeFailure() = runTest(dispatcher) {
        val vm = subject(Export {
            flow {
                emit(ExportProgress.Running(ExportStage.PACKING, 0.4f, "packing"))
                delay(1)
                throw IOException("SYNTHETIC_PRIVATE_PATH_AND_TOKEN")
            }
        })
        vm.exportEnrollment(1, false)
        runCurrent()
        assertTrue(vm.uiState.value.exportProgress is ExportProgress.Running)
        advanceUntilIdle()
        assertEquals(ExportProgress.Failed("导出失败，请稍后重试"), vm.uiState.value.exportProgress)
    }

    @Test fun cancellationDuringFlowConstructionIsNotReportedAsFailure() = runTest(dispatcher) {
        val export = Export { throw CancellationException("normal cancellation") }
        val vm = subject(export)
        vm.startExport(ExportMode.FULL, false)
        advanceUntilIdle()
        assertEquals(1, export.calls)
        assertNull(vm.uiState.value.exportProgress)
    }

    @Test fun cancelledOlderExportCannotPublishLateFailureOverNewerProgress() = runTest(dispatcher) {
        val export = Export { call ->
            if (call == 1) flow {
                emit(ExportProgress.Running(ExportStage.PACKING, 0.4f, "old"))
                try {
                    awaitCancellation()
                } finally {
                    // Some storage APIs translate cancellation cleanup into an IO error.
                    throw IOException("SYNTHETIC_OLD_PRIVATE_FAILURE")
                }
            } else flow {
                emit(ExportProgress.Running(ExportStage.SAVING, 0.75f, "new"))
                delay(1)
                emit(ExportProgress.Failed("new terminal"))
            }
        }
        val vm = subject(export)
        val seen = mutableListOf<ExportProgress?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.map { it.exportProgress }.collect { seen += it }
        }
        vm.startExport(ExportMode.FULL, false)
        runCurrent()
        assertEquals("old", (vm.uiState.value.exportProgress as ExportProgress.Running).message)
        vm.startExport(ExportMode.FULL, false)
        runCurrent()
        assertEquals("new", (vm.uiState.value.exportProgress as ExportProgress.Running).message)
        advanceUntilIdle()
        assertEquals(ExportProgress.Failed("new terminal"), vm.uiState.value.exportProgress)
        assertFalse(seen.contains(ExportProgress.Failed("导出失败，请稍后重试")))
    }
}
