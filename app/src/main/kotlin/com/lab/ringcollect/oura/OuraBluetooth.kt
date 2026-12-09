package com.lab.ringcollect.oura

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal val OuraService = UUID.fromString("98ed0001-a541-11e4-b6a0-0002a5d5c51b")
internal val OuraCommand = UUID.fromString("98ed0002-a541-11e4-b6a0-0002a5d5c51b")
internal val OuraNotify = UUID.fromString("98ed0003-a541-11e4-b6a0-0002a5d5c51b")
@SuppressLint("MissingPermission")
internal data class NearbyOura(val device: BluetoothDevice, val name: String, val paired: Boolean = false) {
    val address: String get() = device.address
    val displayName: String get() = identity?.let { "参考戒指 $it" } ?: "参考戒指"
    val identity: String? get() = OuraBroadcastId.matchEntire(name)?.groupValues?.get(1)

    fun matches(other: NearbyOura): Boolean =
        address.equals(other.address, ignoreCase = true) || (identity != null && identity == other.identity)
}

private val OuraBroadcastId = com.lab.ringcollect.oura.protocol.ReferenceProtocolIdentifiers.broadcastId

@SuppressLint("MissingPermission")
internal fun pairedOura(context: Context): List<NearbyOura> =
    context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
        .mapNotNull { device ->
            val name = device.name.orEmpty()
            if (name.contains(com.lab.ringcollect.oura.protocol.ReferenceProtocolIdentifiers.bondedName, ignoreCase = true) || device.uuids.orEmpty().any { it.uuid == OuraService }) {
                NearbyOura(device, name.ifBlank { "参考戒指" }, paired = true)
            } else {
                null
            }
        }

@SuppressLint("MissingPermission")
internal fun scanOura(context: Context) = callbackFlow {
    val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
        ?: error("无法启动蓝牙扫描")
    val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val name = record.deviceName.orEmpty()
            val isOura = name.startsWith(com.lab.ringcollect.oura.protocol.ReferenceProtocolIdentifiers.scanPrefix, ignoreCase = true) ||
                record.getManufacturerSpecificData(690) != null ||
                record.serviceUuids.orEmpty().any { it.uuid == OuraService }
            if (isOura) trySend(NearbyOura(result.device, name.ifBlank { "参考戒指" }))
        }

        override fun onScanFailed(errorCode: Int) {
            close(IllegalStateException("蓝牙扫描失败（$errorCode）"))
        }
    }
    scanner.startScan(callback)
    awaitClose { runCatching { scanner.stopScan(callback) } }
}

@SuppressLint("MissingPermission")
internal suspend fun pairWithAndroid(context: Context, device: BluetoothDevice) {
    if (device.bondState == BluetoothDevice.BOND_BONDED) return
    val bonded = withTimeoutOrNull(60_000) {
        callbackFlow {
            val receiver = object : BroadcastReceiver() {
                @Suppress("DEPRECATION")
                override fun onReceive(context: Context, intent: Intent) {
                    val target = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (target != device) return
                    when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                        BluetoothDevice.BOND_BONDED -> trySend(true)
                        BluetoothDevice.BOND_NONE -> trySend(false)
                    }
                }
            }
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
            try {
                when (device.bondState) {
                    BluetoothDevice.BOND_BONDED -> trySend(true)
                    BluetoothDevice.BOND_NONE -> if (!device.createBond()) trySend(false)
                }
                awaitClose()
            } finally {
                context.unregisterReceiver(receiver)
            }
        }.first()
    }
    check(bonded == true) { "系统蓝牙配对未完成。请把戒指放在充电座上，并确认手机弹出的配对请求。" }
}
