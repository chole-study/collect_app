package com.lab.ringcollect.ui001

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.session.SessionCoordinator
import com.lab.ringcollect.core.session.StartResult
import com.lab.ringcollect.feature.exercise.ActivityChoice
import com.lab.ringcollect.feature.exercise.ExercisePhase
import com.lab.ringcollect.feature.exercise.ExerciseRepository
import com.lab.ringcollect.feature.exercise.ExerciseSnapshot
import com.lab.ringcollect.feature.exercise.ExerciseViewModel
import com.lab.ringcollect.screenshot.ScreenshotTestTheme
import com.lab.ringcollect.testing.replay.FakeRingSessionMarker
import com.lab.ringcollect.testing.replay.InMemorySessionRepository
import com.lab.ringcollect.ui.modules.ExerciseRoute
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.rules.RuleChain
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class UI001CountdownRouteTest {
    val compose = createComposeRule()
    @get:Rule val rules = RuleChain.outerRule(Ui001ComposeHostRule()).around(compose)

    @Test fun leavingRouteAtOneSecondThenReturningCannotStartAnExercise() {
        val sessions = InMemorySessionRepository()
        val time = fixedTime(Instant.parse("2026-11-12T10:00:00Z").toEpochMilli(), ZoneId.of("Asia/Shanghai"))
        val coordinator = SessionCoordinator(sessions, FakeRingSessionMarker(), time)
        var startCalls = 0
        val repository = Proxy.newProxyInstance(
            ExerciseRepository::class.java.classLoader, arrayOf(ExerciseRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "observe" -> sessions.observeActive().map { ExerciseSnapshot(active = it) }
                "choices" -> ActivityCatalogV1.selectable().map { ActivityChoice(it, it.priorityRank != null) }
                "choicesFlow" -> kotlinx.coroutines.flow.MutableStateFlow(ActivityCatalogV1.selectable().map { ActivityChoice(it, it.priorityRank != null) })
                "refreshChoices" -> kotlin.Unit
                "start" -> {
                    startCalls++
                    runBlocking { coordinator.startExercise(args!![0] as Int, args[1] as Int?) }
                }
                else -> error("Unexpected ExerciseRepository call: ${method.name}")
            }
        } as ExerciseRepository
        val viewModel = ExerciseViewModel(repository, time)
        var visible by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ScreenshotTestTheme {
                if (visible) ExerciseRoute(snackbar = remember { SnackbarHostState() }, viewModel = viewModel)
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { viewModel.select(1) }
        compose.waitForIdle()
        compose.runOnIdle { viewModel.start() }
        compose.waitForIdle()
        // Use the same production Route/LaunchedEffect as bottom navigation; keep the VM alive.
        compose.mainClock.advanceTimeBy(2_100)
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(ExercisePhase.COUNTDOWN, viewModel.state.value.phase)
            assertEquals("Precondition: leave with exactly one second remaining", 1, viewModel.state.value.countdownSec)
        }
        compose.runOnIdle { visible = false }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(10 * 60 * 1_000L)
        compose.waitForIdle()
        assertEquals(0, startCalls)
        compose.runOnIdle { visible = true }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals("Leaving the exercise page cancels pending intent", ExercisePhase.PICK, viewModel.state.value.phase)
            assertNull(viewModel.state.value.countdownSec)
        }
        compose.mainClock.advanceTimeBy(5_000)
        compose.waitForIdle()
        assertEquals(0, startCalls)
        runBlocking { assertNull(sessions.active()) }
    }
}
