package com.lab.ringcollect.reminder

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Same unique name stays RUNNING while ensure must retain the next reminder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ReminderRunningChainTest {
    private val zone = TimeZone.getTimeZone("America/Los_Angeles")
    private val original = TimeZone.getDefault()
    private var context: Context? = null
    private var workers: ExecutorService? = null
    private var tasks: ExecutorService? = null

    @After fun restore() {
        TimeZone.setDefault(original)
        RunningChainHoldWorker.release.countDown()
        val cancel = cancelWork()
        val closeStart = System.nanoTime()
        WorkManagerTestInitHelper.closeWorkDatabase()
        val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart)
        val workersStopped = stopAfterClose(workers)
        val tasksStopped = stopAfterClose(tasks)
        val evidence = "cleanup cancel=$cancel closeMs=$closeMs workersStopped=$workersStopped tasksStopped=$tasksStopped"
        println(evidence)
        assertTrue(evidence, cancel == "completed" && closeMs < CLEANUP_BUDGET_MS && workersStopped && tasksStopped)
    }

    @Test fun runningSameNameKeepsNextBedReminder() {
        TimeZone.setDefault(zone)
        RunningChainHoldWorker.started = CountDownLatch(1)
        RunningChainHoldWorker.release = CountDownLatch(1)
        val context = ApplicationProvider.getApplicationContext<Context>()
        this.context = context
        val workers = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "reminder-hold").apply { isDaemon = true }
        }
        val tasks = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "reminder-task").apply { isDaemon = true }
        }
        this.workers = workers
        this.tasks = tasks
        try {
            WorkManagerTestInitHelper.initializeTestWorkManager(
                context,
                Configuration.Builder().setExecutor(workers).setTaskExecutor(tasks).build(),
            )
            val local = ZoneId.of(zone.id)
            val at = CollectionReminderScheduler.next(ZonedDateTime.now(local), 21, 30)
            val name = "collection-reminder-bed-${at.toLocalDate()}"
            WorkManager.getInstance(context).enqueueUniqueWork(
                name,
                androidx.work.ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<RunningChainHoldWorker>().build(),
            ).result.get(10, TimeUnit.SECONDS)
            assertTrue(RunningChainHoldWorker.started.await(10, TimeUnit.SECONDS))
            val running = WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get()
                .filter { it.state == WorkInfo.State.RUNNING }
            assertEquals(1, running.size)

            CollectionReminderScheduler.ensure(context, CollectionReminderScheduler.KIND_BED, at.toLocalDate().toString())

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var retained = emptyList<WorkInfo>()
            while (System.nanoTime() < deadline) {
                retained = WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get()
                    .filter { it.id != running.single().id && it.state != WorkInfo.State.CANCELLED }
                if (retained.isNotEmpty()) break
                Thread.sleep(50)
            }
            assertTrue("next reminder must stay on the running chain", retained.isNotEmpty())
            assertTrue(retained.all { it.state == WorkInfo.State.BLOCKED || it.state == WorkInfo.State.ENQUEUED })
        } finally {
            RunningChainHoldWorker.release.countDown()
        }
    }

    private fun cancelWork(): String {
        val ctx = context ?: return "skipped"
        return try {
            WorkManager.getInstance(ctx).cancelAllWork().result.get(CLEANUP_BUDGET_MS, TimeUnit.MILLISECONDS)
            "completed"
        } catch (error: Exception) {
            error.javaClass.simpleName
        }
    }

    private fun stopAfterClose(executor: ExecutorService?): Boolean {
        executor ?: return true
        executor.shutdown()
        val stopped = executor.awaitTermination(CLEANUP_BUDGET_MS, TimeUnit.MILLISECONDS)
        if (!stopped) executor.shutdownNow()
        return stopped
    }

    private companion object {
        const val CLEANUP_BUDGET_MS = 5_000L
    }
}

class RunningChainHoldWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        started.countDown()
        release.await(20, TimeUnit.SECONDS)
        return Result.success()
    }

    companion object {
        @JvmField var started = CountDownLatch(1)
        @JvmField var release = CountDownLatch(1)
    }
}
