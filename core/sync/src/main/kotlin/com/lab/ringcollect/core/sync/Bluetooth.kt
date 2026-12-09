package com.lab.ringcollect.core.sync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import com.lab.ringcollect.core.ble.BleException
import com.lab.ringcollect.core.ble.PermissionChecker
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.ScanInfo
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncStage
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** 同步前检查蓝牙开关与权限；不满足时返回对应的 [SyncError]。 */
fun interface BluetoothPreflight {
    fun check(): SyncError?
}

@Singleton
class AndroidBluetoothPreflight @Inject constructor(
    @ApplicationContext context: Context,
) : BluetoothPreflight {
    private val checker = PermissionChecker(context)

    override fun check(): SyncError? = when {
        !checker.hasBluetoothPermissions() -> SyncError.PERMISSION_DENIED
        !checker.isBluetoothEnabled() -> SyncError.BT_OFF
        else -> null
    }
}

/** BLE 扫描（只用于"绑定自研戒指"列表）。取消收集即停止扫描。 */
interface BleScanner {
    fun scan(): Flow<ScanInfo>
}

/**
 * 连接前预扫描（D10 #3）：按 MAC 过滤，在 [timeoutMs] 内看到该戒指的广播才返回 true。
 * 返回 false 不代表一定连不上（部分手机的广播过滤不稳定），调用方超时后仍要直连兜底。
 */
fun interface RingPrescan {
    suspend fun awaitSeen(mac: String, timeoutMs: Long): Boolean
}

@Singleton
class BleScannerPrescan @Inject constructor(
    private val scanner: BleScanner,
) : RingPrescan {
    override suspend fun awaitSeen(mac: String, timeoutMs: Long): Boolean {
        val target = normalizeMac(mac)
        return try {
            withTimeoutOrNull(timeoutMs) {
                scanner.scan().first { normalizeMac(it.mac) == target }
                true
            } ?: false
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 无权限/蓝牙关闭等：交给后面的 preflight 与直连报告真正原因
            false
        }
    }
}

/**
 * 按 XALGO 厂商数据 company id `0x5258` 过滤的扫描器。不使用位置权限（`BLUETOOTH_SCAN` + `neverForLocation`）。
 * 过滤条件写在系统层，省电，同时避免把周围无关设备的广播交给 App。
 */
@Singleton
class AndroidBleScanner @Inject constructor(
    @ApplicationContext private val context: Context,
) : BleScanner {

    @SuppressLint("MissingPermission")
    override fun scan(): Flow<ScanInfo> = callbackFlow {
        val checker = PermissionChecker(context)
        if (!checker.hasScan()) throw BleException(BleException.Kind.PERMISSION_DENIED, "no BLUETOOTH_SCAN")
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) throw BleException(BleException.Kind.BT_OFF, "bluetooth off")
        val scanner = adapter.bluetoothLeScanner
            ?: throw BleException(BleException.Kind.BT_OFF, "no le scanner")

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                trySend(result.toScanInfo())
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { trySend(it.toScanInfo()) }
            }

            override fun onScanFailed(errorCode: Int) {
                Timber.w("BLE scan failed: %d", errorCode)
                close(BleException(BleException.Kind.GATT_ERROR, "scan failed code=$errorCode"))
            }
        }
        val filters = listOf(
            ScanFilter.Builder().setManufacturerData(XALGO_COMPANY_ID, byteArrayOf(), byteArrayOf()).build(),
        )
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(filters, settings, callback)
        awaitClose {
            try {
                scanner.stopScan(callback)
            } catch (e: Exception) {
                Timber.w("stopScan failed: %s", e.javaClass.simpleName)
            }
        }
    }

    private fun ScanResult.toScanInfo(): ScanInfo {
        val record = scanRecord
        val mfr = HashMap<Int, ByteArray>()
        val sparse = record?.manufacturerSpecificData
        if (sparse != null) {
            for (i in 0 until sparse.size()) mfr[sparse.keyAt(i)] = sparse.valueAt(i)
        }
        @SuppressLint("MissingPermission")
        val name = record?.deviceName
        return ScanInfo(mac = device.address, name = name, manufacturerData = mfr, rssi = rssi)
    }

    private companion object {
        const val XALGO_COMPANY_ID = 0x5258
    }
}

/**
 * 把底层异常翻译成契约 §4.1 的错误码，给 `sync_session.error` 和界面用。
 * [stage] 是出错时所处阶段：连接阶段的超时/GATT 错误统一视为"没搜到戒指"。
 */
internal fun Throwable.toSyncError(stage: SyncStage?): SyncError = when (this) {
    is RingException -> error
    is BleException -> when (kind) {
        BleException.Kind.BT_OFF -> SyncError.BT_OFF
        BleException.Kind.PERMISSION_DENIED -> SyncError.PERMISSION_DENIED
        BleException.Kind.DEVICE_NOT_FOUND -> SyncError.DEVICE_NOT_FOUND
        BleException.Kind.TIMEOUT ->
            if (stage == null || stage == SyncStage.SCANNING || stage == SyncStage.CONNECTING) SyncError.DEVICE_NOT_FOUND else SyncError.TIMEOUT
        BleException.Kind.GATT_ERROR ->
            if (stage == null || stage == SyncStage.SCANNING || stage == SyncStage.CONNECTING) SyncError.DEVICE_NOT_FOUND else SyncError.BATCH_INCOMPLETE
        BleException.Kind.DISCONNECTED, BleException.Kind.NOTIFY_OVERFLOW -> SyncError.BATCH_INCOMPLETE
        BleException.Kind.BOND_FAILED -> SyncError.DEVICE_BUSY
    }
    is TimeoutCancellationException ->
        if (stage == null || stage == SyncStage.SCANNING || stage == SyncStage.CONNECTING) SyncError.DEVICE_NOT_FOUND else SyncError.TIMEOUT
    is android.database.sqlite.SQLiteFullException -> SyncError.STORAGE_FULL
    is java.io.IOException ->
        if ((message ?: "").contains("ENOSPC") || (message ?: "").contains("No space left", ignoreCase = true)) SyncError.STORAGE_FULL else SyncError.BATCH_INCOMPLETE
    else -> SyncError.BATCH_INCOMPLETE
}
