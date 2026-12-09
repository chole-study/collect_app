package com.lab.ringcollect.exercise

import com.lab.ringcollect.core.session.SessionCoordinator
import com.lab.ringcollect.feature.exercise.DefaultExerciseRepository
import com.lab.ringcollect.feature.exercise.ExercisePhase
import com.lab.ringcollect.feature.exercise.ExerciseViewModel
import com.lab.ringcollect.testing.replay.FakeRingSessionMarker
import com.lab.ringcollect.testing.replay.FixedTimeSource
import com.lab.ringcollect.testing.replay.InMemoryLabelRepository
import com.lab.ringcollect.testing.replay.InMemorySessionRepository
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExerciseCountdownTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterEach fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.viewModel(): Pair<ExerciseViewModel, InMemorySessionRepository> {
        val time = FixedTimeSource(1_794_304_800_000L)
        val sessions = InMemorySessionRepository()
        val marker = FakeRingSessionMarker().also { it.clockSec = { time.now / 1000 } }
        val repo = DefaultExerciseRepository(
            SessionCoordinator(sessions, marker, time),
            sessions,
            InMemoryLabelRepository(),
            time,
        )
        val vm = ExerciseViewModel(repo, time)
        backgroundScope.launch(dispatcher) { vm.state.collect { } }
        advanceUntilIdle()
        return vm to sessions
    }

    @Test
    fun startShowsThreeSecondCountdownBeforeCreatingSession() = runTest(dispatcher) {
        val (vm, sessions) = viewModel()
        vm.select(1)
        advanceUntilIdle()
        vm.start()
        advanceUntilIdle()
        assertEquals(ExercisePhase.COUNTDOWN, vm.state.value.phase)
        assertEquals(3, vm.state.value.countdownSec)
        assertNull(sessions.active())

        vm.tickCountdown(); advanceUntilIdle()
        assertEquals(2, vm.state.value.countdownSec)
        assertNull(sessions.active())
        vm.tickCountdown(); advanceUntilIdle()
        assertEquals(1, vm.state.value.countdownSec)
        assertNull(sessions.active())

        vm.tickCountdown(); advanceUntilIdle()
        assertEquals(ExercisePhase.RUNNING, vm.state.value.phase)
        assertNull(vm.state.value.countdownSec)
        assertEquals(1, sessions.active()?.activityTypeId)
    }

    @Test
    fun cancelDuringCountdownDoesNotStartSession() = runTest(dispatcher) {
        val (vm, sessions) = viewModel()
        vm.select(1)
        advanceUntilIdle()
        vm.start()
        advanceUntilIdle()
        assertEquals(ExercisePhase.COUNTDOWN, vm.state.value.phase)

        vm.cancelCountdown()
        advanceUntilIdle()
        assertEquals(ExercisePhase.PICK, vm.state.value.phase)
        assertNull(vm.state.value.countdownSec)
        assertNull(sessions.active())
        assertTrue(vm.state.value.canStart)

        vm.tickCountdown()
        advanceUntilIdle()
        assertNull(sessions.active())
    }
}
