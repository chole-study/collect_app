package com.lab.ringcollect.connection

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.testing.replay.FakeDeviceRepository
import com.lab.ringcollect.ui.modules.MineScreen
import com.lab.ringcollect.ui.theme.RingCollectTheme
import com.lab.ringcollect.ui001.Ui001ComposeHostRule
import com.lab.ringcollect.viewmodel.MainUiState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
class MineRingEntryUiTest {
    private val compose = createComposeRule()
    @get:Rule val rules = RuleChain.outerRule(Ui001ComposeHostRule()).around(compose)

    @Test fun unboundOwnerStillHasAVisibleManagementEntry() {
        var opens = 0
        compose.setContent { RingCollectTheme {
            MineScreen(MainUiState(), {}, {}, {}, {}, {}, {}, onRingConnection = { opens++ })
        } }
        compose.onAllNodesWithText("连接")[0].assertIsDisplayed().performClick()
        compose.onNodeWithText("连接并同步").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, opens) }
    }

    @Test fun ringCardsExposeSeparateAndCombinedExportActions() {
        val ring = runBlocking { FakeDeviceRepository(FakeData()).devices.first().first { it.device.ringType == RingType.XALGO } }
        var opens = 0
        var ownExports = 0
        var ouraExports = 0
        var combinedExports = 0
        compose.setContent { RingCollectTheme {
            MineScreen(MainUiState(devices = listOf(ring), researchKeyAvailable = true), {}, {}, {}, {}, {}, {},
                onRingConnection = { opens++ },
                onExportOwnRing = { ownExports++ },
                onExportReferenceRing = { ouraExports++ },
                onExportBothRings = { combinedExports++ },
            )
        } }
        compose.onNodeWithText("已连接 · ${ring.device.mac}").assertIsDisplayed()
        compose.onAllNodesWithText("连接")[0].performClick()
        compose.onNodeWithText("连接并同步").assertDoesNotExist()
        compose.onAllNodesWithText("导出")[0].assertIsDisplayed().performClick()
        compose.onAllNodesWithText("导出")[1].assertIsDisplayed().performClick()
        compose.onNodeWithText("一键导出两种数据").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, opens)
            assertEquals(1, ownExports)
            assertEquals(1, ouraExports)
            assertEquals(1, combinedExports)
        }
    }
}
