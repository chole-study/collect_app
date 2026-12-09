package com.lab.ringcollect.onboarding

import android.Manifest
import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.R
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.testing.replay.*
import com.lab.ringcollect.ui.onboarding.*
import com.lab.ringcollect.screenshot.ScreenshotTestTheme
import com.lab.ringcollect.ui001.Ui001ComposeHostRule
import com.lab.ringcollect.viewmodel.OnboardingViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@LooperMode(LooperMode.Mode.PAUSED)
class OnboardingHardwareFlowTest {
    private val compose=createComposeRule()
    @get:Rule val rules=RuleChain.outerRule(Ui001ComposeHostRule()).around(compose)
    private val app get()=ApplicationProvider.getApplicationContext<Application>()
    private fun text(id:Int)=app.getString(id)
    private class Registry : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get()=this
        val launches=mutableListOf<Pair<Int,Any?>>()
        override fun <I,O> onLaunch(requestCode:Int, contract:ActivityResultContract<I,O>, input:I, options:ActivityOptionsCompat?) {
            launches += requestCode to input
        }
    }
    @Test fun actualPermissionButtonDenialCannotAdvanceAndNextTapRetries() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
        val registry=Registry();var next=0
        compose.setContent { CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
            ScreenshotTestTheme { OnboardPermissions({next++},{}) }
        } }
        compose.onNodeWithText(text(R.string.onboard_perm_continue)).performClick()
        compose.waitForIdle();assertEquals(0,next);assertEquals(1,registry.launches.size)
        val first=registry.launches.last()
        compose.runOnIdle { registry.dispatchResult(first.first,mapOf(Manifest.permission.BLUETOOTH_SCAN to false,Manifest.permission.BLUETOOTH_CONNECT to false)) }
        compose.onNodeWithText(text(R.string.onboard_perm_continue)).performClick()
        compose.waitForIdle();assertEquals(0,next);assertEquals(2,registry.launches.size)
    }
    @Test fun alreadyGrantedEnabledContinuesWithoutRequestingOptionalNotifications() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val registry=Registry();var next=0
        compose.setContent { CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
            ScreenshotTestTheme { OnboardPermissions({next++},{}) }
        } }
        compose.onNodeWithText(text(R.string.onboard_perm_continue)).performClick()
        compose.waitForIdle();assertEquals(1,next);assertTrue(registry.launches.isEmpty())
    }
    @Test fun actualButtonRequestsSystemEnableAndCancellationStaysRetryable() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(false)
        val registry=Registry();var next=0
        compose.setContent { CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
            ScreenshotTestTheme { OnboardPermissions({next++},{}) }
        } }
        compose.onNodeWithText(text(R.string.onboard_perm_continue)).performClick()
        compose.waitForIdle();assertEquals(0,next);assertEquals(1,registry.launches.size)
        assertEquals(BluetoothAdapter.ACTION_REQUEST_ENABLE,(registry.launches.last().second as Intent).action)
        compose.runOnIdle { registry.dispatchResult(registry.launches.last().first,ActivityResult(Activity.RESULT_CANCELED,null)) }
        compose.onNodeWithText(text(R.string.onboard_perm_continue)).performClick()
        compose.waitForIdle();assertEquals(2,registry.launches.size);assertEquals(0,next)
        compose.runOnIdle {
            shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
            registry.dispatchResult(registry.launches.last().first,ActivityResult(Activity.RESULT_OK,null))
        }
        compose.waitForIdle();assertEquals(1,next)
    }
    private class ParticipantRepo : ParticipantRepository {
        override val participant=MutableStateFlow<Participant?>(Participant("SYNTHETIC",1,"https://study.invalid",1,enrollmentId=7))
        var localCalls=0
        var qrCalls=0
        override suspend fun enroll(qrPayload:String):EnrollResult { qrCalls++;return EnrollResult.Success(participant.value!!) }
        override suspend fun ensureLocalEnrollment():EnrollResult { localCalls++;return EnrollResult.Success(participant.value!!) }
    }
    private class Devices : DeviceRepository by FakeDeviceRepository(FakeData()) {
        val result=runBlocking { FakeDeviceRepository(FakeData()).bindXalgo("C0:2E:84:32:05:65") }
        var gate=CompletableDeferred<Unit>()
        var fail=true
        var calls=0
        override fun scanXalgo()=flowOf(listOf(ScannedRing("C0:2E:84:32:05:65","SYNTHETIC",-30)))
        override suspend fun bindXalgo(mac:String):com.lab.ringcollect.core.model.BindResult {
            calls++;gate.await();if(fail)throw com.lab.ringcollect.core.model.RingException(com.lab.ringcollect.core.model.SyncError.TIMEOUT);return result
        }
    }
    @Test fun realFlowWaitsForBindAndFailureVisibleThenRetrySuccessAloneShowsDone() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val devices=Devices();val participant=ParticipantRepo();val vm=OnboardingViewModel(participant,devices)
        compose.setContent { ScreenshotTestTheme { OnboardingFlow({},vm) } }
        compose.onNodeWithText(text(R.string.onboard_start)).performClick()
        compose.onNode(isToggleable()).performClick()
        compose.onNodeWithText(text(R.string.onboard_next)).performClick()
        compose.onNodeWithText(text(R.string.onboard_perm_continue)).performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1,participant.localCalls);assertEquals(0,participant.qrCalls) }
        compose.onNodeWithText("SYNTHETIC …05:65").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.onboard_done_title)).assertDoesNotExist()
        compose.onNodeWithText("SYNTHETIC …05:65").assertIsNotEnabled()
        compose.runOnIdle { devices.gate.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.onboard_done_title)).assertDoesNotExist()
        compose.onNodeWithText("绑定失败，请重试").assertIsDisplayed()
        compose.runOnIdle { devices.fail=false;devices.gate=CompletableDeferred() }
        compose.onNodeWithText("SYNTHETIC …05:65").performClick()
        compose.waitForIdle();compose.onNodeWithText(text(R.string.onboard_done_title)).assertDoesNotExist()
        compose.runOnIdle { devices.gate.complete(Unit) }
        compose.waitForIdle();compose.onNodeWithText(text(R.string.onboard_done_title)).assertIsDisplayed()
        assertEquals(2,devices.calls)
    }
}
