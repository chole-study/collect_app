package com.lab.ringcollect.ui.modules

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lab.ringcollect.R
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale

@Composable
internal fun PeriodDateDialog(
    initial: LocalDate,
    today: LocalDate,
    recordedDates: Set<String>,
    isAllowed: (LocalDate) -> Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val firstMonth = YearMonth.of(1900, 1)
    val lastMonth = YearMonth.from(today)
    var displayed by rememberSaveable { mutableStateOf(YearMonth.from(initial).coerceAtLeast(firstMonth).toString()) }
    var selected by rememberSaveable { mutableStateOf(initial.toString().takeIf { isAllowed(initial) }) }
    val month = YearMonth.parse(displayed)
    val locale = Locale.getDefault()
    val firstWeekday = WeekFields.of(locale).firstDayOfWeek
    val offset = (month.atDay(1).dayOfWeek.value - firstWeekday.value + 7) % 7
    val weeks = (offset + month.lengthOfMonth() + 6) / 7
    val colors = MaterialTheme.colorScheme

    fun showMonth(target: YearMonth) {
        displayed = target.coerceIn(firstMonth, lastMonth).toString()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cycle_calendar_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { showMonth(month.minusYears(1)) }, enabled = month > firstMonth) {
                        Text(stringResource(R.string.cycle_calendar_prev_year))
                    }
                    TextButton(onClick = { showMonth(month.plusYears(1)) }, enabled = month < lastMonth) {
                        Text(stringResource(R.string.cycle_calendar_next_year))
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showMonth(month.minusMonths(1)) }, enabled = month > firstMonth) {
                        Text(stringResource(R.string.cycle_calendar_prev))
                    }
                    Text(stringResource(R.string.cycle_calendar_month, month.year, month.monthValue))
                    TextButton(onClick = { showMonth(month.plusMonths(1)) }, enabled = month < lastMonth) {
                        Text(stringResource(R.string.cycle_calendar_next))
                    }
                }
                Row(Modifier.fillMaxWidth()) {
                    repeat(7) { index ->
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Text(firstWeekday.plus(index.toLong()).getDisplayName(TextStyle.NARROW, locale))
                        }
                    }
                }
                repeat(weeks) { week ->
                    Row(Modifier.fillMaxWidth()) {
                        repeat(7) { index ->
                            val day = week * 7 + index - offset + 1
                            if (day !in 1..month.lengthOfMonth()) {
                                Box(Modifier.weight(1f).height(48.dp))
                            } else {
                                val date = month.atDay(day)
                                val key = date.toString()
                                val marked = key in recordedDates
                                val active = selected == key
                                val enabled = isAllowed(date)
                                val description = if (marked) stringResource(R.string.cycle_calendar_recorded_date, key) else key
                                Box(
                                    Modifier.weight(1f).height(48.dp)
                                        .selectable(active, enabled = enabled, role = Role.Button, onClick = { selected = key })
                                        .semantics { contentDescription = description },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        Modifier.size(32.dp).background(if (active) colors.primaryContainer else colors.surface, CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            day.toString(),
                                            color = when {
                                                active -> colors.onPrimaryContainer
                                                enabled -> colors.onSurface
                                                else -> colors.onSurface.copy(alpha = 0.38f)
                                            },
                                        )
                                    }
                                    if (marked) {
                                        Box(Modifier.align(Alignment.BottomCenter).size(5.dp).background(colors.primary, CircleShape))
                                    }
                                }
                            }
                        }
                    }
                }
                if (recordedDates.isNotEmpty()) {
                    Text("• " + stringResource(R.string.cycle_calendar_recorded), color = colors.primary)
                }
            }
        },
        confirmButton = {
            val date = selected
            TextButton(onClick = { date?.let(onConfirm) }, enabled = date != null && isAllowed(LocalDate.parse(date))) {
                Text(stringResource(R.string.label_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
