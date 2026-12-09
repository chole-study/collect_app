package com.lab.ringcollect.core.sync

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.lab.ringcollect.core.ble.PermissionChecker
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.SyncTrigger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Clock
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 后台调度入口：
 * - WorkManager 周期任务（2 小时一次，系统可推迟）→ [SyncWorker]；
 * - 前台服务 [SyncService]（`connectedDevice`）：夜间实时流 + 解锁触发同步，只在已绑定自研戒指且蓝牙权限齐全时运行；
 * 启动前台服务可能被系统拒绝（后台启动限制），失败只记日志，周期任务照常工作。
 */
@Singleton
class SyncScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: RingCollectDatabase,
    private val credentials: XalgoCredentialStore,
    private val prefs: SyncPreferences,
    private val zone: ZoneId,
    private val clock: Clock,
    private val orchestratorProvider: javax.inject.Provider<SyncOrchestrator>,
) {

    fun ensurePeriodicWork() {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(PERIOD_HOURS, TimeUnit.HOURS, FLEX_MINUTES, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
            .setInputData(Data.Builder().putString(SyncWorker.KEY_TRIGGER, SyncTrigger.SCHEDULED.name).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** 一次性同步（开机后、醒来等）。同名任务已在排队时保留旧的。 */
    fun enqueueOneTime(trigger: SyncTrigger) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(Data.Builder().putString(SyncWorker.KEY_TRIGGER, trigger.name).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_ONCE, ExistingWorkPolicy.KEEP, request)
    }

    /** 是否应该有前台服务在运行。 */
    suspend fun shouldRunService(): Boolean {
        if (!PermissionChecker(context).hasBluetoothPermissions() || currentOwner() == null) return false
        return db.deviceDao().getBound().any { it.ringType == RingType.XALGO && credentials.has(it.mac) }
    }

    /** 按需启动/停止前台服务。幂等。 */
    suspend fun refreshService() {
        try {
            val intent = Intent(context, SyncService::class.java)
            if (shouldRunService()) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.stopService(intent)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Android 12+ 从后台启动前台服务会被拒绝（ForegroundServiceStartNotAllowedException）
            Timber.w("start/stop SyncService failed: %s", e.javaClass.simpleName)
        }
    }

    private suspend fun currentOwner(): Long? = db.participantDao().get()
        ?.takeIf { it.consentAtUtcMs > 0 && it.enrollmentId > 0 }?.enrollmentId

    /** A live, owned collection session overrides the optional night window, only until its deadline. */
    suspend fun shouldStreamNow(expectedEnrollmentId: Long? = null): Boolean {
        val owner = currentOwner() ?: return false
        if (expectedEnrollmentId != null && owner != expectedEnrollmentId) return false
        val now = clock.millis()
        val session = db.collectionSessionDao().active()
        val collecting = session != null && session.enrollmentId == owner && !session.deleted &&
            session.status == com.lab.ringcollect.core.model.session.SessionStatus.ACTIVE &&
            session.kind in setOf(com.lab.ringcollect.core.model.session.SessionKind.SLEEP, com.lab.ringcollect.core.model.session.SessionKind.EXERCISE) &&
            session.startUtcMs <= now && now - session.startUtcMs < session.maxDurationMin.toLong() * 60_000L
        return collecting || NightWindowPolicy.shouldStream(prefs.nightStreamEnabled, now, zone)
    }

    /** 立即按有效采集会话和夜间窗口评估一次（服务没运行时也有效：流会在编排层的作用域里启动）。 */
    suspend fun evaluateStreamNow(expectedEnrollmentId: Long? = null) {
        val owner = currentOwner()
        // A queued callback from the previous enrollment cannot stop or start the new owner's stream.
        if (expectedEnrollmentId != null && owner != expectedEnrollmentId) return
        orchestratorProvider.get().applyStreamPolicy(shouldStreamNow(owner), owner)
    }

    private companion object {
        const val UNIQUE_PERIODIC = "ringcollect_sync_periodic"
        const val UNIQUE_ONCE = "ringcollect_sync_once"
        const val PERIOD_HOURS = 2L
        const val FLEX_MINUTES = 30L
    }
}

/** App 启动时调用一次（`Application.onCreate`）。 */
@Singleton
class SyncBootstrap @Inject constructor(
    private val scheduler: SyncScheduler,
    private val notifications: SyncNotifications,
    private val syncScope: SyncScope,
) {
    fun start() {
        notifications.ensureChannels()
        scheduler.ensurePeriodicWork()
        syncScope.scope.launchSafely { scheduler.refreshService(); scheduler.evaluateStreamNow() }
    }

    private fun kotlinx.coroutines.CoroutineScope.launchSafely(block: suspend () -> Unit) {
        launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w("bootstrap failed: %s", e.javaClass.simpleName)
            }
        }
    }
}
