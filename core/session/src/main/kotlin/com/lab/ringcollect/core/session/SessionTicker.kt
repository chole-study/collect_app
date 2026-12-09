package com.lab.ringcollect.core.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 在 App 进程存活期间每分钟 [SessionCoordinator.tick] 一次：超时自动结束、补发戒指标记。
 * 进程被杀后下次启动先 [SessionCoordinator.recover]，不依赖计时器存活（会话在库里）。
 */
@Singleton
class SessionTicker @Inject constructor(private val coordinator: SessionCoordinator) {
    private var job: Job? = null

    fun start(scope: CoroutineScope, intervalMs: Long = 60_000L) {
        if (job?.isActive == true) return
        job = scope.launch {
            runCatching { coordinator.recover() }
            while (true) {
                delay(intervalMs)
                runCatching { coordinator.tick() }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
