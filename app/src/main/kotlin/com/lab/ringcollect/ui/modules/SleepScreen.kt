package com.lab.ringcollect.ui.modules

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lab.ringcollect.R
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.feature.sleep.BatteryPrompt
import com.lab.ringcollect.feature.sleep.SleepDiary
import com.lab.ringcollect.feature.sleep.SleepPhase
import com.lab.ringcollect.feature.sleep.SleepRingMarkLine
import com.lab.ringcollect.feature.sleep.SleepUiState
import com.lab.ringcollect.feature.sleep.batteryPrompt
import com.lab.ringcollect.ui.components.BigActionButton
import com.lab.ringcollect.ui.components.ChoiceChips
import com.lab.ringcollect.ui.components.HintText
import com.lab.ringcollect.ui.components.SectionCard
import com.lab.ringcollect.ui.components.TimeField
import com.lab.ringcollect.ui.theme.WarningContainer
import com.lab.ringcollect.util.BackfillTimes
import com.lab.ringcollect.util.formatDayLabel
import com.lab.ringcollect.util.formatDuration
import com.lab.ringcollect.util.formatHm
import java.time.ZoneId

/** 睡眠页：只有采集动作与状态，没有任何分析结果（D11/D13）。 */
@Composable
fun SleepScreen(
    state: SleepUiState,
    zone: ZoneId,
    onStart: () -> Unit,
    onWake: () -> Unit,
    onEndAt: (Long) -> Unit,
    onEndUnknown: () -> Unit,
    onBackfill: (bedUtcMs: Long, wakeUtcMs: Long) -> Unit,
    onSaveDiary: (SleepDiary) -> Unit,
    modifier: Modifier = Modifier,
    batteryPct: Int? = null,
    forceBatteryPrompt: Boolean = false,
    collectionResult: CollectionResultActions? = null,
) {
    var showBackfill by rememberSaveable { mutableStateOf(false) }
    var prompt by remember { mutableStateOf(if (forceBatteryPrompt) batteryPrompt(batteryPct ?: 10) else null) }
    fun requestStart() {
        val warning = batteryPrompt(batteryPct)
        if (warning == null) onStart() else prompt = warning
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text(stringResource(R.string.sleep_title), style = MaterialTheme.typography.titleLarge) }
        item { SleepStatusCard(state, zone, ::requestStart, onWake, onEndAt, onEndUnknown) }
        if (state.needsDiary) {
            item { SleepDiaryCard(state, onSaveDiary) }
        }
        if (state.snapshot.active == null) {
            state.snapshot.lastEnded?.let { session ->
                if (collectionResult != null) item { CollectionResultCard(session.startUtcMs, session.endUtcMs, collectionResult) }
            }
        }
        item { LastSleepCard(state, zone, onBackfillClick = { showBackfill = true }) }
    }
    prompt?.let { warning ->
        AlertDialog(
            onDismissRequest = { prompt = null },
            title = { Text(stringResource(R.string.sleep_start)) },
            text = {
                Text(
                    stringResource(
                        if (warning == BatteryPrompt.VERY_LOW) R.string.sleep_battery_very_low else R.string.sleep_battery_low,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = { prompt = null; onStart() }) { Text(stringResource(R.string.sleep_battery_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { prompt = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    if (showBackfill) {
        SleepBackfillDialog(
            nowUtcMs = state.nowUtcMs,
            zone = zone,
            onDismiss = { showBackfill = false },
            onSave = { bed, wake ->
                onBackfill(bed, wake)
                showBackfill = false
            },
        )
    }
}

@Composable
private fun RingMarkLine(line: SleepRingMarkLine?) {
    when (line) {
        SleepRingMarkLine.RECORDED -> HintText(stringResource(R.string.sleep_ring_recorded))
        SleepRingMarkLine.WAITING -> HintText(stringResource(R.string.sleep_ring_waiting))
        null -> Unit
    }
}

@Composable
private fun SleepStatusCard(
    state: SleepUiState,
    zone: ZoneId,
    onStart: () -> Unit,
    onWake: () -> Unit,
    onEndAt: (Long) -> Unit,
    onEndUnknown: () -> Unit,
) {
    val active = state.snapshot.active
    when (state.phase) {
        SleepPhase.IDLE -> SectionCard(title = stringResource(R.string.sleep_idle_title)) {
            HintText(stringResource(R.string.sleep_idle_hint))
            BigActionButton(stringResource(R.string.sleep_start), onStart)
        }
        SleepPhase.SLEEPING -> SectionCard(title = stringResource(R.string.sleep_sleeping_title)) {
            Text(
                stringResource(R.string.sleep_since_fmt, formatHm(active!!.startUtcMs, zone), formatDuration(state.elapsedMs ?: 0)),
                style = MaterialTheme.typography.bodyLarge,
            )
            RingMarkLine(state.ringMarkLine)
            HintText(stringResource(R.string.sleep_sleeping_hint))
            BigActionButton(stringResource(R.string.sleep_wake), onWake)
        }
        SleepPhase.FORGOT_PROMPT -> ForgotWakeCard(active!!, state, zone, onWake, onEndAt, onEndUnknown)
    }
}

@Composable
private fun ForgotWakeCard(
    active: CollectionSession,
    state: SleepUiState,
    zone: ZoneId,
    onWake: () -> Unit,
    onEndAt: (Long) -> Unit,
    onEndUnknown: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    SectionCard(title = stringResource(R.string.sleep_forgot_title), container = WarningContainer) {
        Text(
            stringResource(R.string.sleep_since_fmt, formatHm(active.startUtcMs, zone), formatDuration(state.elapsedMs ?: 0)),
            style = MaterialTheme.typography.bodyLarge,
        )
        RingMarkLine(state.ringMarkLine)
        HintText(stringResource(R.string.sleep_forgot_hint))
        TimeField(
            label = stringResource(R.string.sleep_forgot_time_label),
            value = text,
            onValueChange = { text = it; error = false },
            isError = error,
            modifier = Modifier.fillMaxWidth(),
        )
        if (error) Text(stringResource(R.string.time_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        BigActionButton(
            stringResource(R.string.sleep_forgot_confirm),
            onClick = {
                val ms = BackfillTimes.endAfter(active.startUtcMs, text, state.nowUtcMs, zone)
                if (ms == null) error = true else onEndAt(ms)
            },
        )
        OutlinedButton(onClick = onEndUnknown, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sleep_forgot_unknown)) }
        TextButton(onClick = onWake, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sleep_forgot_now)) }
    }
}

@Composable
private fun SleepDiaryCard(state: SleepUiState, onSave: (SleepDiary) -> Unit) {
    val last = state.snapshot.lastEnded
    val prev = state.snapshot.lastDiary
    var quality by rememberSaveable(last?.id) { mutableStateOf(prev?.quality) }
    var awakenings by rememberSaveable(last?.id) { mutableStateOf(prev?.awakenings ?: 0) }
    var disturbances by rememberSaveable(last?.id) { mutableStateOf(prev?.disturbances?.toList() ?: emptyList()) }
    var note by rememberSaveable(last?.id) { mutableStateOf(prev?.note.orEmpty()) }
    SectionCard(title = stringResource(R.string.sleep_diary_title)) {
        HintText(stringResource(R.string.sleep_diary_hint))
        Text(stringResource(R.string.sleep_diary_quality), style = MaterialTheme.typography.labelLarge)
        SleepQualityFaces(quality) { quality = if (quality == it) null else it }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(stringResource(R.string.sleep_diary_awakenings), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            OutlinedButton(onClick = { awakenings = (awakenings - 1).coerceAtLeast(0) }) { Text("−") }
            Text("$awakenings", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { awakenings = (awakenings + 1).coerceAtMost(20) }) { Text("+") }
        }
        Text(stringResource(R.string.sleep_diary_disturbances), style = MaterialTheme.typography.labelLarge)
        ChoiceChips(
            options = SleepDiary.DISTURBANCE_OPTIONS,
            isSelected = { it in disturbances },
            label = { disturbanceLabel(it) },
            onClick = { disturbances = if (it in disturbances) disturbances - it else disturbances + it },
        )
        OutlinedTextField(
            value = note,
            onValueChange = { note = it.take(200) },
            label = { Text(stringResource(R.string.sleep_diary_note)) },
            modifier = Modifier.fillMaxWidth(),
        )
        BigActionButton(
            stringResource(R.string.diary_save),
            onClick = {
                onSave(SleepDiary(quality = quality, awakenings = awakenings, disturbances = disturbances.toSet(), note = note.ifBlank { null }))
            },
        )
        HintText(stringResource(R.string.sleep_diary_skip_hint))
    }
}

private val sleepQualityEmoji = listOf("😣", "🙁", "😐", "🙂", "😄")

@Composable
private fun SleepQualityFaces(quality: Int?, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        sleepQualityEmoji.forEachIndexed { index, emoji ->
            val value = index + 1
            val selected = quality == value
            val label = qualityLabel(value)
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) colors.primaryContainer else colors.surfaceVariant)
                    .selectable(selected = selected, role = Role.RadioButton, onClick = { onSelect(value) })
                    .semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    emoji,
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
    }
}

@Composable
private fun qualityLabel(q: Int): String = when (q) {
    1 -> stringResource(R.string.quality_1)
    2 -> stringResource(R.string.quality_2)
    3 -> stringResource(R.string.quality_3)
    4 -> stringResource(R.string.quality_4)
    else -> stringResource(R.string.quality_5)
}

@Composable
private fun disturbanceLabel(key: String): String = when (key) {
    "unwell" -> stringResource(R.string.disturbance_unwell)
    "alcohol" -> stringResource(R.string.disturbance_alcohol)
    "late_night" -> stringResource(R.string.disturbance_late_night)
    "travel" -> stringResource(R.string.disturbance_travel)
    else -> stringResource(R.string.disturbance_other)
}

@Composable
private fun LastSleepCard(state: SleepUiState, zone: ZoneId, onBackfillClick: () -> Unit) {
    val last = state.snapshot.lastEnded
    SectionCard(title = stringResource(R.string.sleep_last_title)) {
        if (last == null) {
            HintText(stringResource(R.string.sleep_last_none))
        } else {
            val end = last.endUtcMs
            val day = formatDayLabel(end ?: last.startUtcMs, state.nowUtcMs, zone)
            val range = if (end != null) {
                stringResource(R.string.sleep_last_range_fmt, formatHm(last.startUtcMs, zone), formatHm(end, zone), formatDuration(end - last.startUtcMs))
            } else {
                stringResource(R.string.sleep_last_range_unknown_fmt, formatHm(last.startUtcMs, zone))
            }
            Text("$day · $range", style = MaterialTheme.typography.bodyLarge)
            if (last.status == SessionStatus.ENDED_ASSUMED || last.status == SessionStatus.ENDED_TIMEOUT) {
                HintText(stringResource(R.string.sleep_last_estimated))
            }
        }
        OutlinedButton(onClick = onBackfillClick, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sleep_backfill)) }
    }
}

@Composable
internal fun SleepBackfillDialog(
    nowUtcMs: Long,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onSave: (Long, Long) -> Unit,
) {
    var bed by rememberSaveable { mutableStateOf("") }
    var wake by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sleep_backfill)) },
        text = {
            androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HintText(stringResource(R.string.sleep_backfill_hint))
                TimeField(stringResource(R.string.sleep_backfill_bed), bed, { bed = it; error = false }, Modifier.fillMaxWidth(), isError = error)
                TimeField(stringResource(R.string.sleep_backfill_wake), wake, { wake = it; error = false }, Modifier.fillMaxWidth(), isError = error)
                if (error) Text(stringResource(R.string.time_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val r = BackfillTimes.range(bed, wake, nowUtcMs, zone)
                if (r == null || r.second <= r.first) error = true else onSave(r.first, r.second)
            }) { Text(stringResource(R.string.label_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
