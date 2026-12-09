package com.lab.ringcollect.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.lab.ringcollect.core.model.session.ActivityTier
import com.lab.ringcollect.ui.screenshot.SceneExercise
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** CAT-1 活动目录选择器。图片写到 docs/deliveries/CAT-1_screens/。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w412dp-h892dp-normal-notround-420dpi")
@LooperMode(LooperMode.Mode.PAUSED)
class Cat1RoborazziTest {
    private val fx = ScreenshotFixtures
    private val zone = fx.zone
    private val outDir: File = File(System.getProperty("user.dir") ?: ".").let { cwd ->
        val root = if (cwd.name == "app") cwd.parentFile ?: cwd else cwd
        File(root, "docs/deliveries/CAT-1_screens").also { it.mkdirs() }
    }

    private fun shot(name: String, heightDp: Int, content: @androidx.compose.runtime.Composable () -> Unit) {
        captureRoboImage(File(outDir, "$name.png")) {
            ScreenshotTestTheme { Box(Modifier.width(412.dp).height(heightDp.dp)) { content() } }
        }
    }

    @Test fun core_open() = shot("core_open", 1400) {
        SceneExercise(fx.exercisePick, zone, initialOpen = setOf(ActivityTier.CORE))
    }

    @Test fun common_open() = shot("common_open", 892) {
        SceneExercise(fx.exercisePick, zone, initialOpen = setOf(ActivityTier.COMMON), pickerScrollPx = 1500)
    }

    @Test fun scheduled_open() = shot("scheduled_open", 1600) {
        SceneExercise(fx.exercisePick, zone, initialOpen = setOf(ActivityTier.SCHEDULABLE))
    }

    @Test fun custom() = shot("custom", 1200) {
        SceneExercise(fx.exercisePick, zone, initialOpen = emptySet())
    }

    @Test fun search() = shot("search", 1400) {
        SceneExercise(fx.exercisePick, zone, initialQuery = "球", initialOpen = emptySet())
    }
}
