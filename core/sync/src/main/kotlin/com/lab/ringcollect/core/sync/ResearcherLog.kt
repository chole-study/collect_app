package com.lab.ringcollect.core.sync

import com.lab.ringcollect.ring.xalgo.XalgoDiagnostics
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.withLock
import timber.log.Timber

/**
 * 研究员日志（D9 #1）：给研究员排查问题用的结构化文本，**不给被试看**。
 *
 * 写入规则（契约 §14）：不得出现 auth_id、密钥、令牌、被试个人信息、原始载荷。
 * 实现会兜底把 32 位以上的连续十六进制串替换为 `***`，但调用方仍应自觉只传脱敏字段。
 */
interface ResearcherLog {
    fun info(tag: String, message: String, fields: Map<String, String> = emptyMap())
    fun warn(tag: String, message: String, fields: Map<String, String> = emptyMap())
}

/** 日志字段脱敏与单行化。 */
internal object LogSanitizer {
    private val longHex = Regex("[0-9A-Fa-f]{32,}")

    fun clean(raw: String): String =
        longHex.replace(raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' '), "***")

    /** MAC 只保留末两段，如 `**:**:**:DD:EE:FF`。 */
    fun maskMac(mac: String): String {
        val parts = mac.split(':')
        return if (parts.size == 6) "**:**:**:" + parts.takeLast(3).joinToString(":") else "**"
    }
}

/** 日志文件：`<dir>/researcher_yyyyMMdd.log`（UTC 日期），保留最近 [keepDays] 天。 */
@Singleton
class FileResearcherLog(
    private val dir: File,
    private val nowMs: () -> Long,
    private val keepDays: Int,
) : ResearcherLog {

    @Inject
    constructor(
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
    ) : this(File(context.filesDir, "researcher_log"), { System.currentTimeMillis() }, 30)

    private val lock = ReentrantLock()
    private val stamp: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT
    private val dayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)
    private var lastPruneDay: String? = null

    override fun info(tag: String, message: String, fields: Map<String, String>) = write("INFO", tag, message, fields)

    override fun warn(tag: String, message: String, fields: Map<String, String>) = write("WARN", tag, message, fields)

    private fun write(level: String, tag: String, message: String, fields: Map<String, String>) {
        val now = nowMs()
        val line = buildString {
            append(stamp.format(Instant.ofEpochMilli(now)))
            append('\t').append(level)
            append('\t').append(LogSanitizer.clean(tag))
            append('\t').append(LogSanitizer.clean(message))
            for ((k, v) in fields) {
                append('\t').append(LogSanitizer.clean(k)).append('=').append(LogSanitizer.clean(v))
            }
            append('\n')
        }
        if (level == "WARN") Timber.w("researcher %s: %s", tag, LogSanitizer.clean(message))
        try {
            lock.withLock {
                dir.mkdirs()
                val day = dayFormat.format(Instant.ofEpochMilli(now))
                File(dir, "researcher_$day.log").appendText(line, Charsets.UTF_8)
                if (lastPruneDay != day) {
                    lastPruneDay = day
                    prune()
                }
            }
        } catch (e: Exception) {
            // 日志写失败不能影响同步
            Timber.w("researcher log write failed: %s", e.javaClass.simpleName)
        }
    }

    private fun prune() {
        val files = dir.listFiles { f -> f.name.startsWith("researcher_") && f.name.endsWith(".log") } ?: return
        val sorted = files.sortedBy { it.name }
        val excess = sorted.size - keepDays
        if (excess > 0) sorted.take(excess).forEach { it.delete() }
    }
}

/** 测试与预览用的内存实现。 */
class InMemoryResearcherLog : ResearcherLog {
    data class Entry(val level: String, val tag: String, val message: String, val fields: Map<String, String>)

    private val lock = Any()
    private val _entries = mutableListOf<Entry>()
    val entries: List<Entry> get() = synchronized(lock) { _entries.toList() }

    override fun info(tag: String, message: String, fields: Map<String, String>) = add("INFO", tag, message, fields)

    override fun warn(tag: String, message: String, fields: Map<String, String>) = add("WARN", tag, message, fields)

    private fun add(level: String, tag: String, message: String, fields: Map<String, String>) {
        synchronized(lock) {
            _entries += Entry(
                level,
                LogSanitizer.clean(tag),
                LogSanitizer.clean(message),
                fields.mapKeys { LogSanitizer.clean(it.key) }.mapValues { LogSanitizer.clean(it.value) },
            )
        }
    }
}

/** 把 XALGO 适配器的诊断事件（D8：FEATURE 包头识别结果等）写入研究员日志。 */
class ResearcherXalgoDiagnostics(private val log: ResearcherLog) : XalgoDiagnostics {
    override fun onEvent(event: com.lab.ringcollect.ring.xalgo.XalgoEvent) {
        val tag = "xalgo:${event.code}"
        if (event.warning) log.warn(tag, event.message, event.fields) else log.info(tag, event.message, event.fields)
    }
}
