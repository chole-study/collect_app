package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.toRow
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.DeviceSyncState
import com.lab.ringcollect.core.model.repo.SyncController
import com.lab.ringcollect.core.model.repo.SyncSessionRow
import com.lab.ringcollect.core.model.repo.SyncTrigger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** 真实的 `SyncController`（D9 #1）：界面的"立即同步"、夜间流开关、同步日志。 */
@Singleton
class DefaultSyncController @Inject constructor(
    private val db: RingCollectDatabase,
    private val orchestrator: SyncOrchestrator,
    private val prefs: SyncPreferences,
    private val scheduler: SyncScheduler,
    private val log: ResearcherLog,
    syncScope: SyncScope,
) : SyncController {

    private val scope = syncScope.scope

    override val state: StateFlow<Map<Long, DeviceSyncState>> = orchestrator.states

    private val night = MutableStateFlow(prefs.nightStreamEnabled)

    override val nightStreamEnabled: StateFlow<Boolean> = night.asStateFlow()

    override fun syncNow(deviceId: Long?) {
        scope.launch {
            try {
                if (deviceId == null) {
                    orchestrator.syncAll(SyncTrigger.MANUAL)
                } else {
                    when (db.deviceDao().getById(deviceId)?.ringType) {
                        RingType.XALGO -> orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)
                        RingType.OURA -> orchestrator.importOura(SyncTrigger.MANUAL, null)
                        null -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("sync", "manual sync crashed", mapOf("cause" to e.javaClass.simpleName))
            }
        }
    }

    override suspend fun syncOwnRing(deviceId: Long): String? {
        if (db.deviceDao().getById(deviceId)?.ringType != RingType.XALGO) return "请先绑定自研戒指。"
        val result = orchestrator.syncXalgo(deviceId, SyncTrigger.MANUAL)
        return when {
            result.complete -> null
            result.error != null -> result.error.userMessage
            else -> "本次同步未开始。请等待进行中的同步结束后重试。"
        }
    }

    override suspend fun setNightStreamEnabled(enabled: Boolean) {
        prefs.nightStreamEnabled = enabled
        night.value = enabled
        log.info("stream", "night stream switch", mapOf("enabled" to enabled.toString()))
        // 服务（如果没在运行会被拉起）在启动/每分钟评估一次"开关 + 夜间窗口"；这里立即评估一次，不用等下一分钟
        scheduler.refreshService()
        scheduler.evaluateStreamNow()
    }

    override fun recentSessions(limit: Int): Flow<List<SyncSessionRow>> =
        combine(db.syncSessionDao().observeRecent(limit), db.deviceDao().observeAll()) { sessions, devices ->
            val types = devices.associate { it.id to it.ringType }
            sessions.map { it.toRow(types[it.deviceId] ?: RingType.XALGO) }
        }
}
