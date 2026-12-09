package com.lab.ringcollect.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import org.robolectric.Robolectric
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import com.github.takahirom.roborazzi.captureRoboImage
import com.lab.ringcollect.core.model.session.ActivityTier
import com.lab.ringcollect.ui.modules.ExerciseScreen
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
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
class SwimmingDisabledTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun swimming_scrolledIntoViewport_disabledRadioAndTouchCannotSelect() {
        val selected = mutableListOf<Int>()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            ScreenshotTestTheme {
                Box(Modifier.width(412.dp).height(892.dp)) {
                    ExerciseScreen(ScreenshotFixtures.exercisePick, ScreenshotFixtures.zone,
                        { selected += it }, {}, {}, {}, {}, {}, { _, _, _ -> },
                        initialOpen = setOf(ActivityTier.CORE, ActivityTier.COMMON, ActivityTier.SCHEDULABLE))
                }
            }
        }
        compose.onNodeWithText("游泳", substring = true).assertIsNotDisplayed()
        compose.onNodeWithText("游泳", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("暂不可选").assertIsDisplayed()
        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .filter(isNotEnabled()).assertCountEquals(1)
        compose.onNodeWithText("游泳", substring = true).performTouchInput { click() }
        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .filter(isNotEnabled())[0].performTouchInput { click() }
        compose.runOnIdle { assertEquals(emptyList<Int>(), selected) }
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val root = if (cwd.name == "app") cwd.parentFile else cwd
        val output = File(root, "docs/中层/UI交互/资料/UI-002/第3轮/swimming_disabled.png")
        output.parentFile.mkdirs()
        compose.onRoot().captureRoboImage(output.path)
        controller.pause().stop().destroy()
    }
}
