package com.lab.ringcollect.reminder

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lab.ringcollect.R
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.session.TimeSource
import com.lab.ringcollect.feature.cycle.CycleRepository
import com.lab.ringcollect.feature.cycle.LhPrompt
import com.lab.ringcollect.feature.cycle.LhWindow
import com.lab.ringcollect.feature.sleep.ReminderGate
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

internal val DefaultBedReminderTime: LocalTime = LocalTime.of(21, 30)
internal val DefaultStripReminderTime: LocalTime = LocalTime.of(20, 0)

@Singleton
class CollectionReminderPreferences @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("ringcollect_collection_reminders", Context.MODE_PRIVATE)

    var bedEnabled: Boolean
        get() = prefs.getBoolean(KEY_BED, true)
        set(value) = prefs.edit().putBoolean(KEY_BED, value).apply()

    var stripEnabled: Boolean
        get() = prefs.getBoolean(KEY_STRIP, true)
        set(value) = prefs.edit().putBoolean(KEY_STRIP, value).apply()

    var bedTime: LocalTime
        get() = readTime(KEY_BED_TIME, DefaultBedReminderTime)
        set(value) = writeTime(KEY_BED_TIME, value)

    var stripTime: LocalTime
        get() = readTime(KEY_STRIP_TIME, DefaultStripReminderTime)
        set(value) = writeTime(KEY_STRIP_TIME, value)

    private fun readTime(key: String, default: LocalTime): LocalTime =
        prefs.getInt(key, default.hour * 60 + default.minute)
            .takeIf { it in 0 until 1440 }
            ?.let { LocalTime.of(it / 60, it % 60) } ?: default

    private fun writeTime(key: String, value: LocalTime) {
        prefs.edit().putInt(key, value.hour * 60 + value.minute).apply()
    }

    private companion object {
        const val KEY_BED_TIME = "bed_time_minutes"
        const val KEY_STRIP_TIME = "strip_time_minutes"
        const val KEY_BED = "bed_enabled"
        const val KEY_STRIP = "strip_enabled"
    }
}

@HiltViewModel
class CollectionReminderViewModel @Inject constructor(
    private val prefs: CollectionReminderPreferences,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    var bedEnabled by mutableStateOf(prefs.bedEnabled)
        private set
    var stripEnabled by mutableStateOf(prefs.stripEnabled)
        private set

    var bedTime by mutableStateOf(prefs.bedTime)
        private set
    var stripTime by mutableStateOf(prefs.stripTime)
        private set

    fun updateBedTime(value: LocalTime) {
        if (value == bedTime) return
        prefs.bedTime = value
        bedTime = value
        CollectionReminderScheduler.updateTime(context, CollectionReminderScheduler.KIND_BED, value)
    }

    fun updateStripTime(value: LocalTime) {
        if (value == stripTime) return
        prefs.stripTime = value
        stripTime = value
        CollectionReminderScheduler.updateTime(context, CollectionReminderScheduler.KIND_STRIP, value)
    }

    fun setBed(enabled: Boolean) {
        prefs.bedEnabled = enabled
        bedEnabled = enabled
    }

    fun setStrip(enabled: Boolean) {
        prefs.stripEnabled = enabled
        stripEnabled = enabled
    }
}

/** 一次提醒任务要带上的计划日期和有效时段。Worker 只认这些字段，不拿执行时的“今天”重算。 */
data class ReminderWork(
    val kind: String,
    val plannedUtcMs: Long,
    val validUntilUtcMs: Long,
    val zoneId: String,
    val plannedLocalDate: String,
) {
    companion object {
        fun of(kind: String, at: ZonedDateTime): ReminderWork {
            val until = at.plusMinutes(ReminderGate.GRACE_MINUTES)
            return ReminderWork(
                kind = kind,
                plannedUtcMs = at.toInstant().toEpochMilli(),
                validUntilUtcMs = until.toInstant().toEpochMilli(),
                zoneId = at.zone.id,
                plannedLocalDate = at.toLocalDate().toString(),
            )
        }
    }
}

object CollectionReminderScheduler {
    const val KIND_BED = "bed"
    const val KIND_STRIP = "strip"

    fun ensure(context: Context, runningKind: String? = null, runningPlannedDate: String? = null) {
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val prefs = CollectionReminderPreferences(context)
        val bed = prefs.bedTime
        val strip = prefs.stripTime
        enqueue(context, KIND_BED, next(now, bed.hour, bed.minute), runningKind, runningPlannedDate)
        enqueue(context, KIND_STRIP, next(now, strip.hour, strip.minute), runningKind, runningPlannedDate)
    }

    fun updateTime(context: Context, kind: String, time: LocalTime) {
        val now = ZonedDateTime.now(ZoneId.systemDefault())
        enqueue(context, kind, next(now, time.hour, time.minute), null, null, replace = true)
    }

    fun next(now: ZonedDateTime, hour: Int, minute: Int): ZonedDateTime {
        val time = LocalTime.of(hour, minute)
        val day = now.toLocalDate()
        val today = day.atTime(time).atZone(now.zone)
        return if (today.isAfter(now)) today else day.plusDays(1).atTime(time).atZone(now.zone)
    }

    private fun enqueue(
        context: Context,
        kind: String,
        at: ZonedDateTime,
        runningKind: String?,
        runningPlannedDate: String?,
        replace: Boolean = false,
    ) {
        val plan = ReminderWork.of(kind, at)
        val name = "collection-reminder-$kind-${at.toLocalDate()}"
        val continuesRunningChain = runningKind == kind && runningPlannedDate == at.toLocalDate().toString()
        val delayMs = (at.toInstant().toEpochMilli() - Instant.now().toEpochMilli()).coerceAtLeast(15_000L)
        val request = OneTimeWorkRequestBuilder<CollectionReminderWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(
                workDataOf(
                    CollectionReminderWorker.KEY_KIND to plan.kind,
                    CollectionReminderWorker.KEY_PLANNED_UTC_MS to plan.plannedUtcMs,
                    CollectionReminderWorker.KEY_VALID_UNTIL_UTC_MS to plan.validUntilUtcMs,
                    CollectionReminderWorker.KEY_ZONE to plan.zoneId,
                    CollectionReminderWorker.KEY_PLANNED_LOCAL_DATE to plan.plannedLocalDate,
                ),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            name,
            when {
                replace -> ExistingWorkPolicy.REPLACE
                continuesRunningChain -> ExistingWorkPolicy.APPEND_OR_REPLACE
                else -> ExistingWorkPolicy.KEEP
            },
            request,
        )
    }
}

@HiltWorker
class CollectionReminderWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val sessions: SessionRepository,
    private val cycle: CycleRepository,
    private val prefs: CollectionReminderPreferences,
    private val time: TimeSource,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val kind = inputData.getString(KEY_KIND)
        val plannedDateRaw = inputData.getString(KEY_PLANNED_LOCAL_DATE)
        val zoneRaw = inputData.getString(KEY_ZONE)
        val plannedMs = inputData.getLong(KEY_PLANNED_UTC_MS, -1L)
        val untilMs = inputData.getLong(KEY_VALID_UNTIL_UTC_MS, -1L)
        val plannedDate = plannedDateRaw?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val zone = zoneRaw?.let { runCatching { ZoneId.of(it) }.getOrNull() }
        val executionZone = ZoneId.systemDefault()
        val sameZone = zone != null && zone.id == executionZone.id
        val configuredTime = when (kind) {
            CollectionReminderScheduler.KIND_BED -> prefs.bedTime
            CollectionReminderScheduler.KIND_STRIP -> prefs.stripTime
            else -> null
        }
        val timeStillMatches = zone != null && plannedDate != null && configuredTime != null &&
            plannedDate.atTime(configuredTime).atZone(zone).toInstant().toEpochMilli() == plannedMs
        if (sameZone && timeStillMatches && kind != null && plannedDate != null && zone != null && plannedMs >= 0L && untilMs >= 0L &&
            ReminderGate.stillDue(plannedMs, untilMs, plannedDate, time.nowUtcMs(), executionZone)
        ) {
            when (kind) {
                CollectionReminderScheduler.KIND_BED -> {
                    val started = sessions.observeRecent(60).first().any {
                        ReminderGate.startedThisNight(it.kind, it.status, it.startUtcMs, zone, plannedDate)
                    }
                    if (ReminderGate.sendBed(prefs.bedEnabled, started)) {
                        show(BED_ID, R.string.notify_bed_title, R.string.notify_bed_text)
                    }
                }
                CollectionReminderScheduler.KIND_STRIP -> {
                    val prompt = LhWindow.prompt(cycle.observe(180).first(), plannedDate.toString())
                    val inWindow = prompt == LhPrompt.SUGGEST || prompt == LhPrompt.RECORDED
                    if (ReminderGate.sendStrip(prefs.stripEnabled, inWindow, prompt == LhPrompt.RECORDED)) {
                        show(STRIP_ID, R.string.notify_strip_title, R.string.notify_strip_text)
                    }
                }
            }
        }
        CollectionReminderScheduler.ensure(applicationContext, kind, plannedDate?.toString())
        return Result.success()
    }

    private fun show(id: Int, title: Int, text: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(applicationContext, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (!NotificationManagerCompat.from(applicationContext).areNotificationsEnabled()) return
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "记录提醒", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val launch = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP) }
        val pending = launch?.let {
            PendingIntent.getActivity(applicationContext, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(applicationContext.getString(title))
            .setContentText(applicationContext.getString(text))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        manager.notify(id, notification)
    }

    companion object {
        const val KEY_KIND = "kind"
        const val KEY_PLANNED_UTC_MS = "planned_utc_ms"
        const val KEY_VALID_UNTIL_UTC_MS = "valid_until_utc_ms"
        const val KEY_ZONE = "zone"
        const val KEY_PLANNED_LOCAL_DATE = "planned_local_date"
        private const val CHANNEL = "ringcollect_collection_reminder"
        private const val BED_ID = 4104
        private const val STRIP_ID = 4105
    }
}
