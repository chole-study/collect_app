package com.lab.ringcollect.ui001

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.R
import com.lab.ringcollect.core.session.SessionCoordinator
import com.lab.ringcollect.feature.sleep.SleepPhase
import com.lab.ringcollect.feature.sleep.SleepSnapshot
import com.lab.ringcollect.screenshot.ScreenshotFixtures
import com.lab.ringcollect.screenshot.ScreenshotTestTheme
import com.lab.ringcollect.testing.replay.FakeRingSessionMarker
import com.lab.ringcollect.testing.replay.InMemorySessionRepository
import com.lab.ringcollect.ui.modules.SleepScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
class UI001LowBatteryClickTest {
    val compose = createComposeRule()
    @get:Rule val rules = RuleChain.outerRule(Ui001ComposeHostRule()).around(compose)

    @Test fun cancelCreatesNoSessionAndContinueCreatesExactlyOne() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sessions = InMemorySessionRepository()
        val fx = ScreenshotFixtures
        val coordinator = SessionCoordinator(sessions, FakeRingSessionMarker(), fixedTime(fx.nowUtcMs, fx.zone))
        var state by mutableStateOf(fx.sleepIdle)
        var startCalls = 0
        compose.setContent {
            ScreenshotTestTheme {
                SleepScreen(
                    state = state, zone = fx.zone, batteryPct = 10,
                    onStart = {
                        startCalls++
                        runBlocking {
                            coordinator.startSleep(10)
                            state = state.copy(snapshot = SleepSnapshot(active = sessions.active()), phase = SleepPhase.SLEEPING)
                        }
                    },
                    onWake = {}, onEndAt = {}, onEndUnknown = {}, onBackfill = { _, _ -> }, onSaveDiary = {},
                )
            }
        }
        // Enter through the normal action, never forceBatteryPrompt.
        compose.onNodeWithText(context.getString(R.string.sleep_start)).performClick()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.waitForIdle()
        assertEquals(0, startCalls)
        runBlocking { assertEquals(0, sessions.allForExport().size) }
        compose.onNodeWithText(context.getString(R.string.sleep_start)).performClick()
        compose.onNodeWithText(context.getString(R.string.sleep_battery_continue)).performClick()
        compose.waitForIdle()
        assertEquals(1, startCalls)
        runBlocking { assertEquals(1, sessions.allForExport().size) }
    }
}
