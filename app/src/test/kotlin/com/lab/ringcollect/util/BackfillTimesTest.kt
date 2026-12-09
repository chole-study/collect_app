package com.lab.ringcollect.util

import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BackfillTimesTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int) = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun parsesLooseInputs() {
        assertEquals(LocalTime.of(7, 5), BackfillTimes.parseHm("7:05"))
        assertEquals(LocalTime.of(23, 30), BackfillTimes.parseHm("2330"))
        assertEquals(LocalTime.of(23, 30), BackfillTimes.parseHm(" 23：30 "))
        assertNull(BackfillTimes.parseHm("24:00"))
        assertNull(BackfillTimes.parseHm("7:60"))
        assertNull(BackfillTimes.parseHm("abc"))
    }

    @Test
    fun sleepBackfill_wakeIsLatestPastAndBedIsTheNightBefore() {
        val now = ms(2026, 11, 12, 9, 0)
        val (bed, wake) = BackfillTimes.range("23:30", "07:10", now, zone)!!
        assertEquals(ms(2026, 11, 11, 23, 30), bed)
        assertEquals(ms(2026, 11, 12, 7, 10), wake)
    }

    @Test
    fun wakeTimeLaterThanNow_meansYesterday() {
        val now = ms(2026, 11, 12, 6, 0)
        val (bed, wake) = BackfillTimes.range("22:50", "07:10", now, zone)!!
        assertEquals(ms(2026, 11, 11, 7, 10), wake)
        assertEquals(ms(2026, 11, 10, 22, 50), bed)
    }

    @Test
    fun exerciseSameDay() {
        val now = ms(2026, 11, 12, 20, 0)
        val (start, end) = BackfillTimes.range("18:00", "18:40", now, zone)!!
        assertEquals(ms(2026, 11, 12, 18, 0), start)
        assertEquals(ms(2026, 11, 12, 18, 40), end)
    }

    @Test
    fun forgottenEnd_mustBeAfterStartAndNotInFuture() {
        val start = ms(2026, 11, 11, 23, 0)
        val now = ms(2026, 11, 12, 13, 0) // 睡了 14 小时，正在提示
        assertEquals(ms(2026, 11, 12, 7, 0), BackfillTimes.endAfter(start, "07:00", now, zone))
        // 23:00 就是开始时间本身 → 不合理
        assertNull(BackfillTimes.endAfter(start, "23:00", ms(2026, 11, 11, 23, 30), zone))
        assertNull(BackfillTimes.endAfter(start, "xx", now, zone))
    }

    @Test
    fun durationAndClockFormats() {
        assertEquals("7 小时 32 分", formatDuration((7 * 60 + 32) * 60_000L))
        assertEquals("42 分", formatDuration(42 * 60_000L))
        assertEquals("不到 1 分", formatDuration(10_000L))
        assertEquals("05:09", formatClock(309_000L))
        assertEquals("1:02:03", formatClock(3_723_000L))
    }
}
