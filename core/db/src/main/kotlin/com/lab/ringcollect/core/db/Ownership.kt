package com.lab.ringcollect.core.db

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity

/** Call inside the committing Room transaction as well as at operation entry. */
suspend fun RingCollectDatabase.requireCurrentEnrollment(expected: Long): Long {
    val owner = participantDao().get()
    require(expected > 0 && owner?.enrollmentId == expected && owner.consentAtUtcMs > 0) { "Enrollment changed or unavailable" }
    return expected
}

suspend fun RingCollectDatabase.currentEnrollmentId(): Long =
    participantDao().get()?.takeIf { it.consentAtUtcMs > 0 }?.enrollmentId?.takeIf { it > 0 } ?: error("Enrollment unavailable")

fun DeviceEntity.snapshot(owner: Long) = EnrollmentDeviceEntity(
    owner, id, ringType, mac, serial, model, firmware, adNamePrefix, deviceCode, boundAtUtcMs, unboundAtUtcMs,
)

fun EnrollmentDeviceEntity.toDevice() = DeviceEntity(
    deviceId, ringType, mac, serial, model, firmware, adNamePrefix, deviceCode, boundAtUtcMs, unboundAtUtcMs,
)
