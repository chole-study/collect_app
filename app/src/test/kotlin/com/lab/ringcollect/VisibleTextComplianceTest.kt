package com.lab.ringcollect

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * D11/D13 + PRD A9：界面上不出现 Oura / XALGO 字样，也不出现分析结果类词语。
 *
 * 扫描 app/src/main 全部非协议源码字面量与资源文本（含数组、复数、可见属性）。
 * 通知另扫标题、正文和通道名（含同步、保活、导入提醒和采集提醒）。
 * `AndroidManifest.xml` 里的采集版权限 / 包名是契约要求，不属于可见文字，不扫。
 */
class VisibleTextComplianceTest {

    private val mainDir = File("src/main").takeIf { it.isDirectory } ?: File("app/src/main")

    private val brand = Regex("oura|xalgo", RegexOption.IGNORE_CASE)

    // 采集工具不给被试看分析结果（D11）。出现这些词说明有人把指标 / 评分塞回了界面。
    private val analysis = listOf("睡眠分期", "深睡", "浅睡", "REM", "评分", "得分", "准备度", "恢复度", "排卵日预测", "预测")

    private fun resStrings(): List<Pair<String, String>> = File(mainDir, "res").walkTopDown()
        .filter { it.isFile && it.extension == "xml" }.flatMap { file ->
            val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val doc = factory.newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("*")
            buildList {
                for (index in 0 until nodes.length) {
                    val element = nodes.item(index) as org.w3c.dom.Element
                    if (file.parentFile.name.startsWith("values") && element.tagName in setOf("string", "plurals", "string-array"))
                        add(element.getAttribute("name") to element.textContent)
                    for (attribute in listOf("android:text", "android:hint", "android:contentDescription", "android:title")) {
                        val value = element.getAttribute(attribute)
                        if (value.isNotBlank() && !value.startsWith("@")) add(file.name to value)
                    }
                }
            }
        }.toList()

    // Exact allowlist: wire discovery identifiers only. UI/connection/export code is always scanned.
    private val protocolAllowlist = setOf("kotlin/com/lab/ringcollect/oura/protocol/ReferenceProtocolIdentifiers.kt")

    private fun uiLiterals(): List<Pair<String, String>> = mainDir.walkTopDown()
        .filter { it.isFile && it.extension in setOf("kt", "java") && it.relativeTo(mainDir).invariantSeparatorsPath !in protocolAllowlist }
        .flatMap { file -> sourceLiterals(file.readText()).map { file.relativeTo(mainDir).path to it } }.toList()

    /** Lexer skips comments but handles escaped strings and multiline Kotlin/Java text blocks. */
    private fun sourceLiterals(source: String): List<String> {
        val values = mutableListOf<String>()
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).takeIf { it >= 0 } ?: source.length
                source.startsWith("/*", i) -> {
                    i += 2; var depth = 1
                    while (i < source.length && depth > 0) {
                        when {
                            source.startsWith("/*", i) -> { depth++; i += 2 }
                            source.startsWith("*/", i) -> { depth--; i += 2 }
                            else -> i++
                        }
                    }
                }
                source[i] == '"' -> {
                    val triple = source.startsWith("\"\"\"", i)
                    val delimiter = if (triple) "\"\"\"" else "\""
                    i += delimiter.length
                    val value = StringBuilder()
                    while (i < source.length && !source.startsWith(delimiter, i)) {
                        if (!triple && source[i] == '\\' && i + 1 < source.length) {
                            if (source[i + 1] == 'u' && i + 5 < source.length) {
                                val code = source.substring(i + 2, i + 6).toIntOrNull(16)
                                if (code != null) { value.append(code.toChar()); i += 6; continue }
                            }
                            value.append(source[i + 1]); i += 2
                        } else value.append(source[i++])
                    }
                    i += delimiter.length; values += value.toString()
                }
                else -> i++
            }
        }
        return values
    }

    @Test fun checkerCoversConnectionViewmodelsAndMultilineEscapedLiterals() {
        assertTrue(uiLiterals().any { it.first.contains("oura/OuraDirectExport.kt") })
        assertTrue(uiLiterals().any { it.first.contains("viewmodel/") })
        assertEquals(1, protocolAllowlist.size)
        assertTrue(protocolAllowlist.all { File(mainDir, it).isFile })
        val source = "/* ignored */ val first = \"Ou" + "ra\"; val second = \"\"\"XALGO\nraw\"\"\"; // ignored"
        assertEquals(2, sourceLiterals(source).count { brand.containsMatchIn(it) })
        assertEquals(listOf("Oura"), sourceLiterals("val x = \"\\u004fura\""))
    }

    @Test
    fun resourcesHaveNoBrandNamesOrAnalysisWords() {
        val all = resStrings()
        assertTrue(all.isNotEmpty(), "没有扫到任何字符串资源，路径可能不对")
        val bad = all.filter { (name, text) -> brand.containsMatchIn(name) || brand.containsMatchIn(text) || analysis.any { it in text } }
        assertTrue(bad.isEmpty(), "字符串资源含禁用字样：$bad")
    }

    @Test
    fun uiSourceLiteralsHaveNoBrandNames() {
        val all = uiLiterals()
        assertTrue(all.isNotEmpty(), "没有扫到任何界面字面量，路径可能不对")
        val bad = all.filter { (_, text) -> brand.containsMatchIn(text) }
        assertTrue(bad.isEmpty(), "界面源码字面量含品牌名：$bad")
    }

    @Test
    fun noModuleScreenShowsAnalysisResults() {
        val bad = uiLiterals().filter { (_, text) -> analysis.any { it in text } }
        assertTrue(bad.isEmpty(), "界面源码字面量含分析结果类词语：$bad")
    }

    @Test
    fun checkerRejectsBrandWordsInNotificationCopy() {
        val caught = violations(
            listOf(
                "title" to "Oura 需要同步",
                "body" to "请打开 XALGO",
                "channel" to "oura 同步",
            ),
        )
        assertEquals(listOf("title", "body", "channel"), caught.map { it.first })
        assertTrue(violations(listOf("title" to "配套采集需要同步", "channel" to "记录提醒")).isEmpty())
    }

    @Test
    fun notificationTitlesBodiesAndChannelNamesHaveNoBrandWords() {
        val copies = notificationCopies()
        assertTrue(copies.any { it.second == "记录提醒" }, "没有扫到采集提醒通道名")
        assertTrue(copies.any { it.second == "同步提醒" }, "没有扫到同步提醒通道名")
        assertTrue(copies.any { it.second.contains("准备睡觉") }, "没有扫到就寝提醒文案")
        assertTrue(copies.any { it.second == "配套采集需要同步" }, "没有扫到配套采集提醒标题")
        val bad = violations(copies)
        assertTrue(bad.isEmpty(), "通知标题、正文或通道名含品牌词：$bad")
    }

    private fun violations(copies: List<Pair<String, String>>): List<Pair<String, String>> =
        copies.filter { (_, text) -> brand.containsMatchIn(text) }

    private fun notificationCopies(): List<Pair<String, String>> {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val out = mutableListOf<Pair<String, String>>()
        listOf("app/src/main", "core/sync/src/main", "core/model/src/main").forEach { rel ->
            val dir = File(root, rel)
            if (!dir.isDirectory) return@forEach
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                val lines = file.readLines()
                val watchesNotifications = lines.any {
                    "NotificationChannel" in it || "StaleReminder" in it || "setContentTitle" in it || "OURA_NOT_SYNCED(" in it
                }
                if (!watchesNotifications) return@forEach
                lines.forEach { raw ->
                    val line = raw.trim()
                    if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) return@forEach
                    val quotes = Regex(""""((?:\\.|[^"\\])*)"""").findAll(line).map { it.groupValues[1] }.toList()
                    val channel = Regex("""NotificationChannel\(\s*[^,]+,\s*"((?:\\.|[^"\\])*)"""").find(line)
                    when {
                        channel != null -> out += "${file.name}:channel" to channel.groupValues[1]
                        "StaleReminder(" in line && quotes.size >= 2 -> {
                            out += "${file.name}:title" to quotes[1]
                            if (quotes.size >= 3) out += "${file.name}:body" to quotes[2]
                        }
                        ".setContentTitle(" in line && quotes.isNotEmpty() -> out += "${file.name}:title" to quotes[0]
                        ".setContentText(" in line && quotes.isNotEmpty() -> out += "${file.name}:body" to quotes[0]
                        "description =" in line && quotes.isNotEmpty() -> out += "${file.name}:channel" to quotes[0]
                        "OURA_NOT_SYNCED(" in line && quotes.isNotEmpty() -> out += "${file.name}:body" to quotes[0]
                        "foregroundNotification" in line && quotes.isNotEmpty() -> out += "${file.name}:body" to quotes[0]
                    }
                }
            }
        }
        resStrings().filter { (name, _) -> name.startsWith("notify_") }.forEach { (name, text) ->
            val role = if (name.endsWith("_title")) "title" else "body"
            out += "res:$name:$role" to text
        }
        return out
    }
}
