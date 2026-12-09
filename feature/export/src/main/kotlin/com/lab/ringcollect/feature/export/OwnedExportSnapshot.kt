package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.model.repo.OWN_RING_EXPORT_SUFFIX
import com.lab.ringcollect.core.model.repo.REFERENCE_RING_EXPORT_SUFFIX
import androidx.room.withTransaction
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.entity.*
import com.lab.ringcollect.core.db.toDevice
import com.lab.ringcollect.core.db.toModel
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.core.model.session.*

/** Only immutable, relationally closed inputs leave the short Room read transaction. */
internal data class OwnedExportSnapshot(
    val mode: ExportMode,
    val from: Long,
    val to: Long,
    val devices: List<DeviceEntity>,
    val samples: List<SampleEntity>,
    val raw: List<RawPacketEntity>,
    val syncs: List<SyncSessionEntity>,
    val sessions: List<CollectionSession>,
    val labels: List<UserLabelEntity>,
    val attachments: List<Attachment>,
    val marks: List<RingSessionMarkRecord>,
    val waveforms: List<WaveformFileEntity>,
    val captures: List<CaptureFileEntity>,
    val excluded: Int,
)

internal suspend fun RingCollectDatabase.ownedExportSnapshot(
    participant: Participant, endedAtUtcMs: Long?, requested: ExportMode, now: Long,
): OwnedExportSnapshot = withTransaction {
    val owner = participant.enrollmentId
    require(owner > 0) { "Export enrollment required" }
    val records = exportRecordDao().allRecords()
    val valid = records.filter {
        it.enrollmentId == owner && it.uploadStatus != UploadStatus.NEEDS_REEXPORT &&
            !it.fileName.endsWith(OWN_RING_EXPORT_SUFFIX) && !it.fileName.endsWith(REFERENCE_RING_EXPORT_SUFFIX)
    }
    val needsFull = valid.isEmpty() && records.any {
        (it.enrollmentId == owner || it.enrollmentId == 0L) && it.uploadStatus == UploadStatus.NEEDS_REEXPORT
    }
    val full = requested == ExportMode.FULL || endedAtUtcMs != null || needsFull
    val to = endedAtUtcMs ?: now
    val incrementalFrom = valid.maxOfOrNull { it.rangeEndUtcMs } ?: participant.enrolledAtUtcMs
    val devices = enrollmentDeviceDao().forEnrollment(owner).map { it.toDevice() }
    val deviceIds = devices.map { it.id }.toSet()
    val allSyncs = syncSessionDao().owned(owner)
    val syncsById = allSyncs.associateBy { it.id }
    val allRaw = rawPacketDao().owned(owner)
    val closedRaw = allRaw.filter { r -> syncsById[r.sessionId]?.deviceId == r.deviceId }
    val rawById = closedRaw.associateBy { it.id }
    val allSamples = sampleDao().owned(owner)
    val closedSamples = allSamples.filter { s -> s.rawPacketId == null || rawById[s.rawPacketId]?.deviceId == s.deviceId }
    val allLabels = labelDao().owned(owner)
    val changedLabelSessions = allLabels.filter { it.updatedUtcMs >= incrementalFrom && it.updatedUtcMs <= to }.mapNotNull { it.sessionId }.toSet()
    val allSessions = collectionSessionDao().owned(owner).map { it.toModel() }
    // Event timestamps do not move when a historical session is backfilled or corrected.
    val sessions = allSessions.filter { full || (it.updatedUtcMs >= incrementalFrom && it.updatedUtcMs <= to) ||
        (it.status == SessionStatus.ACTIVE && it.startUtcMs <= to) || it.id in changedLabelSessions }
    fun sessionEnd(s: CollectionSession): Long = s.endUtcMs ?: if (s.status == SessionStatus.ACTIVE) to
        else s.startUtcMs + (if (s.kind == SessionKind.SLEEP) 840L else 360L) * 60_000L
    fun inSlice(start: Long, end: Long = start): Boolean = sessions.any { s ->
        val pad = if (s.kind == SessionKind.SLEEP) 30 * 60_000L else 120_000L
        start <= sessionEnd(s) + pad && end >= s.startUtcMs - pad
    }
    val sessionIds = sessions.map { it.id }.toSet()
    val ringIds = sessions.map { it.ringSessionId }.toSet()
    val closedLabels = allLabels.filter { it.sessionId == null || it.sessionId in sessionIds }
    val labels = closedLabels.filter { full || it.sessionId in sessionIds || (it.updatedUtcMs >= incrementalFrom && it.updatedUtcMs <= to) }
    val labelIds = labels.map { it.id }.toSet()
    val allAttachments = attachmentDao().owned(owner)
    val attachments = allAttachments.filter { a -> when (a.ownerType) {
        AttachmentOwnerType.LABEL -> a.ownerId in labelIds
        AttachmentOwnerType.SESSION -> a.ownerId in sessionIds
    } }.map { it.toModel() }
    val allMarks = ringSessionMarkDao().owned(owner)
    val marks = allMarks.filter { it.ringSessionId in ringIds && it.deviceId in deviceIds }.map { it.toModel() }
    val allWaveforms = waveformFileDao().owned(owner)
    val closedWaves = allWaveforms.filter { it.path.startsWith("waveform/$owner/") && it.bytes >= 0 }
    val waves = closedWaves.filter { full || (it.startUtcMs < to && it.endUtcMs > incrementalFrom) || inSlice(it.startUtcMs, it.endUtcMs) }
    val captures = captureFileDao().owned(owner)
        .filter { it.localPath.startsWith("oura_capture/$owner/") && (full || it.exportedIn == null) }
        .groupBy { it.relPath }.values.mapNotNull { it.maxByOrNull { cf -> cf.version } }
    val from = if (full) listOfNotNull(
        participant.enrolledAtUtcMs, closedSamples.minOfOrNull { it.tsUtcMs }, closedRaw.minOfOrNull { it.hostUtcMs },
        sessions.minOfOrNull { it.startUtcMs }, labels.minOfOrNull { it.startUtcMs }, waves.minOfOrNull { it.startUtcMs },
        captures.minOfOrNull { it.firstSeenUtcMs },
    ).min() else incrementalFrom
    var excluded = allRaw.size - closedRaw.size + allSamples.size - closedSamples.size + allLabels.size - closedLabels.size +
        allAttachments.size - attachments.size + allMarks.size - marks.size + allWaveforms.size - closedWaves.size
    // Count unknown provenance without emitting identifiers, paths or original row contents.
    for (table in listOf("sync_session", "raw_packet", "sample", "collection_session", "user_label", "attachment", "ring_session_mark", "waveform_file", "capture_file")) {
        val where = if (table == "capture_file") "enrollmentId=0 OR exportEligible=0" else "enrollmentId=0"
        openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table WHERE $where").use { c ->
            if (c.moveToFirst()) excluded = (excluded.toLong() + c.getLong(0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
    val selectedRaw = closedRaw.filter { full || it.hostUtcMs in incrementalFrom until to || inSlice(it.hostUtcMs) }
    val referencedSyncIds = selectedRaw.map { it.sessionId }.toSet()
    OwnedExportSnapshot(
        if (full) ExportMode.FULL else ExportMode.INCREMENTAL, from, to, devices.toList(),
        closedSamples.filter { full || it.tsUtcMs in incrementalFrom until to || inSlice(it.tsUtcMs) }.toList(),
        selectedRaw.map { it.copy(payload=it.payload.copyOf()) },
        allSyncs.filter { full || it.startedUtcMs in incrementalFrom until to || it.id in referencedSyncIds }.toList(),
        sessions.toList(), labels.toList(), attachments.toList(), marks.toList(), waves.toList(), captures.toList(), excluded,
    )
}
