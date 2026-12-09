package com.lab.ringcollect.ui.modules

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lab.ringcollect.ui.onboarding.OnboardRing
import com.lab.ringcollect.ui.onboarding.rememberOnboardingPermissionContinue
import com.lab.ringcollect.viewmodel.RingConnectionViewModel

@Composable
fun RingConnectionRoute(
    onBack: () -> Unit,
    onConnected: () -> Unit,
    viewModel: RingConnectionViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val checkPermissionsAndScan = rememberOnboardingPermissionContinue(viewModel::startScan)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(viewModel, lifecycle) {
        viewModel.enter()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.resume()
                Lifecycle.Event.ON_STOP -> viewModel.pause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); viewModel.leave() }
    }
    LaunchedEffect(viewModel) { checkPermissionsAndScan() }
    LaunchedEffect(state.bound, state.binding) {
        if (state.bound && !state.binding) onConnected()
    }
    Column(Modifier.fillMaxSize()) {
        Button(onClick = checkPermissionsAndScan, enabled = !state.binding, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.scanning) "重新扫描戒指" else "扫描戒指")
        }
        if (state.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        OnboardRing(rings = state.rings, loading = state.binding, onBind = viewModel::bind,
            onBack = onBack, error = state.message.takeUnless { state.bound })
    }
}
