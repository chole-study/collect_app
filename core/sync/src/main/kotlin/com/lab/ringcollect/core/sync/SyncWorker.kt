package com.lab.ringcollect.core.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.SyncTrigger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 周期（2 小时）/一次性同步任务：所有已绑定设备同步一次，然后检查"数据太久没更新"的提醒。
 * 依赖通过 [SyncEntryPoint] 获取（WorkManager 的默认工厂可直接构造本类，不依赖 HiltWorkerFactory 的生成代码）。
 * 同步失败不让任务重试（失败原因已进 `sync_session`），下个周期自然再来。
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val deps = applicationContext.syncEntryPoint()
        val trigger = inputData.getString(KEY_TRIGGER)
            ?.let { name -> runCatching { SyncTrigger.valueOf(name) }.getOrNull() }
            ?: SyncTrigger.SCHEDULED
        try {
            deps.orchestrator().syncAll(trigger)
            checkReminders(deps)
            deps.scheduler().refreshService()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            deps.researcherLog().warn("worker", "periodic sync crashed", mapOf("cause" to e.javaClass.simpleName))
        }
        return Result.success()
    }

    private suspend fun checkReminders(deps: SyncEntryPoint) {
        val db = deps.database()
        val now = deps.clock().millis()
        val zone = deps.zone()
        val prefs = deps.prefs()
        val bound = db.deviceDao().getBound()

        val oura = bound.firstOrNull { it.ringType == RingType.OURA }
        val ouraLatest = oura?.let { prefs.latestDataUtcMs(it.id) ?: db.syncSessionDao().lastComplete(it.id)?.endedUtcMs }
        val xalgo = bound.firstOrNull { it.ringType == RingType.XALGO && deps.credentials().has(it.mac) }
        val xalgoLast = xalgo?.let { db.syncSessionDao().lastComplete(it.id)?.endedUtcMs }

        val reminders = listOfNotNull(
            StaleDataPolicy.ouraReminder(now, ouraLatest, oura != null)?.let { it to SyncNotifications.NOTIFICATION_REMINDER_OURA },
            StaleDataPolicy.xalgoReminder(now, xalgoLast, xalgo != null)?.let { it to SyncNotifications.NOTIFICATION_REMINDER_XALGO },
        )
        for ((reminder, id) in reminders) {
            if (!StaleDataPolicy.mayNotifyNow(now, zone, prefs.lastReminderUtcMs(reminder.key))) continue
            if (deps.notifications().showReminder(id, reminder.title, reminder.text)) {
                prefs.setLastReminderUtcMs(reminder.key, now)
            }
        }
    }

    companion object {
        const val KEY_TRIGGER = "trigger"
    }
}

/** 开机/升级后：重新排周期任务、按需拉起前台服务（夜间流）。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        val deps = context.syncEntryPoint()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                deps.notifications().ensureChannels()
                deps.scheduler().ensurePeriodicWork()
                deps.scheduler().refreshService()
            } catch (e: Throwable) {
                Timber.w("boot receiver failed: %s", e.javaClass.simpleName)
            } finally {
                pending.finish()
            }
        }
    }
}
