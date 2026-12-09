package com.lab.ringcollect.source.ouracapture.parse.parsed

import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.core.model.CaptureParser
import com.lab.ringcollect.core.model.ParsedCapture
import com.lab.ringcollect.source.ouracapture.parse.CaptureFileReader
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `device/codex_parsed/parse_link_*.txt` 人读文本 → `sample`。
 * 同名 `output_file` 二进制 protobuf 仅随采集文件原样入库/导出，不做 wire 解码（套件未提供 schema）。
 */
@Singleton
class ParsedOutputParser @Inject constructor(
    private val files: CaptureFileReader,
) : CaptureParser {
    override val version: String = "0.1.0"

    override fun accepts(relativePath: String): Boolean =
        relativePath.startsWith("device/codex_parsed/parse_link_") && relativePath.endsWith(".txt")

    override fun parse(file: CaptureFileRef, previous: CaptureFileRef?): ParsedCapture {
        val warnings = mutableListOf<String>()
        val fullText = files.readBytes(file).decodeToString()
        val header = ParseLinkHeader.parse(fullText)
        val body = ParseLinkHeader.bodyText(fullText, header.headerLineCount)
        val linkKey = "${file.relativePath}@v${file.version}"
        val blocks = OuraTextEventParser.parse(body)
        if (blocks.isEmpty() && header.blocks.isNotEmpty() && body.isBlank()) {
            warnings += "parse_link has no text body; output_file kept in capture only"
        }
        val (samples, mapWarnings) = ParserSampleMapper.map(file.deviceId, blocks, linkKey)
        warnings += mapWarnings
        return ParsedCapture(samples = samples, warnings = warnings)
    }
}
