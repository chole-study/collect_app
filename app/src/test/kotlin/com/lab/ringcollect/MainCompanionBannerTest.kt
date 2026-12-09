package com.lab.ringcollect

import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.testing.replay.*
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
class MainCompanionBannerTest {
    private val dispatcher = StandardTestDispatcher()
    @BeforeEach fun setup() { Dispatchers.setMain(dispatcher) }
    @AfterEach fun reset() { Dispatchers.resetMain() }

    private fun TestScope.subject(includeOura: Boolean, installed: Boolean, oldData: Boolean): MainViewModel {
        val data = FakeData(days = 1)
        val delegate = FakeDeviceRepository(data)
        val deviceRepo = object : DeviceRepository by delegate {
            override val devices = flowOf(data.devices.filter { includeOura || it.ringType != RingType.OURA }.map {
                DeviceStatus(it, null, DeviceConnection.DISCONNECTED, null, null, null,
                    if (it.ringType == RingType.OURA && oldData) System.currentTimeMillis() - 20 * 3_600_000L else null, null)
            })
            override val ouraCapture = flowOf(CaptureStatus(installed, null, false, false, emptyMap()))
        }
        return MainViewModel(FakeParticipantRepository(data), deviceRepo,
            FakeSyncController(data, backgroundScope), FakeExportController(data)).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }
    }

    @Test fun selfRingOnlyDoesNotPromptForAnUnusedOuraImport() = runTest(dispatcher) {
        val vm = subject(false, false, false); advanceUntilIdle()
        assertFalse(vm.uiState.value.showCompanionNotReadyBanner)
        assertFalse(vm.uiState.value.showCompanionStaleBanner)
        assertTrue(vm.uiState.value.devices.any { it.device.ringType == RingType.XALGO })
    }
    @Test fun actualOuraWithoutImportedDataKeepsItsReminder() = runTest(dispatcher) {
        val vm = subject(true, false, false); advanceUntilIdle()
        assertTrue(vm.uiState.value.showCompanionNotReadyBanner)
        assertFalse(vm.uiState.value.showCompanionStaleBanner)
    }
    @Test fun actualOuraWithOldDataKeepsItsStaleReminder() = runTest(dispatcher) {
        val vm = subject(true, true, true); advanceUntilIdle()
        assertFalse(vm.uiState.value.showCompanionNotReadyBanner)
        assertTrue(vm.uiState.value.showCompanionStaleBanner)
    }
}
