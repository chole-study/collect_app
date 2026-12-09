package com.lab.ringcollect.feature.cycle

import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertFalse
import com.lab.ringcollect.testing.replay.assertNotNull
import com.lab.ringcollect.testing.replay.assertNull
import com.lab.ringcollect.testing.replay.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

private class FakeSanitizer(var result: SanitizedPhoto? = SanitizedPhoto(byteArrayOf(9, 9), 100, 80)) : PhotoSanitizer {
    override suspend fun sanitize(raw: ByteArray): SanitizedPhoto? = result
}

@OptIn(ExperimentalCoroutinesApi::class)
class CycleViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterEach fun tearDown() = Dispatchers.resetMain()

    @Test fun staleCameraCallbackCannotBecomeNewParticipantsPhoto() = runTest(dispatcher) {
        val e = CycleEnv()
        val repo = object : CycleRepository by e.repo { override suspend fun currentEnrollmentId() = 2L }
        val vm = CycleViewModel(repo, FakeSanitizer(), e.time)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.onPhotoCaptured(byteArrayOf(1), 1L); advanceUntilIdle()
        assertNull(vm.state.value.pendingPhoto)
        assertEquals(0, e.attachments.allForExport().size)
    }

    @Test fun enrollmentChangeWhileSanitizingCannotPublishOldPhoto() = runTest(dispatcher) {
        val e = CycleEnv()
        var owner = 1L
        val repo = object : CycleRepository by e.repo { override suspend fun currentEnrollmentId() = owner }
        val sanitizer = object : PhotoSanitizer {
            override suspend fun sanitize(raw: ByteArray): SanitizedPhoto { owner = 2L; return e.photo }
        }
        val vm = CycleViewModel(repo, sanitizer, e.time)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.onPhotoCaptured(byteArrayOf(1), 1L); advanceUntilIdle()
        assertNull(vm.state.value.pendingPhoto)
    }

    @Test fun pendingPhotoFromEndedEnrollmentCannotBeSavedUnderNextEnrollment() = runTest(dispatcher) {
        val e = CycleEnv()
        var owner = 1L
        val repo = object : CycleRepository by e.repo { override suspend fun currentEnrollmentId() = owner }
        val vm = CycleViewModel(repo, FakeSanitizer(), e.time)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.onPhotoCaptured(byteArrayOf(1), 1L); advanceUntilIdle()
        assertNotNull(vm.state.value.pendingPhoto)
        owner = 2L
        vm.saveLh(LhRead.POS); advanceUntilIdle()
        assertEquals(0, e.labels.snapshot.size)
        assertEquals(0, e.attachments.allForExport().size)
        assertNull(vm.state.value.pendingPhoto)
    }

    private fun TestScope.vm(e: CycleEnv, s: FakeSanitizer = FakeSanitizer()): Pair<CycleViewModel, MutableList<CycleEvent>> {
        val vm = CycleViewModel(e.repo, s, e.time)
        val events = mutableListOf<CycleEvent>()
        backgroundScope.launch(dispatcher) { vm.state.collect { } }
        // 事件收集器用 Unconfined：backgroundScope 里的任务不会被 advanceUntilIdle 等待，Standard 调度器下会漏收。
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events += it } }
        advanceUntilIdle()
        return vm to events
    }

    @Test
    fun todayIsLocalDate_andPeriodFlowStartsAndEnds() = runTest(dispatcher) {
        val e = CycleEnv()
        val (vm, events) = vm(e)
        assertEquals("2026-11-10", vm.state.value.todayLocalDate)
        vm.startPeriod(PeriodFlow.MEDIUM); advanceUntilIdle()
        assertEquals("2026-11-10", vm.state.value.openPeriod?.startLocalDate)
        vm.startPeriod(PeriodFlow.LIGHT); advanceUntilIdle()
        vm.endPeriod(); advanceUntilIdle()
        assertNull(vm.state.value.openPeriod)
        assertEquals(listOf(CycleEvent.PERIOD_STARTED, CycleEvent.PERIOD_ALREADY_OPEN, CycleEvent.PERIOD_ENDED), events)
    }

    @Test
    fun lhPhotoFlow_capture_save_clearsPending() = runTest(dispatcher) {
        val e = CycleEnv()
        val (vm, events) = vm(e)
        vm.onPhotoCaptured(byteArrayOf(1), 1L); advanceUntilIdle()
        assertNotNull(vm.state.value.pendingPhoto)
        vm.saveLh(LhRead.POS); advanceUntilIdle()
        assertNull(vm.state.value.pendingPhoto, "保存后不再保留/展示照片")
        assertEquals(0, vm.state.value.retakesUsed)
        assertTrue(vm.state.value.todayLhDone)
        assertEquals(listOf(CycleEvent.LH_SAVED), events)
        assertEquals(1, e.attachments.allForExport().size)
    }

    @Test
    fun retakes_areLimitedToThree() = runTest(dispatcher) {
        val e = CycleEnv()
        val (vm, events) = vm(e)
        repeat(3) {
            vm.onPhotoCaptured(byteArrayOf(1), 1L); advanceUntilIdle()
            assertTrue(vm.state.value.canRetake)
            vm.retakePhoto(); advanceUntilIdle()
            assertNull(vm.state.value.pendingPhoto)
        }
        assertEquals(3, vm.state.value.retakesUsed)
        vm.onPhotoCaptured(byteArrayOf(1), 1L); advanceUntilIdle()
        assertFalse(vm.state.value.canRetake)
        vm.retakePhoto(); advanceUntilIdle()
        assertNotNull(vm.state.value.pendingPhoto, "第 4 次重拍被拒绝，当前照片保留")
        assertEquals(listOf(CycleEvent.RETAKE_LIMIT), events)
    }

    @Test
    fun sanitizerFailure_keepsNoPhoto_andSaveWithoutPhotoStillWorks() = runTest(dispatcher) {
        val e = CycleEnv()
        val (vm, events) = vm(e, FakeSanitizer(null))
        vm.onPhotoCaptured(byteArrayOf(0), 1L); advanceUntilIdle()
        assertNull(vm.state.value.pendingPhoto)
        vm.saveLh(LhRead.NEG); advanceUntilIdle()
        assertEquals(0, e.labels.snapshot.size, "没有照片时 saveLh 不落库")
        vm.saveLhWithoutPhoto(LhRead.NEG); advanceUntilIdle()
        assertEquals(listOf(CycleEvent.PHOTO_FAILED, CycleEvent.NO_PHOTO_TO_SAVE, CycleEvent.LH_SAVED_NO_PHOTO), events)
        assertEquals(1, e.labels.snapshot.size)
    }

    @Test
    fun notTestedAndNotWorn() = runTest(dispatcher) {
        val e = CycleEnv()
        val (vm, events) = vm(e)
        vm.markNotTested("出差"); advanceUntilIdle()
        assertTrue(vm.state.value.todayNotTested)
        vm.markNotWorn(e.time.now, e.time.now - 1, "forgot"); advanceUntilIdle()
        vm.markNotWorn(e.time.now - 3_600_000L, e.time.now, "forgot"); advanceUntilIdle()
        assertEquals(listOf(CycleEvent.NOT_TESTED_SAVED, CycleEvent.INVALID_TIME, CycleEvent.NOT_WORN_SAVED), events)
    }
}
