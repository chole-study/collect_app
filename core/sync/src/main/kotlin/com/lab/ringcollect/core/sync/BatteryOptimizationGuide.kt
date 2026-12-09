package com.lab.ringcollect.core.sync

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * 后台保活引导（D9 #1，供界面 WP6b 使用）：
 * - 本 App 与采集版 Oura（`com.ouraring.oura`）都需要加入"电池优化白名单"，否则息屏后蓝牙同步会被系统杀掉；
 * - 国产系统还要额外开"自启动/后台运行"，按品牌给出步骤（[BackgroundKeepAliveGuide]）。
 */
class BatteryOptimizationGuide(private val context: Context) {

    private val powerManager: PowerManager
        get() = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    /** 指定包是否已在电池优化白名单里。 */
    fun isIgnoringOptimizations(packageName: String = context.packageName): Boolean =
        powerManager.isIgnoringBatteryOptimizations(packageName)

    fun isOuraIgnoringOptimizations(): Boolean = isIgnoringOptimizations(OURA_PACKAGE)

    /** 直接弹出系统对话框，请求本 App 加入白名单（需要 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）。 */
    @SuppressLint("BatteryLife")
    fun requestIgnoreIntent(): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 打开系统"电池优化"总列表（采集版 Oura 只能在这里手动设置，第三方 App 无法替它申请）。 */
    fun optimizationSettingsIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 本机品牌对应的设置步骤（中文，每条一步）。 */
    fun stepsForThisDevice(): List<String> = BackgroundKeepAliveGuide.stepsFor(Build.MANUFACTURER)

    companion object {
        const val OURA_PACKAGE = "com.ouraring.oura"
    }
}

object BackgroundKeepAliveGuide {
    /** 品牌名不区分大小写；未识别的按原生 Android 处理。 */
    fun stepsFor(manufacturer: String): List<String> {
        val m = manufacturer.lowercase()
        val brandSteps = when {
            m.containsAny("xiaomi", "redmi", "poco") -> listOf(
                "设置 → 应用设置 → 应用管理 → 找到本 App 和配套采集 → 开启「自启动」。",
                "同一页面 → 省电策略 → 选「无限制」。",
                "打开多任务界面，长按本 App 和配套采集 的卡片，点「锁定」，防止被一键清理。",
            )
            m.containsAny("huawei", "honor") -> listOf(
                "设置 → 应用和服务 → 应用启动管理 → 关闭本 App 和配套采集 的「自动管理」，手动打开「自启动」「关联启动」「后台活动」三项。",
                "设置 → 电池 → 把本 App 和配套采集 的耗电限制设为「不受限制」（不同机型菜单名称略有差异）。",
                "多任务界面下拉两个 App 的卡片锁定。",
            )
            m.containsAny("oppo", "realme", "oneplus") -> listOf(
                "设置 → 应用管理 → 本 App 和配套采集 → 耗电管理 → 允许后台运行、允许自动启动。",
                "设置 → 电池 → 更多设置 → 关闭「睡眠待机优化」。",
                "多任务界面锁定两个 App。",
            )
            m.containsAny("vivo", "iqoo") -> listOf(
                "设置 → 电池 → 后台高耗电 → 允许本 App 和配套采集。",
                "i 管家 → 应用管理 → 权限管理 → 自启动 → 打开两个 App。",
                "多任务界面锁定两个 App。",
            )
            m.containsAny("samsung") -> listOf(
                "设置 → 电池 → 后台使用限制 → 把本 App 和配套采集 从「休眠应用」「深度休眠应用」中移除。",
                "设置 → 应用程序 → 本 App /配套采集 → 电池 → 选「不受限制」。",
            )
            else -> emptyList()
        }
        val common = listOf(
            "在系统弹窗里允许本 App 忽略电池优化（或：设置 → 电池 → 电池优化 → 所有应用 → 本 App /配套采集 → 不优化）。",
            "保持蓝牙开启；不要使用「一键清理/内存加速」类功能清除后台。",
        )
        return brandSteps + common
    }

    private fun String.containsAny(vararg keys: String) = keys.any { contains(it) }
}
