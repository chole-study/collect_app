package com.lab.ringcollect.source.ouracapture.parse.parsed

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.source.ouracapture.parse.TestCaptureFileReader
import com.lab.ringcollect.source.ouracapture.parse.ref
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ParsedOutputParserTest {
    @Test
    fun `maps ibi block to HR and IBI samples`() {
        val link = """
            input_file	concat_a.bin
            output_file	output_a.bin
            blocks	ibi_and_amplitude_event
            frame_count	1

            ibi_and_amplitude_event {
              timestamp: 1700000000000
              hr_bpm: 72.0
              ibi_ms: 833.0
              amplitude: 120.0
            }
        """.trimIndent()
        val reader = TestCaptureFileReader(mutableMapOf())
        val file = ref("device/codex_parsed/parse_link_1700000000000_abcd.txt")
        reader.registerLatest(file.relativePath, file, link.toByteArray())
        val parsed = ParsedOutputParser(reader).parse(file, null)
        assertEquals(2, parsed.samples.size)
        assertTrue(parsed.samples.any { it.metric == Metric.HR && it.value == 72.0 })
        assertTrue(parsed.samples.any { it.metric == Metric.IBI && it.value == 833.0 })
        val again = ParsedOutputParser(reader).parse(file, null)
        assertEquals(parsed.samples, again.samples)
    }

    @Test
    fun `missing text body notes output kept in capture`() {
        val link = "input_file\ta\noutput_file\tb.bin\nblocks\tmotion_event\n"
        val reader = TestCaptureFileReader(mutableMapOf())
        val file = ref("device/codex_parsed/parse_link_1_deadbeef.txt")
        reader.registerLatest(file.relativePath, file, link.toByteArray())
        val parsed = ParsedOutputParser(reader).parse(file, null)
        assertTrue(parsed.samples.isEmpty())
        assertTrue(parsed.warnings.any { it.contains("output_file kept") })
    }

    @Test
    fun `does not read binary output_file`() {
        val link = """
            input_file	a.bin
            output_file	b.bin
            blocks	ibi_and_amplitude_event
        """.trimIndent()
        val reader = TestCaptureFileReader(mutableMapOf())
        val out = ref("device/codex_parsed/b.bin")
        reader.put(out, byteArrayOf(0, 1, 2, 3, 4, 5))
        val file = ref("device/codex_parsed/parse_link_2_deadbeef.txt")
        reader.registerLatest(file.relativePath, file, link.toByteArray())
        val parsed = ParsedOutputParser(reader).parse(file, null)
        assertTrue(parsed.samples.isEmpty())
    }
}
