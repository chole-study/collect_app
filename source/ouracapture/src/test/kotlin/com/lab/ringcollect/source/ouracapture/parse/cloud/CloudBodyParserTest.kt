package com.lab.ringcollect.source.ouracapture.parse.cloud

import com.lab.ringcollect.source.ouracapture.parse.TestCaptureFileReader
import com.lab.ringcollect.source.ouracapture.parse.ref
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloudBodyParserTest {
    @Test
    fun `reproductive JSON produces no samples or warnings`() {
        val reader = TestCaptureFileReader(mutableMapOf())
        val file = ref("device/codex_cloud/documents_reproductivecycleprediction.json")
        val json = """{"prediction":{"next_period_date":"2026-12-01"}}"""
        reader.registerLatest(file.relativePath, file, json.toByteArray())
        val parsed = CloudBodyParser(reader).parse(file, null)
        assertTrue(parsed.samples.isEmpty())
        assertTrue(parsed.warnings.isEmpty())
    }

    @Test
    fun `missing series is normal not error`() {
        val reader = TestCaptureFileReader(mutableMapOf())
        val file = ref("device/codex_cloud/misc.json")
        reader.registerLatest(file.relativePath, file, """{"foo":1}""".toByteArray())
        val parsed = CloudBodyParser(reader).parse(file, null)
        assertEquals(0, parsed.samples.size)
        assertTrue(parsed.warnings.isEmpty())
    }
}
