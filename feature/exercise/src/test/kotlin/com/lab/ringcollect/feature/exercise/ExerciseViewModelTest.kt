package com.lab.ringcollect.feature.exercise

import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertFalse
import com.lab.ringcollect.testing.replay.assertNotNull
import com.lab.ringcollect.testing.replay.assertNull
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
class ExerciseViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterEach fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.vm(e: ExerciseEnv): ExerciseViewModel {
        val vm = ExerciseViewModel(e.repo, e.time)
        backgroundScope.launch(dispatcher) { vm.state.collect { } }
        advanceUntilIdle()
        return vm
    }

    private fun TestScope.finishCountdown(vm: ExerciseViewModel) {
        assertEquals(ExercisePhase.COUNTDOWN, vm.state.value.phase)
        assertEquals(3, vm.state.value.countdownSec)
        assertNull(vm.state.value.active)
        repeat(3) {
            vm.tickCountdown()
            advanceUntilIdle()
        }
    }

    @Test
    fun cannotStartWithoutPickingAType() = runTest(dispatcher) {
        val e = ExerciseEnv()
        val vm = vm(e)
        assertFalse(vm.state.value.canStart)
        vm.start(); advanceUntilIdle()
        assertEquals(ExercisePhase.PICK, vm.state.value.phase)
        assertNull(e.sessions.active())
    }

    @Test
    fun typeStartEndRpe_walksThroughAllPhases() = runTest(dispatcher) {
        val e = ExerciseEnv()
        val vm = vm(e)
        vm.select(3); advanceUntilIdle()
        assertTrue(vm.state.value.canStart)

        vm.start(); advanceUntilIdle()
        finishCountdown(vm)
        assertEquals(ExercisePhase.RUNNING, vm.state.value.phase)
        assertEquals(3, vm.state.value.active?.activityTypeId)
        assertTrue(vm.state.value.activeType?.nameZh.orEmpty().startsWith("跑步"))

        e.time.advanceMs(5 * MIN); vm.refreshClock(); advanceUntilIdle()
        assertEquals(5 * MIN, vm.state.value.elapsedMs)
        assertTrue(vm.state.value.belowRecommendedMinMs > 0, "跑步建议至少 15 分钟")

        e.time.advanceMs(25 * MIN); vm.refreshClock(); advanceUntilIdle()
        assertEquals(0L, vm.state.value.belowRecommendedMinMs)

        vm.end(); advanceUntilIdle()
        assertEquals(ExercisePhase.NEEDS_RPE, vm.state.value.phase)

        vm.saveRpe(6); advanceUntilIdle()
        assertEquals(ExercisePhase.PICK, vm.state.value.phase)
        assertEquals(6, assertNotNull(vm.state.value.lastEnded).rpe)
    }

    @Test
    fun selectingUnknownType_isIgnored() = runTest(dispatcher) {
        val vm = vm(ExerciseEnv())
        vm.select(999); advanceUntilIdle()
        assertNull(vm.state.value.selectedTypeId)
        vm.select(12); advanceUntilIdle() // 游泳未开放
        assertNull(vm.state.value.selectedTypeId)
    }

    @Test
    fun discard_returnsToPick_withoutAskingForRpe() = runTest(dispatcher) {
        val e = ExerciseEnv()
        val vm = vm(e)
        vm.select(1); vm.start(); advanceUntilIdle()
        finishCountdown(vm)
        e.time.advanceMs(3 * MIN)
        vm.discard(); advanceUntilIdle()
        assertEquals(ExercisePhase.PICK, vm.state.value.phase)
        assertEquals(1, e.sessions.allForExport().size, "丢弃的数据保留，导出时标记")
    }

    @Test
    fun skipRpe_returnsToPick_andNextExerciseStillAsksForRpe() = runTest(dispatcher) {
        val e = ExerciseEnv()
        val vm = vm(e)
        vm.select(1); vm.start(); advanceUntilIdle()
        finishCountdown(vm)
        e.time.advanceMs(20 * MIN)
        vm.end(); advanceUntilIdle()
        assertEquals(ExercisePhase.NEEDS_RPE, vm.state.value.phase)

        vm.skipRpe(); advanceUntilIdle()
        assertEquals(ExercisePhase.PICK, vm.state.value.phase)
        assertNull(assertNotNull(vm.state.value.lastEnded).rpe, "跳过不会写入强度")

        // 跳过只对那一次生效：下一次运动结束后仍然会询问 RPE
        vm.select(1); vm.start(); advanceUntilIdle()
        finishCountdown(vm)
        e.time.advanceMs(20 * MIN)
        vm.end(); advanceUntilIdle()
        assertEquals(ExercisePhase.NEEDS_RPE, vm.state.value.phase)
    }

    @Test
    fun countdownStart_createsSessionOnlyAfterThreeTicks() = runTest(dispatcher) {
        val e = ExerciseEnv()
        val vm = vm(e)
        vm.select(1); advanceUntilIdle()
        vm.start(); advanceUntilIdle()
        assertEquals(ExercisePhase.COUNTDOWN, vm.state.value.phase)
        assertEquals(3, vm.state.value.countdownSec)
        assertNull(e.sessions.active())

        vm.tickCountdown(); advanceUntilIdle()
        assertEquals(2, vm.state.value.countdownSec)
        assertNull(e.sessions.active())
        vm.tickCountdown(); advanceUntilIdle()
        assertEquals(1, vm.state.value.countdownSec)
        assertNull(e.sessions.active())

        vm.tickCountdown(); advanceUntilIdle()
        assertEquals(ExercisePhase.RUNNING, vm.state.value.phase)
        assertNull(vm.state.value.countdownSec)
        assertEquals(1, assertNotNull(e.sessions.active()).activityTypeId)
    }

    @Test
    fun cancelCountdown_doesNotStartSession() = runTest(dispatcher) {
        val e = ExerciseEnv()
        val vm = vm(e)
        vm.select(1); advanceUntilIdle()
        vm.start(); advanceUntilIdle()
        assertEquals(ExercisePhase.COUNTDOWN, vm.state.value.phase)

        vm.cancelCountdown(); advanceUntilIdle()
        assertEquals(ExercisePhase.PICK, vm.state.value.phase)
        assertNull(vm.state.value.countdownSec)
        assertNull(e.sessions.active())
        assertTrue(vm.state.value.canStart)

        vm.tickCountdown(); advanceUntilIdle()
        assertNull(e.sessions.active(), "取消后再走一秒也不开始")
    }
}
