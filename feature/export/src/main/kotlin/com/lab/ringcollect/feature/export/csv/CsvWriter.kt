package com.lab.ringcollect.feature.export.csv

import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** UTF-8 带 BOM，RFC 4180 风格（契约 §8）。 */
class CsvWriter(
    output: OutputStream,
    private val zoneId: ZoneId,
) : AutoCloseable {

    private val writer = BufferedWriter(OutputStreamWriter(output, StandardCharsets.UTF_8))

  init {
        writer.write('\uFEFF'.code)
    }

    var recordCount: Int = 0
        private set

    fun writeRow(columns: List<String?>) {
        writer.write(columns.joinToString(",") { escape(it ?: "") })
        writer.write('\n'.code)
        recordCount++
    }

    fun writeHeader(vararg columns: String) = writeRow(columns.toList())

    fun tsUtc(tsMs: Long): String =
        DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(tsMs))

    fun tsLocal(tsMs: Long): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
            .withZone(zoneId)
            .format(Instant.ofEpochMilli(tsMs))

    private fun escape(value: String): String {
        if (value.none { it == ',' || it == '"' || it == '\n' || it == '\r' }) return value
        return "\"${value.replace("\"", "\"\"")}\""
    }

    override fun close() {
        writer.flush()
    }
}
