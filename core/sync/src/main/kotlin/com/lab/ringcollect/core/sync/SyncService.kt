package com.lab.ringcollect.core.sync

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.SyncTrigger
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

/** 后台组件拿依赖的入口（Service / Worker / Receiver 都不走 Hilt 注入注解，减少对生成代码的依赖）。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface SyncEntryPoint {
    fun orchestrator(): SyncOrchestrator
    fun scheduler(): SyncScheduler
    fun prefs(): SyncPreferences
    fun database(): RingCollectDatabase
    fun zone(): ZoneId
    fun clock(): Clock
    fun notifications(): SyncNotifications
    fun credentials(): XalgoCredentialStore
    fun researcherLog(): ResearcherLog
}

internal fun Context.syncEntryPoint(): SyncEntryPoint =
    EntryPointAccessors.fromApplication(applicationContext, SyncEntryPoint::class.java)

/**
 * 前台服务（`connectedDevice`）：
 * 1. 每分钟评估有效采集会话及夜间窗口（22:00–09:00），按需保持实时流，窗口结束补一次历史同步；
 * 2. 动态注册 `ACTION_USER_PRESENT`（Manifest 里无法静态注册）：手机解锁时按 [UnlockSyncPolicy] 触发同步。
 * 只在已绑定自研戒指且蓝牙权限齐全时由 [SyncScheduler.refreshService] 拉起。
 */
open class SyncService : Service() {
    internal open fun entryPoint(): SyncEntryPoint = syncEntryPoint()
    internal open val serviceDispatcher: kotlinx.coroutines.CoroutineDispatcher get() = Dispatchers.Default

    private val scope by lazy { CoroutineScope(SupervisorJob() + serviceDispatcher) }
    private var loop: Job? = null
    private lateinit var wakeLease: StreamWakeLease
    private var receiverRegistered = false
    private lateinit var deps: SyncEntryPoint

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) onUnlock()
        }
    }

    override fun onCreate() {
        super.onCreate()
        deps = entryPoint()
        wakeLease = StreamWakeLease(this)
        try {
            ServiceCompat.startForeground(
                this, SyncNotifications.NOTIFICATION_SERVICE_ID, deps.notifications().foregroundNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: Exception) {
            // 权限不全或系统拒绝：不能常驻，直接结束，周期任务仍会工作
            Timber.w("startForeground failed: %s", e.javaClass.simpleName)
            wakeLease.close()
            stopSelf()
            return
        }
        ContextCompat.registerReceiver(
            this, unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
        deps.researcherLog().info("service", "sync service started")
        scope.launch {
            try {
                deps.orchestrator().streamRequested.collect { wakeLease.update(it) }
            } finally { wakeLease.update(false) }
        }
        loop = scope.launch { try { tickLoop() } finally { wakeLease.update(false) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        if (::wakeLease.isInitialized) wakeLease.close()
        loop?.cancel()
        if (receiverRegistered) {
            try {
                unregisterReceiver(unlockReceiver)
            } catch (e: IllegalArgumentException) {
                Timber.w("receiver already unregistered")
            }
            receiverRegistered = false
        }
        if (::deps.isInitialized) {
            // 服务结束 = 不再保证后台连接：停掉夜间流（编排层在 NonCancellable 里把缓冲写完）
            val orchestrator = deps.orchestrator()
            CoroutineScope(Dispatchers.Default).launch { runCatching { orchestrator.applyStreamPolicy(false) } }
            deps.researcherLog().info("service", "sync service stopped")
        }
        super.onDestroy()
    }

    private suspend fun tickLoop() {
        var wasNightWindow = false
        while (scope.isActive) {
            try {
                if (!deps.scheduler().shouldRunService()) {
                    wakeLease.update(false)
                    deps.orchestrator().applyStreamPolicy(false)
                    stopSelf()
                    return
                }
                val nightWindow = NightWindowPolicy.shouldStream(deps.prefs().nightStreamEnabled, deps.clock().millis(), deps.zone())
                deps.scheduler().evaluateStreamNow()
                wakeLease.update(deps.orchestrator().streamRequested.value)
                if (wasNightWindow && !nightWindow) {
                    // 夜间窗口结束：早上补一次完整历史同步（夜里定时同步被让位给了实时流）
                    deps.orchestrator().syncAll(SyncTrigger.SCHEDULED)
                }
                wasNightWindow = nightWindow
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                wakeLease.update(false)
                Timber.w("service tick failed: %s", e.javaClass.simpleName)
            }
            delay(TICK_MS)
        }
    }

    private fun onUnlock() {
        scope.launch {
            try {
                val d = deps
                val now = d.clock().millis()
                val db = d.database()
                val lastComplete = db.deviceDao().getBound()
                    .filter { it.ringType == RingType.XALGO }
                    .mapNotNull { db.syncSessionDao().lastComplete(it.id)?.endedUtcMs }
                    .maxOrNull()
                val trigger = UnlockSyncPolicy.decide(now, d.zone(), d.prefs().lastWakeLocalDate, d.prefs().lastAttemptUtcMs, lastComplete)
                    ?: return@launch
                val outcomes = d.orchestrator().syncAll(trigger)
                if (trigger == SyncTrigger.WAKE && outcomes.any { it.complete }) {
                    d.prefs().lastWakeLocalDate = Instant.ofEpochMilli(now).atZone(d.zone()).toLocalDate().toString()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w("unlock sync failed: %s", e.javaClass.simpleName)
            }
        }
    }

    private companion object {
        const val TICK_MS = 60_000L
    }
}
