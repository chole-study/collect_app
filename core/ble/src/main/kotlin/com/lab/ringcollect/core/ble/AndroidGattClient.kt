package com.lab.ringcollect.core.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 超时配置（毫秒）。 */
data class GattTimeouts(
    val operationMs: Long = 10_000,
    val serviceDiscoveryMs: Long = 15_000,
    val mtuMs: Long = 5_000,
    val bondMs: Long = 30_000,
    val connectRetries: Int = 2,
    val retryDelayMs: Long = 600,
)

/**
 * [GattClient] 的 Android 实现（契约 §1、WP4 任务书第 1 条）。
 *
 * - 所有 GATT 操作进 [GattOperationQueue]，串行 + 每个操作有超时；
 * - 通知经 [NotificationHub]：缓冲 ≥ 4096，写满则记录并断开连接，**不静默丢弃**；
 * - 连接阶段 `status 133`/62/8 用全新的 `BluetoothGatt` 重试（最多 [GattTimeouts.connectRetries] 次）；
 * - 读写被拒 `Encryption is insufficient`（status 5/15）时触发系统配对，配对成功后**重试一次**；
 * - 日志只写 MAC 后两段、状态码、长度、单调耗时，不写载荷。
 *
 * 需要运行时权限 `BLUETOOTH_CONNECT`（minSdk 32，不处理 Android 11 及以下）。
 */
@SuppressLint("MissingPermission")
class AndroidGattClient(
    private val context: Context,
    override val mac: String,
    private val timeouts: GattTimeouts = GattTimeouts(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val scannedDevice: BluetoothDevice? = null,
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : GattClient {

    private class Attempt(val id: Long) {
        val gatt = AtomicReference<BluetoothGatt?>(null)
        private val closed = AtomicBoolean(false)

        fun attach(g: BluetoothGatt) {
            gatt.compareAndSet(null, g)
        }

        fun closeOnce(fallback: BluetoothGatt?, bridge: GattCallbackBridge) {
            val target = gatt.getAndSet(null) ?: fallback
            if (target != null && closed.compareAndSet(false, true)) {
                bridge.retire(target)
                runCatching { target.close() }
            }
        }
    }

    private data class ConnectOutcome(
        val ok: Boolean,
        val phase: String,
        val rawStatus: Int,
        val disconnected: Boolean = false,
        val localDeadline: Boolean = false,
    ) {
        fun isRetryable(): Boolean =
            localDeadline ||
                GattStatus.isRetryableConnectError(rawStatus) ||
                (disconnected && rawStatus == GattStatus.SUCCESS)
    }

    private val connId = connSeq.incrementAndGet()
    private val queue = GattOperationQueue()
    private val callbackBridge = GattCallbackBridge(queue)

    private fun completeGatt(g: BluetoothGatt, kind: String, result: GattResult): Boolean =
        callbackBridge.complete(g, kind, result)

    private val hub = NotificationHub(NotificationHub.DEFAULT_CAPACITY) {
        Timber.e("BLE conn=%d %s notify buffer overflow mono_ms=%d; disconnecting", connId, shortMac(), monoMs())
        overflowed = true
        queue.failAll(BleException(BleException.Kind.NOTIFY_OVERFLOW, "notify buffer overflow"))
        // 回调线程里不能做挂起操作，另起协程断开
        scope.launch { runCatching { disconnect() } }
    }
    private val scope = CoroutineScope(Dispatchers.Default)

    private val state = MutableStateFlow(ConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ConnectionState> get() = state

    override val notifications: Flow<Notification> get() = hub.notifications

    private val activeAttempt = AtomicReference<Attempt?>(null)

    @Volatile
    private var negotiatedMtu: Int? = null

    @Volatile
    private var overflowed = false

    @Volatile
    private var connectWaiter: CompletableDeferred<ConnectOutcome>? = null

    @Volatile
    private var discoverWaiter: CompletableDeferred<ConnectOutcome>? = null

    private fun activeGatt(): BluetoothGatt? = activeAttempt.get()?.gatt?.get()

    private fun shortMac() = mac.takeLast(5)

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    // ------------------------------------------------------------------ 回调

    private fun createCallback(attempt: Attempt): BluetoothGattCallback = object : BluetoothGattCallback() {
        private fun isCurrent(g: BluetoothGatt): Boolean {
            if (activeAttempt.get() !== attempt) return false
            attempt.attach(g)
            return attempt.gatt.get() === g
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (!isCurrent(g)) return
            val nowMono = monoMs()
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Timber.i(
                        "BLE conn=%d attempt=%d %s connected raw_status=%d mono_ms=%d",
                        connId, attempt.id, shortMac(), status, nowMono,
                    )
                    if (status == GattStatus.SUCCESS) {
                        state.value = ConnectionState.CONNECTED
                        connectWaiter?.complete(ConnectOutcome(ok = true, phase = "connect", rawStatus = status))
                    } else {
                        connectWaiter?.complete(ConnectOutcome(ok = false, phase = "connect", rawStatus = status))
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Timber.i(
                        "BLE conn=%d attempt=%d %s disconnected raw_status=%d mono_ms=%d",
                        connId, attempt.id, shortMac(), status, nowMono,
                    )
                    state.value = ConnectionState.DISCONNECTED
                    connectWaiter?.complete(
                        ConnectOutcome(ok = false, phase = "connect", rawStatus = status, disconnected = true),
                    )
                    discoverWaiter?.complete(
                        ConnectOutcome(ok = false, phase = "discover", rawStatus = status, disconnected = true),
                    )
                    queue.failAll(BleException(BleException.Kind.DISCONNECTED, "disconnected status=$status"))
                    retireAttempt(attempt, g)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (!isCurrent(g)) return
            Timber.i(
                "BLE conn=%d attempt=%d %s services_discovered raw_status=%d mono_ms=%d",
                connId, attempt.id, shortMac(), status, monoMs(),
            )
            discoverWaiter?.complete(
                ConnectOutcome(ok = status == GattStatus.SUCCESS, phase = "discover", rawStatus = status),
            )
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (!isCurrent(g)) return
            if (status == GattStatus.SUCCESS) negotiatedMtu = mtu
            val solicited = completeGatt(g, "mtu", GattResult(status, intValue = mtu))
            Timber.i(
                "BLE conn=%d attempt=%d %s mtu_changed mtu=%d raw_status=%d solicited=%s mono_ms=%d",
                connId, attempt.id, shortMac(), mtu, status, solicited, monoMs(),
            )
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (!isCurrent(g)) return
            if (status != GattStatus.SUCCESS) {
                Timber.w(
                    "BLE conn=%d attempt=%d %s write_cb raw_status=%d mono_ms=%d",
                    connId, attempt.id, shortMac(), status, monoMs(),
                )
            }
            completeGatt(g, "write", GattResult(status))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (!isCurrent(g)) return
            Timber.i(
                "BLE conn=%d attempt=%d %s cccd_cb raw_status=%d mono_ms=%d",
                connId, attempt.id, shortMac(), status, monoMs(),
            )
            completeGatt(g, "cccd", GattResult(status))
        }

        // API 33+：新签名带 value（回调里的 characteristic.value 可能被后续通知覆盖，所以必须用参数）
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (isCurrent(g)) hub.offer(Notification(characteristic.uuid, value.copyOf(), clock()))
        }

        // API 32：旧签名
        @Deprecated("API 33 以下使用")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33 || !isCurrent(g)) return
            val v = characteristic.value ?: return
            hub.offer(Notification(characteristic.uuid, v.copyOf(), clock()))
        }
    }

    // ------------------------------------------------------------------ 连接

    override suspend fun connect(timeoutMs: Long) {
        val adapter = adapter
        if (adapter == null || !adapter.isEnabled) throw BleException(BleException.Kind.BT_OFF, "bluetooth off")
        if (!PermissionChecker(context).hasConnect()) {
            throw BleException(BleException.Kind.PERMISSION_DENIED, "BLUETOOTH_CONNECT missing")
        }
        val device = try {
            scannedDevice ?: adapter.getRemoteDevice(mac)
        } catch (e: IllegalArgumentException) {
            throw BleException(BleException.Kind.DEVICE_NOT_FOUND, "bad mac", e)
        }
        overflowed = false
        var attemptNum = 0
        while (true) {
            attemptNum++
            val startedMono = monoMs()
            state.value = ConnectionState.CONNECTING
            Timber.i(
                "BLE conn=%d %s connect_start attempt=%d timeout_ms=%d mono_ms=%d",
                connId, shortMac(), attemptNum, timeoutMs, startedMono,
            )
            val outcome = try {
                withTimeout(timeoutMs) { connectOnce(device) }
            } catch (e: TimeoutCancellationException) {
                val elapsed = monoMs() - startedMono
                val phase = if (discoverWaiter != null) "discover" else "connect"
                closeGatt()
                state.value = ConnectionState.DISCONNECTED
                Timber.w(
                    "BLE conn=%d %s local_%s_deadline attempt=%d elapsed_ms=%d mono_ms=%d; not_hci_reason",
                    connId, shortMac(), phase, attemptNum, elapsed, monoMs(),
                )
                throw BleException(BleException.Kind.TIMEOUT, "connect timeout ($phase)", e)
            } catch (e: CancellationException) {
                val elapsed = monoMs() - startedMono
                // Caller cancellation must not leave a native connect/discovery in flight.
                closeGatt()
                state.value = ConnectionState.DISCONNECTED
                Timber.i(
                    "BLE conn=%d %s local_connect_cancelled attempt=%d elapsed_ms=%d mono_ms=%d",
                    connId, shortMac(), attemptNum, elapsed, monoMs(),
                )
                throw e
            } finally {
                connectWaiter = null
                discoverWaiter = null
            }
            if (outcome.ok) {
                Timber.i(
                    "BLE conn=%d %s connect_ready attempt=%d elapsed_ms=%d mono_ms=%d",
                    connId, shortMac(), attemptNum, monoMs() - startedMono, monoMs(),
                )
                return
            }
            Timber.w(
                "BLE conn=%d %s connect_failed phase=%s raw_status=%d disconnected=%s local_deadline=%s attempt=%d elapsed_ms=%d mono_ms=%d",
                connId, shortMac(), outcome.phase, outcome.rawStatus, outcome.disconnected,
                outcome.localDeadline, attemptNum, monoMs() - startedMono, monoMs(),
            )
            closeGatt()
            state.value = ConnectionState.DISCONNECTED
            if (!outcome.isRetryable() || attemptNum > timeouts.connectRetries) {
                throw BleException(
                    BleException.Kind.GATT_ERROR,
                    "connect failed phase=${outcome.phase} status=${outcome.rawStatus}",
                )
            }
            delay(timeouts.retryDelayMs * attemptNum)
        }
    }

    fun hasGattCharacteristic(service: UUID, characteristic: UUID): Boolean =
        activeGatt()?.getService(service)?.getCharacteristic(characteristic) != null

    /** 建立一次连接并发现服务。保留原始 Android status 与阶段信息。 */
    private suspend fun connectOnce(device: BluetoothDevice): ConnectOutcome {
        closeGatt()
        negotiatedMtu = null
        val attempt = Attempt(attemptSeq.incrementAndGet())
        val waiter = CompletableDeferred<ConnectOutcome>()
        connectWaiter = waiter
        activeAttempt.set(attempt)
        val created = device.connectGatt(context, false, createCallback(attempt), BluetoothDevice.TRANSPORT_LE)
        if (created == null) {
            activeAttempt.compareAndSet(attempt, null)
            connectWaiter = null
            return ConnectOutcome(ok = false, phase = "connect_call", rawStatus = GattStatus.GATT_ERROR)
        }
        attempt.attach(created)
        if (activeAttempt.get() !== attempt) {
            attempt.closeOnce(created, callbackBridge)
            return ConnectOutcome(ok = false, phase = "connect", rawStatus = GattStatus.GATT_ERROR, disconnected = true)
        }

        val connected = waiter.await()
        connectWaiter = null
        if (!connected.ok) return connected

        val g = attempt.gatt.get()
            ?: return ConnectOutcome(ok = false, phase = "discover", rawStatus = GattStatus.GATT_ERROR, disconnected = true)
        val discover = CompletableDeferred<ConnectOutcome>()
        discoverWaiter = discover
        if (!g.discoverServices()) {
            discoverWaiter = null
            return ConnectOutcome(ok = false, phase = "discover_call", rawStatus = GattStatus.GATT_ERROR)
        }
        return try {
            withTimeout(timeouts.serviceDiscoveryMs) { discover.await() }
        } catch (e: TimeoutCancellationException) {
            Timber.w(
                "BLE conn=%d attempt=%d %s local_discover_deadline timeout_ms=%d mono_ms=%d; not_hci_reason",
                connId, attempt.id, shortMac(), timeouts.serviceDiscoveryMs, monoMs(),
            )
            ConnectOutcome(ok = false, phase = "discover", rawStatus = GattStatus.CONN_TIMEOUT, localDeadline = true)
        } finally {
            discoverWaiter = null
        }
    }

    override suspend fun requestMtu(mtu: Int): Int {
        val g = requireGatt()
        val startedMono = monoMs()
        val result = try {
            executeGatt(g, "mtu", timeouts.mtuMs) { g.requestMtu(mtu) }
        } catch (e: BleException) {
            // A timed-out callback has no Android request id; retire the link rather than reuse it.
            if (e.kind == BleException.Kind.TIMEOUT) throw e
            throw e
        }
        val effective = if (result.ok) result.intValue else (negotiatedMtu ?: DEFAULT_MTU)
        Timber.i(
            "BLE conn=%d %s mtu_done requested=%d effective=%d raw_status=%d elapsed_ms=%d mono_ms=%d",
            connId, shortMac(), mtu, effective, result.status, monoMs() - startedMono, monoMs(),
        )
        return effective
    }

    override suspend fun enableNotify(service: UUID, characteristic: UUID) {
        val g = requireGatt()
        val ch = findCharacteristic(g, service, characteristic)
        if (!g.setCharacteristicNotification(ch, true)) {
            throw BleException(BleException.Kind.GATT_ERROR, "setCharacteristicNotification failed")
        }
        val cccd = ch.getDescriptor(CCCD_UUID)
            ?: throw BleException(BleException.Kind.GATT_ERROR, "no CCCD")
        val enable = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        val startedMono = monoMs()
        withBondingRetry("cccd") {
            executeGatt(g, "cccd", timeouts.operationMs) { writeDescriptorCompat(g, cccd, enable) }
        }
        Timber.i(
            "BLE conn=%d %s cccd_enabled elapsed_ms=%d mono_ms=%d",
            connId, shortMac(), monoMs() - startedMono, monoMs(),
        )
    }

    override suspend fun write(service: UUID, characteristic: UUID, data: ByteArray, withResponse: Boolean) {
        val g = requireGatt()
        val ch = findCharacteristic(g, service, characteristic)
        val type = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        withBondingRetry("write") {
            executeGatt(g, "write", timeouts.operationMs) { writeCharacteristicCompat(g, ch, data, type) }
        }
    }

    override suspend fun disconnect() {
        val current = activeAttempt.getAndSet(null)
        if (current == null) {
            state.value = ConnectionState.DISCONNECTED
            failConnectWaiters()
            return
        }
        state.value = ConnectionState.DISCONNECTING
        current.gatt.get()?.let { runCatching { it.disconnect() } }
        current.closeOnce(null, callbackBridge)
        negotiatedMtu = null
        state.value = ConnectionState.DISCONNECTED
        failConnectWaiters()
        queue.failAll(BleException(BleException.Kind.DISCONNECTED, "closed locally"))
    }

    private fun failConnectWaiters() {
        val closed = ConnectOutcome(ok = false, phase = "closed_locally", rawStatus = GattStatus.CONN_TERMINATE_LOCAL_HOST, disconnected = true)
        connectWaiter?.complete(closed)
        discoverWaiter?.complete(closed)
    }

    private fun closeGatt() {
        val current = activeAttempt.getAndSet(null)
        negotiatedMtu = null
        current?.closeOnce(null, callbackBridge)
    }

    private fun retireAttempt(attempt: Attempt, fallback: BluetoothGatt) {
        activeAttempt.compareAndSet(attempt, null)
        negotiatedMtu = null
        attempt.closeOnce(fallback, callbackBridge)
    }

    // ------------------------------------------------------------------ 辅助

    private suspend fun executeGatt(connection: BluetoothGatt, name: String, timeout: Long, issue: () -> Boolean): GattResult =
        queue.executeTagged(
            name, timeout,
            onTimeout = { retirePendingConnection(connection, name, "local_operation_deadline") },
            onCancelled = { retirePendingConnection(connection, name, "local_operation_cancelled") },
            onRejected = { id -> callbackBridge.clear(connection, id) },
        ) { id ->
            if (activeGatt() !== connection || state.value != ConnectionState.CONNECTED) {
                throw BleException(BleException.Kind.DISCONNECTED, "queued operation belongs to retired GATT")
            }
            callbackBridge.issue(connection, name, id)
            issue()
        }

    /** Called while the operation queue is locked, before a waiting operation can issue. */
    private fun retirePendingConnection(connection: BluetoothGatt, operation: String, cause: String) {
        if (activeGatt() !== connection) return
        Timber.w(
            "BLE conn=%d %s retiring_link operation=%s cause=%s mono_ms=%d; not_hci_reason",
            connId, shortMac(), operation, cause, monoMs(),
        )
        closeGatt()
        state.value = ConnectionState.DISCONNECTED
    }

    private fun requireGatt(): BluetoothGatt {
        if (overflowed) throw BleException(BleException.Kind.NOTIFY_OVERFLOW, "notify buffer overflow")
        val g = activeGatt()
        if (g == null || state.value != ConnectionState.CONNECTED) {
            throw BleException(BleException.Kind.DISCONNECTED, "not connected")
        }
        return g
    }

    private fun findCharacteristic(g: BluetoothGatt, service: UUID, characteristic: UUID): BluetoothGattCharacteristic =
        g.getService(service)?.getCharacteristic(characteristic)
            ?: throw BleException(BleException.Kind.GATT_ERROR, "characteristic missing")

    /** 读写返回非 0：权限不足（5/15）则触发配对并重试一次；其他非 0 直接抛错。 */
    private suspend fun withBondingRetry(name: String, op: suspend () -> GattResult) {
        var result = op()
        if (!result.ok && GattStatus.needsBonding(result.status)) {
            Timber.i("BLE conn=%d %s %s raw_status=%d: pairing then retry once", connId, shortMac(), name, result.status)
            ensureBonded()
            result = op()
        }
        if (!result.ok) throw BleException(BleException.Kind.GATT_ERROR, "$name failed status=${result.status}")
    }

    private suspend fun ensureBonded() {
        val device = adapter?.getRemoteDevice(mac)
            ?: throw BleException(BleException.Kind.BT_OFF, "no adapter")
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        val done = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val d = intent.bluetoothDevice() ?: return
                if (d.address != mac) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDED -> done.complete(true)
                    BluetoothDevice.BOND_NONE -> done.complete(false)
                }
            }
        }
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        try {
            if (device.bondState != BluetoothDevice.BOND_BONDING && !device.createBond()) {
                throw BleException(BleException.Kind.BOND_FAILED, "createBond rejected")
            }
            val ok = try {
                withTimeout(timeouts.bondMs) { done.await() }
            } catch (e: TimeoutCancellationException) {
                throw BleException(BleException.Kind.BOND_FAILED, "bond timeout", e)
            }
            if (!ok) throw BleException(BleException.Kind.BOND_FAILED, "bond failed")
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.bluetoothDevice(): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    @Suppress("DEPRECATION")
    private fun writeDescriptorCompat(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            val code = g.writeDescriptor(d, value)
            if (code != BluetoothGatt.GATT_SUCCESS) {
                Timber.w("BLE conn=%d %s writeDescriptor rejected api33_code=%d mono_ms=%d", connId, shortMac(), code, monoMs())
            }
            code == BluetoothGatt.GATT_SUCCESS
        } else {
            d.value = value
            g.writeDescriptor(d)
        }

    @Suppress("DEPRECATION")
    private fun writeCharacteristicCompat(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, type: Int): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            val code = g.writeCharacteristic(ch, value, type)
            if (code != BluetoothGatt.GATT_SUCCESS) {
                Timber.w("BLE conn=%d %s writeCharacteristic rejected api33_code=%d len=%d mono_ms=%d", connId, shortMac(), code, value.size, monoMs())
            }
            code == BluetoothGatt.GATT_SUCCESS
        } else {
            ch.writeType = type
            ch.value = value
            g.writeCharacteristic(ch)
        }

    private companion object {
        val connSeq = AtomicLong(0)
        val attemptSeq = AtomicLong(0)
        const val DEFAULT_MTU = 23
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}

/** 默认工厂：每次同步新建一个 [AndroidGattClient]。 */
class AndroidGattClientFactory(private val context: Context) : GattClientFactory {
    override fun create(mac: String): GattClient = AndroidGattClient(context.applicationContext, mac)
}
