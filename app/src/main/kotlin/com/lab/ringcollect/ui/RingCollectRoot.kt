package com.lab.ringcollect.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.ui.theme.RingCollectTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

sealed interface AppLaunchState {
    data object Preparing : AppLaunchState
    data object Ready : AppLaunchState
    data class ConsentRequired(val enrollmentId: Long?) : AppLaunchState
    data class Failed(val message: String?) : AppLaunchState
}

@HiltViewModel
class AppGateViewModel @Inject constructor(private val participantRepository: ParticipantRepository) : ViewModel() {
    private val launchState = MutableStateFlow<AppLaunchState>(AppLaunchState.Preparing)
    val state = launchState.asStateFlow()
    private var observer: Job? = null
    private var accepting = false
    init { observeOwner() }
    fun retry() { if (launchState.value is AppLaunchState.Failed) observeOwner() }
    private fun observeOwner() {
        observer?.cancel()
        observer = viewModelScope.launch {
            try {
                participantRepository.participant.collect { owner ->
                    launchState.value = if (owner != null && owner.enrollmentId > 0 && owner.consentAtUtcMs > 0)
                        AppLaunchState.Ready else AppLaunchState.ConsentRequired(owner?.enrollmentId)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { launchState.value = AppLaunchState.Failed(null) }
        }
    }
    fun acceptConsent() {
        val pending = state.value as? AppLaunchState.ConsentRequired ?: return
        if (accepting) return
        accepting = true
        viewModelScope.launch {
            try {
                val result = participantRepository.acceptConsent(pending.enrollmentId)
                if (result !is EnrollResult.Success || result.participant.consentAtUtcMs <= 0)
                    launchState.value = AppLaunchState.Failed(null)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { launchState.value = AppLaunchState.Failed(null) }
            finally { accepting = false }
        }
    }
}

@Composable
fun RingCollectRoot(gateViewModel: AppGateViewModel = hiltViewModel()) {
    val state by gateViewModel.state.collectAsState()
    RingCollectTheme {
        when (val launch = state) {
            AppLaunchState.Ready -> MainShell()
            AppLaunchState.Preparing -> CircularProgressIndicator()
            is AppLaunchState.ConsentRequired -> ConsentHomeShell(launch.enrollmentId, gateViewModel::acceptConsent)
            is AppLaunchState.Failed -> Column(Modifier.padding(24.dp)) {
                Text("本机采集初始化未完成，请重试")
                Button(onClick = gateViewModel::retry) { Text("重试") }
            }
        }
    }
}

@Composable
internal fun ConsentHomeShell(enrollmentId: Long?, onAccept: () -> Unit) {
    var show by rememberSaveable(enrollmentId) { mutableStateOf(true) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Scaffold(bottomBar = { ModuleBottomBar(ModuleTab.entries[tab]) { tab = it.ordinal } }) { padding ->
        Column(Modifier.padding(padding).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("戒指研究采集", style = MaterialTheme.typography.headlineSmall)
            Text("尚未确认参与，采集功能未开启。")
            Button(onClick = { show = true }) { Text("查看知情同意说明") }
        }
    }
    if (show) AlertDialog(
        onDismissRequest = { show = false },
        title = { Text("知情同意") },
        text = { Text(ConsentNotice.TEXT) },
        confirmButton = { TextButton(onClick = onAccept) { Text("同意并开始") } },
        dismissButton = { TextButton(onClick = { show = false }) { Text("暂不参加") } },
    )
}
