package com.lab.ringcollect.onboarding

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.testing.replay.FakeDeviceRepository
import com.lab.ringcollect.ui.onboarding.OnboardingFlow
import com.lab.ringcollect.ui.theme.RingCollectTheme
import com.lab.ringcollect.ui001.Ui001ComposeHostRule
import com.lab.ringcollect.viewmodel.OnboardingViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Drive the actual normal flow; obsolete QR preview/golden scenes remain untouched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LocalOnboardingUiTest {
    private val compose = createComposeRule()
    @get:Rule val rules = RuleChain.outerRule(Ui001ComposeHostRule()).around(compose)

    private class LocalParticipant(private val fail: Boolean) : ParticipantRepository {
        override val participant = MutableStateFlow<Participant?>(null)
        var localCalls = 0
        var qrCalls = 0
        override suspend fun enroll(qrPayload: String): EnrollResult {
            qrCalls++
            error("Normal onboarding must not invoke QR")
        }
        override suspend fun ensureLocalEnrollment(): EnrollResult {
            localCalls++
            if (fail) return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "本机采集初始化未完成，请重试")
            val owner = Participant("LOCAL-UI-SYNTHETIC", 1, null, 1, enrollmentId = 7)
            participant.value = owner
            return EnrollResult.Success(owner)
        }
    }

    private fun openAtPermissions(repository: LocalParticipant) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val vm = OnboardingViewModel(repository, FakeDeviceRepository(FakeData()))
        compose.setContent { RingCollectTheme { OnboardingFlow(onFinished = {}, viewModel = vm) } }
        compose.onNodeWithText("开始设置").performClick()
        compose.onNode(isToggleable()).performClick()
        compose.onNodeWithText("下一步").performClick()
        compose.onNodeWithText("需要这些权限").assertIsDisplayed()
        assertNoQrStep()
    }

    private fun assertNoQrStep() {
        compose.onAllNodesWithText("扫码入组").assertCountEquals(0)
        compose.onAllNodesWithText("扫描入组二维码").assertCountEquals(0)
        compose.onAllNodesWithText("模拟扫码成功").assertCountEquals(0)
        compose.onAllNodesWithText("配套采集说明").assertCountEquals(0)
    }

    @Test fun normalFlowGoesFromPermissionsToRingWithoutShowingOrCallingQr() {
        val p = LocalParticipant(fail = false)
        openAtPermissions(p)
        compose.onNodeWithText("授权并继续").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("绑定自研戒指").assertIsDisplayed()
        compose.onNodeWithText("设置完成").assertDoesNotExist()
        assertNoQrStep()
        compose.runOnIdle { assertEquals(1, p.localCalls); assertEquals(0, p.qrCalls) }
    }

    @Test fun failedLocalInitializationStaysOnPermissionsWithRetryAndNoQr() {
        val p = LocalParticipant(fail = true)
        openAtPermissions(p)
        compose.onNodeWithText("授权并继续").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("需要这些权限").assertIsDisplayed()
        compose.onNodeWithText("本机采集初始化未完成，请重试").assertIsDisplayed()
        compose.onNodeWithText("绑定自研戒指").assertDoesNotExist()
        compose.onNodeWithText("授权并继续").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertNoQrStep()
        compose.runOnIdle { assertEquals(2, p.localCalls); assertEquals(0, p.qrCalls) }
    }
}
