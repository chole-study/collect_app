package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.RingSession
import com.lab.ringcollect.core.model.SyncCursor
import com.lab.ringcollect.core.model.SyncEvent
import com.lab.ringcollect.core.model.SyncSummary
import kotlin.coroutines.cancellation.CancellationException
import timber.log.Timber

/** [syncHistoryPersistThenCommit] 的结果。 */
data class PersistedSyncResult(
    /** 适配器给出的汇总；同步流被异常中断时为 null。 */
    val summary: SyncSummary?,
    /** 数据已落库但确认没能送达戒指的批次数（数据安全，下次靠游标/去重续传）。 */
    val ackFailures: Int,
)

/**
 * 给编排层（WP4）用的"落库 → 确认"驱动，把契约 §2 原则 2 做成调用结构：
 *
 * ```
 * collect Batch → persist(batch)      // 同一个数据库事务：raw_packet → 回填 rawIndex → sample → sync_cursor
 *               → commit(batch.token) // 只有 persist 正常返回后才会执行
 * ```
 * [persist] 抛任何异常（含取消）都会跳过 `commit`，戒指上的数据原封不动。
 * 编排层不要自己拼 `collect { commit() }`，请用本函数，或保持同样的先后顺序。
 */
suspend fun RingSession.syncHistoryPersistThenCommit(
    cursors: List<SyncCursor>,
    onProgress: (SyncEvent.Progress) -> Unit = {},
    persist: suspend (SyncEvent.Batch) -> Unit,
): PersistedSyncResult {
    var summary: SyncSummary? = null
    var ackFailures = 0
    syncHistory(cursors).collect { ev ->
        when (ev) {
            is SyncEvent.Progress -> onProgress(ev)
            is SyncEvent.Batch -> {
                persist(ev) // 必须在事务提交后才返回
                try {
                    commit(ev.token)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RingException) {
                    ackFailures++
                    Timber.w("XALGO ack not delivered (%s); data already persisted", e.error)
                }
            }
            is SyncEvent.Completed -> summary = ev.summary
        }
    }
    return PersistedSyncResult(summary, ackFailures)
}
