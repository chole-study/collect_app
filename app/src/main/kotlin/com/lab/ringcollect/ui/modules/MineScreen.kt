package com.lab.ringcollect.ui.modules

import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import com.lab.ringcollect.reminder.DefaultBedReminderTime
import com.lab.ringcollect.reminder.DefaultStripReminderTime
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lab.ringcollect.R
import com.lab.ringcollect.ui.components.BigActionButton
import com.lab.ringcollect.ui.theme.RingBg
import com.lab.ringcollect.ui.theme.RingGreen
import com.lab.ringcollect.viewmodel.MainUiState

/** 「我的」：自研戒指、参考戒指、同步、加密导出、记录。只有采集状态，没有分析结果。 */
@Composable
fun MineScreen(
    state: MainUiState,
    onSync: () -> Unit,
    onConnectOura: () -> Unit,
    onSyncLog: () -> Unit,
    onExportRecords: () -> Unit,
    onNotWorn: () -> Unit,
    onRescan: () -> Unit,
    modifier: Modifier = Modifier,
    bedReminderOn: Boolean = true,
    stripReminderOn: Boolean = true,
    onBedReminder: (Boolean) -> Unit = {},
    onStripReminder: (Boolean) -> Unit = {},
    bedReminderTime: LocalTime = DefaultBedReminderTime,
    stripReminderTime: LocalTime = DefaultStripReminderTime,
    onBedReminderTime: (LocalTime) -> Unit = {},
    onStripReminderTime: (LocalTime) -> Unit = {},
    onRingConnection: () -> Unit = {},
    onExportOwnRing: () -> Unit = {},
    onExportReferenceRing: () -> Unit = {},
    onExportBothRings: () -> Unit = {},
    onBackupKey: () -> Unit = {},
    cleanupPending: Boolean = false,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(stringResource(R.string.mine_title), style = MaterialTheme.typography.titleLarge)
            state.participant?.let {
                Text(stringResource(R.string.mine_participant, it.code), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            val ownRing = state.devices.firstOrNull { it.device.ringType == com.lab.ringcollect.core.model.RingType.XALGO }
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RingDeviceCard(
                    title = stringResource(R.string.ring_self),
                    boundMac = ownRing?.device?.mac,
                    onManage = onRingConnection,
                    onExport = onExportOwnRing,
                    exportEnabled = state.researchKeyAvailable == true,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                RingDeviceCard(
                    title = stringResource(R.string.mine_reference_ring),
                    onManage = onConnectOura,
                    onExport = onExportReferenceRing,
                    exportEnabled = state.researchKeyAvailable == true,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
        item {
            BigActionButton(
                text = stringResource(R.string.mine_export_both_rings),
                onClick = onExportBothRings,
                enabled = state.researchKeyAvailable == true,
            )
        }
        item {
            OutlinedButton(onClick = onBackupKey, enabled = state.researchKeyAvailable == true, modifier = Modifier.fillMaxWidth()) {
                Text("备份当前入组解密密钥")
            }
        }
        if (cleanupPending) item { Text("部分历史文件需在系统文件管理中手动清理") }
        if (state.researchKeyAvailable != true) item {
            Text(stringResource(if (state.researchKeyAvailable == null) R.string.export_checking_key else R.string.export_missing_key))
        }
        item {
            ReminderCard(
                stringResource(R.string.mine_reminder_bed), stringResource(R.string.mine_reminder_bed_hint),
                bedReminderOn, bedReminderTime, onBedReminder, onBedReminderTime,
            )
        }
        item {
            ReminderCard(
                stringResource(R.string.mine_reminder_strip), stringResource(R.string.mine_reminder_strip_hint),
                stripReminderOn, stripReminderTime, onStripReminder, onStripReminderTime,
            )
        }
        item {
            Column {
                MineLink(stringResource(R.string.action_sync), onSync)
                MineLink(stringResource(R.string.mine_not_worn), onNotWorn)
                MineLink(stringResource(R.string.mine_sync_log), onSyncLog)
                MineLink(stringResource(R.string.mine_export_history), onExportRecords)
                MineLink(stringResource(R.string.mine_rescan), onRescan)
            }
        }
    }
}

private val ReminderTimeFormat = DateTimeFormatter.ofPattern("HH:mm")

@Composable
private fun ReminderCard(
    title: String,
    hint: String,
    checked: Boolean,
    time: LocalTime,
    onChecked: (Boolean) -> Unit,
    onTimeChanged: (LocalTime) -> Unit,
) {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(title, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Switch(checked = checked, onCheckedChange = onChecked)
            }
            Text(hint, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(
                onClick = {
                    TimePickerDialog(context, { _, hour, minute ->
                        onTimeChanged(LocalTime.of(hour, minute))
                    }, time.hour, time.minute, true).apply { setTitle(title) }.show()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.mine_reminder_time_fmt, time.format(ReminderTimeFormat)))
            }
        }
    }
}

@Composable
private fun MineLink(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(text, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun RingDeviceCard(
    title: String,
    onManage: () -> Unit,
    onExport: () -> Unit,
    modifier: Modifier,
    boundMac: String? = null,
    exportEnabled: Boolean = true,
) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = RingBg)) {
        Column(
            Modifier.fillMaxWidth().fillMaxHeight().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, fontWeight = FontWeight.Bold, color = RingGreen)
            boundMac?.let {
                Text("已连接 · $it", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onClick = onManage, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.mine_ring_connect))
            }
            FilledTonalButton(
                onClick = onExport,
                enabled = exportEnabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.mine_ring_export))
            }
        }
    }
}
