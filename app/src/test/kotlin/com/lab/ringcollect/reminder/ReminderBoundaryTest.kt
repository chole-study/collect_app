package com.lab.ringcollect.reminder

import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.feature.sleep.ReminderGate
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** P1-B 审查两处必改：凌晨睡眠不抑制当晚提醒；过期任务次日上午不补发。 */
class ReminderBoundaryTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val night: LocalDate = LocalDate.of(2026, 11, 12)

    @Test
    fun earlyMorningFinishedSleepStillRemindsThatEvening() {
        val early = night.atTime(0, 30).atZone(zone).toInstant().toEpochMilli()
        assertFalse(ReminderGate.startedThisNight(SessionKind.SLEEP, SessionStatus.ENDED, early, zone, night))
        val planned = night.atTime(21, 30).atZone(zone)
        val until = planned.plusMinutes(ReminderGate.GRACE_MINUTES).toInstant().toEpochMilli()
        assertTrue(
            ReminderGate.shouldSendBed(
                enabled = true,
                alreadyStartedTonight = false,
                plannedUtcMs = planned.toInstant().toEpochMilli(),
                validUntilUtcMs = until,
                plannedLocalDate = night,
                nowUtcMs = planned.toInstant().toEpochMilli(),
                zone = zone,
            ),
        )
        val plan = ReminderWork.of(CollectionReminderScheduler.KIND_BED, planned)
        assertEquals("2026-11-12", plan.plannedLocalDate)
        assertEquals(zone.id, plan.zoneId)
        assertTrue(plan.validUntilUtcMs > plan.plannedUtcMs)
    }

    @Test
    fun nextMorningDoesNotSendExpiredBedOrStripReminder() {
        val bedAt = ZonedDateTime.of(2026, 11, 12, 21, 30, 0, 0, zone)
        val stripAt = ZonedDateTime.of(2026, 11, 12, 20, 0, 0, 0, zone)
        val morning = ZonedDateTime.of(2026, 11, 13, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
        val bed = ReminderWork.of(CollectionReminderScheduler.KIND_BED, bedAt)
        val strip = ReminderWork.of(CollectionReminderScheduler.KIND_STRIP, stripAt)
        assertFalse(
            ReminderGate.shouldSendBed(
                true, false, bed.plannedUtcMs, bed.validUntilUtcMs, night, morning, zone,
            ),
        )
        assertFalse(
            ReminderGate.shouldSendStrip(
                true, true, false, strip.plannedUtcMs, strip.validUntilUtcMs, night, morning, zone,
            ),
        )
        val onTime = bedAt.plusMinutes(10).toInstant().toEpochMilli()
        assertTrue(ReminderGate.shouldSendBed(true, false, bed.plannedUtcMs, bed.validUntilUtcMs, night, onTime, zone))
        assertEquals(5, java.time.Instant.ofEpochMilli(onTime).atZone(ZoneId.of("America/Los_Angeles")).hour)
        assertTrue(ReminderGate.stillDue(bed.plannedUtcMs, bed.validUntilUtcMs, night, onTime, zone))
    }
}
