package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.Attachment
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord

/**
 * D13：会话分目录导出需要的数据（PRD §8）。由 [RoomExportController] 按导出范围取出，纯数据，便于单测。
 *
 * @property attachmentBytes 取附件的**明文 JPEG**；本地文件已被保留期规则清理（或缺失）时返回 null，
 *   此时 `attachments.csv` 仍保留这一行（哈希、尺寸不丢），只是包里没有图片文件（`purged=true`）。
 */
class SessionExportBundle(
    val sessions: List<CollectionSession> = emptyList(),
    val ringMarks: List<RingSessionMarkRecord> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
    val attachmentBytes: (Attachment) -> ByteArray? = { null },
    val catalog: List<ActivityType> = emptyList(),
) {
    companion object {
        val EMPTY = SessionExportBundle()
    }
}
