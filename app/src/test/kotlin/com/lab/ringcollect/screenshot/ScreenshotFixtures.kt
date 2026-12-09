package com.lab.ringcollect.screenshot

import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.repo.SyncTrigger
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.DeviceConnection
import com.lab.ringcollect.core.model.repo.DeviceStatus
import com.lab.ringcollect.core.model.repo.EnrollmentSummary
import com.lab.ringcollect.core.model.repo.ExportRow
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.repo.SyncSessionRow
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityTier
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingProfile
import com.lab.ringcollect.core.model.session.SessionEndReason
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.core.session.SessionPolicy
import com.lab.ringcollect.feature.cycle.LhPrompt
import com.lab.ringcollect.feature.cycle.CycleSnapshot
import com.lab.ringcollect.feature.cycle.CycleUiState
import com.lab.ringcollect.feature.cycle.LhRead
import com.lab.ringcollect.feature.cycle.LhTestRecord
import com.lab.ringcollect.feature.cycle.LhWindow
import com.lab.ringcollect.feature.cycle.PeriodFlow
import com.lab.ringcollect.feature.cycle.PeriodRecord
import com.lab.ringcollect.feature.cycle.SanitizedPhoto
import com.lab.ringcollect.feature.exercise.ActivityChoice
import com.lab.ringcollect.feature.exercise.ExercisePhase
import com.lab.ringcollect.feature.exercise.ExerciseUiState
import com.lab.ringcollect.feature.sleep.SleepPhase
import com.lab.ringcollect.feature.sleep.SleepRingMarkLine
import com.lab.ringcollect.feature.sleep.SleepSnapshot
import com.lab.ringcollect.feature.sleep.SleepUiState
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.viewmodel.MainUiState
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** 四个模块截图用的固定状态（时间固定在 2026-11 的某天，截图可复现）。 */
object ScreenshotFixtures {
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN
    private val tzMin = 480

    fun at(day: Int, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(2026, 11, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private val data = FakeData(nowUtcMs = at(11, 10))

    // ───────── 睡眠 ─────────
    private fun sleepSession(bed: Long, wake: Long?, status: SessionStatus = SessionStatus.ENDED) = CollectionSession(
        id = 1,
        sessionUuid = "fixture-sleep-$bed",
        ringSessionId = 1,
        kind = SessionKind.SLEEP,
        startUtcMs = bed,
        endUtcMs = wake,
        startTzOffsetMin = tzMin,
        endTzOffsetMin = wake?.let { tzMin },
        nightLocalDate = wake?.let { SessionPolicy.nightLocalDate(it, tzMin) },
        sourceStart = SessionSource.USER,
        sourceEnd = wake?.let { SessionSource.USER },
        status = status,
        endReason = wake?.let { SessionEndReason.USER },
        ringProfile = RingProfile.NIGHT_V1,
        ringMarkStartState = RingMarkState.CONFIRMED,
        maxDurationMin = SessionPolicy.SLEEP_MAX_MIN,
        createdUtcMs = bed,
        updatedUtcMs = wake ?: bed,
    )

    val sleepIdle: SleepUiState = run {
        val last = sleepSession(at(10, 23, 20), at(11, 7, 5))
        val now = at(11, 21, 30)
        SleepUiState(
            snapshot = SleepSnapshot(lastEnded = last, lastDiary = com.lab.ringcollect.feature.sleep.SleepDiary(quality = 4), recent = listOf(last)),
            nowUtcMs = now,
            phase = SleepPhase.IDLE,
        )
    }

    val sleepSleeping: SleepUiState = run {
        val active = sleepSession(at(11, 23, 20), null, SessionStatus.ACTIVE)
        val now = at(12, 3, 45)
        SleepUiState(
            snapshot = SleepSnapshot(active = active),
            nowUtcMs = now,
            phase = SleepPhase.SLEEPING,
            elapsedMs = now - active.startUtcMs,
            ringMarkLine = SleepRingMarkLine.RECORDED,
        )
    }

    val sleepForgot: SleepUiState = run {
        val active = sleepSession(at(11, 23, 20), null, SessionStatus.ACTIVE)
        val now = at(12, 12, 40)
        SleepUiState(
            snapshot = SleepSnapshot(active = active),
            nowUtcMs = now,
            phase = SleepPhase.FORGOT_PROMPT,
            elapsedMs = now - active.startUtcMs,
        )
    }

    val sleepDiary: SleepUiState = run {
        val last = sleepSession(at(11, 23, 20), at(12, 7, 10))
        SleepUiState(
            snapshot = SleepSnapshot(lastEnded = last, lastDiary = null, recent = listOf(last)),
            nowUtcMs = at(12, 7, 12),
            phase = SleepPhase.IDLE,
            needsDiary = true,
        )
    }

    // ───────── 运动 ─────────
    private val choices = (
        ActivityCatalogV2.pickerBuiltIns() + ActivityCatalogV2.custom(35, "夜跑")
        ).map { ActivityChoice(it, recommended = it.tier == ActivityTier.CORE) }
    private val walkTypeId = choices.first().type.activityTypeId

    private fun exerciseSession(typeId: Int, start: Long, end: Long?, rpe: Int? = null) = CollectionSession(
        id = 2,
        sessionUuid = "fixture-ex-$start",
        ringSessionId = 2,
        kind = SessionKind.EXERCISE,
        activityTypeId = typeId,
        catalogVersion = ActivityCatalogV1.VERSION,
        startUtcMs = start,
        endUtcMs = end,
        startTzOffsetMin = tzMin,
        endTzOffsetMin = end?.let { tzMin },
        sourceStart = SessionSource.USER,
        sourceEnd = end?.let { SessionSource.USER },
        status = if (end == null) SessionStatus.ACTIVE else SessionStatus.ENDED,
        endReason = end?.let { SessionEndReason.USER },
        ringProfile = RingProfile.EXERCISE_V1,
        ringMarkStartState = RingMarkState.CONFIRMED,
        maxDurationMin = 180,
        rpeScale = rpe?.let { "CR10" },
        rpe = rpe,
        createdUtcMs = start,
        updatedUtcMs = end ?: start,
    )

    val exerciseNeedType: ExerciseUiState = ExerciseUiState(
        choices = choices,
        selectedTypeId = null,
        phase = ExercisePhase.PICK,
        nowUtcMs = at(11, 17, 50),
    )

    val exercisePick: ExerciseUiState = ExerciseUiState(
        choices = choices,
        selectedTypeId = walkTypeId,
        phase = ExercisePhase.PICK,
        nowUtcMs = at(11, 17, 50),
        recentTypeIds = listOf(1, 3, 8),
    )

    val exerciseCountdown: ExerciseUiState = exercisePick.copy(
        phase = ExercisePhase.COUNTDOWN,
        countdownSec = 3,
    )

    val exerciseRunning: ExerciseUiState = run {
        val active = exerciseSession(walkTypeId, at(11, 18, 0), null)
        val now = at(11, 18, 12)
        ExerciseUiState(
            choices = choices,
            selectedTypeId = walkTypeId,
            phase = ExercisePhase.RUNNING,
            active = active,
            activeType = ActivityCatalogV1.find(walkTypeId),
            elapsedMs = now - active.startUtcMs,
            nowUtcMs = now,
            belowRecommendedMinMs = (ActivityCatalogV1.find(walkTypeId)!!.minDurationSRecommended * 1000L - (now - active.startUtcMs)).coerceAtLeast(0),
        )
    }

    val exerciseRpe: ExerciseUiState = run {
        val last = exerciseSession(walkTypeId, at(11, 18, 0), at(11, 18, 42))
        ExerciseUiState(
            choices = choices,
            phase = ExercisePhase.NEEDS_RPE,
            lastEnded = last,
            nowUtcMs = at(11, 18, 43),
        )
    }

    // ───────── 女性 ─────────
    private const val TODAY = "2026-11-11"

    val cycleSuggest: CycleUiState = CycleUiState(
        snapshot = CycleSnapshot(periods = listOf(PeriodRecord(1, "2026-10-14", "2026-10-19", PeriodFlow.MEDIUM))),
        todayLocalDate = TODAY,
        lhPrompt = LhPrompt.SUGGEST,
    )

    val cycleRecorded: CycleUiState = run {
        val snapshot = cycleSuggest.snapshot.copy(
            lhTests = listOf(
                LhTestRecord(
                    6, at(11, 10), TODAY, LhRead.NEG,
                    attachmentId = null, noPhoto = true, qualityFlag = null, note = "synthetic fixture",
                ),
            ),
        )
        cycleSuggest.copy(snapshot = snapshot, lhPrompt = LhWindow.prompt(snapshot, TODAY))
    }

    val cycleIdle: CycleUiState = CycleUiState(
        snapshot = CycleSnapshot(
            periods = listOf(PeriodRecord(1, "2026-10-14", "2026-10-19", PeriodFlow.MEDIUM)),
        ),
        todayLocalDate = TODAY,
    )

    val cyclePeriodOpen: CycleUiState = CycleUiState(
        snapshot = CycleSnapshot(
            periods = listOf(
                PeriodRecord(2, "2026-11-09", null, PeriodFlow.MEDIUM),
                PeriodRecord(1, "2026-10-14", "2026-10-19", PeriodFlow.MEDIUM),
            ),
            lhTests = listOf(
                LhTestRecord(5, at(8, 20), "2026-11-08", LhRead.NEG, attachmentId = 3, noPhoto = false, qualityFlag = null, note = null),
            ),
        ),
        todayLocalDate = TODAY,
    )

    val cycleLhPhoto: CycleUiState = cyclePeriodOpen.copy(
        pendingPhoto = SanitizedPhoto(jpeg = ByteArray(0), width = 1200, height = 1600),
        retakesUsed = 1,
    )

    // ───────── 我的 ─────────
    val mine: MainUiState by lazy {
        val companion = DeviceStatus(
            device = data.oura, deviceCode = "01", connection = DeviceConnection.DISCONNECTED,
            batteryPct = null, charging = false,
            lastSyncUtcMs = data.nowUtcMs - 6 * HOUR, latestDataUtcMs = data.ouraLatestUtcMs, lastError = null,
        )
        val selfRing = DeviceStatus(
            device = data.xalgo, deviceCode = "02", connection = DeviceConnection.CONNECTED,
            batteryPct = 78, charging = false,
            lastSyncUtcMs = data.xalgoLatestUtcMs, latestDataUtcMs = data.xalgoLatestUtcMs, lastError = null,
        )
        MainUiState(
            participant = Participant(
                code = "P023", consentAtUtcMs = data.nowUtcMs, serverUrl = "https://ring.lab.internal",
                enrolledAtUtcMs = data.nowUtcMs, showCyclePrediction = false,
            ),
            devices = listOf(companion, selfRing),
            capture = CaptureStatus(
                installed = true, versionName = "1.0.0", signatureMatches = true, providerReady = true,
                rawStatus = mapOf("ready" to "1"), latestBleEventUtcMs = data.ouraLatestUtcMs,
            ),
            exportHistory = listOf(exportRow(2, 24_000_000), exportRow(1, 18_500_000)),
            enrollments = listOf(
                EnrollmentSummary(2, "P023", data.nowUtcMs - 8 * 24 * HOUR, null, 2),
                EnrollmentSummary(1, "P011", data.nowUtcMs - 40 * 24 * HOUR, data.nowUtcMs - 9 * 24 * HOUR, 1),
            ),
            syncSessions = listOf(
                syncRow(3, RingType.XALGO, data.nowUtcMs - HOUR, ok = true),
                syncRow(2, RingType.OURA, data.nowUtcMs - 6 * HOUR, ok = true),
                syncRow(1, RingType.XALGO, data.nowUtcMs - 9 * HOUR, ok = false),
            ),
        )
    }

    fun exportRow(id: Long, bytes: Long) = ExportRow(
        id = id, createdUtcMs = data.nowUtcMs - id * HOUR, rangeStartUtcMs = 0, rangeEndUtcMs = data.nowUtcMs,
        fileName = "P023_20261101-20261111.rce", bytes = bytes, sha256 = "a".repeat(64),
        savedPath = "content://downloads/ringcollect/$id", uploadId = null, uploadedUtcMs = null,
        uploadStatus = UploadStatus.NONE,
    )

    private fun syncRow(id: Long, type: RingType, started: Long, ok: Boolean) = SyncSessionRow(
        id = id, deviceId = 1, ringType = type, trigger = SyncTrigger.MANUAL, startedUtcMs = started,
        endedUtcMs = started + MIN, stageReached = SyncStage.entries.last(),
        error = if (ok) null else com.lab.ringcollect.core.model.SyncError.entries.first(),
        complete = ok, rawCount = 10, sampleCount = 10, batteryPct = 80, firmware = null,
    )

    val nowUtcMs: Long get() = data.nowUtcMs
    val localToday: LocalDate = LocalDate.of(2026, 11, 11)
}
