package com.lab.ringcollect.ui001

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.lab.ringcollect.feature.cycle.CycleRepository
import com.lab.ringcollect.feature.cycle.CycleSnapshot
import com.lab.ringcollect.feature.cycle.PeriodFlow
import com.lab.ringcollect.feature.cycle.PeriodRecord
import com.lab.ringcollect.reminder.CollectionReminderPreferences
import com.lab.ringcollect.reminder.CollectionReminderScheduler
import com.lab.ringcollect.reminder.CollectionReminderWorker
import com.lab.ringcollect.reminder.ReminderWork
import com.lab.ringcollect.testing.replay.InMemorySessionRepository
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Actual doWork path, with a same-zone positive control to exclude disabled-notification false passes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class UI001CustomReminderTimezoneTest {
    @Test fun customBedReminderTimeSurvivesReplanningAndRejectsStaleWork() =
        checkWorker(CollectionReminderScheduler.KIND_BED, 22, 15, 6, 25, custom = true)

    private fun checkWorker(kind: String, hour: Int, minute: Int, laHour: Int, laMinute: Int, custom: Boolean = false) {
        val originalZone = TimeZone.getDefault()
        val contextForPrefs = ApplicationProvider.getApplicationContext<Context>()
        val originalBed = CollectionReminderPreferences(contextForPrefs).bedTime
        var initialized = false
        try {
            val planned = ZonedDateTime.of(2026, 11, 12, hour, minute, 0, 0, ZoneId.of("Asia/Shanghai"))
            val now = planned.plusMinutes(10).toInstant().toEpochMilli()
            val context = ApplicationProvider.getApplicationContext<Context>()
            if (custom) CollectionReminderPreferences(context).bedTime = LocalTime.of(hour, minute)
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancelAll()
            val notifications = shadowOf(manager)
            WorkManagerTestInitHelper.initializeTestWorkManager(
                context, Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
            )
            initialized = true
            val workManager = WorkManager.getInstance(context)
            val plan = ReminderWork.of(kind, planned)
            val cycle = Proxy.newProxyInstance(
                CycleRepository::class.java.classLoader, arrayOf(CycleRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "observe" -> flowOf(CycleSnapshot(periods = listOf(
                        PeriodRecord(1, "2026-10-14", "2026-10-19", PeriodFlow.MEDIUM),
                    )))
                    else -> error("Unexpected CycleRepository call: ${method.name}")
                }
            } as CycleRepository

            fun runWorker() {
                val executionZone = ZoneId.systemDefault()
                val factory = object : WorkerFactory() {
                    override fun createWorker(context: Context, workerClassName: String, params: WorkerParameters): ListenableWorker {
                        require(workerClassName == CollectionReminderWorker::class.java.name)
                        return CollectionReminderWorker(context, params, InMemorySessionRepository(), cycle,
                            CollectionReminderPreferences(context), fixedTime(now, executionZone))
                    }
                }
                val worker = TestListenableWorkerBuilder<CollectionReminderWorker>(context)
                    .setWorkerFactory(factory)
                    .setInputData(workDataOf(
                        CollectionReminderWorker.KEY_KIND to kind,
                        CollectionReminderWorker.KEY_PLANNED_UTC_MS to plan.plannedUtcMs,
                        CollectionReminderWorker.KEY_VALID_UNTIL_UTC_MS to plan.validUntilUtcMs,
                        CollectionReminderWorker.KEY_ZONE to plan.zoneId,
                        CollectionReminderWorker.KEY_PLANNED_LOCAL_DATE to plan.plannedLocalDate,
                    )).build()
                runBlocking { assertEquals(ListenableWorker.Result.success(), worker.doWork()) }
            }

            // Same timestamp and input must actually notify when the execution zone is Shanghai.
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            runWorker()
            assertEquals("Positive control must reach the notification path", 1, notifications.size())
            manager.cancelAll()
            workManager.cancelAllWork().result.get()

            if (custom) {
                val prefs = CollectionReminderPreferences(context)
                prefs.bedTime = LocalTime.of(hour, minute).plusMinutes(20)
                runWorker()
                assertEquals("Superseded reminder must not notify", 0, notifications.size())
                prefs.bedTime = LocalTime.of(hour, minute)
                workManager.cancelAllWork().result.get()
            }

            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val localZone = ZoneId.systemDefault()
            val localNow = Instant.ofEpochMilli(now).atZone(localZone)
            assertEquals(laHour, localNow.hour)
            assertEquals(laMinute, localNow.minute)
            val expectedDate = CollectionReminderScheduler.next(ZonedDateTime.now(localZone), hour, minute).toLocalDate()
            runWorker()
            assertEquals("Old-zone task must not notify at execution-local dawn", 0, notifications.size())
            val next = workManager.getWorkInfosForUniqueWork("collection-reminder-$kind-$expectedDate").get()
                .filter { it.state == WorkInfo.State.ENQUEUED }
            assertTrue("Worker must enqueue the current-zone reminder", next.isNotEmpty())
            val nextLocal = Instant.ofEpochMilli(next.single().nextScheduleTimeMillis).atZone(localZone)
            assertEquals(expectedDate, nextLocal.toLocalDate())
            assertEquals("Next reminder must use execution-local hour", hour, nextLocal.hour)
            assertEquals(minute, nextLocal.minute)
        } finally {
            try {
                if (initialized) {
                    val context = ApplicationProvider.getApplicationContext<Context>()
                    WorkManager.getInstance(context).cancelAllWork().result.get()
                    WorkManagerTestInitHelper.closeWorkDatabase()
                }
            } finally {
                CollectionReminderPreferences(contextForPrefs).bedTime = originalBed
                TimeZone.setDefault(originalZone)
            }
        }
    }
}
