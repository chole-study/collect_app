package com.lab.ringcollect.feature.sleep

import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertFalse
import com.lab.ringcollect.testing.replay.assertNotNull
import com.lab.ringcollect.testing.replay.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SleepViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterEach fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.vm(e: SleepEnv): SleepViewModel {
        val vm = SleepViewModel(e.repo, e.time)
        backgroundScope.launch(dispatcher) { vm.state.collect { } }
        advanceUntilIdle()
        return vm
    }

    @Test
    fun idleAtFirst_thenSleepingAfterStart_thenNeedsDiaryAfterWake() = runTest(dispatcher) {
        val e = SleepEnv()
        val vm = vm(e)
        assertEquals(SleepPhase.IDLE, vm.state.value.phase)
        assertFalse(vm.state.value.needsDiary)

        vm.startSleep(); advanceUntilIdle()
        assertEquals(SleepPhase.SLEEPING, vm.state.value.phase)
        assertEquals(SleepRingMarkLine.RECORDED, vm.state.value.ringMarkLine)

        e.time.advanceMs(7 * H); vm.refreshClock(); advanceUntilIdle()
        assertEquals(7 * H, vm.state.value.elapsedMs)

        vm.wake(); advanceUntilIdle()
        assertEquals(SleepPhase.IDLE, vm.state.value.phase)
        assertTrue(vm.state.value.needsDiary)

        vm.saveDiary(SleepDiary(quality = 3)); advanceUntilIdle()
        assertFalse(vm.state.value.needsDiary)
        assertEquals(3, assertNotNull(vm.state.value.snapshot.lastDiary).quality)
    }

    @Test
    fun after12Hours_promptsForForgottenWake_thenEndAtResolvesIt() = runTest(dispatcher) {
        val e = SleepEnv()
        val vm = vm(e)
        vm.startSleep(); advanceUntilIdle()
        val start = e.time.now
        e.time.advanceMs(12 * H + 5 * 60_000); vm.refreshClock(); advanceUntilIdle()
        assertEquals(SleepPhase.FORGOT_PROMPT, vm.state.value.phase)

        vm.endAt(start + 8 * H); advanceUntilIdle()
        assertEquals(SleepPhase.IDLE, vm.state.value.phase)
        assertEquals(SessionStatus.ENDED_ASSUMED, vm.state.value.snapshot.lastEnded?.status)
        assertTrue(vm.state.value.needsDiary)
    }

    @Test
    fun wakeWithoutActiveSession_doesNothing() = runTest(dispatcher) {
        val e = SleepEnv()
        val vm = vm(e)
        vm.wake(); advanceUntilIdle()
        assertEquals(SleepPhase.IDLE, vm.state.value.phase)
        assertEquals(0, e.sessions.allForExport().size)
    }

    @Test
    fun unsupportedRingMarker_showsNothing_butSessionStillRuns() = runTest(dispatcher) {
        val e = SleepEnv()
        e.marker.supported = false
        val vm = vm(e)
        vm.startSleep(); advanceUntilIdle()
        assertEquals(SleepPhase.SLEEPING, vm.state.value.phase)
        assertEquals(null, vm.state.value.ringMarkLine)
    }

    @Test
    fun waitingRing_showsConnectionLine() = runTest(dispatcher) {
        val e = SleepEnv()
        e.marker.connected = false
        val vm = vm(e)
        vm.startSleep(); advanceUntilIdle()
        assertEquals(SleepRingMarkLine.WAITING, vm.state.value.ringMarkLine)
    }
}
