package com.lab.ringcollect.ui.modules

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import com.lab.ringcollect.R
import com.lab.ringcollect.core.model.repo.CollectionSignal
import com.lab.ringcollect.core.model.repo.SampleRepository
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.ui.components.HintText
import com.lab.ringcollect.ui.components.SectionCard
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

data class CollectionResultActions(
    val enrollmentId: Long,
    val ownSyncRunning: Boolean,
    val referenceReadRunning: Boolean,
    val syncOwn: () -> Unit,
    val readReference: () -> Unit,
    val exportOwn: () -> Unit,
    val exportRunning: Boolean,
)

@HiltViewModel
class CollectionResultViewModel @Inject constructor(private val samples: SampleRepository) : ViewModel() {
    fun signals(enrollmentId: Long, start: Long, end: Long) =
        samples.collectionSignals(enrollmentId, start, end)
}

@Composable
internal fun CollectionResultCard(
    start: Long,
    end: Long?,
    actions: CollectionResultActions,
    viewModel: CollectionResultViewModel = hiltViewModel(),
) {
    val zone = ZoneId.systemDefault()
    val formatter = remember(zone) { DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(zone) }
    fun time(ms: Long) = formatter.format(Instant.ofEpochMilli(ms))
    if (end == null || end <= start) {
        SectionCard(title = stringResource(R.string.collection_result_title)) {
            HintText(stringResource(R.string.collection_result_end_unknown))
        }
        return
    }
    val flow = remember(viewModel, actions.enrollmentId, start, end) {
        viewModel.signals(actions.enrollmentId, start, end)
    }
    val signals by androidx.compose.runtime.key(flow) {
        flow.collectAsState(initial = null as List<CollectionSignal>?)
    }
    var expanded by rememberSaveable(actions.enrollmentId, start, end) { mutableStateOf(false) }
    val rows = signals
    val own = rows?.filter { it.ringType == RingType.XALGO }
    val reference = rows?.filter { it.ringType == RingType.OURA }
    val busy = actions.ownSyncRunning || actions.exportRunning

    SectionCard(title = stringResource(R.string.collection_result_title)) {
        HintText(stringResource(R.string.collection_result_window, time(start), time(end)))
        RingResult(
            name = stringResource(R.string.collection_result_own),
            signals = own,
            running = actions.ownSyncRunning,
            runningText = stringResource(R.string.collection_result_syncing),
            action = stringResource(R.string.collection_result_sync),
            onAction = actions.syncOwn,
            busy = busy,
        )
        HorizontalDivider()
        RingResult(
            name = stringResource(R.string.collection_result_reference),
            signals = reference,
            running = actions.referenceReadRunning,
            runningText = stringResource(R.string.collection_result_reading_reference),
            action = stringResource(R.string.collection_result_read_reference),
            onAction = actions.readReference,
            busy = busy,
        )
        if (!own.isNullOrEmpty() && reference?.isEmpty() == true) {
            TextButton(onClick = actions.exportOwn, enabled = !busy) {
                Text(stringResource(R.string.collection_result_export_own))
            }
        }
        if (!rows.isNullOrEmpty()) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(stringResource(if (expanded) R.string.collection_result_hide_details else R.string.collection_result_show_details))
            }
            if (expanded) {
                for ((name, signalsForRing) in listOf(
                    stringResource(R.string.collection_result_own) to own.orEmpty(),
                    stringResource(R.string.collection_result_reference) to reference.orEmpty(),
                )) {
                    if (signalsForRing.isEmpty()) continue
                    Text(name, style = MaterialTheme.typography.labelLarge)
                    signalsForRing.forEach { row ->
                        HintText(stringResource(R.string.collection_result_signal, collectionSignalLabel(row.metric), row.count, time(row.firstUtcMs), time(row.lastUtcMs)))
                    }
                }
                HintText(stringResource(R.string.collection_result_alignment))
            }
        }
    }
}

@Composable
private fun RingResult(
    name: String,
    signals: List<CollectionSignal>?,
    running: Boolean,
    runningText: String,
    action: String,
    onAction: () -> Unit,
    busy: Boolean,
) {
    val status = when {
        running -> runningText
        signals == null -> stringResource(R.string.collection_result_checking)
        signals.isEmpty() -> stringResource(R.string.collection_result_no_samples)
        else -> stringResource(R.string.collection_result_received)
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = MaterialTheme.typography.titleSmall)
        Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        if (signals?.isEmpty() == true && !running) {
            TextButton(onClick = onAction, enabled = !busy) { Text(action) }
        }
    }
}

/** These are recorded signal categories, never values or derived conclusions. */
internal fun collectionSignalLabel(metric: com.lab.ringcollect.core.model.Metric): String = when (metric) {
    com.lab.ringcollect.core.model.Metric.HR -> "心率信号"
    com.lab.ringcollect.core.model.Metric.IBI, com.lab.ringcollect.core.model.Metric.HRV_RMSSD -> "心搏间期信号"
    com.lab.ringcollect.core.model.Metric.SPO2_PCT, com.lab.ringcollect.core.model.Metric.SPO2_R -> "血氧信号"
    com.lab.ringcollect.core.model.Metric.SKIN_TEMP, com.lab.ringcollect.core.model.Metric.CORE_TEMP, com.lab.ringcollect.core.model.Metric.HEAT_FLUX -> "温度信号"
    com.lab.ringcollect.core.model.Metric.WEAR -> "佩戴信号"
    com.lab.ringcollect.core.model.Metric.BATTERY -> "电量记录"
    com.lab.ringcollect.core.model.Metric.BEDTIME, com.lab.ringcollect.core.model.Metric.SLEEP_STAGE -> "夜间记录"
    com.lab.ringcollect.core.model.Metric.RESP_RATE -> "呼吸信号"
    else -> "活动信号"
}
