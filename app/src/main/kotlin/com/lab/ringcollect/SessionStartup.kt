package com.lab.ringcollect

import com.lab.ringcollect.core.model.repo.AttachmentRepository
import com.lab.ringcollect.core.model.session.TimeSource
import com.lab.ringcollect.core.session.SessionTicker
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 两个变体共用的会话启动动作（D13）：
 * - 启动会话计时器：先恢复上次进程被杀时遗留的会话（超时自动结束、补发戒指标记），之后每分钟检查一次；
 * - 清理已过保留期的试纸照片文件（只有"已成功导出 + 7 天"才会被清理，没导出过的永远保留）。
 */
@Singleton
class SessionStartup @Inject constructor(
    private val ticker: SessionTicker,
    private val attachments: AttachmentRepository,
    private val time: TimeSource,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun start() {
        ticker.start(scope)
        scope.launch { runCatching { attachments.purgeExpired(time.nowUtcMs()) } }
    }
}
