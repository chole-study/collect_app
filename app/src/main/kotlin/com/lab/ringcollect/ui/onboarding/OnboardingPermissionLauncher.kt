package com.lab.ringcollect.ui.onboarding

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.lab.ringcollect.BuildConfig
import com.lab.ringcollect.core.ble.PermissionChecker

@Composable
internal fun rememberOnboardingPermissionContinue(onNext: () -> Unit): () -> Unit {
    // Demo never requests access to real hardware.
    if (BuildConfig.DEMO_MODE) return onNext
    val context = LocalContext.current
    val next = rememberUpdatedState(onNext)
    val checker = remember(context) { PermissionChecker(context) }
    val gate = remember(checker) { OnboardingPermissionGate(checker::hasBluetoothPermissions, checker::isBluetoothEnabled) }
    val enable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        try {
            if (gate.enableReturned() == OnboardingPermissionGate.Action.Continue) next.value()
        } catch (_: Exception) { gate.launchFailed() }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        try { when (gate.permissionsReturned()) {
            OnboardingPermissionGate.Action.Continue -> next.value()
            OnboardingPermissionGate.Action.EnableBluetooth -> try {
                enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Exception) { gate.launchFailed() }
            else -> Unit
        } } catch (_: Exception) { gate.launchFailed() }
    }
    return {
        try {
            when (gate.continueClicked()) {
                // Notification permission is requested with the existing policy, but its denial
                // never blocks Bluetooth. Storage uses scoped storage and needs no runtime grant.
                OnboardingPermissionGate.Action.RequestPermissions -> permissions.launch(checker.missingPermissions().toTypedArray())
                OnboardingPermissionGate.Action.EnableBluetooth -> enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                OnboardingPermissionGate.Action.Continue -> next.value()
                OnboardingPermissionGate.Action.Stay -> Unit
            }
        } catch (_: Exception) { gate.launchFailed() }
    }
}
