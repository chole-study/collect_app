package com.lab.ringcollect.testing.replay

import com.lab.ringcollect.core.model.repo.AttachmentRepository
import com.lab.ringcollect.core.model.repo.InsertSessionResult
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.Attachment
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.core.model.session.AttachmentRetention
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.MarkBackfillRequest
import com.lab.ringcollect.core.model.session.MarkEndRequest
import com.lab.ringcollect.core.model.session.MarkResult
import com.lab.ringcollect.core.model.session.MarkStartRequest
import com.lab.ringcollect.core.model.session.NewAttachment
import com.lab.ringcollect.core.model.session.NewSession
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import com.lab.ringcollect.core.model.session.RingSessionMarker
import com.lab.ringcollect.core.model.session.RingSessionQuery
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update as updateFlow

/**
 * 内存版会话仓库：演示变体（demo）与单元测试使用。业务约束与 Room 实现一致：
 * 同一时刻只允许一个 ACTIVE；补录区间不得与已有会话重叠；`ringSessionId` 自增且唯一。
 */
class InMemorySessionRepository : SessionRepository {
    var enrollmentId: Long = 1 // Explicit synthetic enrollment used by demo/tests.
    override suspend fun currentEnrollmentId(): Long = enrollmentId
    private val rows = MutableStateFlow<List<CollectionSession>>(emptyList())
    private val marks = MutableStateFlow<List<RingSessionMarkRecord>>(emptyList())
    private var nextId = 1L

    private val live: List<CollectionSession> get() = rows.value.filter { !it.deleted }

    override fun observeActive(): Flow<CollectionSession?> = rows.map { l -> l.firstOrNull { it.isActive && !it.deleted } }

    override fun observeRecent(limit: Int): Flow<List<CollectionSession>> =
        rows.map { l -> l.filter { !it.deleted }.sortedByDescending { it.startUtcMs }.take(limit) }

    override suspend fun get(id: Long): CollectionSession? = rows.value.firstOrNull { it.id == id }
    override suspend fun active(): CollectionSession? = live.firstOrNull { it.isActive }
    override suspend fun byRingSessionId(ringSessionId: Long): CollectionSession? =
        rows.value.firstOrNull { it.ringSessionId == ringSessionId }
    override suspend fun insertActive(new: NewSession): InsertSessionResult {
        live.firstOrNull { it.isActive }?.let { return InsertSessionResult.ActiveExists(it) }
        val s = CollectionSession(
            enrollmentId = new.enrollmentId,
            id = nextId++,
            sessionUuid = UUID.randomUUID().toString(),
            ringSessionId = (rows.value.maxOfOrNull { it.ringSessionId } ?: 0L) + 1,
            kind = new.kind,
            activityTypeId = new.activityTypeId,
            catalogVersion = new.catalogVersion,
            startUtcMs = new.startUtcMs,
            startTzOffsetMin = new.startTzOffsetMin,
            sourceStart = new.sourceStart,
            ringProfile = new.ringProfile,
            maxDurationMin = new.maxDurationMin,
            batteryStartPct = new.batteryStartPct,
            flags = new.flags,
            createdUtcMs = new.startUtcMs,
            updatedUtcMs = new.startUtcMs,
        )
        rows.updateFlow { it + s }
        return InsertSessionResult.Inserted(s)
    }
    override suspend fun insertFinished(session: CollectionSession): InsertSessionResult {
        if (session.ringSessionId != 0L && rows.value.any { it.ringSessionId == session.ringSessionId }) {
            return InsertSessionResult.Overlaps(rows.value.first { it.ringSessionId == session.ringSessionId })
        }
        val end = session.endUtcMs ?: session.startUtcMs
        live.firstOrNull { other ->
            val oEnd = other.endUtcMs ?: Long.MAX_VALUE
            session.startUtcMs < oEnd && end > other.startUtcMs
        }?.let { return InsertSessionResult.Overlaps(it) }
        val s = session.copy(
            id = nextId++,
            ringSessionId = if (session.ringSessionId == 0L) (rows.value.maxOfOrNull { it.ringSessionId } ?: 0L) + 1 else session.ringSessionId,
        )
        rows.updateFlow { it + s }
        return InsertSessionResult.Inserted(s)
    }
    override suspend fun update(session: CollectionSession) {
        rows.updateFlow { l -> l.map { if (it.id == session.id) session else it } }
    }

    override suspend fun pendingMarkSessions(): List<CollectionSession> =
        live.filter { it.ringMarkStartState == RingMarkState.PENDING || it.ringMarkEndState == RingMarkState.PENDING }

    override suspend fun allForExport(): List<CollectionSession> = rows.value.sortedBy { it.startUtcMs }
    override suspend fun upsertRingMarks(marks: List<RingSessionMarkRecord>) {
        this.marks.updateFlow { cur ->
            val keys = marks.map { it.deviceId to it.recordSeq }.toSet()
            cur.filterNot { (it.deviceId to it.recordSeq) in keys } + marks
        }
    }

    override suspend fun ringMarks(): List<RingSessionMarkRecord> = marks.value

    private val customTypes = MutableStateFlow<List<ActivityType>>(emptyList())

    override suspend fun activityCatalog(): List<ActivityType> =
        ActivityCatalogV1.all + ActivityCatalogV2.all + customTypes.value

    override suspend fun saveCustomActivity(nameZh: String): ActivityType? {
        val name = ActivityCatalogV2.normalizeCustomName(nameZh) ?: return null
        val next = ActivityCatalogV2.nextCustomId(customTypes.value.map { it.activityTypeId })
        val type = ActivityCatalogV2.custom(next, name)
        customTypes.value = customTypes.value + type
        return type
    }

    override suspend fun retireCustomActivity(activityTypeId: Int): Boolean {
        if (activityTypeId < ActivityCatalogV2.CUSTOM_ID_MIN) return false
        val hit = customTypes.value.firstOrNull { it.activityTypeId == activityTypeId } ?: return false
        if (hit.deprecatedInVersion != null) return true
        customTypes.value = customTypes.value.map {
            if (it.activityTypeId == activityTypeId) it.copy(deprecatedInVersion = ActivityCatalogV2.VERSION) else it
        }
        return true
    }
}

/** 内存版附件仓库：明文字节直接放内存（演示/测试用）；保留期规则与 Room 实现共用 [AttachmentRetention]。 */
class InMemoryAttachmentRepository : AttachmentRepository {
    private val rows = MutableStateFlow<List<Attachment>>(emptyList())
    private val blobs = HashMap<Long, ByteArray>()
    private var nextId = 1L
    override suspend fun save(request: NewAttachment): Attachment {
        val sha = MessageDigest.getInstance("SHA-256").digest(request.jpeg).joinToString("") { "%02x".format(it) }
        val a = Attachment(
            enrollmentId = request.enrollmentId,
            id = nextId++,
            ownerType = request.ownerType,
            ownerId = request.ownerId,
            kind = request.kind,
            path = "att/${UUID.randomUUID()}.jpg.enc",
            sha256 = sha,
            bytes = request.jpeg.size.toLong(),
            width = request.width,
            height = request.height,
            capturedUtcMs = request.capturedUtcMs,
            qualityFlag = request.qualityFlag,
            createdUtcMs = System.currentTimeMillis(),
        )
        blobs[a.id] = request.jpeg.copyOf()
        rows.updateFlow { it + a }
        return a
    }

    override suspend fun get(id: Long): Attachment? = rows.value.firstOrNull { it.id == id }
    override suspend fun forOwner(ownerType: AttachmentOwnerType, ownerId: Long): List<Attachment> =
        rows.value.filter { it.ownerType == ownerType && it.ownerId == ownerId && !it.deleted }

    override suspend fun allForExport(): List<Attachment> = rows.value
    override suspend fun readPlain(id: Long): ByteArray? = blobs[id]?.copyOf()
    override suspend fun markExported(ids: List<Long>, exportedUtcMs: Long) {
        rows.updateFlow { l -> l.map { if (it.id in ids && it.exportedUtcMs == null) it.copy(exportedUtcMs = exportedUtcMs) else it } }
    }
    override suspend fun purgeExpired(nowUtcMs: Long): Int {
        val due = rows.value.filter { AttachmentRetention.isDue(it, nowUtcMs) }
        due.forEach { blobs.remove(it.id) }
        rows.updateFlow { l -> l.map { if (it in due) it.copy(purgedUtcMs = nowUtcMs) else it } }
        return due.size
    }

    override suspend fun softDelete(id: Long) {
        rows.updateFlow { l -> l.map { if (it.id == id) it.copy(deleted = true) else it } }
    }
}

/**
 * 假戒指会话标记：演示变体与测试使用。
 * - [supported] / [connected] 可切换，模拟"固件不支持""没连上"；
 * - [rejectCode] 非空则一律拒绝；
 * - 成功时返回递增的戒指时间戳与序号，并记录收到的请求供断言。
 */
class FakeRingSessionMarker : RingSessionMarker {
    override var supported: Boolean = true
    var connected: Boolean = true
    var rejectCode: Int? = null
    var clockSec: () -> Long = { System.currentTimeMillis() / 1000 }
    var batteryPct: Int? = 80

    val starts = mutableListOf<MarkStartRequest>()
    val ends = mutableListOf<MarkEndRequest>()
    val backfills = mutableListOf<MarkBackfillRequest>()
    var marksToReturn: List<RingSessionMarkRecord> = emptyList()
    private var seq = 100L

    private fun result(): MarkResult = when {
        !supported -> MarkResult.Unsupported
        !connected -> MarkResult.NotConnected
        rejectCode != null -> MarkResult.Rejected(rejectCode!!)
        else -> MarkResult.Acked(ringTsS = clockSec(), markSeq = seq++, batteryPct = batteryPct)
    }

    override suspend fun start(request: MarkStartRequest): MarkResult = result().also { if (it is MarkResult.Acked) starts += request }
    override suspend fun end(request: MarkEndRequest): MarkResult = result().also { if (it is MarkResult.Acked) ends += request }
    override suspend fun backfill(request: MarkBackfillRequest): MarkResult =
        result().also { if (it is MarkResult.Acked) backfills += request }

    override suspend fun query(): RingSessionQuery? = null
    override suspend fun readMarks(): List<RingSessionMarkRecord> = marksToReturn
}
