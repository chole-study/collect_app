package com.lab.ringcollect.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Female
import androidx.compose.material.icons.outlined.FitnessCenter
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import com.lab.ringcollect.R
import com.lab.ringcollect.feature.cycle.CycleViewModel
import com.lab.ringcollect.ui.modules.CompanionImportPage
import com.lab.ringcollect.ui.modules.OuraConnectionRoute
import com.lab.ringcollect.oura.ReferenceAccessViewModel
import com.lab.ringcollect.viewmodel.KeyBackupViewModel
import com.lab.ringcollect.ui.modules.KeyBackupDialog
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.PrivacyMaintenanceStatus
import com.lab.ringcollect.oura.readOuraForJointExport
import com.lab.ringcollect.ui.modules.CollectionResultActions
import com.lab.ringcollect.ui.modules.CycleRoute
import com.lab.ringcollect.ui.modules.ExerciseRoute
import com.lab.ringcollect.ui.modules.ExportProgressDialog
import com.lab.ringcollect.ui.modules.ExportRecordsPage
import com.lab.ringcollect.core.model.repo.RingExportSelection
import com.lab.ringcollect.ui.onboarding.rememberOnboardingPermissionContinue
import com.lab.ringcollect.ui.modules.MineScreen
import com.lab.ringcollect.ui.modules.RingConnectionRoute
import com.lab.ringcollect.ui.modules.NotWornPage
import com.lab.ringcollect.ui.modules.SleepRoute
import com.lab.ringcollect.ui.modules.SyncLogPage
import com.lab.ringcollect.ui.modules.SyncSheet
import com.lab.ringcollect.viewmodel.MainViewModel
import com.lab.ringcollect.viewmodel.EnrollmentRecoveryViewModel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import java.time.ZoneId

/** 底栏四个模块。只有采集动作和状态，没有任何分析结果。 */
enum class ModuleTab(val labelRes: Int, val icon: ImageVector) {
    Sleep(R.string.tab_sleep, Icons.Outlined.Bedtime),
    Exercise(R.string.tab_exercise, Icons.Outlined.FitnessCenter),
    Cycle(R.string.tab_female, Icons.Outlined.Female),
    Mine(R.string.tab_mine, Icons.Outlined.Person),
}

@Composable
fun ModuleBottomBar(selected: ModuleTab, onSelect: (ModuleTab) -> Unit) {
    NavigationBar {
        ModuleTab.entries.forEach { t ->
            NavigationBarItem(
                selected = selected == t,
                onClick = { onSelect(t) },
                icon = { Icon(t.icon, contentDescription = null) },
                label = { Text(stringResource(t.labelRes)) },
            )
        }
    }
}

enum class MineSubPage { CompanionImport, SyncLog, ExportRecords, NotWorn, RingConnection, OuraConnection }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainShell(
    viewModel: MainViewModel = hiltViewModel(),
    cycleViewModel: CycleViewModel = hiltViewModel(),
    reminders: com.lab.ringcollect.reminder.CollectionReminderViewModel = hiltViewModel(),
    recovery: EnrollmentRecoveryViewModel = hiltViewModel(),
    referenceAccess: ReferenceAccessViewModel = hiltViewModel(),
    keyBackup: KeyBackupViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showSyncSheet by remember { mutableStateOf(false) }
    var subPage by remember { mutableStateOf<MineSubPage?>(null) }
    val recoveryState by recovery.state.collectAsState()
    val scope = rememberCoroutineScope()
    val applicationContext = LocalContext.current.applicationContext
    var backupOwner by remember { mutableStateOf<Long?>(null) }
    val maintenance by PrivacyMaintenanceStatus.cleanupPending.collectAsState()
    val exportOuraHere = rememberOnboardingPermissionContinue {
        showSyncSheet = false
        viewModel.exportRings(RingExportSelection.REFERENCE_ONLY, upload = false) { request ->
            readOuraForJointExport(applicationContext, request, referenceAccess.pairings)
        }
    }
    LaunchedEffect(state.participant?.enrollmentId) { backupOwner = null }
    val scan = rememberEnrollmentScanner(recovery::submit) { message -> scope.launch { snackbar.showSnackbar(message) } }
    LaunchedEffect(recoveryState.message) {
        recoveryState.message?.let { message ->
            viewModel.refreshResearchKey()
            snackbar.showSnackbar(message)
            recovery.dismiss()
        }
    }

    val zipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { viewModel.importCompanionZip(it.toString()) }
    }

    LaunchedEffect(state.importMessage, state.importError) {
        state.importError?.let {
            snackbar.showSnackbar(it)
            viewModel.clearImportFeedback()
        }
        state.importMessage?.let {
            snackbar.showSnackbar(it)
            viewModel.clearImportFeedback()
        }
    }
    LaunchedEffect(subPage) {
        if (subPage == MineSubPage.ExportRecords) viewModel.refreshEnrollments()
    }

    val syncOwnRing = rememberOnboardingPermissionContinue {
        viewModel.syncNow()
    }
    LaunchedEffect(state.ownSyncFeedback) {
        state.ownSyncFeedback?.let { snackbar.showSnackbar(it) }
    }
    val exportBothRings = rememberOnboardingPermissionContinue {
        showSyncSheet = false
        viewModel.exportRings(RingExportSelection.BOTH, upload = false) { request ->
            readOuraForJointExport(applicationContext, request, referenceAccess.pairings)
        }
    }
    val page = subPage
    if (page != null) {
        val back = { subPage = null }
        fun completeConnection(message: String) {
            subPage = null
            tab = ModuleTab.Mine.ordinal
            scope.launch { snackbar.showSnackbar(message) }
        }
        when (page) {
            MineSubPage.CompanionImport -> CompanionImportPage(
                running = state.importRunning,
                onBack = back,
                onPickZip = { zipLauncher.launch(arrayOf("application/zip")) },
            )
            MineSubPage.OuraConnection -> OuraConnectionRoute(onBack = back, onConnected = {
                completeConnection("参考戒指连接验证成功。")
            })
            MineSubPage.SyncLog -> SyncLogPage(state, back)
            MineSubPage.ExportRecords -> ExportRecordsPage(state, back) { viewModel.exportEnrollment(it, upload = false) }
            MineSubPage.NotWorn -> NotWornPage(System.currentTimeMillis(), ZoneId.systemDefault(), back) { from, to, reason ->
                cycleViewModel.markNotWorn(from, to, reason)
                subPage = null
            }
            MineSubPage.RingConnection -> RingConnectionRoute(
                onBack = back,
                onConnected = { completeConnection("自研戒指连接成功。") },
            )
        }
        state.exportProgress?.let { ExportProgressDialog(it, onDismiss = viewModel::clearExportProgress) }
        return
    }

    val collectionResult = state.participant?.enrollmentId?.takeIf { it > 0 }?.let { enrollmentId ->
        CollectionResultActions(
            enrollmentId = enrollmentId,
            ownSyncRunning = state.ownSyncRunning,
            referenceReadRunning = state.ringExportSelection != RingExportSelection.OWN_ONLY && state.exportProgress is ExportProgress.Running,
            syncOwn = syncOwnRing,
            readReference = exportOuraHere,
            exportOwn = { viewModel.exportRings(RingExportSelection.OWN_ONLY, upload = false) },
            exportRunning = state.exportProgress is ExportProgress.Running,
        )
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { ModuleBottomBar(ModuleTab.entries[tab]) { tab = it.ordinal } },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            when (ModuleTab.entries[tab]) {
                ModuleTab.Sleep -> SleepRoute(
                    snackbar,
                    collectionResult = collectionResult,
                    batteryPct = state.devices.firstOrNull { it.device.ringType == com.lab.ringcollect.core.model.RingType.XALGO }?.batteryPct,
                )
                ModuleTab.Exercise -> ExerciseRoute(snackbar, collectionResult = collectionResult)
                ModuleTab.Cycle -> CycleRoute(snackbar, collectionResult = collectionResult)
                ModuleTab.Mine -> MineScreen(
                    state = state,
                    onSync = { showSyncSheet = true },
                    onConnectOura = { subPage = MineSubPage.OuraConnection },
                    onSyncLog = { subPage = MineSubPage.SyncLog },
                    onExportRecords = { subPage = MineSubPage.ExportRecords },
                    onNotWorn = { subPage = MineSubPage.NotWorn },
                    onRescan = { if (!recoveryState.busy) { cycleViewModel.cancelPhoto(); scan() } },
                    bedReminderOn = reminders.bedEnabled,
                    stripReminderOn = reminders.stripEnabled,
                    onBedReminder = reminders::setBed,
                    onStripReminder = reminders::setStrip,
                    bedReminderTime = reminders.bedTime,
                    stripReminderTime = reminders.stripTime,
                    onBedReminderTime = reminders::updateBedTime,
                    onStripReminderTime = reminders::updateStripTime,
                    onRingConnection = { subPage = MineSubPage.RingConnection },
                    onExportOwnRing = { viewModel.exportRings(RingExportSelection.OWN_ONLY, upload = false) },
                    onExportReferenceRing = exportOuraHere,
                    onExportBothRings = exportBothRings,
                    onBackupKey = { backupOwner = state.participant?.enrollmentId },
                    cleanupPending = maintenance,
                )
            }
        }
    }

    if (recoveryState.confirmSwitch) {
        AlertDialog(
            onDismissRequest = recovery::dismiss,
            title = { Text(stringResource(R.string.mine_rescan)) },
            text = { Text(stringResource(R.string.mine_rescan_confirm)) },
            confirmButton = { TextButton(onClick = recovery::confirmEnd) { Text(stringResource(R.string.mine_rescan_ok)) } },
            dismissButton = { TextButton(onClick = recovery::dismiss) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (showSyncSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSyncSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            SyncSheet(
                onPickGuide = { subPage = MineSubPage.CompanionImport; showSyncSheet = false },
                onPickZip = { zipLauncher.launch(arrayOf("application/zip")) },
                onSyncRing = { showSyncSheet = false; syncOwnRing() },
            )
        }
    }

    state.exportProgress?.let { progress ->
        val offerSeparate = state.ringExportSelection == RingExportSelection.BOTH
        ExportProgressDialog(
            progress,
            onDismiss = viewModel::clearExportProgress,
            onExportOwn = if (offerSeparate) {
                { viewModel.exportRings(RingExportSelection.OWN_ONLY, upload = false) }
            } else null,
            onExportOura = exportOuraHere.takeIf { offerSeparate },
        )
    }
    backupOwner?.let { owner ->
        KeyBackupDialog(
            onDismiss = { backupOwner = null },
            onConfirm = {
                backupOwner = null
                scope.launch {
                    val copied = keyBackup.copyConfirmed(owner)
                    snackbar.showSnackbar(if (copied) "解密密钥已复制，请立即保存到安全位置。" else "密钥不可用或入组已变化，请重试。")
                }
            },
        )
    }
}
