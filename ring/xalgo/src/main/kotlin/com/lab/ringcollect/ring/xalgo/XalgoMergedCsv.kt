package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * XALGO 5 列合并导出（沿用现有标准，契约 §8.1）：
 *
 * ```
 * Datetime,skintemp_C,heatflux_uV,heart_rate,code
 * 09/09/2026 20:44:11,30.89,4376,,0     <- 皮温+热流（历史类型 17），code=0
 * 09/09/2026 20:44:12,,,72,1            <- 心率（历史类型 0），code=1
 * ```
 * `Datetime` 为本地时间 `dd/mm/yyyy hh:mm:ss`；按时间戳升序，稳定排序（同一时刻两类各留一行）；
 * 不属于该行类型的列留空，不前向填充；心率 0 保留为 `0`。
 * 文件名 `<MAC去冒号>_<code>_merged.csv` 由导出层（WP5）负责。
 */
object XalgoMergedCsv {
    const val HEADER = "Datetime,skintemp_C,heatflux_uV,heart_rate,code"

    private val FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")

    /** 类型 17 的一条皮温+热流记录（原始整数）。 */
    class TempRow(val tsUtcSec: Long, val skinCentiC: Int, val heatFluxVoltCenti: Int)

    /** 类型 0 的一条心率记录。 */
    class HrRow(val tsUtcSec: Long, val hr: Int)

    fun render(temps: List<TempRow>, hrs: List<HrRow>, zoneOffsetSeconds: Int): String {
        class Line(val ts: Long, val text: String)
        val lines = ArrayList<Line>(temps.size + hrs.size)
        for (t in temps) {
            lines += Line(t.tsUtcSec, "${dt(t.tsUtcSec, zoneOffsetSeconds)},${fmt2(t.skinCentiC)},${fmtTrim(t.heatFluxVoltCenti)},,0")
        }
        for (h in hrs) {
            lines += Line(h.tsUtcSec, "${dt(h.tsUtcSec, zoneOffsetSeconds)},,,${h.hr},1")
        }
        // sortedBy 是稳定排序：同一时间戳时，先放入的皮温行在前
        val sorted = lines.sortedBy { it.ts }
        val sb = StringBuilder(HEADER).append('\n')
        for (l in sorted) sb.append(l.text).append('\n')
        return sb.toString()
    }

    /**
     * 从标准样本生成：类型 17 = `SKIN_TEMP` 且 `seq == XalgoSeqSlot.SKIN_TEMP_RAW17`，热流取同时刻 `HEAT_FLUX.value`（µV）；
     * 类型 0 = `HR` 且 `seq == XalgoSeqSlot.HR_TYPE0`。其余来源（FEATURE、1 Hz 等）不进这个文件。
     */
    fun fromSamples(samples: List<Sample>, zoneOffsetSeconds: Int): String {
        val flux = samples.filter { it.metric == Metric.HEAT_FLUX }.associateBy { it.tsUtcMs }
        val temps = samples
            .filter { it.metric == Metric.SKIN_TEMP && it.seq == XalgoSeqSlot.SKIN_TEMP_RAW17 }
            .mapNotNull { s ->
                val f = flux[s.tsUtcMs] ?: return@mapNotNull null
                val skin = s.value ?: return@mapNotNull null
                val volt = f.value ?: return@mapNotNull null
                TempRow(Math.floorDiv(s.tsUtcMs, 1000L), Math.round(skin * 100).toInt(), Math.round(volt * 100).toInt())
            }
        val hrs = samples
            .filter { it.metric == Metric.HR && it.seq == XalgoSeqSlot.HR_TYPE0 && it.value != null }
            .map { HrRow(Math.floorDiv(it.tsUtcMs, 1000L), it.value!!.toInt()) }
        return render(temps, hrs, zoneOffsetSeconds)
    }

    private fun dt(tsUtcSec: Long, off: Int): String =
        FMT.format(Instant.ofEpochSecond(tsUtcSec + off).atOffset(ZoneOffset.UTC))

    /** 0.01 单位 → 固定两位小数（30.89）。 */
    private fun fmt2(centi: Int): String = BigDecimal(centi).movePointLeft(2).setScale(2).toPlainString()

    /** 0.01 单位 → 去掉多余的 0（4376、4376.5、4376.25）。 */
    private fun fmtTrim(centi: Int): String {
        val v = BigDecimal(centi).movePointLeft(2).stripTrailingZeros()
        return if (v.scale() < 0) v.setScale(0).toPlainString() else v.toPlainString()
    }
}
