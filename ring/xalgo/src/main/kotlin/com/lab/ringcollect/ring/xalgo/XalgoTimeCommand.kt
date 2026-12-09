package com.lab.ringcollect.ring.xalgo

import java.time.LocalDateTime
import java.time.ZoneOffset

/** Exact23 firmware interprets calendar fields as UTC and applies zone for its local clock. */
internal object XalgoTimeCommand {
    fun encode(nowMs: Long, offsetSeconds: Int, protocol: RingProtocol, legacy23: Boolean): ByteArray {
        val exact23 = legacy23 && protocol == RingProtocol.V115
        val t = LocalDateTime.ofEpochSecond(nowMs / 1000 + if (exact23) 0 else offsetSeconds, 0, ZoneOffset.UTC)
        val zone = if (exact23) offsetSeconds / 3600 else
            if (protocol == RingProtocol.V116 || !XalgoAssumptions.V115_SET_TIME_ZONE_IN_HOURS) offsetSeconds / 900 else offsetSeconds / 3600
        return LeWriter(10).u16(t.year).u8(t.monthValue).u8(t.dayOfMonth).u8(t.hour).u8(t.minute).u8(t.second)
            .u8(t.dayOfWeek.value % 7).u8(zone).toByteArray()
    }
}
