package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.XalgoMergedCsvFormat
import com.lab.ringcollect.core.model.XalgoMergedRow
import com.lab.ringcollect.feature.export.csv.CsvWriter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 从 XALGO 设备样本生成契约 §8.1 5 列合并 CSV（greentag 标准）。
 */
object XalgoMergedCsvBuilder {

    private val localDt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")

    fun rowsFromSamples(samples: List<SampleEntity>): List<XalgoMergedRow> = buildList {
        for (s in samples.sortedBy { it.tsUtcMs }) {
            when (s.metric) {
                Metric.SKIN_TEMP -> add(
                    XalgoMergedRow(s.tsUtcMs, s.value, null, null, 0),
                )
                Metric.HEAT_FLUX -> add(
                    XalgoMergedRow(s.tsUtcMs, null, s.value, null, 0),
                )
                Metric.HR -> add(
                    XalgoMergedRow(s.tsUtcMs, null, null, s.value, 1),
                )
                else -> Unit
            }
        }
    }

    fun writeCsv(rows: List<XalgoMergedRow>, zoneId: ZoneId, sink: Appendable) {
        val writer = object {
            fun row(cols: List<String?>) {
                sink.append(cols.joinToString(",") { escape(it ?: "") })
                sink.append('\n')
            }
        }
        sink.append('\uFEFF') // BOM
        writer.row(XalgoMergedCsvFormat.HEADER.split(","))
        for (r in rows) {
            val dt = localDt.format(Instant.ofEpochMilli(r.tsUtcMs).atZone(zoneId))
            writer.row(
                listOf(
                    dt,
                    r.skinTempC?.toString(),
                    r.heatFluxUv?.toString(),
                    r.heartRate?.toString(),
                    r.code.toString(),
                ),
            )
        }
    }

    private fun escape(v: String): String {
        if (v.none { it == ',' || it == '"' }) return v
        return "\"${v.replace("\"", "\"\"")}\""
    }
}
