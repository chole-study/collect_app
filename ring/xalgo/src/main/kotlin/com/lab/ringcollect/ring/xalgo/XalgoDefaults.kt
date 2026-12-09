package com.lab.ringcollect.ring.xalgo

/**
 * 默认采集配置（来源：`docs/XALGO_固件需求.md` F10、D4 第 2 项、V1.16 草案 §6.5）。
 * 固件把 HR_1HZ 窗口 TLV 定稿后，换掉 [Hr1HzWindowEncoder] 的实现即可，其余不动。
 */
object XalgoDefaults {

    /** HR_1HZ 离线保存窗口：默认夜间 22:00–08:00（本地时间），D4 第 2 项。 */
    val HR1HZ_WINDOW = Hr1HzWindow(startHour = 22, startMinute = 0, endHour = 8, endMinute = 0, allDay = false)

    /** 自动监测配置：心率 5 分钟、体温 1 分钟（固件需求 F10 的"默认采集配置"）。 */
    val LEGACY23_MONITORING: List<MonitorSetting> = listOf(
        MonitorSetting(MonitorKind.HEART_RATE, 5),
        MonitorSetting(MonitorKind.SKIN_TEMP, 1),
        MonitorSetting(MonitorKind.SPO2, 5),
    )

    val MONITORING: List<MonitorSetting> = listOf(
        MonitorSetting(MonitorKind.HEART_RATE, intervalMinutes = 5),
        MonitorSetting(MonitorKind.SKIN_TEMP, intervalMinutes = 1),
    )
}

/** HR_1HZ 离线保存窗口（本地时间）；[allDay] 为 true 时全天保存（D4：待容量报告再定是否默认开启）。 */
data class Hr1HzWindow(
    val startHour: Int,
    val startMinute: Int,
    val endHour: Int,
    val endMinute: Int,
    val allDay: Boolean,
)

/** 自动监测种类，值 = `02 xx` 的 KEY（V1.15 PDF §2.2.16–2.2.21）。 */
enum class MonitorKind(val key: Int) {
    HEART_RATE(0x10), SPO2(0x11), HRV(0x12), SKIN_TEMP(0x13),
}

/**
 * 一项自动监测设置：`mode=1(定时)`、间隔分钟、可选时间段。
 * 编码：`mode, interval, time_on_off, start_hour, start_min, end_hour, end_min`（7 字节）。
 */
data class MonitorSetting(
    val kind: MonitorKind,
    val intervalMinutes: Int,
    val window: Pair<Pair<Int, Int>, Pair<Int, Int>>? = null,
) {
    init {
        require(intervalMinutes in 1..255) { "monitor interval must fit positive minutes byte" }
        window?.let {
            require(it.first.first in 0..23 && it.second.first in 0..23)
            require(it.first.second in 0..59 && it.second.second in 0..59)
        }
    }

    internal fun encode(): ByteArray {
        val w = LeWriter(7).u8(1).u8(intervalMinutes)
        if (window == null) {
            w.u8(0).u8(0).u8(0).u8(0).u8(0)
        } else {
            w.u8(1).u8(window.first.first).u8(window.first.second).u8(window.second.first).u8(window.second.second)
        }
        return w.toByteArray()
    }
}

/**
 * 把 [Hr1HzWindow] 编码成戒指命令的策略。**固件尚未给出 TLV**（草案 §6.5："具体 TLV 由固件在实现说明中回填"），
 * 默认实现 [PendingFirmware] 不发送任何命令，只在日志里提示；固件定稿后提供真实实现并通过 [XalgoConfig] 注入。
 */
fun interface Hr1HzWindowEncoder {
    /** 返回 `Triple(cmd, key, data)`；返回 null 表示不发送。 */
    fun encode(window: Hr1HzWindow, zoneQ15: Int): Triple<Int, Int, ByteArray>?

    companion object {
        val PendingFirmware: Hr1HzWindowEncoder = Hr1HzWindowEncoder { _, _ -> null }
    }
}
