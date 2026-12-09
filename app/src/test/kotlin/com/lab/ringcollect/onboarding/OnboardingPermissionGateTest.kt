package com.lab.ringcollect.onboarding

import com.lab.ringcollect.ui.onboarding.OnboardingPermissionGate
import com.lab.ringcollect.ui.onboarding.OnboardingPermissionGate.Action.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class OnboardingPermissionGateTest {
    @Test fun firstUseRequestsAndCannotAdvanceBeforeGrant() {
        var granted = false
        val gate = OnboardingPermissionGate({ granted }, { true })
        assertEquals(RequestPermissions, gate.continueClicked())
        assertEquals(Stay, gate.continueClicked())
        granted = true
        assertEquals(Continue, gate.permissionsReturned())
    }
    @Test fun denialStaysAndNextClickRetries() {
        val gate = OnboardingPermissionGate({ false }, { true })
        assertEquals(RequestPermissions, gate.continueClicked())
        assertEquals(Stay, gate.permissionsReturned())
        assertEquals(RequestPermissions, gate.continueClicked())
    }
    @Test fun alreadyAuthorizedAndEnabledContinues() {
        assertEquals(Continue, OnboardingPermissionGate({ true }, { true }).continueClicked())
    }
    @Test fun disabledBluetoothRequiresActualEnabledStateAndCanRetry() {
        var enabled = false
        val gate = OnboardingPermissionGate({ true }, { enabled })
        assertEquals(EnableBluetooth, gate.continueClicked())
        assertEquals(Stay, gate.enableReturned())
        assertEquals(EnableBluetooth, gate.continueClicked())
        enabled = true
        assertEquals(Continue, gate.enableReturned())
    }
    @Test fun grantThenDisabledRadioRequestsSystemEnableAndLostGrantCannotAdvance() {
        var granted = false
        val gate = OnboardingPermissionGate({ granted }, { false })
        assertEquals(RequestPermissions, gate.continueClicked())
        granted = true
        assertEquals(EnableBluetooth, gate.permissionsReturned())
        granted = false
        assertEquals(Stay, gate.enableReturned())
    }
    @Test fun failedSystemLaunchReleasesRetryGuard() {
        val gate = OnboardingPermissionGate({ true }, { false })
        assertEquals(EnableBluetooth, gate.continueClicked())
        gate.launchFailed()
        assertEquals(EnableBluetooth, gate.continueClicked())
    }
}
