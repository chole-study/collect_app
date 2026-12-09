package com.lab.ringcollect.core.db.entity

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.LabelSource
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.session.AttachmentKind
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.core.model.session.RingMarkKind
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingProfile
import com.lab.ringcollect.core.model.session.SessionEndReason
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.core.model.session.WearFeasibility
import com.lab.ringcollect.core.model.WaveformKind
import com.lab.ringcollect.core.model.repo.SyncTrigger
import com.lab.ringcollect.core.model.repo.UploadStatus

@Entity(tableName = "participant")
data class ParticipantEntity(
    @PrimaryKey val id: Long = 1,
    val code: String,
    val consentAtUtcMs: Long,
    val serverUrl: String?,
    val enrolledAtUtcMs: Long,
    val showCyclePrediction: Boolean = false,
    /** v6（D10 #2）：入组序号，从 1 开始，单调递增；令牌/研究密钥按它分开存。 */
    val enrollmentId: Long = 0,
    @androidx.room.ColumnInfo(defaultValue = "''") val consentVersion: String = "",
)

@Entity(
    tableName = "device",
    indices = [Index(value = ["mac"], unique = true)],
)
data class DeviceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ringType: RingType,
    val mac: String,
    val serial: String?,
    val model: String?,
    val firmware: String?,
    val adNamePrefix: String?,
    val deviceCode: String?,
    val boundAtUtcMs: Long,
    val unboundAtUtcMs: Long?,
)

@Entity(tableName = "sync_session")
data class SyncSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val deviceId: Long,
    val trigger: SyncTrigger,
    val startedUtcMs: Long,
    val endedUtcMs: Long?,
    val stageReached: SyncStage?,
    val error: SyncError?,
    val complete: Boolean,
    val rawCount: Int,
    val sampleCount: Int,
    val batteryPct: Int?,
    val firmware: String?,
    /** D10 #4：被拒绝 ZIP 的结构化原因码（如 HASH_MISMATCH）。 */
    val reasonCode: String? = null,
    /** D10 #4：被拒绝 ZIP 的文件名。 */
    val reasonFile: String? = null,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

@Entity(
    tableName = "sync_cursor",
    primaryKeys = ["deviceId", "stream"],
)
data class SyncCursorEntity(
    val deviceId: Long,
    val stream: String,
    /** persisted 游标：已落库、下次续传的起点（D7）。 */
    val value: String,
    val updatedUtcMs: Long,
    /** acked 游标：已向戒指确认的位置；从未确认为 null（D7，schema v3）。仅诊断，不参与续传。 */
    val ackedValue: String? = null,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

@Entity(
    tableName = "raw_packet",
    indices = [Index(value = ["enrollmentId", "deviceId", "kind", "deviceTs", "payload"], unique = true)],
)
data class RawPacketEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val deviceId: Long,
    val sessionId: Long,
    val hostUtcMs: Long,
    val kind: String,
    val deviceTs: String?,
    val deviceTsUtcMs: Long?,
    val payload: ByteArray,
    val decodedJson: String?,
    val decoderVersion: String,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
) {
    override fun equals(other: Any?): Boolean =
        other is RawPacketEntity && id == other.id && deviceId == other.deviceId &&
            sessionId == other.sessionId && hostUtcMs == other.hostUtcMs && kind == other.kind &&
            deviceTs == other.deviceTs && deviceTsUtcMs == other.deviceTsUtcMs &&
            payload.contentEquals(other.payload) && decodedJson == other.decodedJson &&
            decoderVersion == other.decoderVersion

    override fun hashCode(): Int {
        var h = id.hashCode()
        h = 31 * h + deviceId.hashCode()
        h = 31 * h + sessionId.hashCode()
        h = 31 * h + hostUtcMs.hashCode()
        h = 31 * h + kind.hashCode()
        h = 31 * h + (deviceTs?.hashCode() ?: 0)
        h = 31 * h + (deviceTsUtcMs?.hashCode() ?: 0)
        h = 31 * h + payload.contentHashCode()
        h = 31 * h + (decodedJson?.hashCode() ?: 0)
        h = 31 * h + decoderVersion.hashCode()
        return h
    }
}

@Entity(
    tableName = "sample",
    primaryKeys = ["enrollmentId", "deviceId", "metric", "tsUtcMs", "seq"],
    indices = [Index("metric", "tsUtcMs")],
)
data class SampleEntity(
    val deviceId: Long,
    val metric: Metric,
    val tsUtcMs: Long,
    val seq: Int = 0,
    val value: Double?,
    val value2: Double?,
    val endUtcMs: Long?,
    val quality: Int?,
    val source: SampleSource,
    val rawPacketId: Long?,
    val extraJson: String?,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

@Entity(tableName = "user_label")
data class UserLabelEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: LabelType,
    val startUtcMs: Long,
    val endUtcMs: Long?,
    val localDate: String?,
    val valueJson: String,
    val createdUtcMs: Long,
    val updatedUtcMs: Long,
    val deleted: Boolean,
    /** D13：挂在采集会话上的标签（睡眠日记、运动 RPE）。无外键约束，会话软删除/丢弃时标签保留。 */
    val sessionId: Long? = null,
    val source: LabelSource = LabelSource.USER,
    val tzOffsetMin: Int? = null,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

@Entity(
    tableName = "waveform_file",
    indices = [Index(value = ["path"], unique = true)],
)
data class WaveformFileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val deviceId: Long,
    val kind: WaveformKind,
    val path: String,
    val startUtcMs: Long,
    val endUtcMs: Long,
    val recordCount: Int,
    val bytes: Int,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

@Entity(
    tableName = "capture_file",
    primaryKeys = ["relPath", "version"],
)
data class CaptureFileEntity(
    val relPath: String,
    val version: Int,
    val bytes: Long,
    val sha256: String,
    val localPath: String,
    val firstSeenUtcMs: Long,
    val appendOfVersion: Int?,
    val parsed: Boolean,
    val exportedIn: Long?,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
    @ColumnInfo(defaultValue = "0") val exportEligible: Boolean = false,
)

/** v4（WP4，D9 #1）：已导入的采集包 manifest 内容哈希，幂等键；原先由 WP1 的 JSON 索引保存。 */
@Entity(tableName = "capture_manifest", primaryKeys = ["enrollmentId", "sha256"])
data class CaptureManifestEntity(
    val sha256: String,
    val importedUtcMs: Long,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

/**
 * v4（WP4，D9 #3）：已结束的入组记录。重新扫码前把当前 `participant` 行转入此表，**不删除任何采集数据**。
 * @property endReason NO_UNEXPORTED_DATA（入组以来的数据都已导出或没有数据）/ SKIPPED_BY_RESEARCHER（研究员确认跳过导出）。
 */
@Entity(tableName = "participant_history")
data class ParticipantHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val code: String,
    val consentAtUtcMs: Long,
    val serverUrl: String?,
    val enrolledAtUtcMs: Long,
    val showCyclePrediction: Boolean,
    val endedAtUtcMs: Long,
    val endReason: String,
    val enrollmentId: Long = 0,
    @androidx.room.ColumnInfo(defaultValue = "''") val consentVersion: String = "",
)

@Entity(tableName = "export_record")
data class ExportRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val createdUtcMs: Long,
    val rangeStartUtcMs: Long,
    val rangeEndUtcMs: Long,
    val fileName: String,
    val bytes: Long,
    val sha256: String,
    val savedPath: String?,
    val uploadId: String?,
    val uploadedUtcMs: Long?,
    val uploadStatus: UploadStatus,
    /** v6（D10 #2）：导出属于哪次入组；0 = 迁移前无法判定。 */
    val enrollmentId: Long = 0,
)

/** D13：采集会话（PRD v1 §9.1）。同一时刻只允许一个 ACTIVE 由 [com.lab.ringcollect.core.db.repo.RoomSessionRepository] 在事务内保证。 */
@Entity(
    tableName = "collection_session",
    indices = [
        Index(value = ["sessionUuid"], unique = true),
        Index(value = ["ringSessionId"], unique = true),
        Index(value = ["kind", "startUtcMs"]),
        Index(value = ["nightLocalDate"]),
    ],
)
data class CollectionSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionUuid: String,
    val ringSessionId: Long,
    val kind: SessionKind,
    val activityTypeId: Int?,
    val catalogVersion: Int?,
    val startUtcMs: Long,
    val endUtcMs: Long?,
    val startTzOffsetMin: Int,
    val endTzOffsetMin: Int?,
    val nightLocalDate: String?,
    val sourceStart: SessionSource,
    val sourceEnd: SessionSource?,
    val status: SessionStatus,
    val endReason: SessionEndReason?,
    val ringProfile: RingProfile,
    val ringMarkStartState: RingMarkState,
    val ringMarkEndState: RingMarkState,
    val ringMarkStartRingTsS: Long?,
    val ringMarkEndRingTsS: Long?,
    val ringMarkStartSeq: Long?,
    val ringMarkEndSeq: Long?,
    val maxDurationMin: Int,
    val batteryStartPct: Int?,
    val batteryEndPct: Int?,
    val rpeScale: String?,
    val rpe: Int?,
    /** JSON 数组，如 `["ring_mode_late_start","stream_gap"]`。 */
    val flagsJson: String,
    val markRetryCount: Int,
    val note: String?,
    val createdUtcMs: Long,
    val updatedUtcMs: Long,
    val deleted: Boolean,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

/** D13：运动类型目录（PRD §9.4）。App 首次使用时由 `ActivityCatalogV1` 种子写入；废弃只标记不删除。 */
@Entity(tableName = "activity_type_catalog", primaryKeys = ["catalogVersion", "activityTypeId"])
data class ActivityTypeEntity(
    @androidx.room.ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
    val catalogVersion: Int,
    val activityTypeId: Int,
    val nameZh: String,
    val nameEn: String,
    val compendiumCode: String,
    val compendiumEdition: String,
    val metNominal: Double,
    val wearFeasibility: WearFeasibility,
    val wearHintZh: String?,
    val streamsRequiredJson: String,
    val accRateHzMin: Int,
    val minDurationSRecommended: Int,
    val maxDurationMin: Int,
    val ringProfile: RingProfile,
    val v1Enabled: Boolean,
    val priorityRank: Int?,
    val deprecatedInVersion: Int?,
)

/** D13：附件（PRD §9.3）。`path` 是相对私有目录的加密文件；`exif_stripped` 恒为 true。 */
@Entity(
    tableName = "attachment",
    indices = [
        Index(value = ["path"], unique = true),
        Index(value = ["ownerType", "ownerId"]),
    ],
)
data class AttachmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ownerType: AttachmentOwnerType,
    val ownerId: Long,
    val kind: AttachmentKind,
    val mime: String,
    val path: String,
    val sha256: String,
    val bytes: Long,
    val width: Int,
    val height: Int,
    val exifStripped: Boolean,
    val capturedUtcMs: Long,
    val qualityFlag: String?,
    val createdUtcMs: Long,
    val exportedUtcMs: Long?,
    val purgedUtcMs: Long?,
    val deleted: Boolean,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

/** D13：同步历史后由解码器写入的戒指会话标记（PRD §9.5）。 */
@Entity(
    tableName = "ring_session_mark",
    primaryKeys = ["enrollmentId", "deviceId", "recordSeq"],
    indices = [Index(value = ["ringSessionId"])],
)
data class RingSessionMarkEntity(
    val deviceId: Long,
    val recordSeq: Long,
    val ringTsS: Long,
    val markKind: RingMarkKind,
    val sessionKind: SessionKind,
    val ringSessionId: Long,
    val activityTypeId: Int?,
    val userTsS: Long?,
    val endReason: Int?,
    val flags: Int,
    @ColumnInfo(defaultValue = "0") val enrollmentId: Long = 0,
)

/** Immutable binding metadata; physical device rows may be reused by another enrollment. */
@Entity(tableName = "enrollment_device", primaryKeys = ["enrollmentId", "deviceId"])
data class EnrollmentDeviceEntity(
    val enrollmentId: Long,
    val deviceId: Long,
    val ringType: RingType,
    val mac: String,
    val serial: String?,
    val model: String?,
    val firmware: String?,
    val adNamePrefix: String?,
    val deviceCode: String?,
    val boundAtUtcMs: Long,
    val unboundAtUtcMs: Long?,
)
