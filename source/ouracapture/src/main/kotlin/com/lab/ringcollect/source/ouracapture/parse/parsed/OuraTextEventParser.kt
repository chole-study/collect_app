package com.lab.ringcollect.source.ouracapture.parse.parsed

/**
 * 解析采集版 RingEventParser 的**人读文本**（parse_link / output 中的 protobuf text）。
 * 格式：`event_name {` 或独立字段行 `field: value`，重复字段可多次出现或 `[a, b]`。
 */
internal object OuraTextEventParser {
    data class Block(val name: String, val fields: Map<String, List<String>>)

    private val blockStart = Regex("^([a-z][a-z0-9_]*)\\s*\\{?\\s*$")
    private val fieldLine = Regex("^([a-z][a-z0-9_]*):\\s*(.+)$")
    private val listValue = Regex("^\\[(.*)]$")

    fun parse(text: String): List<Block> {
        val blocks = mutableListOf<Block>()
        var currentName: String? = null
        val fields = linkedMapOf<String, MutableList<String>>()

        fun flush() {
            val name = currentName ?: return
            if (fields.isNotEmpty()) blocks += Block(name, fields.mapValues { it.value.toList() })
            currentName = null
            fields.clear()
        }

        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            if (line == "}") {
                flush()
                continue
            }
            val headerMatch = blockStart.matchEntire(line)
            if (headerMatch != null) {
                flush()
                currentName = headerMatch.groupValues[1]
                continue
            }
            val fieldMatch = fieldLine.matchEntire(line) ?: continue
            val key = fieldMatch.groupValues[1]
            val rawVal = fieldMatch.groupValues[2].trim()
            val values = expandValue(rawVal)
            val list = fields.getOrPut(key) { mutableListOf() }
            list += values
            if (currentName == null && key == "timestamp" && values.firstOrNull()?.length == 13) {
                currentName = "anonymous_event"
            }
        }
        flush()
        return mergeFieldOnlyBlocks(blocks, text)
    }

    private fun mergeFieldOnlyBlocks(blocks: List<Block>, text: String): List<Block> {
        if (blocks.isNotEmpty()) return blocks
        val fields = linkedMapOf<String, MutableList<String>>()
        for (raw in text.lines()) {
            val line = raw.trim()
            val m = fieldLine.matchEntire(line) ?: continue
            val key = m.groupValues[1]
            fields.getOrPut(key) { mutableListOf() } += expandValue(m.groupValues[2].trim())
        }
        if (fields.isEmpty()) return emptyList()
        return listOf(Block("embedded_fields", fields.mapValues { it.value.toList() }))
    }

    private fun expandValue(raw: String): List<String> {
        val list = listValue.matchEntire(raw)
        if (list != null) {
            val inner = list.groupValues[1].trim()
            if (inner.isEmpty()) return emptyList()
            return inner.split(',').map { it.trim().trim('"') }.filter { it.isNotEmpty() }
        }
        return listOf(raw.trim('"'))
    }
}

internal object ParseLinkHeader {
    data class Info(
        val inputFile: String?,
        val outputFile: String?,
        val blocks: List<String>,
        val headerLineCount: Int,
    )

    private val headerField = Regex("^([a-z][a-z0-9_]*)\\t(.+)$")

    fun parse(text: String): Info {
        var input: String? = null
        var output: String? = null
        var blocks = ""
        var lineCount = 0
        for (line in text.lineSequence()) {
            val m = headerField.matchEntire(line) ?: break
            lineCount++
            when (m.groupValues[1]) {
                "input_file" -> input = m.groupValues[2].trim()
                "output_file" -> output = m.groupValues[2].trim()
                "blocks" -> blocks = m.groupValues[2].trim()
            }
        }
        val blockList = blocks.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return Info(input, output, blockList, lineCount)
    }

    fun bodyText(fullText: String, headerLines: Int): String =
        fullText.lineSequence().drop(headerLines).joinToString("\n")
}
