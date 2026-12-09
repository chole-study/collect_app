package com.lab.ringcollect.ui001

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.lab.ringcollect.feature.cycle.CycleUiState
import com.lab.ringcollect.feature.cycle.LhPrompt
import com.lab.ringcollect.feature.cycle.LhWindow
import com.lab.ringcollect.feature.cycle.NotTestedRecord
import com.lab.ringcollect.screenshot.ScreenshotFixtures
import com.lab.ringcollect.screenshot.ScreenshotTestTheme
import com.lab.ringcollect.ui.screenshot.SceneCycle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w412dp-h892dp-normal-notround-420dpi")
@LooperMode(LooperMode.Mode.PAUSED)
class UI001ScreenshotRecordTest {
    @Test fun existingRecordedScreenshotMustContainATodaysActualSyntheticRecord() {
        val state = ScreenshotFixtures.cycleRecorded
        assertTrue("Setting lhPrompt=RECORDED is insufficient", state.todayLhDone)
        assertTrue(state.snapshot.lhTests.any { it.localDate == state.todayLocalDate })
        assertFalse(state.todayNotTested)
        shot("ui001_cycle_real_recorded", state)
    }

    @Test fun notTestedScreenshotComesFromANotTestedRecordNotJustPromptText() {
        val original = ScreenshotFixtures.cycleSuggest
        val snapshot = original.snapshot.copy(
                lhTests = emptyList(),
                notTested = listOf(NotTestedRecord(9001, original.todayLocalDate, "synthetic fixture")),
            )
        val state = original.copy(
            snapshot = snapshot,
            lhPrompt = LhWindow.prompt(snapshot, original.todayLocalDate),
        )
        assertTrue(state.todayNotTested)
        assertFalse(state.todayLhDone)
        shot("ui001_cycle_real_not_tested", state)
    }

    private fun shot(name: String, state: CycleUiState) {
        captureRoboImage("$name.png") {
            ScreenshotTestTheme { Box(Modifier.width(412.dp).height(892.dp)) { SceneCycle(state) } }
        }
    }
}
