package com.lab.ringcollect.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.lab.ringcollect.ui.screenshot.SceneCompanionImport
import com.lab.ringcollect.ui.screenshot.SceneCycle
import com.lab.ringcollect.ui.screenshot.SceneExercise
import com.lab.ringcollect.ui.screenshot.SceneExerciseBackfill
import com.lab.ringcollect.ui.screenshot.SceneExportDone
import com.lab.ringcollect.ui.screenshot.SceneExportRecords
import com.lab.ringcollect.ui.screenshot.SceneMine
import com.lab.ringcollect.ui.screenshot.SceneMineExport
import com.lab.ringcollect.ui.screenshot.SceneMineSync
import com.lab.ringcollect.ui.screenshot.SceneNotWorn
import com.lab.ringcollect.ui.screenshot.SceneOnboardQr
import com.lab.ringcollect.ui.screenshot.SceneSleep
import com.lab.ringcollect.ui.screenshot.SceneSleepBattery
import com.lab.ringcollect.ui.screenshot.SceneSleepBackfill
import com.lab.ringcollect.viewmodel.MainUiState
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * D13 四个模块的主页面与关键流程截图。
 * 普通 `test` 只跑一遍渲染；要写出图片需 `recordRoborazzi*`（输出到 docs/deliveries/ARCH_screens/）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w412dp-h892dp-normal-notround-420dpi")
@LooperMode(LooperMode.Mode.PAUSED)
class ModuleRoborazziTest {

    private val phone = Modifier.width(412.dp).height(892.dp)
    private val fx = ScreenshotFixtures
    private val zone = fx.zone
    private val mine: MainUiState get() = fx.mine

    private fun shot(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        captureRoboImage("$name.png") { ScreenshotTestTheme { Box(phone) { content() } } }
    }

    @Test fun onboard_qr() = shot("onboard_qr") { SceneOnboardQr() }

    // 睡眠
    @Test fun sleep_idle() = shot("sleep_idle") { SceneSleep(fx.sleepIdle, zone) }
    @Test fun sleep_sleeping() = shot("sleep_sleeping") { SceneSleep(fx.sleepSleeping, zone) }
    @Test fun sleep_battery_low() = shot("sleep_battery_low") { SceneSleepBattery(fx.sleepIdle, zone) }
    @Test fun sleep_forgot_wake() = shot("sleep_forgot_wake") { SceneSleep(fx.sleepForgot, zone) }
    @Test fun sleep_diary() = shot("sleep_diary") { SceneSleep(fx.sleepDiary, zone) }
    @Test fun sleep_backfill() = shot("sleep_backfill") { SceneSleepBackfill(fx.sleepIdle, zone) }

    // 运动
    @Test fun exercise_pick() = shot("exercise_pick") { SceneExercise(fx.exercisePick, zone) }
    @Test fun exercise_countdown() = shot("exercise_countdown") { SceneExercise(fx.exerciseCountdown, zone) }
    @Test fun exercise_need_type() = shot("exercise_need_type") { SceneExercise(fx.exerciseNeedType, zone) }
    @Test fun exercise_running() = shot("exercise_running") { SceneExercise(fx.exerciseRunning, zone) }
    @Test fun exercise_rpe() = shot("exercise_rpe") { SceneExercise(fx.exerciseRpe, zone) }
    @Test fun exercise_backfill() = shot("exercise_backfill") { SceneExerciseBackfill(fx.exercisePick, zone) }

    // 女性
    @Test fun cycle_period_idle() = shot("cycle_period_idle") { SceneCycle(fx.cycleIdle) }
    @Test fun cycle_lh_suggest() = shot("cycle_lh_suggest") { SceneCycle(fx.cycleSuggest) }
    @Test fun cycle_lh_recorded() = shot("cycle_lh_recorded") { SceneCycle(fx.cycleRecorded) }
    @Test fun cycle_period_open() = shot("cycle_period_open") { SceneCycle(fx.cyclePeriodOpen) }
    @Test fun cycle_lh_photo() = shot("cycle_lh_photo") { SceneCycle(fx.cycleLhPhoto) }

    // 我的
    @Test fun mine_main() = shot("mine_main") { SceneMine(mine) }
    @Test fun mine_sync_sheet() = shot("mine_sync_sheet") { SceneMineSync(mine) }
    @Test fun mine_export_sheet() = shot("mine_export_sheet") { SceneMineExport(mine) }
    @Test fun mine_export_done() = shot("mine_export_done") { SceneExportDone(mine, fx.exportRow(3, 24_000_000)) }
    @Test fun mine_export_records() = shot("mine_export_records") { SceneExportRecords(mine) }
    @Test fun mine_companion_import() = shot("mine_companion_import") { SceneCompanionImport() }
    @Test fun mine_not_worn() = shot("mine_not_worn") { SceneNotWorn(fx.nowUtcMs, zone) }
}
