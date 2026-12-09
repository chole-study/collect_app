package com.lab.ringcollect.core.ble

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * 蓝牙与通知权限检查，给界面（WP6）用。minSdk 32：只有 Android 12+ 的 `BLUETOOTH_SCAN`（neverForLocation）/`BLUETOOTH_CONNECT`，
 * 不需要位置权限，也不处理 Android 11 及以下。
 */
class PermissionChecker(private val context: Context) {

    fun hasScan(): Boolean = granted(Manifest.permission.BLUETOOTH_SCAN)

    fun hasConnect(): Boolean = granted(Manifest.permission.BLUETOOTH_CONNECT)

    /** Android 13+ 才需要运行时授权；更低版本恒为 true。 */
    fun hasNotifications(): Boolean =
        Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)

    /** 蓝牙功能所需的权限是否齐全。 */
    fun hasBluetoothPermissions(): Boolean = hasScan() && hasConnect()

    /** 需要向用户申请但还没授权的运行时权限（蓝牙 + 通知）。 */
    fun missingPermissions(): List<String> = buildList {
        if (!hasScan()) add(Manifest.permission.BLUETOOTH_SCAN)
        if (!hasConnect()) add(Manifest.permission.BLUETOOTH_CONNECT)
        if (!hasNotifications()) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun isBluetoothEnabled(): Boolean =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        /** 供界面一次性申请：蓝牙 + 通知（通知在 Android 13 以下系统会忽略）。 */
        val RUNTIME_PERMISSIONS: Array<String> = arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }
}
