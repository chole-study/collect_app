package com.lab.ringcollect.ui.modules

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lab.ringcollect.R
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.ui.components.BigActionButton
import com.lab.ringcollect.ui.components.ChoiceChips
import com.lab.ringcollect.ui.components.HintText
import com.lab.ringcollect.ui.components.SectionCard
import com.lab.ringcollect.ui.components.TimeField
import com.lab.ringcollect.util.BackfillTimes
import com.lab.ringcollect.util.formatLocalShort
import com.lab.ringcollect.viewmodel.MainUiState
import java.time.ZoneId

@Composable
fun SyncSheet(onPickGuide: () -> Unit, onPickZip: () -> Unit, onSyncRing: () -> Unit) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.sync_sheet_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.sync_sheet_ring), style = MaterialTheme.typography.bodyMedium)
        Button(onClick = onSyncRing, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sync_now)) }
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.sync_sheet_companion_step1))
        Text(stringResource(R.string.sync_sheet_companion_step2))
        Text(stringResource(R.string.sync_sheet_companion_step3))
        OutlinedButton(onClick = onPickGuide, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sync_sheet_open_companion)) }
        TextButton(onClick = onPickZip, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sync_sheet_pick_zip)) }
    }
}

@Composable
fun ExportSheet(keyAvailable: Boolean? = null, onStart: (ExportMode, Boolean) -> Unit) {
    var upload by remember { mutableStateOf(false) }
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.export_sheet_title), style = MaterialTheme.typography.titleLarge)
        HintText(stringResource(R.string.export_upload_hint))
        if (keyAvailable != true) HintText(stringResource(if (keyAvailable == null) R.string.export_checking_key else R.string.export_missing_key))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = upload, onCheckedChange = { upload = it })
            Text(stringResource(R.string.export_upload))
        }
        BigActionButton(stringResource(R.string.export_mode_incremental), enabled = keyAvailable == true, onClick = { onStart(ExportMode.INCREMENTAL, upload) })
        TextButton(onClick = { onStart(ExportMode.FULL, upload) }, enabled = keyAvailable == true, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.export_mode_full))
        }
    }
}

@Composable
fun ExportProgressDialog(
    progress: ExportProgress,
    onDismiss: () -> Unit,
    onExportOwn: (() -> Unit)? = null,
    onExportOura: (() -> Unit)? = null,
) {
    when (progress) {
        is ExportProgress.Running -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.export_sheet_title)) },
            text = {
                Column {
                    Text(com.lab.ringcollect.ui.VisibleErrorMapper.exportStage(progress.stage))
                    LinearProgressIndicator(progress = { progress.fraction ?: 0f }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {},
        )
        is ExportProgress.Done -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.export_done_title)) },
            text = { Text(stringResource(R.string.export_done_body)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.export_close)) } },
        )
        is ExportProgress.Failed -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.export_sheet_title)) },
            text = {
                Column {
                    Text(com.lab.ringcollect.ui.VisibleErrorMapper.exportFailure(progress))
                    if (onExportOwn != null) TextButton(onClick = onExportOwn) { Text("仅导出自研戒指") }
                    if (onExportOura != null) TextButton(onClick = onExportOura) { Text("从参考戒指读取并导出") }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.export_close)) } },
        )
        is ExportProgress.Saved -> Unit
    }
}

@Composable
fun SubPageFrame(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.onboard_back)) }
        Text(title, style = MaterialTheme.typography.titleLarge)
        content()
    }
}

@Composable
fun CompanionImportPage(running: Boolean, onBack: () -> Unit, onPickZip: () -> Unit) {
    SubPageFrame(stringResource(R.string.companion_import_title), onBack) {
        Text(stringResource(R.string.companion_guide_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.sync_sheet_companion_step1))
        Text(stringResource(R.string.sync_sheet_companion_step2))
        Text(stringResource(R.string.sync_sheet_companion_step3))
        BigActionButton(stringResource(R.string.companion_import_pick), onPickZip, enabled = !running)
        if (running) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

/** 「我的 → 同步记录」：最近每次同步的成功 / 失败与时间，不含任何数据内容。 */
@Composable
fun SyncLogPage(state: MainUiState, onBack: () -> Unit) {
    SubPageFrame(stringResource(R.string.sync_log_title), onBack) {
        HintText(stringResource(R.string.sync_log_researcher_hint))
        if (state.syncSessions.isEmpty()) {
            Text(stringResource(R.string.sync_log_empty), style = MaterialTheme.typography.bodyMedium)
        }
        LazyColumn {
            items(state.syncSessions) { row ->
                val who = if (row.ringType == RingType.OURA) stringResource(R.string.companion_capture_title) else stringResource(R.string.ring_self)
                val result = if (row.error == null) stringResource(R.string.sync_result_ok) else stringResource(R.string.sync_result_fail)
                Text(
                    stringResource(R.string.sync_row_fmt, who, result) + " " + formatLocalShort(row.startedUtcMs),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        }
    }
}

/** 「我的 → 导出记录」：已导出文件 + 按入组单独导出（旧入组的数据也能导，D10 #2）。 */
@Composable
fun ExportRecordsPage(state: MainUiState, onBack: () -> Unit, onExportEnrollment: (Long) -> Unit) {
    SubPageFrame(stringResource(R.string.export_history_title), onBack) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.enrollments.isNotEmpty()) {
                item { Text(stringResource(R.string.export_by_enrollment_title), style = MaterialTheme.typography.titleMedium) }
                item { HintText(stringResource(R.string.export_by_enrollment_hint)) }
                items(state.enrollments) { e ->
                    SectionCard {
                        val range = if (e.endedAtUtcMs == null) {
                            stringResource(R.string.enrollment_current_fmt, formatLocalShort(e.enrolledAtUtcMs))
                        } else {
                            stringResource(R.string.enrollment_ended_fmt, formatLocalShort(e.enrolledAtUtcMs), formatLocalShort(e.endedAtUtcMs!!))
                        }
                        Text("${e.participantCode} · $range", style = MaterialTheme.typography.bodyLarge)
                        HintText(stringResource(R.string.enrollment_exports_fmt, e.exportCount))
                        val canExport = e.enrollmentId in state.exportableEnrollments
                        if (!canExport) HintText(stringResource(R.string.export_missing_key))
                        OutlinedButton(onClick = { onExportEnrollment(e.enrollmentId) }, enabled = canExport, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.export_enrollment))
                        }
                    }
                }
            }
            item { Text(stringResource(R.string.export_files_title), style = MaterialTheme.typography.titleMedium) }
            if (state.exportHistory.isEmpty()) item { HintText(stringResource(R.string.export_files_empty)) }
            items(state.exportHistory) { row ->
                if (row.uploadStatus == UploadStatus.NEEDS_REEXPORT) HintText(stringResource(R.string.export_needs_reexport))
                Text(
                    stringResource(R.string.export_history_row, com.lab.ringcollect.ui.VisibleErrorMapper.exportName(row.id), row.bytes / 1024),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

/** 登记一段没戴戒指的时间（HH:mm 起止，日期按"不晚于现在的最近一次"推出）。 */
@Composable
fun NotWornPage(nowUtcMs: Long, zone: ZoneId, onBack: () -> Unit, onSave: (fromUtcMs: Long, toUtcMs: Long, reason: String) -> Unit) {
    var from by rememberSaveable { mutableStateOf("") }
    var to by rememberSaveable { mutableStateOf("") }
    var reason by rememberSaveable { mutableStateOf("charging") }
    var error by remember { mutableStateOf(false) }
    SubPageFrame(stringResource(R.string.not_worn_title), onBack) {
        HintText(stringResource(R.string.not_worn_hint))
        TimeField(stringResource(R.string.not_worn_from), from, { from = it; error = false }, Modifier.fillMaxWidth(), isError = error)
        TimeField(stringResource(R.string.not_worn_to), to, { to = it; error = false }, Modifier.fillMaxWidth(), isError = error)
        if (error) Text(stringResource(R.string.time_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        ChoiceChips(
            options = listOf("charging", "forgot", "uncomfortable", "other"),
            isSelected = { it == reason },
            label = {
                when (it) {
                    "charging" -> stringResource(R.string.not_worn_charging)
                    "forgot" -> stringResource(R.string.not_worn_forgot)
                    "uncomfortable" -> stringResource(R.string.not_worn_uncomfortable)
                    else -> stringResource(R.string.disturbance_other)
                }
            },
            onClick = { reason = it },
        )
        BigActionButton(
            stringResource(R.string.label_save),
            onClick = {
                val r = BackfillTimes.range(from, to, nowUtcMs, zone)
                if (r == null || r.second <= r.first) error = true else onSave(r.first, r.second, reason)
            },
        )
    }
}
