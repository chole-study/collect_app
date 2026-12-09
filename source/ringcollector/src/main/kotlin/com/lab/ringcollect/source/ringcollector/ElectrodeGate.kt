package com.lab.ringcollect.source.ringcollector

/** 固件上报的电极贴合等级。绿、黄算贴好；红、脱落、未知不算。 */
enum class ElectrodeLevel {
    UNKNOWN,
    GREEN,
    YELLOW,
    RED,
    DETACHED,
}

data class ElectrodeChannel(
    val name: String,
    val level: ElectrodeLevel,
    /** 为 true 时，这一路必须是绿或黄，采集才允许开始。 */
    val required: Boolean = true,
)

data class ElectrodeReport(
    val fitCheckCompleted: Boolean,
    val channels: List<ElectrodeChannel>,
)

enum class ElectrodeBlock {
    FIT_CHECK_INCOMPLETE,
    NO_READING,
    NOT_CONFIRMED,
}

data class ElectrodeGate(
    val allowed: Boolean,
    val block: ElectrodeBlock? = null,
    val message: String = "",
    val confirmedChannels: List<String> = emptyList(),
) {
    companion object {
        fun evaluate(report: ElectrodeReport): ElectrodeGate {
            if (!report.fitCheckCompleted) {
                return blocked(ElectrodeBlock.FIT_CHECK_INCOMPLETE, "请先完成电极贴合检测")
            }
            if (report.channels.isEmpty() || report.channels.all { it.level == ElectrodeLevel.UNKNOWN }) {
                return blocked(ElectrodeBlock.NO_READING, "未收到电极帧")
            }
            val required = report.channels.filter { it.required }
            val watched = required.ifEmpty { report.channels }
            val confirmed = watched.filter { it.level == ElectrodeLevel.GREEN || it.level == ElectrodeLevel.YELLOW }
            val passed = if (required.isEmpty()) confirmed.isNotEmpty() else confirmed.size == watched.size
            if (!passed) {
                val names = watched
                    .filter { it.level != ElectrodeLevel.GREEN && it.level != ElectrodeLevel.YELLOW }
                    .joinToString("、") { it.name }
                return blocked(ElectrodeBlock.NOT_CONFIRMED, "电极没贴好：$names")
            }
            return ElectrodeGate(allowed = true, confirmedChannels = confirmed.map { it.name })
        }

        private fun blocked(block: ElectrodeBlock, message: String) = ElectrodeGate(
            allowed = false,
            block = block,
            message = message,
        )
    }
}
