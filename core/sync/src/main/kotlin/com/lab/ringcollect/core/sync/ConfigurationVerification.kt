package com.lab.ringcollect.core.sync

/** Fixed diagnostic enums only. Firmware metadata and identifiers never enter these fields. */
internal fun configurationVerification(extra: Map<String, String>): Map<String, String> {
    val keys = setOf("monitor_heart_rate", "monitor_spo2", "monitor_skin_temp", "time_command_format")
    val values = setOf("CONFIRMED", "REJECTED", "UNVERIFIED_INVALID_ACK", "UNVERIFIED_INVALID_READBACK",
        "READBACK_MISMATCH", "UNSUPPORTED_COMMAND", "UNVERIFIED_REQUEST_FAILED",
        "UTC_FIELDS_ZONE_HOURS", "LOCAL_FIELDS_LEGACY_FORMAT")
    return extra.filterKeys { it in keys }.mapValues { (_, value) -> value.takeIf { it in values } ?: "UNVERIFIED" }
}
