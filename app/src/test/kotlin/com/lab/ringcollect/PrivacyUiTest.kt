package com.lab.ringcollect

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.ui.ConsentHomeShell
import com.lab.ringcollect.ui.VisibleErrorMapper
import com.lab.ringcollect.ui.modules.*
import com.lab.ringcollect.ui.theme.RingCollectTheme
import com.lab.ringcollect.ui001.Ui001ComposeHostRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class PrivacyUiTest {
    private val compose = createComposeRule()
    @get:Rule val rules = RuleChain.outerRule(Ui001ComposeHostRule()).around(compose)
    @Test fun declineKeepsEmptyHomeAndOnlyExplicitAcceptanceCallsConsent() {
        var accepts = 0
        compose.setContent { RingCollectTheme { ConsentHomeShell(null) { accepts++ } } }
        compose.onNodeWithText("同意并开始").assertIsDisplayed()
        compose.onNodeWithText("暂不参加").performClick()
        compose.onNodeWithText("尚未确认参与，采集功能未开启。").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, accepts) }
        compose.onNodeWithText("查看知情同意说明").performClick()
        compose.onNodeWithText("同意并开始").performClick()
        compose.runOnIdle { assertEquals(1, accepts) }
    }
    @Test fun keyDialogDoesNotCopyUntilConfirmation() {
        var copies = 0
        compose.setContent { RingCollectTheme { KeyBackupDialog({}, { copies++ }) } }
        compose.onNodeWithText("确认并复制密钥").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, copies) }
        compose.onNodeWithText("确认并复制密钥").performClick()
        compose.runOnIdle { assertEquals(1, copies) }
    }
    @Test fun exportErrorNeverRendersExternalExceptionOrFilename() {
        compose.setContent { RingCollectTheme {
            ExportProgressDialog(ExportProgress.Failed("Oura / XALGO / secret-key / file.zip"), {})
        } }
        compose.onNodeWithText("Oura", substring = true).assertDoesNotExist()
        compose.onNodeWithText("secret-key", substring = true).assertDoesNotExist()
    }
    @Test fun signalCategoriesAndErrorsStayNeutral() {
        for (metric in Metric.entries) {
            val label = collectionSignalLabel(metric)
            assertFalse(label.contains(metric.name))
            assertFalse(Regex("Oura|XALGO|分期|评分|REM", RegexOption.IGNORE_CASE).containsMatchIn(label))
        }
        assertFalse(VisibleErrorMapper.operation(IllegalStateException("Oura secret")).contains("secret"))
    }
    @Test fun calendarMarksRecordedDatesAndDisallowsFutureSelection() {
        val today = java.time.LocalDate.of(2026, 12, 2)
        var saved: String? = null
        compose.setContent { RingCollectTheme {
            PeriodDateDialog(today, today, setOf("2026-12-01"), { !it.isAfter(today) }, {}, { saved = it })
        } }
        compose.onNodeWithContentDescription("2026-12-03").assertIsNotEnabled()
        compose.onNodeWithContentDescription("2026-12-01，已记录").performClick()
        compose.onNodeWithText("保存").performClick()
        compose.runOnIdle { assertEquals("2026-12-01", saved) }
    }
    @Test fun cycleStartRequiresFlowChoiceAndSubmitsSelectedLocalDate() {
        var result: Triple<com.lab.ringcollect.feature.cycle.PeriodFlow, String, String?>? = null
        compose.setContent { RingCollectTheme {
            CycleScreen(com.lab.ringcollect.feature.cycle.CycleUiState(todayLocalDate = "2026-12-02"),
                { flow, date, end -> result = Triple(flow, date, end) }, {}, { _, _ -> }, {}, {}, {}, { _, _ -> }, { _, _ -> }, {})
        } }
        compose.onNodeWithText("记录经期开始").assertIsNotEnabled()
        compose.onNodeWithText("中").performClick()
        compose.onNodeWithText("记录经期开始").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(Triple(com.lab.ringcollect.feature.cycle.PeriodFlow.MEDIUM, "2026-12-02", null), result) }
    }
    @Test fun collectionDetailsRenderNeutralCategoryInsteadOfMetricEnum() {
        val repo = object : com.lab.ringcollect.core.model.repo.SampleRepository by com.lab.ringcollect.testing.replay.FakeSampleRepository(com.lab.ringcollect.testing.replay.FakeData()) {
            override fun collectionSignals(enrollmentId: Long, start: Long, end: Long) = kotlinx.coroutines.flow.flowOf(listOf(
                com.lab.ringcollect.core.model.repo.CollectionSignal(com.lab.ringcollect.core.model.RingType.OURA, Metric.SLEEP_STAGE, 2, start, end - 1),
            ))
        }
        compose.setContent { RingCollectTheme {
            CollectionResultCard(1000, 2000, CollectionResultActions(3, false, false, {}, {}, {}, false), CollectionResultViewModel(repo))
        } }
        compose.onNodeWithText("查看样本明细").performClick()
        compose.onNodeWithText("夜间记录", substring = true).assertExists()
        compose.onNodeWithText("SLEEP_STAGE", substring = true).assertDoesNotExist()
    }

}
