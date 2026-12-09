package com.lab.ringcollect.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.lab.ringcollect.R
import com.lab.ringcollect.BuildConfig
import com.lab.ringcollect.ui.theme.RingCollectTheme
import com.lab.ringcollect.viewmodel.OnboardingViewModel

enum class OnboardStep { Welcome, Consent, Permissions, Qr, CompanionGuide, Ring, Done }

/** Old saved routes cannot restore a removed QR step or bypass consent/owner initialization. */
internal fun restoredOnboardingStep(
    saved: OnboardStep, consentChecked: Boolean, existingConsent: Boolean,
    localReady: Boolean, bound: Boolean,
): OnboardStep {
    val initialization = if (consentChecked || existingConsent) OnboardStep.Permissions else OnboardStep.Consent
    return when (saved) {
        OnboardStep.Qr, OnboardStep.CompanionGuide -> initialization
        OnboardStep.Permissions -> initialization
        OnboardStep.Ring -> if (localReady) OnboardStep.Ring else initialization
        OnboardStep.Done -> if (bound) OnboardStep.Done else if (localReady) OnboardStep.Ring else initialization
        else -> saved
    }
}

@Composable
fun OnboardingFlow(
    onFinished: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val participant by viewModel.hasParticipant.collectAsState()
    val step = androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(OnboardStep.Welcome) }
    val visibleStep = restoredOnboardingStep(step.value, state.consentChecked,
        participant?.let { it.enrollmentId > 0 && it.consentAtUtcMs > 0 } == true,
        state.localEnrollmentReady, state.bound)
    LaunchedEffect(visibleStep) {
        if (step.value != visibleStep) step.value = visibleStep
    }
    LaunchedEffect(state.localEnrollmentReady) {
        if (state.localEnrollmentReady && step.value == OnboardStep.Permissions) {
            viewModel.prepareRingBinding()
            step.value = OnboardStep.Ring
        }
    }

  when (visibleStep) {
        OnboardStep.Welcome -> OnboardWelcome(
            onStart = { step.value = OnboardStep.Consent },
            onSkip = { viewModel.skipToDemoMain(); onFinished() },
        )
        OnboardStep.Consent -> OnboardConsent(
            checked = state.consentChecked,
            onChecked = viewModel::setConsent,
            onNext = { step.value = OnboardStep.Permissions },
            onBack = { step.value = OnboardStep.Welcome },
        )
        OnboardStep.Permissions -> OnboardPermissions(
            onNext = viewModel::prepareLocalEnrollment,
            onBack = { step.value = OnboardStep.Consent },
            error = state.enrollError,
            busy = state.enrolling,
        )
        OnboardStep.Qr, OnboardStep.CompanionGuide -> Unit // normalized before rendering
        OnboardStep.Ring -> {
            LaunchedEffect(Unit) { viewModel.startScan() }
            LaunchedEffect(state.bound) { if (state.bound) step.value = OnboardStep.Done }
            OnboardRing(
                rings = state.scannedRings,
                loading = state.bindInProgress,
                onBind = viewModel::bindXalgo,
                error = state.enrollError,
                onBack = { step.value = OnboardStep.Permissions },
            )
        }
        OnboardStep.Done -> OnboardDone(onEnter = onFinished)
    }
}

@Composable
private fun OnboardScaffold(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit,
) {
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        Spacer(Modifier.weight(1f, fill = false))
        actions()
    }
}

@Composable
fun OnboardWelcome(onStart: () -> Unit, onSkip: () -> Unit, modifier: Modifier = Modifier) {
    OnboardScaffold(
        title = stringResource(R.string.onboard_welcome_title),
        body = stringResource(R.string.onboard_welcome_body),
        modifier = modifier,
    ) {
        Button(onClick = onStart, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text(stringResource(R.string.onboard_start))
        }
        if (BuildConfig.DEMO_MODE) {
            OutlinedButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.onboard_skip_demo))
            }
        }
    }
}

@Composable
fun OnboardConsent(checked: Boolean, onChecked: (Boolean) -> Unit, onNext: () -> Unit, onBack: () -> Unit) {
    OnboardScaffold(stringResource(R.string.onboard_consent_title), stringResource(R.string.onboard_consent_body)) {
        RowWithCheckbox(checked, onChecked, stringResource(R.string.onboard_consent_check))
        Button(onClick = onNext, enabled = checked, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.onboard_next))
        }
        TextButton(onClick = onBack) { Text(stringResource(R.string.onboard_back)) }
    }
}

@Composable
private fun RowWithCheckbox(checked: Boolean, onChecked: (Boolean) -> Unit, label: String) {
    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChecked)
        Text(label)
    }
}

@Composable
fun OnboardPermissions(onNext: () -> Unit, onBack: () -> Unit, error: String? = null, busy: Boolean = false) {
    val continueWithPermissions = rememberOnboardingPermissionContinue(onNext)
    OnboardScaffold(stringResource(R.string.onboard_permissions_title), "") {
        PermissionRow(stringResource(R.string.onboard_perm_bt), stringResource(R.string.onboard_perm_bt_hint))
        PermissionRow(stringResource(R.string.onboard_perm_notif), stringResource(R.string.onboard_perm_notif_hint))
        PermissionRow(stringResource(R.string.onboard_perm_storage), stringResource(R.string.onboard_perm_storage_hint))
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Button(onClick = continueWithPermissions, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.onboard_perm_continue))
        }
        TextButton(onClick = onBack, enabled = !busy) { Text(stringResource(R.string.onboard_back)) }
    }
}

@Composable
private fun PermissionRow(title: String, hint: String) {
    Column(Modifier.padding(vertical = 8.dp)) {
        Text(title, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        Text(hint, style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.onboard_perm_will_ask), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun OnboardQr(error: String?, onSimulate: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier, busy: Boolean = false) {
    OnboardScaffold(
        stringResource(R.string.onboard_qr_title),
        stringResource(R.string.onboard_qr_body),
        modifier = modifier,
    ) {
        BoxPlaceholder()
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = onSimulate, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (BuildConfig.DEMO_MODE) R.string.onboard_qr_simulate else R.string.scan_enrollment_qr))
        }
        TextButton(onClick = onBack) { Text(stringResource(R.string.onboard_back)) }
    }
}

@Composable
private fun BoxPlaceholder() {
    androidx.compose.foundation.layout.Box(
        Modifier
            .height(160.dp)
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, androidx.compose.foundation.shape.RoundedCornerShape(12.dp)),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        Text("QR", style = MaterialTheme.typography.headlineMedium)
    }
}

@Composable
fun OnboardCompanionGuide(onContinue: () -> Unit, onBack: () -> Unit) {
    OnboardScaffold(stringResource(R.string.onboard_companion_title), stringResource(R.string.onboard_companion_body)) {
        Text("• ${stringResource(R.string.onboard_companion_export_dir_value)}")
        Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.onboard_companion_continue))
        }
        TextButton(onClick = onBack) { Text(stringResource(R.string.onboard_back)) }
    }
}

@Composable
fun OnboardRing(
    rings: List<com.lab.ringcollect.core.model.repo.ScannedRing>,
    loading: Boolean,
    onBind: (String) -> Unit,
    onBack: () -> Unit,
    error: String? = null,
) {
    OnboardScaffold(stringResource(R.string.onboard_ring_title), stringResource(R.string.onboard_ring_body)) {
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val defaultRingName = stringResource(R.string.ring_self)
        rings.forEach { ring ->
            OutlinedButton(
                onClick = { onBind(ring.mac) },
                enabled = !loading,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
            ) {
                val suffix = ring.mac.takeLast(5)
                Text("${ring.name ?: defaultRingName} …$suffix")
            }
        }
        TextButton(onClick = onBack) { Text(stringResource(R.string.onboard_back)) }
    }
}

@Composable
fun OnboardDone(onEnter: () -> Unit) {
    OnboardScaffold(stringResource(R.string.onboard_done_title), stringResource(R.string.onboard_done_body)) {
        Button(onClick = onEnter, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.onboard_done_enter))
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun PreviewWelcome() {
    RingCollectTheme { OnboardWelcome({}, {}) }
}

@Preview(showBackground = true, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PreviewWelcomeDark() {
    RingCollectTheme { OnboardWelcome({}, {}) }
}
