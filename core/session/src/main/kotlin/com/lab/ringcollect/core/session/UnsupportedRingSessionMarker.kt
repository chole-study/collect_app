package com.lab.ringcollect.core.session

import com.lab.ringcollect.core.model.session.MarkBackfillRequest
import com.lab.ringcollect.core.model.session.MarkEndRequest
import com.lab.ringcollect.core.model.session.MarkResult
import com.lab.ringcollect.core.model.session.MarkStartRequest
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import com.lab.ringcollect.core.model.session.RingSessionMarker
import com.lab.ringcollect.core.model.session.RingSessionQuery
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 固件 FW-S1/S2（会话标记命令）未交付前的占位实现：`supported = false`，所有命令返回 [MarkResult.Unsupported]。
 * 编排层据此只记 App 侧时间并打 `ring_mark_unsupported`。固件到位后，在 `:core:sync` 里用真正的 XALGO `06 10..14`
 * 实现替换这个绑定，其余代码不用改。
 */
@Singleton
class UnsupportedRingSessionMarker @Inject constructor() : RingSessionMarker {
    override val supported: Boolean = false
    override suspend fun start(request: MarkStartRequest): MarkResult = MarkResult.Unsupported
    override suspend fun end(request: MarkEndRequest): MarkResult = MarkResult.Unsupported
    override suspend fun backfill(request: MarkBackfillRequest): MarkResult = MarkResult.Unsupported
    override suspend fun query(): RingSessionQuery? = null
    override suspend fun readMarks(): List<RingSessionMarkRecord> = emptyList()
}
