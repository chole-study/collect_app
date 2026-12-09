package com.lab.ringcollect.ui.modules

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lab.ringcollect.R
import com.lab.ringcollect.feature.cycle.CycleUiState
import com.lab.ringcollect.feature.cycle.LhPrompt
import com.lab.ringcollect.feature.cycle.LhRead
import com.lab.ringcollect.feature.cycle.PeriodFlow
import com.lab.ringcollect.feature.cycle.PhotoLimits
import com.lab.ringcollect.feature.cycle.SanitizedPhoto
import com.lab.ringcollect.ui.components.BigActionButton
import com.lab.ringcollect.ui.components.ChoiceChips
import com.lab.ringcollect.ui.components.HintText
import com.lab.ringcollect.ui.components.SectionCard
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * 女性页：经期记录 + 排卵试纸（系统相机拍照）。**没有任何预测、趋势或周期分析**（D11/D13，A6）。
 * 照片保存后界面不再显示（PRD §6.6 #5）；保存前只给被试确认拍得清不清楚。
 */
@Composable
fun CycleScreen(
    state: CycleUiState,
    onStartPeriod: (flow: PeriodFlow, date: String, endDate: String?) -> Unit,
    onEndPeriod: (String) -> Unit,
    onDailyFlow: (String, PeriodFlow) -> Unit,
    onTakePhoto: () -> Unit,
    onRetakePhoto: () -> Unit,
    onCancelPhoto: () -> Unit,
    onSaveLh: (LhRead, String?) -> Unit,
    onSaveLhNoPhoto: (LhRead, String?) -> Unit,
    onNotTested: () -> Unit,
    modifier: Modifier = Modifier,
    collectionResult: CollectionResultActions? = null,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text(stringResource(R.string.cycle_title), style = MaterialTheme.typography.titleLarge) }
        item { PeriodCard(state, onStartPeriod, onEndPeriod, onDailyFlow) }
        item { LhCard(state, onTakePhoto, onRetakePhoto, onCancelPhoto, onSaveLh, onSaveLhNoPhoto, onNotTested) }
        if (collectionResult != null && (state.todayLhDone || state.todayNotTested ||
                state.snapshot.dailyFlow.any { it.localDate == state.todayLocalDate } ||
                state.openPeriod?.startLocalDate == state.todayLocalDate)
        ) {
            val day = java.time.LocalDate.parse(state.todayLocalDate)
            val zone = java.time.ZoneId.systemDefault()
            item {
                CollectionResultCard(
                    day.atStartOfDay(zone).toInstant().toEpochMilli(),
                    day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
                    collectionResult,
                )
            }
        }
        item { RecordsCard(state) }
    }
}

@Composable
private fun flowLabel(f: PeriodFlow): String = when (f) {
    PeriodFlow.SPOTTING -> stringResource(R.string.flow_spotting)
    PeriodFlow.LIGHT -> stringResource(R.string.flow_light)
    PeriodFlow.MEDIUM -> stringResource(R.string.flow_medium)
    PeriodFlow.HEAVY -> stringResource(R.string.flow_heavy)
}

@Composable
private fun lhLabel(r: LhRead): String = when (r) {
    LhRead.NEG -> stringResource(R.string.lh_neg)
    LhRead.POS -> stringResource(R.string.lh_pos)
    LhRead.PEAK -> stringResource(R.string.lh_peak)
    LhRead.INVALID -> stringResource(R.string.lh_invalid)
}

private enum class PeriodDatePurpose { START, BACKFILL_END, DAILY, END }

@Composable
private fun PeriodCard(
    state: CycleUiState,
    onStart: (PeriodFlow, String, String?) -> Unit,
    onEnd: (String) -> Unit,
    onDaily: (String, PeriodFlow) -> Unit,
) {
    val today = LocalDate.parse(state.todayLocalDate)
    val open = state.openPeriod
    val periods = state.snapshot.periods
    val latestClosed = periods.firstOrNull { !it.isOpen }
    val lastEnd = latestClosed?.endLocalDate
    var newPeriod by rememberSaveable(open?.labelId, latestClosed?.labelId) { mutableStateOf(periods.isEmpty()) }
    val recordedDates = state.snapshot.dailyFlow.map { it.localDate }.toSet() +
        periods.flatMap { listOfNotNull(it.startLocalDate, it.endLocalDate) }
    var purpose by rememberSaveable { mutableStateOf<PeriodDatePurpose?>(null) }
    var startDate by rememberSaveable(open?.labelId, today.toString()) { mutableStateOf(today.toString()) }
    var startFlow by rememberSaveable(open?.labelId) { mutableStateOf<PeriodFlow?>(null) }
    val nextStart = periods.map { it.startLocalDate }.filter { it > startDate }.minOrNull()
    fun hasPeriodOn(date: String) = periods.any {
        date >= it.startLocalDate && (it.endLocalDate?.let { end -> date <= end } ?: true)
    }
    val insideExisting = hasPeriodOn(startDate)
    var backfillEnd by rememberSaveable(startDate) { mutableStateOf<String?>(null) }
    var addEnd by rememberSaveable(startDate) { mutableStateOf(false) }
    val needsEnd = nextStart != null || addEnd
    val defaultDailyDate = open?.let { today.toString() } ?: periods.firstOrNull()?.endLocalDate
    var chosenDailyDate by rememberSaveable(open?.labelId, defaultDailyDate) { mutableStateOf<String?>(null) }
    val dailyDate = chosenDailyDate ?: defaultDailyDate
    val displayedPeriod = periods.firstOrNull { period ->
        val end = period.endLocalDate
        dailyDate != null && end != null && dailyDate >= period.startLocalDate && dailyDate <= end
    } ?: latestClosed
    val savedFlow = state.snapshot.dailyFlow.firstOrNull { it.localDate == dailyDate }?.flow
    val initialFlow = periods.firstOrNull { it.startLocalDate == dailyDate }?.flow
    var pendingFlow by rememberSaveable(dailyDate, savedFlow, initialFlow) { mutableStateOf<PeriodFlow?>(null) }
    val selectedFlow = pendingFlow ?: savedFlow ?: initialFlow

    SectionCard(title = stringResource(R.string.cycle_period_title)) {
        if (open == null && newPeriod) {
            OutlinedButton(onClick = { purpose = PeriodDatePurpose.START }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cycle_period_start_date, startDate))
            }
            HintText(stringResource(if (insideExisting) R.string.cycle_period_existing_date else R.string.cycle_period_actual_date_hint))
            if (needsEnd) {
                OutlinedButton(onClick = { purpose = PeriodDatePurpose.BACKFILL_END }, modifier = Modifier.fillMaxWidth()) {
                    Text(backfillEnd?.let { stringResource(R.string.cycle_period_end_date, it) }
                        ?: stringResource(R.string.cycle_period_pick_end))
                }
                if (nextStart == null) {
                    TextButton(onClick = { addEnd = false; backfillEnd = null }) {
                        Text(stringResource(R.string.cycle_period_still_open))
                    }
                }
            } else {
                TextButton(onClick = { addEnd = true; purpose = PeriodDatePurpose.BACKFILL_END }) {
                    Text(stringResource(R.string.cycle_period_already_ended))
                }
            }
            Text(stringResource(R.string.cycle_flow_label), style = MaterialTheme.typography.labelLarge)
            ChoiceChips(PeriodFlow.entries, { it == startFlow }, { flowLabel(it) }, { startFlow = it })
            BigActionButton(
                stringResource(if (needsEnd) R.string.cycle_period_save_history else R.string.cycle_period_start),
                onClick = {
                    startFlow?.let { onStart(it, startDate, backfillEnd.takeIf { needsEnd }) }
                    if (backfillEnd != null) {
                        chosenDailyDate = startDate
                        newPeriod = false
                    }
                },
                enabled = startFlow != null && !insideExisting && (!needsEnd || backfillEnd != null),
            )
            if (latestClosed != null) {
                TextButton(onClick = { newPeriod = false }) { Text(stringResource(R.string.cancel)) }
            }
        } else if (open != null) {
            val day = ChronoUnit.DAYS.between(LocalDate.parse(open.startLocalDate), today).toInt() + 1
            Text(
                if (day >= 1) stringResource(R.string.cycle_period_open_fmt, open.startLocalDate, day)
                else stringResource(R.string.cycle_period_open_simple_fmt, open.startLocalDate),
                style = MaterialTheme.typography.bodyLarge,
            )
        } else if (displayedPeriod != null) {
            displayedPeriod.endLocalDate?.let { end ->
                Text(stringResource(R.string.cycle_record_period_fmt, displayedPeriod.startLocalDate, end))
            }
        }
        if (dailyDate != null && !newPeriod) {
            Text(stringResource(R.string.cycle_daily_title), style = MaterialTheme.typography.titleSmall)
            OutlinedButton(onClick = { purpose = PeriodDatePurpose.DAILY }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cycle_daily_date, dailyDate))
            }
            ChoiceChips(PeriodFlow.entries, { it == selectedFlow }, { flowLabel(it) }, { pendingFlow = it })
            if (savedFlow != null && selectedFlow == savedFlow) HintText(stringResource(R.string.cycle_flow_saved))
            BigActionButton(
                stringResource(R.string.cycle_daily_save),
                onClick = { selectedFlow?.let { onDaily(dailyDate, it) } },
                enabled = selectedFlow != null,
            )
        }
        if (open != null) {
            TextButton(onClick = { purpose = PeriodDatePurpose.END }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cycle_period_end))
            }
        } else if (!newPeriod) {
            TextButton(onClick = { newPeriod = true; purpose = PeriodDatePurpose.START }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cycle_period_new))
            }
        }
    }

    purpose?.let { target ->
        val date = when (target) {
            PeriodDatePurpose.START -> startDate
            PeriodDatePurpose.BACKFILL_END -> backfillEnd ?: startDate
            PeriodDatePurpose.DAILY -> dailyDate ?: today.toString()
            PeriodDatePurpose.END -> today.toString()
        }
        PeriodDateDialog(
            initial = LocalDate.parse(date).coerceAtMost(today),
            today = today,
            recordedDates = recordedDates,
            isAllowed = { day ->
                val formatted = day.toString()
                day <= today && when (target) {
                    PeriodDatePurpose.START -> true
                    PeriodDatePurpose.BACKFILL_END -> formatted >= startDate && (nextStart == null || formatted < nextStart)
                    PeriodDatePurpose.DAILY -> (open != null &&
                        (lastEnd?.let { formatted > it } ?: true)) ||
                        periods.any { period ->
                            period.endLocalDate?.let { formatted >= period.startLocalDate && formatted <= it } == true
                        }
                    PeriodDatePurpose.END -> open != null && formatted >= open.startLocalDate
                }
            },
            onDismiss = { purpose = null },
            onConfirm = { selected ->
                purpose = null
                when (target) {
                    PeriodDatePurpose.START -> if (hasPeriodOn(selected)) {
                        chosenDailyDate = selected
                        newPeriod = false
                    } else {
                        startDate = selected
                    }
                    PeriodDatePurpose.BACKFILL_END -> backfillEnd = selected
                    PeriodDatePurpose.DAILY -> chosenDailyDate = selected
                    PeriodDatePurpose.END -> onEnd(selected)
                }
            },
        )
    }
}

private const val CLEARBLUE_RESULT_NOTE = "test_method=clearblue"

@Composable
private fun LhCard(
    state: CycleUiState,
    onTake: () -> Unit,
    onRetake: () -> Unit,
    onCancel: () -> Unit,
    onSave: (LhRead, String?) -> Unit,
    onSaveNoPhoto: (LhRead, String?) -> Unit,
    onNotTested: () -> Unit,
) {
    var read by rememberSaveable { mutableStateOf<LhRead?>(null) }
    var note by rememberSaveable { mutableStateOf("") }
    var clearblue by rememberSaveable { mutableStateOf(false) }
    val photo = state.pendingPhoto
    SectionCard(title = stringResource(R.string.cycle_lh_title)) {
        when (state.lhPrompt) {
            LhPrompt.SUGGEST -> Text(stringResource(R.string.cycle_lh_suggest), style = MaterialTheme.typography.titleMedium)
            LhPrompt.RECORDED -> Text(stringResource(R.string.cycle_lh_recorded_today), style = MaterialTheme.typography.titleMedium)
            LhPrompt.NONE -> Unit
        }
        when {
            photo != null -> {
                PhotoPreview(photo)
                HintText(stringResource(R.string.cycle_lh_photo_hint, state.retakesUsed, PhotoLimits.MAX_RETAKES))
                Text(stringResource(R.string.cycle_lh_read_label), style = MaterialTheme.typography.labelLarge)
                ChoiceChips(LhRead.entries, { it == read }, { lhLabel(it) }, { read = it })
                OutlinedTextField(
                    value = note, onValueChange = { note = it.take(120) },
                    label = { Text(stringResource(R.string.cycle_lh_note)) }, modifier = Modifier.fillMaxWidth(),
                )
                BigActionButton(
                    stringResource(R.string.label_save),
                    onClick = { onSave(read!!, note.ifBlank { null }); read = null; note = "" },
                    enabled = read != null,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onRetake, enabled = state.canRetake, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.cycle_lh_retake))
                    }
                    TextButton(onClick = { onCancel(); read = null; note = "" }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.cancel))
                    }
                }
                if (!state.canRetake) HintText(stringResource(R.string.cycle_lh_retake_limit))
            }
            clearblue -> {
                Text(stringResource(R.string.cycle_clearblue_question), style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    listOf(LhRead.PEAK, LhRead.NEG), { it == read },
                    { stringResource(if (it == LhRead.PEAK) R.string.cycle_clearblue_yes else R.string.cycle_clearblue_no) },
                    { read = it },
                )
                BigActionButton(
                    stringResource(R.string.label_save),
                    onClick = {
                        read?.let { onSaveNoPhoto(it, CLEARBLUE_RESULT_NOTE) }
                        read = null
                        clearblue = false
                    },
                    enabled = read != null,
                )
                TextButton(onClick = { clearblue = false; read = null }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.cancel))
                }
            }
            else -> {
                val latestClearblue = state.snapshot.lhTests.firstOrNull {
                    it.localDate == state.todayLocalDate && it.note == CLEARBLUE_RESULT_NOTE
                }
                if (latestClearblue != null) {
                    Text(stringResource(R.string.cycle_clearblue_saved, lhLabel(latestClearblue.read)))
                } else if (state.todayLhDone) {
                    HintText(stringResource(R.string.cycle_lh_done))
                } else {
                    HintText(stringResource(R.string.cycle_lh_hint))
                }
                BigActionButton(
                    stringResource(if (state.todayLhDone) R.string.cycle_lh_another else R.string.cycle_lh_take),
                    onTake,
                )
                OutlinedButton(onClick = { read = null; clearblue = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.cycle_clearblue_record))
                }
                if (state.todayLhDone) return@SectionCard
                if (state.todayNotTested) {
                    HintText(stringResource(R.string.cycle_not_tested_saved))
                } else {
                    TextButton(onClick = onNotTested, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.cycle_not_tested)) }
                }
            }
        }
    }
}

/** 保存前确认拍得清不清楚；解码失败（或在截图环境里）就只给一行文字，不影响保存。 */
@Composable
private fun PhotoPreview(photo: SanitizedPhoto) {
    val bitmap = remember(photo) {
        runCatching { BitmapFactory.decodeByteArray(photo.jpeg, 0, photo.jpeg.size)?.asImageBitmap() }.getOrNull()
    }
    if (bitmap != null) {
        Image(bitmap, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp))
    } else {
        Text(stringResource(R.string.cycle_lh_photo_taken_fmt, photo.width, photo.height), style = MaterialTheme.typography.bodyMedium)
    }
}

/** 只列"记过什么"：日期，不含读数、不含预测。 */
@Composable
private fun RecordsCard(state: CycleUiState) {
    val lh = state.snapshot.lhTests.take(5)
    if (lh.isEmpty()) return
    SectionCard(title = stringResource(R.string.cycle_records_title)) {
        Text(
            stringResource(R.string.cycle_record_lh_fmt, lh.joinToString("、") { it.localDate.substringAfter('-') }),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
