package com.lab.ringcollect.core.db

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.ExportRecordEntity
import com.lab.ringcollect.core.db.entity.ParticipantEntity
import com.lab.ringcollect.core.db.entity.RawPacketEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.db.entity.UserLabelEntity
import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.db.entity.SyncSessionEntity
import com.lab.ringcollect.core.model.repo.ExportRow
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.repo.SyncSessionRow
import com.lab.ringcollect.core.model.repo.UserLabel

fun ParticipantEntity.toModel() = Participant(
    code = code,
    consentAtUtcMs = consentAtUtcMs,
    consentVersion = consentVersion,
    serverUrl = serverUrl,
    enrolledAtUtcMs = enrolledAtUtcMs,
    showCyclePrediction = showCyclePrediction,
    enrollmentId = enrollmentId,
)

fun Participant.toEntity() = ParticipantEntity(
    code = code,
    consentAtUtcMs = consentAtUtcMs,
    consentVersion = consentVersion,
    serverUrl = serverUrl,
    enrolledAtUtcMs = enrolledAtUtcMs,
    showCyclePrediction = showCyclePrediction,
    enrollmentId = enrollmentId,
)

fun DeviceEntity.toBoundDevice() = BoundDevice(
    deviceId = id,
    ringType = ringType,
    mac = mac,
    serial = serial,
    model = model,
    firmware = firmware,
    adNamePrefix = adNamePrefix,
)

fun SampleEntity.toModel() = Sample(
    enrollmentId = enrollmentId,
    deviceId = deviceId,
    metric = metric,
    tsUtcMs = tsUtcMs,
    seq = seq,
    value = value,
    value2 = value2,
    endUtcMs = endUtcMs,
    quality = quality,
    source = source,
    rawPacketId = rawPacketId,
    extraJson = extraJson,
)

fun Sample.toEntity(rawPacketId: Long?) = SampleEntity(
    enrollmentId = enrollmentId,
    deviceId = deviceId,
    metric = metric,
    tsUtcMs = tsUtcMs,
    seq = seq,
    value = value,
    value2 = value2,
    endUtcMs = endUtcMs,
    quality = quality,
    source = source,
    rawPacketId = rawPacketId,
    extraJson = extraJson,
)

fun RawPacket.toEntity(sessionId: Long) = RawPacketEntity(
    enrollmentId = enrollmentId,
    deviceId = deviceId,
    sessionId = sessionId,
    hostUtcMs = hostUtcMs,
    kind = kind,
    deviceTs = deviceTs,
    deviceTsUtcMs = deviceTsUtcMs,
    payload = payload,
    decodedJson = decodedJson,
    decoderVersion = decoderVersion,
)

fun RawPacketEntity.toModel() = RawPacket(
    enrollmentId = enrollmentId,
    deviceId = deviceId,
    sessionId = sessionId,
    hostUtcMs = hostUtcMs,
    kind = kind,
    deviceTs = deviceTs,
    deviceTsUtcMs = deviceTsUtcMs,
    payload = payload,
    decodedJson = decodedJson,
    decoderVersion = decoderVersion,
)

fun UserLabelEntity.toModel() = UserLabel(
    enrollmentId = enrollmentId,
    id = id,
    type = type,
    startUtcMs = startUtcMs,
    endUtcMs = endUtcMs,
    localDate = localDate,
    valueJson = valueJson,
    createdUtcMs = createdUtcMs,
    updatedUtcMs = updatedUtcMs,
    deleted = deleted,
    sessionId = sessionId,
    source = source,
    tzOffsetMin = tzOffsetMin,
)

fun UserLabel.toEntity() = UserLabelEntity(
    enrollmentId = enrollmentId,
    id = id,
    type = type,
    startUtcMs = startUtcMs,
    endUtcMs = endUtcMs,
    localDate = localDate,
    valueJson = valueJson,
    createdUtcMs = createdUtcMs,
    updatedUtcMs = updatedUtcMs,
    deleted = deleted,
    sessionId = sessionId,
    source = source,
    tzOffsetMin = tzOffsetMin,
)

fun ExportRecordEntity.toRow() = ExportRow(
    id = id,
    createdUtcMs = createdUtcMs,
    rangeStartUtcMs = rangeStartUtcMs,
    rangeEndUtcMs = rangeEndUtcMs,
    fileName = fileName,
    bytes = bytes,
    sha256 = sha256,
    savedPath = savedPath,
    uploadId = uploadId,
    uploadedUtcMs = uploadedUtcMs,
    uploadStatus = uploadStatus,
    enrollmentId = enrollmentId,
)

fun SyncSessionEntity.toRow(ringType: RingType) = SyncSessionRow(
    id = id,
    deviceId = deviceId,
    ringType = ringType,
    trigger = trigger,
    startedUtcMs = startedUtcMs,
    endedUtcMs = endedUtcMs,
    stageReached = stageReached,
    error = error,
    complete = complete,
    rawCount = rawCount,
    sampleCount = sampleCount,
    batteryPct = batteryPct,
    firmware = firmware,
)
