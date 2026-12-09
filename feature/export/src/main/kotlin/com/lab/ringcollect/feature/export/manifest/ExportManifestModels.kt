package com.lab.ringcollect.feature.export.manifest

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class ExportManifestDoc(
    @SerialName("schema_version") val schemaVersion: Int = 2,
    @SerialName("export_id") val exportId: Long,
    @SerialName("created_utc") val createdUtc: String,
    val timezone: String,
    val participant: String,
    val consent: ConsentDoc? = null,
    val reference: ReferenceExportDoc? = null,
    val range: ExportRangeDoc,
    val app: ExportAppDoc,
    @SerialName("oura_capture") val ouraCapture: OuraCaptureDoc,
    val phone: PhoneDoc,
    val devices: List<DeviceDoc>,
    val files: List<FileDoc>,
    val coverage: List<CoverageDoc>,
    @SerialName("layout_version") val layoutVersion: Int = 2,
    @SerialName("activity_catalog") val activityCatalog: ActivityCatalogDoc? = null,
    val sessions: List<SessionSummaryDoc> = emptyList(),
    @SerialName("clock_sync") val clockSync: List<ClockSyncDoc> = emptyList(),
    val attachments: AttachmentsSummaryDoc = AttachmentsSummaryDoc(),
    @SerialName("collection_checks") val collectionChecks: List<CollectionCheckDoc> = emptyList(),
)

@Serializable
data class ExportRangeDoc(
    @SerialName("start_utc") val startUtc: String,
    @SerialName("end_utc") val endUtc: String,
    val mode: String,
)

@Serializable
data class ExportAppDoc(
    val version: String,
    val build: Int,
    @SerialName("parser_oura_capture") val parserOuraCapture: String,
    @SerialName("decoder_xalgo") val decoderXalgo: String,
)

@Serializable
data class OuraCaptureDoc(
    @SerialName("app_version") val appVersion: String?,
    val build: String?,
    val status: JsonObject,
)

@Serializable
data class PhoneDoc(
    val model: String,
    val android: Int,
)

@Serializable
data class DeviceDoc(
    @SerialName("ring_type") val ringType: String,
    val serial: String?,
    val model: String?,
    val firmware: String?,
    @SerialName("device_code") val deviceCode: String?,
    val mac: String? = null,
)

@Serializable
data class FileDoc(
    val path: String,
    val rows: Int? = null,
    val bytes: Long,
    val sha256: String,
)

@Serializable
data class CoverageDoc(
    @SerialName("ring_type") val ringType: String,
    val date: String,
    @SerialName("hours_with_data") val hoursWithData: Int,
)

@Serializable
data class ActivityCatalogDoc(
    val version: Int? = null,
    val types: List<ActivityTypeDoc> = emptyList(),
)

@Serializable
data class ActivityTypeDoc(
    @SerialName("catalog_version") val catalogVersion: Int,
    val id: Int,
    @SerialName("name_zh") val nameZh: String,
    @SerialName("name_en") val nameEn: String,
    @SerialName("compendium_code") val compendiumCode: String,
    @SerialName("met_nominal") val metNominal: Double,
    @SerialName("v1_enabled") val v1Enabled: Boolean,
)

@Serializable
data class SessionStreamDoc(
    val rows: Int,
    @SerialName("rows_in_session") val rowsInSession: Int,
    @SerialName("coverage_pct") val coveragePct: Double? = null,
)

@Serializable
data class SessionSummaryDoc(
    @SerialName("session_id") val sessionId: String,
    @SerialName("ring_session_id") val ringSessionId: Long,
    val kind: String,
    val dir: String,
    val status: String,
    @SerialName("start_utc") val startUtc: String,
    @SerialName("end_utc") val endUtc: String? = null,
    @SerialName("night_local_date") val nightLocalDate: String? = null,
    @SerialName("activity_type_id") val activityTypeId: Int? = null,
    @SerialName("pad_s") val padS: Long,
    val streams: Map<String, SessionStreamDoc> = emptyMap(),
)

@Serializable
data class ClockSyncDoc(
    @SerialName("session_id") val sessionId: String,
    val event: String,
    @SerialName("phone_utc") val phoneUtc: String,
    @SerialName("ring_utc") val ringUtc: String,
    @SerialName("offset_s") val offsetS: Long,
)

/** 附件汇总（不含任何图片内容）。`in_package` = 图片文件真正进了这个包的数量。 */
@Serializable
data class AttachmentsSummaryDoc(
    val total: Int = 0,
    @SerialName("in_package") val inPackage: Int = 0,
    @SerialName("exif_stripped") val exifStripped: Boolean = true,
)

@Serializable
data class CollectionCheckDoc(
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("local_date") val localDate: String? = null,
    @SerialName("start_utc_ms") val startUtcMs: Long,
    @SerialName("end_utc_ms_exclusive") val endUtcMsExclusive: Long?,
    @SerialName("export_covers_window") val exportCoversWindow: Boolean,
    val alignment: String = "unverified",
    val rings: List<CollectionCheckRingDoc>,
)

@Serializable
data class CollectionCheckRingDoc(
    @SerialName("ring_type") val ringType: String,
    val status: String,
    val signals: List<CollectionCheckSignalDoc>,
    @SerialName("standard_samples_observed_before_exclusion") val observedBeforeExclusion: Boolean? = null,
)

@Serializable
data class CollectionCheckSignalDoc(
    val metric: String,
    val count: Int,
    @SerialName("first_utc_ms") val firstUtcMs: Long,
    @SerialName("last_utc_ms") val lastUtcMs: Long,
)

@Serializable
data class ConsentDoc(@SerialName("consent_at_utc_ms") val consentAtUtcMs: Long, val version: String)

@Serializable
data class ReferenceExportDoc(
    @SerialName("enrollment_id") val enrollmentId: Long,
    val status: String,
    @SerialName("start_cursor") val startCursor: Long? = null,
    @SerialName("last_cursor") val lastCursor: Long? = null,
    @SerialName("utc_alignment") val utcAlignment: String = "unverified",
    @SerialName("unavailable_reason") val unavailableReason: String? = null,
)
