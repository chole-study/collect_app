package com.lab.ringcollect.ui.onboarding

/** System results are hints; always recheck actual grants/radio before advancing. */
internal class OnboardingPermissionGate(
    private val hasBluetoothPermissions: () -> Boolean,
    private val isBluetoothEnabled: () -> Boolean,
) {
    enum class Action { RequestPermissions, EnableBluetooth, Continue, Stay }
    private var pending: Action? = null

    fun continueClicked(): Action {
        if (pending != null) return Action.Stay
        return evaluate().also { if (it != Action.Continue) pending = it }
    }
    fun permissionsReturned(): Action {
        pending = null
        if (!hasBluetoothPermissions()) return Action.Stay
        return evaluate().also { if (it == Action.EnableBluetooth) pending = it }
    }
    fun enableReturned(): Action {
        pending = null
        return if (hasBluetoothPermissions() && isBluetoothEnabled()) Action.Continue else Action.Stay
    }
    fun launchFailed() { pending = null }
    private fun evaluate(): Action = when {
        !hasBluetoothPermissions() -> Action.RequestPermissions
        !isBluetoothEnabled() -> Action.EnableBluetooth
        else -> Action.Continue
    }
}
