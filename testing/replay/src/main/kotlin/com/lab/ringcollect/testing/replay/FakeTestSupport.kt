package com.lab.ringcollect.testing.replay

import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.UserLabel
import com.lab.ringcollect.core.model.session.TimeSource
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** 可手动拨动的时间源（默认东八区），单元测试与 demo 变体共用。 */
class FixedTimeSource(
    var now: Long,
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai"),
) : TimeSource {
    override fun nowUtcMs(): Long = now
    override fun zone(): ZoneId = zone
    fun advanceMs(ms: Long) { now += ms }
}

/** 空的内存标签库（与 [FakeLabelRepository] 不同：不带合成数据），测试用。 */
class InMemoryLabelRepository : LabelRepository {
    var enrollmentId: Long = 1 // Explicit synthetic enrollment used by demo/tests.
    override suspend fun currentEnrollmentId(): Long = enrollmentId
    private val all = MutableStateFlow<List<UserLabel>>(emptyList())
    private var nextId = 1L

    val snapshot: List<UserLabel> get() = all.value

    override fun labels(type: LabelType, fromUtcMs: Long, toUtcMs: Long): Flow<List<UserLabel>> =
        all.map { list ->
            list.filter {
                !it.deleted && it.type == type &&
                    it.startUtcMs < toUtcMs && (it.endUtcMs ?: it.startUtcMs) >= fromUtcMs
            }.sortedBy { it.startUtcMs }
        }

    override fun forSession(sessionId: Long): Flow<List<UserLabel>> =
        all.map { list -> list.filter { !it.deleted && it.sessionId == sessionId }.sortedBy { it.startUtcMs } }

    override suspend fun upsert(label: UserLabel): Long {
        var id = label.id
        all.update { list ->
            if (id == 0L || list.none { it.id == id }) {
                if (id == 0L) id = nextId++
                list + label.copy(id = id)
            } else {
                list.map { if (it.id == id) label else it }
            }
        }
        return id
    }

    override suspend fun softDelete(id: Long) {
        all.update { list -> list.map { if (it.id == id) it.copy(deleted = true) else it } }
    }
}
