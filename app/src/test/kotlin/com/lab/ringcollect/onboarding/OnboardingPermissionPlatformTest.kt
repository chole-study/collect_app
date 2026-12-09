package com.lab.ringcollect.onboarding

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.ble.PermissionChecker
import com.lab.ringcollect.ui.onboarding.OnboardingPermissionGate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
// Permission assertions do not draw; reserve NATIVE graphics for screenshot tests.
// Keep both SDK checks without loading a second native graphics runtime.
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Config(sdk=[33])
class OnboardingPermissionPlatformTest {
    @Test fun notificationDenialIsOptionalButScanAndConnectAreRequired() {
        val app=ApplicationProvider.getApplicationContext<Application>()
        val permissions=shadowOf(app)
        permissions.denyPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
        val checker=PermissionChecker(app)
        assertFalse(checker.hasBluetoothPermissions())
        assertTrue(checker.missingPermissions().contains(Manifest.permission.BLUETOOTH_SCAN))
        permissions.grantPermissions(Manifest.permission.BLUETOOTH_SCAN)
        assertFalse(checker.hasBluetoothPermissions())
        permissions.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        assertTrue(checker.hasBluetoothPermissions())
        assertFalse(checker.hasNotifications())
        assertEquals(OnboardingPermissionGate.Action.Continue, OnboardingPermissionGate(checker::hasBluetoothPermissions,{true}).continueClicked())
        assertFalse(checker.missingPermissions().contains(Manifest.permission.ACCESS_FINE_LOCATION))
    }
    @Test @Config(sdk=[32]) fun android12PolicyOnlyRequestsBluetoothRuntimeGrants() {
        val app=ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val checker=PermissionChecker(app)
        assertTrue(checker.hasNotifications())
        assertEquals(setOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT),checker.missingPermissions().toSet())
    }
}
