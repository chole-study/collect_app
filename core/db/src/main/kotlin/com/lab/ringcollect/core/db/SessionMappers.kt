package com.lab.ringcollect.core.db

import com.lab.ringcollect.core.db.entity.ActivityTypeEntity
import com.lab.ringcollect.core.db.entity.AttachmentEntity
import com.lab.ringcollect.core.db.entity.CollectionSessionEntity
import com.lab.ringcollect.core.db.entity.RingSessionMarkEntity
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.ActivityTier
import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.Attachment
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.RingSessionMarkRecord
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }
private val stringList = ListSerializer(String.serializer())

internal fun encodeStrings(values: Collection<String>): String = json.encodeToString(stringList, values.sorted())
internal fun decodeStrings(raw: String): Set<String> =
    runCatching { json.decodeFromString(stringList, raw).toSet() }.getOrDefault(emptySet())

fun CollectionSessionEntity.toModel() = CollectionSession(
    enrollmentId = enrollmentId,
    id = id, sessionUuid = sessionUuid, ringSessionId = ringSessionId, kind = kind,
    activityTypeId = activityTypeId, catalogVersion = catalogVersion,
    startUtcMs = startUtcMs, endUtcMs = endUtcMs, startTzOffsetMin = startTzOffsetMin, endTzOffsetMin = endTzOffsetMin,
    nightLocalDate = nightLocalDate, sourceStart = sourceStart, sourceEnd = sourceEnd, status = status, endReason = endReason,
    ringProfile = ringProfile, ringMarkStartState = ringMarkStartState, ringMarkEndState = ringMarkEndState,
    ringMarkStartRingTsS = ringMarkStartRingTsS, ringMarkEndRingTsS = ringMarkEndRingTsS,
    ringMarkStartSeq = ringMarkStartSeq, ringMarkEndSeq = ringMarkEndSeq,
    maxDurationMin = maxDurationMin, batteryStartPct = batteryStartPct, batteryEndPct = batteryEndPct,
    rpeScale = rpeScale, rpe = rpe, flags = decodeStrings(flagsJson), markRetryCount = markRetryCount, note = note,
    createdUtcMs = createdUtcMs, updatedUtcMs = updatedUtcMs, deleted = deleted,
)

fun CollectionSession.toEntity() = CollectionSessionEntity(
    enrollmentId = enrollmentId,
    id = id, sessionUuid = sessionUuid, ringSessionId = ringSessionId, kind = kind,
    activityTypeId = activityTypeId, catalogVersion = catalogVersion,
    startUtcMs = startUtcMs, endUtcMs = endUtcMs, startTzOffsetMin = startTzOffsetMin, endTzOffsetMin = endTzOffsetMin,
    nightLocalDate = nightLocalDate, sourceStart = sourceStart, sourceEnd = sourceEnd, status = status, endReason = endReason,
    ringProfile = ringProfile, ringMarkStartState = ringMarkStartState, ringMarkEndState = ringMarkEndState,
    ringMarkStartRingTsS = ringMarkStartRingTsS, ringMarkEndRingTsS = ringMarkEndRingTsS,
    ringMarkStartSeq = ringMarkStartSeq, ringMarkEndSeq = ringMarkEndSeq,
    maxDurationMin = maxDurationMin, batteryStartPct = batteryStartPct, batteryEndPct = batteryEndPct,
    rpeScale = rpeScale, rpe = rpe, flagsJson = encodeStrings(flags), markRetryCount = markRetryCount, note = note,
    createdUtcMs = createdUtcMs, updatedUtcMs = updatedUtcMs, deleted = deleted,
)

fun ActivityType.toEntity() = ActivityTypeEntity(
    catalogVersion = catalogVersion, activityTypeId = activityTypeId, nameZh = nameZh, nameEn = nameEn,
    compendiumCode = compendiumCode, compendiumEdition = compendiumEdition, metNominal = metNominal,
    wearFeasibility = wearFeasibility, wearHintZh = wearHintZh, streamsRequiredJson = encodeStrings(streamsRequired),
    accRateHzMin = accRateHzMin, minDurationSRecommended = minDurationSRecommended, maxDurationMin = maxDurationMin,
    ringProfile = ringProfile, v1Enabled = v1Enabled, priorityRank = priorityRank, deprecatedInVersion = deprecatedInVersion,
)

fun ActivityTypeEntity.toModel(): ActivityType {
    val builtIn = when (catalogVersion) {
        ActivityCatalogV2.VERSION -> ActivityCatalogV2.find(activityTypeId)
        ActivityCatalogV1.VERSION -> ActivityCatalogV1.find(activityTypeId)
        else -> null
    }
    val custom = activityTypeId >= ActivityCatalogV2.CUSTOM_ID_MIN
    return ActivityType(
        catalogVersion = catalogVersion, activityTypeId = activityTypeId, nameZh = nameZh, nameEn = nameEn,
        compendiumCode = compendiumCode, compendiumEdition = compendiumEdition, metNominal = metNominal,
        wearFeasibility = wearFeasibility, wearHintZh = wearHintZh, streamsRequired = decodeStrings(streamsRequiredJson),
        accRateHzMin = accRateHzMin, minDurationSRecommended = minDurationSRecommended, maxDurationMin = maxDurationMin,
        ringProfile = ringProfile, v1Enabled = v1Enabled, priorityRank = priorityRank, deprecatedInVersion = deprecatedInVersion,
        tier = when {
            builtIn != null -> builtIn.tier
            custom -> ActivityTier.CUSTOM
            else -> ActivityTier.COMMON
        },
        pickerListed = when {
            builtIn != null -> builtIn.pickerListed
            custom -> deprecatedInVersion == null
            else -> true
        },
    )
}

fun AttachmentEntity.toModel() = Attachment(
    enrollmentId = enrollmentId,
    id = id, ownerType = ownerType, ownerId = ownerId, kind = kind, mime = mime, path = path, sha256 = sha256,
    bytes = bytes, width = width, height = height, exifStripped = exifStripped, capturedUtcMs = capturedUtcMs,
    qualityFlag = qualityFlag, createdUtcMs = createdUtcMs, exportedUtcMs = exportedUtcMs, purgedUtcMs = purgedUtcMs,
    deleted = deleted,
)

fun Attachment.toEntity() = AttachmentEntity(
    enrollmentId = enrollmentId,
    id = id, ownerType = ownerType, ownerId = ownerId, kind = kind, mime = mime, path = path, sha256 = sha256,
    bytes = bytes, width = width, height = height, exifStripped = exifStripped, capturedUtcMs = capturedUtcMs,
    qualityFlag = qualityFlag, createdUtcMs = createdUtcMs, exportedUtcMs = exportedUtcMs, purgedUtcMs = purgedUtcMs,
    deleted = deleted,
)

fun RingSessionMarkEntity.toModel() = RingSessionMarkRecord(
    enrollmentId = enrollmentId,
    deviceId = deviceId, recordSeq = recordSeq, ringTsS = ringTsS, markKind = markKind, sessionKind = sessionKind,
    ringSessionId = ringSessionId, activityTypeId = activityTypeId, userTsS = userTsS, endReason = endReason, flags = flags,
)

fun RingSessionMarkRecord.toEntity() = RingSessionMarkEntity(
    enrollmentId = enrollmentId,
    deviceId = deviceId, recordSeq = recordSeq, ringTsS = ringTsS, markKind = markKind, sessionKind = sessionKind,
    ringSessionId = ringSessionId, activityTypeId = activityTypeId, userTsS = userTsS, endReason = endReason, flags = flags,
)
