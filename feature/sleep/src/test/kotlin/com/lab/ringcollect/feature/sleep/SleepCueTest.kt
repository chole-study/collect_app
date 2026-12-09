package com.lab.ringcollect.feature.sleep

import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertFalse
import com.lab.ringcollect.testing.replay.assertNull
import com.lab.ringcollect.testing.replay.assertTrue
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.jupiter.api.Test

class SleepCueTest {
    @Test
    fun batteryPrompt_isSilentAtOrAbove25_andStrongerBelow15() {
        assertNull(batteryPrompt(null))
        assertNull(batteryPrompt(25))
        assertNull(batteryPrompt(80))
        assertEquals(BatteryPrompt.LOW, batteryPrompt(24))
        assertEquals(BatteryPrompt.LOW, batteryPrompt(15))
        assertEquals(BatteryPrompt.VERY_LOW, batteryPrompt(14))
        assertEquals(BatteryPrompt.VERY_LOW, batteryPrompt(0))
    }

    @Test
    fun remindersStayQuietAfterTonightIsAlreadyRecorded() {
        assertTrue(ReminderGate.sendBed(enabled = true, alreadyStartedTonight = false))
        assertFalse(ReminderGate.sendBed(enabled = true, alreadyStartedTonight = true))
        assertFalse(ReminderGate.sendBed(enabled = false, alreadyStartedTonight = false))

        assertTrue(ReminderGate.sendStrip(enabled = true, inSuggestWindow = true, alreadyRecorded = false))
        assertFalse(ReminderGate.sendStrip(enabled = true, inSuggestWindow = true, alreadyRecorded = true))
        assertFalse(ReminderGate.sendStrip(enabled = true, inSuggestWindow = false, alreadyRecorded = false))
        assertFalse(ReminderGate.sendStrip(enabled = false, inSuggestWindow = true, alreadyRecorded = false))
    }

    @Test
    fun bedReminderLooksAtTodaysSleepStart_andIgnoresDiscarded() {
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.of(2026, 11, 12)
        val start = today.atTime(23, 10).atZone(zone).toInstant().toEpochMilli()
        assertTrue(ReminderGate.startedToday(SessionKind.SLEEP, SessionStatus.ACTIVE, start, zone, today))
        assertFalse(ReminderGate.startedToday(SessionKind.SLEEP, SessionStatus.DISCARDED, start, zone, today))
        assertFalse(ReminderGate.startedToday(SessionKind.EXERCISE, SessionStatus.ACTIVE, start, zone, today))
        assertFalse(ReminderGate.startedToday(SessionKind.SLEEP, SessionStatus.ACTIVE, start, zone, today.minusDays(1)))
    }

    @Test
    fun earlyMorningSleepDoesNotSuppressTonightsReminder() {
        val zone = ZoneId.of("Asia/Shanghai")
        val night = LocalDate.of(2026, 11, 12)
        val early = night.atTime(0, 30).atZone(zone).toInstant().toEpochMilli()
        assertFalse(
            ReminderGate.startedThisNight(SessionKind.SLEEP, SessionStatus.ENDED, early, zone, night),
            "12日00:30就寝属于上一晚，不能挡住12日21:30",
        )
        val daytime = night.atTime(14, 0).atZone(zone).toInstant().toEpochMilli()
        assertFalse(ReminderGate.startedThisNight(SessionKind.SLEEP, SessionStatus.ENDED, daytime, zone, night))
        val tonight = night.atTime(23, 10).atZone(zone).toInstant().toEpochMilli()
        assertTrue(ReminderGate.startedThisNight(SessionKind.SLEEP, SessionStatus.ACTIVE, tonight, zone, night))

        val planned = night.atTime(21, 30).atZone(zone)
        val until = planned.plusMinutes(ReminderGate.GRACE_MINUTES).toInstant().toEpochMilli()
        val atReminder = planned.toInstant().toEpochMilli()
        assertTrue(
            ReminderGate.shouldSendBed(
                enabled = true,
                alreadyStartedTonight = ReminderGate.startedThisNight(SessionKind.SLEEP, SessionStatus.ENDED, early, zone, night),
                plannedUtcMs = atReminder,
                validUntilUtcMs = until,
                plannedLocalDate = night,
                nowUtcMs = atReminder,
                zone = zone,
            ),
        )
    }

    @Test
    fun expiredReminderIsSkippedTheNextMorning() {
        val zone = ZoneId.of("Asia/Shanghai")
        val night = LocalDate.of(2026, 11, 12)
        val bed = ZonedDateTime.of(2026, 11, 12, 21, 30, 0, 0, zone)
        val strip = ZonedDateTime.of(2026, 11, 12, 20, 0, 0, 0, zone)
        val morning = ZonedDateTime.of(2026, 11, 13, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
        val bedUntil = bed.plusMinutes(ReminderGate.GRACE_MINUTES).toInstant().toEpochMilli()
        val stripUntil = strip.plusMinutes(ReminderGate.GRACE_MINUTES).toInstant().toEpochMilli()
        assertFalse(
            ReminderGate.shouldSendBed(true, false, bed.toInstant().toEpochMilli(), bedUntil, night, morning, zone),
            "次日上午不补发准备睡觉",
        )
        assertFalse(
            ReminderGate.shouldSendStrip(true, true, false, strip.toInstant().toEpochMilli(), stripUntil, night, morning, zone),
            "次日上午不按新日期补发试纸提醒",
        )
        val onTime = bed.plusMinutes(10).toInstant().toEpochMilli()
        assertTrue(ReminderGate.shouldSendBed(true, false, bed.toInstant().toEpochMilli(), bedUntil, night, onTime, zone))
        val losAngelesHour = java.time.Instant.ofEpochMilli(onTime).atZone(ZoneId.of("America/Los_Angeles")).hour
        assertEquals(5, losAngelesHour)
        assertTrue(
            ReminderGate.stillDue(bed.toInstant().toEpochMilli(), bedUntil, night, onTime, zone),
            "按排程时的上海时区判断，不改发到新时区的早晨",
        )
    }
}
