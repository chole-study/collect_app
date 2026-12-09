package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.BatchToken
import java.security.SecureRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * 待发给戒指的确认动作。**构造权限仅限本模块的会话实现**，且只会在"某批数据已作为 `SyncEvent.Batch` 发给编排层"之后
 * 才会被登记进 [CommitLedger]；发出去的唯一途径是编排层调用 `RingSession.commit(token)`。
 */
internal sealed interface AckAction {
    /** V1.16：`04 06 type up_to_seq`（逻辑确认，戒指只在空间不足时才擦除）。 */
    data class V116(val type: Int, val upToSeq: Long) : AckAction

    /** V1.15：`04 04 type status=2 today=1`（删除该类型已传历史）。 */
    data class V115(val type: Int, val upToValue: String) : AckAction
}

/**
 * "先落库后确认"的账本（契约 §2 原则 2、决策 D5 第 3 条）。
 *
 * 保证：
 * 1. 确认只能由 `commit(token)` 触发，且 token 只能来自本会话已发出的 `Batch`（带会话随机数，别的会话/猜出来的 id 无效）。
 * 2. 同一传输的多个批次必须**按发出顺序**提交；乱序抛 [IllegalStateException]。
 * 3. 重复 `commit` 同一 token 是幂等空操作；不会重复发确认。
 * 4. 同步流结束（取消、超时、不完整）后仍未提交的 token 被"废弃"：之后即使编排层补调 `commit` 也**不发确认**
 *    （戒指数据留在原处，靠游标续传和去重兜底，绝不会因此丢数据）。
 */
internal class CommitLedger {
    private val nonce: Long = (SecureRandom().nextInt() and 0x7FFFFFFF).toLong()
    private var counter = 0L
    private val mutex = Mutex()

    private class Entry(val ack: AckAction?, val done: CompletableDeferred<Boolean>)

    private val pending = LinkedHashMap<Long, Entry>()
    private val committed = HashSet<Long>()
    private val abandoned = HashSet<Long>()

    class Issued(val token: BatchToken, val done: CompletableDeferred<Boolean>)

    @Synchronized
    fun issue(ack: AckAction?): Issued {
        counter++
        val id = (nonce shl 32) or counter
        val done = CompletableDeferred<Boolean>()
        pending[id] = Entry(ack, done)
        return Issued(BatchToken(id), done)
    }

    /**
     * @param send 真正向戒指发确认的函数；仅当该 token 带确认动作时才会被调用。
     *   失败（异常）时本 token 被视为"确认未送达"：数据已在编排层落库，不重试，下次同步靠游标/去重处理。
     */
    suspend fun commit(token: BatchToken, send: suspend (AckAction) -> Unit) {
        mutex.withLock {
            val id = token.id
            if (id in committed) return
            if (id in abandoned) {
                Timber.w("XALGO commit for abandoned batch ignored (no ack sent)")
                return
            }
            val entry = synchronized(this) { pending[id] } ?: throw IllegalArgumentException("unknown BatchToken")
            val first = synchronized(this) { pending.keys.first() }
            if (first != id) throw IllegalStateException("BatchToken committed out of order")
            try {
                entry.ack?.let { send(it) }
            } catch (e: Throwable) {
                finish(id, entry, false)
                throw e
            }
            finish(id, entry, true)
        }
    }

    private fun finish(id: Long, entry: Entry, ok: Boolean) {
        synchronized(this) {
            pending.remove(id)
            committed.add(id)
        }
        entry.done.complete(ok)
    }

    /** 同步流结束时调用：所有仍在等待的 token 作废。 */
    @Synchronized
    fun abandonAll() {
        for ((id, e) in pending) {
            abandoned.add(id)
            e.done.cancel()
        }
        pending.clear()
    }
}
