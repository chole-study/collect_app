package com.lab.ringcollect.ui.modules

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lab.ringcollect.R
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityTier
import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.WearFeasibility
import com.lab.ringcollect.feature.exercise.ActivityChoice
import com.lab.ringcollect.feature.exercise.ExercisePhase
import com.lab.ringcollect.feature.exercise.ExerciseUiState
import com.lab.ringcollect.feature.exercise.RpeScale
import com.lab.ringcollect.ui.components.BigActionButton
import com.lab.ringcollect.ui.components.ChoiceChips
import com.lab.ringcollect.ui.components.HintText
import com.lab.ringcollect.ui.components.SectionCard
import com.lab.ringcollect.ui.components.TimeField
import com.lab.ringcollect.ui.theme.WarningContainer
import com.lab.ringcollect.util.BackfillTimes
import com.lab.ringcollect.util.formatClock
import com.lab.ringcollect.util.formatDayLabel
import com.lab.ringcollect.util.formatDuration
import com.lab.ringcollect.util.formatHm
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.Role
import java.time.ZoneId

/** 运动页：选类型 → 开始 → 3 秒准备 → 计时 → 结束 → 主观强度（可跳过）。没有任何分析结果。 */
@Composable
fun ExerciseScreen(
    state: ExerciseUiState,
    zone: ZoneId,
    onSelect: (Int) -> Unit,
    onStart: () -> Unit,
    onEnd: () -> Unit,
    onDiscard: () -> Unit,
    onSaveRpe: (Int) -> Unit,
    onSkipRpe: () -> Unit,
    onBackfill: (typeId: Int, startUtcMs: Long, endUtcMs: Long) -> Unit,
    onAddCustom: (String) -> Unit = {},
    onDeleteCustom: (Int) -> Unit = {},
    initialQuery: String = "",
    initialOpen: Set<ActivityTier> = setOf(ActivityTier.CORE),
    pickerScrollPx: Int = 0,
    onCancelCountdown: () -> Unit = {},
    modifier: Modifier = Modifier,
    collectionResult: CollectionResultActions? = null,
) {
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = if (pickerScrollPx > 0) 1 else 0,
        initialFirstVisibleItemScrollOffset = pickerScrollPx,
    )
    var showBackfill by rememberSaveable { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    Box(modifier.fillMaxSize()) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text(stringResource(R.string.ex_title), style = MaterialTheme.typography.titleLarge) }
        when (state.phase) {
            ExercisePhase.PICK, ExercisePhase.COUNTDOWN -> {
                item { ExercisePicker(state, onSelect, onStart, onAddCustom, onDeleteCustom, initialQuery, initialOpen) }
                item {
                    OutlinedButton(onClick = { showBackfill = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.ex_backfill))
                    }
                }
                state.lastEnded?.let { last ->
                    item { LastExerciseCard(state, last.activityTypeId, last.startUtcMs, last.endUtcMs, last.rpe, zone) }
                }
            }
            ExercisePhase.RUNNING -> item { RunningCard(state, onEnd, onDiscardClick = { confirmDiscard = true }) }
            ExercisePhase.NEEDS_RPE -> item { RpeCard(state, onSaveRpe, onSkipRpe) }
        }
        if (state.phase == ExercisePhase.PICK || state.phase == ExercisePhase.NEEDS_RPE) {
            state.lastEnded?.let { session ->
                if (collectionResult != null) item { CollectionResultCard(session.startUtcMs, session.endUtcMs, collectionResult) }
            }
        }
        if (state.ringMarkUnavailable) {
            item { HintText(stringResource(R.string.session_ring_mark_unavailable)) }
        }
    }
        if (state.phase == ExercisePhase.COUNTDOWN) {
            CountdownSheet(state.countdownSec ?: 3, onCancelCountdown, Modifier.align(Alignment.BottomCenter))
        }
    }
    if (showBackfill) {
        ExerciseBackfillDialog(
            choices = state.choices,
            nowUtcMs = state.nowUtcMs,
            zone = zone,
            onDismiss = { showBackfill = false },
            onSave = { typeId, s, e ->
                onBackfill(typeId, s, e)
                showBackfill = false
            },
        )
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.ex_discard)) },
            text = { Text(stringResource(R.string.ex_discard_confirm)) },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; onDiscard() }) { Text(stringResource(R.string.ex_discard_ok)) }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun ExercisePicker(
    state: ExerciseUiState,
    onSelect: (Int) -> Unit,
    onStart: () -> Unit,
    onAddCustom: (String) -> Unit,
    onDeleteCustom: (Int) -> Unit,
    initialQuery: String,
    initialOpen: Set<ActivityTier>,
) {
    var query by rememberSaveable { mutableStateOf(initialQuery) }
    var coreOpen by rememberSaveable { mutableStateOf(ActivityTier.CORE in initialOpen) }
    var commonOpen by rememberSaveable { mutableStateOf(ActivityTier.COMMON in initialOpen) }
    var scheduledOpen by rememberSaveable { mutableStateOf(ActivityTier.SCHEDULABLE in initialOpen) }
    var customName by rememberSaveable { mutableStateOf("") }
    val sections = ActivityCatalogV2.arrange(
        state.choices.map { it.type },
        query,
        state.recentTypeIds,
    )
    val filtering = query.isNotBlank()
    SectionCard(title = stringResource(R.string.ex_pick_title)) {
        HintText(stringResource(R.string.ex_pick_hint))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it.take(40) },
            label = { Text(stringResource(R.string.ex_search)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (sections.recent.isNotEmpty()) {
            Text(stringResource(R.string.ex_recent), style = MaterialTheme.typography.titleSmall)
            RecentActivities(sections.recent, state.selectedTypeId, onSelect)
        }
        ActivitySection(
            title = stringResource(R.string.ex_tier_core),
            types = sections.core,
            open = filtering || coreOpen,
            onToggle = { coreOpen = !coreOpen },
            selectedId = state.selectedTypeId,
            onSelect = onSelect,
        )
        ActivitySection(
            title = stringResource(R.string.ex_tier_common),
            types = sections.common,
            open = filtering || commonOpen,
            onToggle = { commonOpen = !commonOpen },
            selectedId = state.selectedTypeId,
            onSelect = onSelect,
        )
        ActivitySection(
            title = stringResource(R.string.ex_tier_scheduled),
            types = sections.scheduled,
            open = filtering || scheduledOpen,
            onToggle = { scheduledOpen = !scheduledOpen },
            selectedId = state.selectedTypeId,
            onSelect = onSelect,
        )
        if (!filtering || sections.custom.isNotEmpty() || customName.isNotBlank()) {
            Text(stringResource(R.string.ex_tier_custom), style = MaterialTheme.typography.titleMedium)
            sections.custom.forEach { type ->
                TypeRow(type, state.selectedTypeId == type.activityTypeId, onSelect, onDelete = { onDeleteCustom(type.activityTypeId) })
            }
            val trimmed = customName.trim()
            val nameOk = ActivityCatalogV2.normalizeCustomName(customName) != null
            OutlinedTextField(
                value = customName,
                onValueChange = { customName = it.take(ActivityCatalogV2.CUSTOM_NAME_MAX) },
                label = { Text(stringResource(R.string.ex_custom_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (trimmed.isNotEmpty() && !nameOk) HintText(stringResource(R.string.ex_custom_invalid))
            OutlinedButton(
                onClick = {
                    val name = ActivityCatalogV2.normalizeCustomName(customName) ?: return@OutlinedButton
                    onAddCustom(name)
                    customName = ""
                },
                enabled = nameOk,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.ex_custom_save)) }
        }
        val selected = state.choices.firstOrNull { it.type.activityTypeId == state.selectedTypeId }?.type
        if (selected == null) {
            HintText(stringResource(R.string.ex_need_type))
        }
        if (selected != null && selected.isSelectable) {
            selected.wearHintZh?.let { hint ->
                androidx.compose.material3.Card(
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = if (selected.wearFeasibility == WearFeasibility.OK) MaterialTheme.colorScheme.surfaceVariant else WarningContainer,
                    ),
                ) { Text(hint, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
            }
        }
        val nothing = filtering && sections.recent.isEmpty() && sections.core.isEmpty() && sections.common.isEmpty() &&
            sections.scheduled.isEmpty() && sections.custom.isEmpty()
        if (nothing) HintText(stringResource(R.string.ex_search_empty))
        BigActionButton(stringResource(R.string.ex_start), onStart, enabled = state.canStart)
    }
}

/** 最近用过的活动换行排开，名称完整显示；一行放不下就换到下一行，单条最长两行。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecentActivities(types: List<ActivityType>, selectedId: Int?, onSelect: (Int) -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        types.forEach { type ->
            FilterChip(
                selected = selectedId == type.activityTypeId,
                onClick = { onSelect(type.activityTypeId) },
                modifier = Modifier.fillMaxWidth(),
                label = {
                    Text(
                        type.nameZh,
                        maxLines = 2,
                        softWrap = true,
                        overflow = TextOverflow.Clip,
                    )
                },
            )
        }
    }
}

@Composable
private fun ActivitySection(
    title: String,
    types: List<ActivityType>,
    open: Boolean,
    onToggle: () -> Unit,
    selectedId: Int?,
    onSelect: (Int) -> Unit,
) {
    if (types.isEmpty()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        TextButton(onClick = onToggle) { Text(stringResource(if (open) R.string.ex_more_hide else R.string.ex_section_show)) }
    }
    if (open) types.forEach { TypeRow(it, selectedId == it.activityTypeId, onSelect) }
}

@Composable
private fun TypeRow(type: ActivityType, selected: Boolean, onSelect: (Int) -> Unit, onDelete: (() -> Unit)? = null) {
    val enabled = type.isSelectable
    Row(
        Modifier.fillMaxWidth().then(if (enabled) Modifier.clickable { onSelect(type.activityTypeId) } else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            modifier = Modifier.semantics {
                role = Role.RadioButton
                if (!enabled) disabled()
            },
            selected = selected && enabled,
            onClick = if (enabled) { { onSelect(type.activityTypeId) } } else null,
            enabled = enabled,
        )
        Column(Modifier.weight(1f)) {
            Text(
                type.nameZh,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
            )
        }
        if (type.tier == ActivityTier.ADDON) {
            Text(stringResource(R.string.ex_addon), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        if (!enabled) {
            Text(stringResource(R.string.ex_unavailable), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
        }
        if (onDelete != null) {
            TextButton(onClick = onDelete) { Text(stringResource(R.string.ex_custom_delete)) }
        }
    }
}

/** 准备倒计时。只显示秒数和佩戴提示，不显示心率、步数或卡路里。 */
@Composable
private fun CountdownSheet(seconds: Int, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        tonalElevation = 4.dp,
        shadowElevation = 8.dp,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.ex_countdown_title), style = MaterialTheme.typography.titleLarge)
            Text(
                "$seconds",
                style = MaterialTheme.typography.displayMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            HintText(stringResource(R.string.ex_countdown_hint))
            TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
}

@Composable
private fun RunningCard(state: ExerciseUiState, onEnd: () -> Unit, onDiscardClick: () -> Unit) {
    SectionCard(title = state.activeType?.nameZh ?: stringResource(R.string.ex_running_title)) {
        Text(formatClock(state.elapsedMs ?: 0), style = MaterialTheme.typography.displayMedium)
        if (state.belowRecommendedMinMs > 0) {
            HintText(stringResource(R.string.ex_min_duration_fmt, formatDuration(state.belowRecommendedMinMs)))
        }
        HintText(stringResource(R.string.ex_running_hint))
        BigActionButton(stringResource(R.string.ex_end), onEnd)
        TextButton(onClick = onDiscardClick, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ex_discard)) }
    }
}

@Composable
private fun RpeCard(state: ExerciseUiState, onSave: (Int) -> Unit, onSkip: () -> Unit) {
    var rpe by rememberSaveable(state.lastEnded?.id) { mutableIntStateOf(-1) }
    val last = state.lastEnded
    SectionCard(title = stringResource(R.string.ex_rpe_title)) {
        val typeName = last?.activityTypeId?.let { id -> state.choices.firstOrNull { it.type.activityTypeId == id }?.type?.nameZh }
        val dur = last?.endUtcMs?.let { it - last.startUtcMs }
        if (typeName != null && dur != null) Text("$typeName · ${formatDuration(dur)}", style = MaterialTheme.typography.bodyLarge)
        HintText(stringResource(R.string.ex_rpe_hint))
        ChoiceChips(
            options = RpeScale.RANGE.toList(),
            isSelected = { it == rpe },
            label = { "$it" },
            onClick = { rpe = it },
        )
        Text(
            if (rpe >= 0) RpeScale.anchorZh(rpe) else stringResource(R.string.ex_rpe_pick_one),
            style = MaterialTheme.typography.bodyMedium,
        )
        BigActionButton(stringResource(R.string.label_save), onClick = { onSave(rpe) }, enabled = rpe >= 0)
        TextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ex_rpe_skip)) }
    }
}

@Composable
private fun LastExerciseCard(state: ExerciseUiState, typeId: Int?, startUtcMs: Long, endUtcMs: Long?, rpe: Int?, zone: ZoneId) {
    val name = typeId?.let { id -> state.choices.firstOrNull { it.type.activityTypeId == id }?.type?.nameZh } ?: stringResource(R.string.ex_title)
    SectionCard(title = stringResource(R.string.ex_last_title)) {
        val day = formatDayLabel(startUtcMs, state.nowUtcMs, zone)
        val dur = endUtcMs?.let { formatDuration(it - startUtcMs) } ?: "—"
        Text("$day · $name · ${formatHm(startUtcMs, zone)} · $dur", style = MaterialTheme.typography.bodyLarge)
        if (rpe != null) HintText(stringResource(R.string.ex_last_rpe_fmt, rpe))
    }
}

@Composable
internal fun ExerciseBackfillDialog(
    choices: List<ActivityChoice>,
    nowUtcMs: Long,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onSave: (Int, Long, Long) -> Unit,
) {
    var typeId by rememberSaveable { mutableIntStateOf(choices.firstOrNull()?.type?.activityTypeId ?: -1) }
    var start by rememberSaveable { mutableStateOf("") }
    var end by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ex_backfill)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HintText(stringResource(R.string.ex_backfill_hint))
                Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                    choices.filter { it.type.isSelectable }.forEach { choice ->
                        TypeRow(choice.type, typeId == choice.type.activityTypeId, onSelect = { typeId = it })
                    }
                }
                TimeField(stringResource(R.string.ex_backfill_start), start, { start = it; error = false }, Modifier.fillMaxWidth(), isError = error)
                TimeField(stringResource(R.string.ex_backfill_end), end, { end = it; error = false }, Modifier.fillMaxWidth(), isError = error)
                if (error) Text(stringResource(R.string.time_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val r = BackfillTimes.range(start, end, nowUtcMs, zone)
                if (r == null || r.second <= r.first || typeId < 0) error = true else onSave(typeId, r.first, r.second)
            }) { Text(stringResource(R.string.label_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
