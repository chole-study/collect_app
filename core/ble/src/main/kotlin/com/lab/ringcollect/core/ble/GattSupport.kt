package com.lab.ringcollect.core.ble

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong

/**
 * 蓝牙层异常。本模块不依赖 `:core:model`，所以不直接使用 `SyncError`；
 * 编排层（`:core:sync`）按 [kind] 映射成契约 §4.1 的错误码。
 */
class BleException(val kind: Kind, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Kind {
        BT_OFF,
        PERMISSION_DENIED,
        DEVICE_NOT_FOUND,
        TIMEOUT,
        DISCONNECTED,
        GATT_ERROR,
        BOND_FAILED,

        /** 通知缓冲写满：为避免静默丢 notify，连接会被主动断开。 */
        NOTIFY_OVERFLOW,
    }
}

/** 一次 GATT 回调的结果。 */
class GattResult(val status: Int, val value: ByteArray? = null, val intValue: Int = 0) {
    val ok: Boolean get() = status == GattStatus.SUCCESS
}

/** Android GATT 状态码里和重试策略有关的几个（见 `BluetoothGatt.GATT_*`）。 */
object GattStatus {
    const val SUCCESS = 0
    const val INSUFFICIENT_AUTHENTICATION = 5
    const val INSUFFICIENT_ENCRYPTION = 15

    /** 通用 GATT 错误，Android 上连接失败最常见的一个。 */
    const val GATT_ERROR = 133
    const val CONN_FAIL_ESTABLISH = 62
    const val CONN_TIMEOUT = 8
    const val CONN_TERMINATE_LOCAL_HOST = 22

    /** 连接阶段值得用一个全新的 `BluetoothGatt` 重试的状态。 */
    fun isRetryableConnectError(status: Int): Boolean =
        status == GATT_ERROR || status == CONN_FAIL_ESTABLISH || status == CONN_TIMEOUT

    /** 读写被拒是因为还没配对/加密：先触发系统配对再重试一次。 */
    fun needsBonding(status: Int): Boolean =
        status == INSUFFICIENT_AUTHENTICATION || status == INSUFFICIENT_ENCRYPTION
}

/**
 * Android 同一连接同一时刻只能有一个未完成的 GATT 操作。
 * 所有操作经本队列串行执行：先拿锁，发起操作，等回调（或超时/断连），再放锁。
 */
class GattOperationQueue {
    private val mutex = Mutex()

    @Volatile
    private var pending: CompletableDeferred<GattResult>? = null
    @Volatile private var pendingName: String? = null
    @Volatile private var pendingId: Long = 0
    private val sequence = AtomicLong(0)
    private val stateLock = Any()

    /**
     * @param issue 真正调用 `BluetoothGatt` 的 lambda，返回系统是否接受了该操作（false 视为立即失败）。
     * @throws BleException 超时（[BleException.Kind.TIMEOUT]）、被拒绝、断连（[failAll]）。
     */
    suspend fun execute(name: String, timeoutMs: Long, issue: () -> Boolean): GattResult =
        executeTagged(name, timeoutMs) { issue() }

    suspend fun executeTagged(
        name: String,
        timeoutMs: Long,
        onTimeout: () -> Unit = {},
        onCancelled: () -> Unit = {},
        onRejected: (Long) -> Unit = {},
        issue: (Long) -> Boolean,
    ): GattResult = mutex.withLock {
        val deferred = CompletableDeferred<GattResult>()
        val requestId = sequence.incrementAndGet()
        synchronized(stateLock) {
            pendingId = requestId
            pendingName = name
            pending = deferred
        }
        try {
            if (!issue(requestId)) {
                onRejected(requestId)
                throw BleException(BleException.Kind.GATT_ERROR, "$name rejected by stack")
            }
            try {
                withTimeout(timeoutMs) { deferred.await() }
            } catch (e: TimeoutCancellationException) {
                // Retire the native connection before withLock permits another operation.
                onTimeout()
                throw BleException(BleException.Kind.TIMEOUT, "$name timed out after ${timeoutMs}ms", e)
            } catch (e: CancellationException) {
                // Native Android requests are not cancelled with their coroutine. Retire the
                // connection before releasing the mutex: a late same-kind callback has no id.
                onCancelled()
                throw e
            }
        } finally {
            synchronized(stateLock) {
                pending = null
                pendingName = null
            }
        }
    }

    /** 由 `BluetoothGattCallback` 调用：完成当前操作。没有挂起的操作时忽略（例如超时后迟到的回调）。 */
    fun complete(requestId: Long, result: GattResult) {
        synchronized(stateLock) { if (requestId == pendingId) pending?.complete(result) }
    }

    /** Android callbacks identify operation type. Timed-out Android links are retired before reuse. */
    fun complete(name: String, result: GattResult) {
        synchronized(stateLock) { if (name == pendingName) complete(pendingId, result) }
    }

    fun complete(result: GattResult) {
        pending?.complete(result)
    }

    /** 连接断开等：让当前挂起的操作立即失败。 */
    fun failAll(error: BleException) {
        pending?.completeExceptionally(error)
    }
}

/** Maps native callbacks (which carry no request id) to an immutable connection/request pair. */
class GattCallbackBridge(private val queue: GattOperationQueue) {
    private data class Request(val connection: Any, val kind: String, val id: Long)
    @Volatile private var request: Request? = null
    fun issue(connection: Any, kind: String, id: Long) { request = Request(connection, kind, id) }
    fun clear(connection: Any, id: Long) {
        val captured = request
        if (captured != null && captured.connection === connection && captured.id == id) request = null
    }
    fun retire(connection: Any) { if (request?.connection === connection) request = null }
    fun complete(connection: Any, kind: String, result: GattResult): Boolean {
        val captured = request ?: return false
        if (captured.connection === connection && captured.kind == kind) {
            queue.complete(captured.id, result)
            return true
        }
        return false
    }
}

/**
 * 通知分发：有界缓冲（≥ 4096），**不得丢 notify**。
 * 满了就报错（记录 + [onOverflow]），而不是静默丢弃；调用方（[AndroidGattClient]）收到后会断开连接，
 * 这样同步以"不完整"结束、不确认，数据靠游标续传。
 */
class NotificationHub(
    capacity: Int = DEFAULT_CAPACITY,
    private val onOverflow: () -> Unit = {},
) {
    private val flow = MutableSharedFlow<Notification>(
        replay = 0,
        extraBufferCapacity = capacity,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    private val overflows = AtomicLong(0)

    val notifications: SharedFlow<Notification> = flow.asSharedFlow()

    val overflowCount: Long get() = overflows.get()

    /** @return 是否成功入缓冲。false 时已经记录并触发 [onOverflow]。 */
    fun offer(notification: Notification): Boolean {
        if (flow.tryEmit(notification)) return true
        overflows.incrementAndGet()
        onOverflow()
        return false
    }

    companion object {
        const val DEFAULT_CAPACITY = 4096
    }
}

/** 创建某个 MAC 的 [GattClient]。每次同步新建一个，用完 `disconnect()`。 */
fun interface GattClientFactory {
    fun create(mac: String): GattClient
}
