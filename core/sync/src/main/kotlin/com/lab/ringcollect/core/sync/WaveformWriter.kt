package com.lab.ringcollect.core.sync

import android.content.Context
import android.util.AtomicFile
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.WaveformChunk
import com.lab.ringcollect.core.model.WaveformKind
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/** 一个波形文件在本次追加后的元数据增量，由编排层在落库事务里 upsert 到 `waveform_file`。 */
data class WaveformFileUpdate(
    val deviceId: Long,
    val kind: WaveformKind,
    /** 相对 `filesDir` 的路径（导出器按此读取）。 */
    val path: String,
    val firstHostUtcMs: Long,
    val lastHostUtcMs: Long,
    val addedRecords: Int,
    /** 追加后的文件实际大小。 */
    val fileBytes: Long,
    val enrollmentId: Long = 0,
)

/**
 * 高频波形按 UTC 小时滚动写文件（契约 §5.3）：
 * `waveform/<ring>/<deviceId>/<kind>/<yyyyMMdd_HH>.bin`，记录格式 `u64 host_utc_ms LE | u32 len LE | payload`。
 *
 * 顺序要求：**先写文件并 fsync，再进数据库事务，最后才确认戒指**（原则 1、2）。
 * 已知限制：事务失败后同一批会被戒指重发，波形文件里会出现重复记录（读取方按 host_utc_ms+payload 去重即可）。
 */
@Singleton
class WaveformWriter @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val filesRoot: File = context.filesDir
    internal val pendingDirectory: File get() = File(filesRoot, "stream_pending").also {
        require(it.canonicalPath.startsWith(filesRoot.canonicalPath + File.separator)) { "Stream journal outside private files" }
    }
    private val hourFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HH").withZone(ZoneOffset.UTC)
    private val lock = Any()

    /** Test seam for a crash after durable bytes but before the journal records file metadata. */
    internal var afterDurableWrite: () -> Unit = {}

    fun append(chunks: List<WaveformChunk>, enrollmentId: Long = 0, streamBatchToken: String? = null): List<WaveformFileUpdate> {
        require(streamBatchToken == null || streamBatchToken.matches(Regex("[a-f0-9-]{36}")))
        require(enrollmentId > 0) { "Waveform enrollment required" }
        if (chunks.isEmpty()) return emptyList()
        val groups = chunks.groupBy { Triple(it.deviceId, it.kind, hourName(it.hostUtcMs)) }
        val updates = ArrayList<WaveformFileUpdate>(groups.size)
        synchronized(lock) {
            for ((key, items) in groups) {
                val (deviceId, kind, hour) = key
                val relPath = "waveform/$enrollmentId/${ringDir(kind)}/$deviceId/${kind.name.lowercase()}/${hour}_${streamBatchToken ?: UUID.randomUUID()}.bin"
                val file = File(filesRoot, relPath)
                file.parentFile?.mkdirs()
                val buf = ByteBuffer.allocate(items.sumOf { 12 + it.payload.size }).order(ByteOrder.LITTLE_ENDIAN)
                for (c in items) {
                    buf.putLong(c.hostUtcMs)
                    buf.putInt(c.payload.size)
                    buf.put(c.payload)
                }
                val bytes = buf.array().copyOf(buf.position())
                if (streamBatchToken == null) check(!file.exists())
                // Stream token is durable in the WAL before any bytes: reuse a complete orphan,
                // or atomically repair a crash-truncated file using the authoritative journal.
                if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
                    val atomic = AtomicFile(file)
                    val out = atomic.startWrite()
                    try {
                        out.write(bytes); out.flush(); atomic.finishWrite(out)
                    } catch (t: Throwable) { atomic.failWrite(out); throw t }
                }
                afterDurableWrite()
                updates += WaveformFileUpdate(
                    deviceId = deviceId,
                    kind = kind,
                    path = relPath,
                    firstHostUtcMs = items.minOf { it.hostUtcMs },
                    lastHostUtcMs = items.maxOf { it.hostUtcMs },
                    addedRecords = items.size,
                    fileBytes = file.length(),
                    enrollmentId = enrollmentId,
                )
            }
        }
        return updates
    }

    private fun hourName(hostUtcMs: Long): String = hourFormat.format(Instant.ofEpochMilli(hostUtcMs))

    private fun ringDir(kind: WaveformKind): String = when (kind) {
        WaveformKind.OURA_CVA_PPG -> RingType.OURA.name.lowercase()
        else -> RingType.XALGO.name.lowercase()
    }
}
