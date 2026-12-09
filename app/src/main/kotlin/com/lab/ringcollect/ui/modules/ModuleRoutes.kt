package com.lab.ringcollect.ui.modules

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.PackageManager
import androidx.hilt.navigation.compose.hiltViewModel
import com.lab.ringcollect.R
import com.lab.ringcollect.CameraCaptureFiles
import com.lab.ringcollect.feature.cycle.CycleEvent
import com.lab.ringcollect.feature.cycle.CycleViewModel
import com.lab.ringcollect.feature.exercise.ExerciseEvent
import com.lab.ringcollect.feature.exercise.ExercisePhase
import com.lab.ringcollect.feature.exercise.ExerciseViewModel
import com.lab.ringcollect.feature.sleep.SleepEvent
import com.lab.ringcollect.feature.sleep.SleepViewModel
import java.io.File
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 界面每 30 秒刷新一次"已睡 / 已运动多久"和"今天"。 */
private const val CLOCK_REFRESH_MS = 30_000L

@Composable
fun SleepRoute(
    snackbar: SnackbarHostState,
    modifier: Modifier = Modifier,
    batteryPct: Int? = null,
    collectionResult: CollectionResultActions? = null,
    viewModel: SleepViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        while (true) { viewModel.refreshClock(); delay(CLOCK_REFRESH_MS) }
    }
    LaunchedEffect(Unit) {
        viewModel.events.collect { snackbar.showSnackbar(ctx.getString(sleepEventText(it))) }
    }
    SleepScreen(
        state = state,
        zone = ZoneId.systemDefault(),
        onStart = { viewModel.startSleep() },
        onWake = viewModel::wake,
        onEndAt = viewModel::endAt,
        onEndUnknown = viewModel::endUnknown,
        onBackfill = viewModel::backfill,
        onSaveDiary = viewModel::saveDiary,
        modifier = modifier,
        collectionResult = collectionResult,
        batteryPct = batteryPct,
    )
}

@Composable
fun ExerciseRoute(
    snackbar: SnackbarHostState,
    modifier: Modifier = Modifier,
    viewModel: ExerciseViewModel = hiltViewModel(),
    collectionResult: CollectionResultActions? = null,
) {
    val state by viewModel.state.collectAsState()
    val ctx = LocalContext.current
    DisposableEffect(viewModel) {
        // The ViewModel survives navigation; pending start intent belongs to this page.
        onDispose { viewModel.cancelCountdown() }
    }
    LaunchedEffect(Unit) {
        while (true) { viewModel.refreshClock(); delay(CLOCK_REFRESH_MS) }
    }
    LaunchedEffect(Unit) {
        viewModel.events.collect { snackbar.showSnackbar(ctx.getString(exerciseEventText(it))) }
    }
    LaunchedEffect(state.phase, state.countdownSec) {
        if (state.phase != ExercisePhase.COUNTDOWN) return@LaunchedEffect
        delay(1_000)
        viewModel.tickCountdown()
    }
    ExerciseScreen(
        state = state,
        zone = ZoneId.systemDefault(),
        onSelect = viewModel::select,
        onStart = { viewModel.start() },
        onEnd = viewModel::end,
        onDiscard = viewModel::discard,
        onSaveRpe = viewModel::saveRpe,
        onSkipRpe = viewModel::skipRpe,
        onBackfill = viewModel::backfill,
        onAddCustom = viewModel::addCustom,
        onDeleteCustom = viewModel::deleteCustom,
        onCancelCountdown = viewModel::cancelCountdown,
        modifier = modifier,
        collectionResult = collectionResult,
    )
}

/**
 * 女性模块。试纸照片走系统相机（FileProvider 的临时文件），读完字节立刻删掉临时文件；
 * 照片本身由 [CycleViewModel] 净化（去 EXIF、压缩）后保存，之后不再给被试展示。
 */
@Composable
fun CycleRoute(
    snackbar: SnackbarHostState,
    modifier: Modifier = Modifier,
    viewModel: CycleViewModel = hiltViewModel(),
    collectionResult: CollectionResultActions? = null,
) {
    val state by viewModel.state.collectAsState()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val captureFiles = remember(ctx) { CameraCaptureFiles.forContext(ctx) }
    var capturePath by rememberSaveable { mutableStateOf<String?>(null) }
    var captureEnrollmentId by rememberSaveable { mutableStateOf<Long?>(null) }

    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val path = capturePath
        val enrollmentId = captureEnrollmentId
        capturePath = null
        captureEnrollmentId = null
        if (path != null) {
            captureFiles.receive(scope, path, ok && enrollmentId != null, { viewModel.onPhotoCaptured(it, enrollmentId!!) }, {
                scope.launch { snackbar.showSnackbar(ctx.getString(R.string.ev_photo_failed)) }
            })
        }
    }

    val launchPhoto: () -> Unit = {
        scope.launch {
            var file: File? = null
            try {
                val owner = viewModel.captureEnrollmentId()
                check(owner > 0)
                file = captureFiles.newCapture()
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
                capturePath = file.absolutePath
                captureEnrollmentId = owner
                camera.launch(uri)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                file?.let { captureFiles.discardAndAudit(it.absolutePath) }
                capturePath = null; captureEnrollmentId = null
                throw cancelled
            } catch (_: Exception) {
                file?.let { captureFiles.discardAndAudit(it.absolutePath) }
                capturePath = null; captureEnrollmentId = null
                snackbar.showSnackbar(ctx.getString(R.string.ev_photo_failed))
            }
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchPhoto() else scope.launch { snackbar.showSnackbar(ctx.getString(R.string.camera_permission_needed)) }
    }

    LaunchedEffect(Unit) {
        while (true) { viewModel.refreshClock(); delay(CLOCK_REFRESH_MS) }
    }
    LaunchedEffect(Unit) {
        viewModel.events.collect { snackbar.showSnackbar(ctx.getString(cycleEventText(it))) }
    }

    CycleScreen(
        state = state,
        onStartPeriod = viewModel::startPeriod,
        onEndPeriod = viewModel::endPeriod,
        onDailyFlow = { date, flow -> viewModel.setDailyFlow(date, true, flow) },
        onTakePhoto = {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) launchPhoto()
            else cameraPermission.launch(Manifest.permission.CAMERA)
        },
        onRetakePhoto = viewModel::retakePhoto,
        onCancelPhoto = viewModel::cancelPhoto,
        onSaveLh = { read, note -> viewModel.saveLh(read, note) },
        onSaveLhNoPhoto = { read, note -> viewModel.saveLhWithoutPhoto(read, note) },
        onNotTested = { viewModel.markNotTested() },
        modifier = modifier,
        collectionResult = collectionResult,
    )
}

private fun sleepEventText(e: SleepEvent): Int = when (e) {
    SleepEvent.STARTED -> R.string.ev_sleep_started
    SleepEvent.WOKE -> R.string.ev_sleep_woke
    SleepEvent.ENDED_ESTIMATED -> R.string.ev_ended_estimated
    SleepEvent.ENDED_UNKNOWN -> R.string.ev_ended_unknown
    SleepEvent.BACKFILL_SAVED -> R.string.ev_backfill_saved
    SleepEvent.DIARY_SAVED -> R.string.ev_diary_saved
    SleepEvent.ALREADY_ACTIVE -> R.string.ev_already_active
    SleepEvent.NOT_ACTIVE -> R.string.ev_not_active
    SleepEvent.INVALID_TIME -> R.string.time_invalid
    SleepEvent.OVERLAPS -> R.string.ev_overlaps
}

private fun exerciseEventText(e: ExerciseEvent): Int = when (e) {
    ExerciseEvent.STARTED -> R.string.ev_exercise_started
    ExerciseEvent.ENDED -> R.string.ev_exercise_ended
    ExerciseEvent.ENDED_ESTIMATED -> R.string.ev_ended_estimated
    ExerciseEvent.ENDED_UNKNOWN -> R.string.ev_ended_unknown
    ExerciseEvent.DISCARDED -> R.string.ev_discarded
    ExerciseEvent.BACKFILL_SAVED -> R.string.ev_backfill_saved
    ExerciseEvent.RPE_SAVED -> R.string.ev_rpe_saved
    ExerciseEvent.ALREADY_ACTIVE -> R.string.ev_already_active
    ExerciseEvent.NOT_ACTIVE -> R.string.ev_not_active
    ExerciseEvent.INVALID_TIME -> R.string.time_invalid
    ExerciseEvent.OVERLAPS -> R.string.ev_overlaps
    ExerciseEvent.ACTIVITY_NOT_AVAILABLE -> R.string.ev_activity_unavailable
}

private fun cycleEventText(e: CycleEvent): Int = when (e) {
    CycleEvent.PERIOD_STARTED -> R.string.ev_period_started
    CycleEvent.PERIOD_ENDED -> R.string.ev_period_ended
    CycleEvent.PERIOD_BACKFILLED -> R.string.ev_period_backfilled
    CycleEvent.PERIOD_OVERLAP -> R.string.ev_period_overlap
    CycleEvent.PERIOD_ALREADY_OPEN -> R.string.ev_period_already_open
    CycleEvent.DAILY_SAVED -> R.string.ev_daily_saved
    CycleEvent.LH_SAVED -> R.string.ev_lh_saved
    CycleEvent.LH_SAVED_NO_PHOTO -> R.string.ev_lh_saved_no_photo
    CycleEvent.LH_DELETED -> R.string.ev_lh_deleted
    CycleEvent.PHOTO_FAILED -> R.string.ev_photo_failed
    CycleEvent.RETAKE_LIMIT -> R.string.ev_retake_limit
    CycleEvent.NO_PHOTO_TO_SAVE -> R.string.ev_no_photo
    CycleEvent.NOT_TESTED_SAVED -> R.string.ev_not_tested_saved
    CycleEvent.NOT_WORN_SAVED -> R.string.ev_not_worn_saved
    CycleEvent.INVALID_TIME -> R.string.time_invalid
}
