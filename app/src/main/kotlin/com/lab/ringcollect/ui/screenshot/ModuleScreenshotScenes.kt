package com.lab.ringcollect.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.ExportRow
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.feature.cycle.CycleUiState
import com.lab.ringcollect.core.model.session.ActivityTier
import com.lab.ringcollect.feature.exercise.ExerciseUiState
import com.lab.ringcollect.feature.sleep.SleepUiState
import com.lab.ringcollect.ui.ModuleBottomBar
import com.lab.ringcollect.ui.ModuleTab
import com.lab.ringcollect.ui.modules.CompanionImportPage
import com.lab.ringcollect.ui.modules.CycleScreen
import com.lab.ringcollect.ui.modules.ExerciseBackfillDialog
import com.lab.ringcollect.ui.modules.ExerciseScreen
import com.lab.ringcollect.ui.modules.ExportProgressDialog
import com.lab.ringcollect.ui.modules.ExportRecordsPage
import com.lab.ringcollect.ui.modules.ExportSheet
import com.lab.ringcollect.ui.modules.MineScreen
import com.lab.ringcollect.ui.modules.NotWornPage
import com.lab.ringcollect.ui.modules.SleepBackfillDialog
import com.lab.ringcollect.ui.modules.SleepScreen
import com.lab.ringcollect.ui.modules.SyncSheet
import com.lab.ringcollect.ui.onboarding.OnboardQr
import com.lab.ringcollect.viewmodel.MainUiState
import java.time.ZoneId

/** 截图专用场景：把各模块页面放进和真实 App 一样的底栏壳里，状态由测试夹具给定。 */
@Composable
private fun SceneShell(tab: ModuleTab, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Scaffold(modifier = modifier.fillMaxSize(), bottomBar = { ModuleBottomBar(tab) {} }) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) { content() }
    }
}

@Composable
private fun SceneSheetOver(modifier: Modifier = Modifier, content: @Composable () -> Unit, sheet: @Composable () -> Unit) {
    Box(modifier.fillMaxSize()) {
        content()
        Surface(
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
            tonalElevation = 4.dp,
            shadowElevation = 8.dp,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
        ) { sheet() }
    }
}

@Composable
fun SceneOnboardQr(modifier: Modifier = Modifier) {
    OnboardQr(error = null, onSimulate = {}, onBack = {}, modifier = modifier.fillMaxSize())
}

@Composable
fun SceneSleep(state: SleepUiState, zone: ZoneId, modifier: Modifier = Modifier) {
    SceneShell(ModuleTab.Sleep, modifier) {
        SleepScreen(state, zone, {}, {}, {}, {}, { _, _ -> }, {})
    }
}

@Composable
fun SceneSleepBattery(state: SleepUiState, zone: ZoneId, modifier: Modifier = Modifier) {
    SceneShell(ModuleTab.Sleep, modifier) {
        SleepScreen(
            state, zone, {}, {}, {}, {}, { _, _ -> }, {},
            batteryPct = 20,
            forceBatteryPrompt = true,
        )
    }
}

@Composable
fun SceneSleepBackfill(state: SleepUiState, zone: ZoneId, modifier: Modifier = Modifier) {
    SceneShell(ModuleTab.Sleep, modifier) {
        SleepScreen(state, zone, {}, {}, {}, {}, { _, _ -> }, {})
        SleepBackfillDialog(nowUtcMs = state.nowUtcMs, zone = zone, onDismiss = {}, onSave = { _, _ -> })
    }
}

@Composable
fun SceneExercise(
    state: ExerciseUiState,
    zone: ZoneId,
    modifier: Modifier = Modifier,
    initialQuery: String = "",
    initialOpen: Set<ActivityTier> = setOf(ActivityTier.CORE),
    pickerScrollPx: Int = 0,
) {
    SceneShell(ModuleTab.Exercise, modifier) {
        ExerciseScreen(
            state, zone, {}, {}, {}, {}, {}, {}, { _, _, _ -> },
            initialQuery = initialQuery,
            initialOpen = initialOpen,
            pickerScrollPx = pickerScrollPx,
        )
    }
}

@Composable
fun SceneExerciseBackfill(state: ExerciseUiState, zone: ZoneId, modifier: Modifier = Modifier) {
    SceneShell(ModuleTab.Exercise, modifier) {
        ExerciseScreen(state, zone, {}, {}, {}, {}, {}, {}, { _, _, _ -> })
        ExerciseBackfillDialog(state.choices, state.nowUtcMs, zone, {}, { _, _, _ -> })
    }
}

@Composable
fun SceneCycle(state: CycleUiState, modifier: Modifier = Modifier) {
    SceneShell(ModuleTab.Cycle, modifier) {
        CycleScreen(state, { _, _, _ -> }, {}, { _, _ -> }, {}, {}, {}, { _, _ -> }, { _, _ -> }, {})
    }
}

@Composable
fun SceneMine(state: MainUiState, modifier: Modifier = Modifier) {
    SceneShell(ModuleTab.Mine, modifier) {
        MineScreen(state, {}, {}, {}, {}, {}, {})
    }
}

@Composable
fun SceneMineSync(state: MainUiState, modifier: Modifier = Modifier) {
    SceneSheetOver(modifier, content = { SceneMine(state) }, sheet = { SyncSheet({}, {}, {}) })
}

@Composable
fun SceneMineExport(state: MainUiState, modifier: Modifier = Modifier) {
    SceneSheetOver(modifier, content = { SceneMine(state) }, sheet = { ExportSheet { _: ExportMode, _: Boolean -> } })
}

@Composable
fun SceneExportDone(state: MainUiState, row: ExportRow, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize()) {
        SceneMine(state)
        ExportProgressDialog(ExportProgress.Done(row), onDismiss = {})
    }
}

@Composable
fun SceneExportRecords(state: MainUiState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize()) { ExportRecordsPage(state, onBack = {}, onExportEnrollment = {}) }
}

@Composable
fun SceneCompanionImport(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize()) { CompanionImportPage(running = false, onBack = {}, onPickZip = {}) }
}

@Composable
fun SceneNotWorn(nowUtcMs: Long, zone: ZoneId, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize()) { NotWornPage(nowUtcMs, zone, onBack = {}, onSave = { _, _, _ -> }) }
}
