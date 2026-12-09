package com.lab.ringcollect.core.sync

import org.junit.Assert.*
import org.junit.Test

class ConfigurationVerificationTest {
    @Test fun confirmedAndUnverifiedMonitorStatesRemainDistinct() {
        assertEquals(mapOf("monitor_heart_rate" to "CONFIRMED", "monitor_spo2" to "UNSUPPORTED_COMMAND"),
            configurationVerification(mapOf("monitor_heart_rate" to "CONFIRMED", "monitor_spo2" to "UNSUPPORTED_COMMAND")))
    }
    @Test fun arbitraryFirmwareIdentifiersAndSecretsCannotBecomeDiagnosticFields() {
        val result = configurationVerification(mapOf("serial" to "SYNTHETIC-ID", "mac" to "AA:BB:CC:DD:EE:FF",
            "auth_id" to "SYNTHETIC-SECRET", "monitor_spo2" to "SYNTHETIC-SECRET"))
        assertEquals(mapOf("monitor_spo2" to "UNVERIFIED"), result)
        assertFalse(result.toString().contains("SYNTHETIC"))
    }
    @Test fun legacyClockInputIsRecordedWithoutLoggingClockPayload() {
        assertEquals(mapOf("time_command_format" to "UTC_FIELDS_ZONE_HOURS"),
            configurationVerification(mapOf("time_command_format" to "UTC_FIELDS_ZONE_HOURS", "timestamp" to "private")))
    }
}
