package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncSummary
import com.lab.ringcollect.core.model.repo.SyncTrigger
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncPoliciesTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private fun at(h: Int, m: Int = 0): Long = ZonedDateTime.of(2026, 11, 11, h, m, 0, 0, zone).toInstant().toEpochMilli()
    private val min = 60_000L
    private val hour = 3_600_000L

    // ---- 夜间窗口 ----

    @Test
    fun nightWindowCrossesMidnight() {
        val w = NightWindow()
        assertTrue(w.contains(LocalTime.of(22, 0)))
        assertTrue(w.contains(LocalTime.of(23, 59)))
        assertTrue(w.contains(LocalTime.of(0, 0)))
        assertTrue(w.contains(LocalTime.of(8, 59)))
        assertFalse(w.contains(LocalTime.of(9, 0)))
        assertFalse(w.contains(LocalTime.of(12, 0)))
        assertFalse(w.contains(LocalTime.of(21, 59)))
    }

    @Test
    fun nightStreamNeedsSwitchAndWindow_andUsesInjectedZone() {
        assertTrue(NightWindowPolicy.shouldStream(true, at(23), zone))
        assertFalse(NightWindowPolicy.shouldStream(false, at(23), zone))
        assertFalse(NightWindowPolicy.shouldStream(true, at(14), zone))
        // 同一时刻换时区，结果跟着变：证明没有偷用系统默认时区
        val utc = ZoneId.of("UTC")
        assertFalse(NightWindowPolicy.shouldStream(true, at(23), utc)) // 23:00 +08 = 15:00 UTC
    }

    // ---- 解锁触发 ----

    @Test
    fun morningUnlockTriggersWakeSyncOncePerDay() {
        val now = at(7, 30)
        assertEquals(SyncTrigger.WAKE, UnlockSyncPolicy.decide(now, zone, lastWakeLocalDate = null, lastAttemptUtcMs = now - hour, lastCompleteUtcMs = now - 10 * hour))
        // 今天已经醒来同步过：落到普通补偿规则
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        assertNull(UnlockSyncPolicy.decide(now, zone, today, lastAttemptUtcMs = now - 10 * min, lastCompleteUtcMs = now - 10 * min))
    }

    @Test
    fun wakeSyncIsThrottledWhenTheLastAttemptFailedJustNow() {
        val now = at(7, 30)
        assertNull(UnlockSyncPolicy.decide(now, zone, null, lastAttemptUtcMs = now - 2 * min, lastCompleteUtcMs = null))
        assertEquals(SyncTrigger.WAKE, UnlockSyncPolicy.decide(now, zone, null, lastAttemptUtcMs = now - 6 * min, lastCompleteUtcMs = null))
    }

    @Test
    fun daytimeUnlockOnlySyncsWhenStaleAndNotTooOften() {
        val now = at(15)
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        // 最近同步过：不触发
        assertNull(UnlockSyncPolicy.decide(now, zone, today, now - 3 * hour, lastCompleteUtcMs = now - hour))
        // 超过 2 小时没同步且距上次尝试 ≥ 30 分钟：补偿
        assertEquals(SyncTrigger.SCHEDULED, UnlockSyncPolicy.decide(now, zone, today, now - 40 * min, lastCompleteUtcMs = now - 3 * hour))
        // 刚尝试过：不重复
        assertNull(UnlockSyncPolicy.decide(now, zone, today, now - 10 * min, lastCompleteUtcMs = now - 3 * hour))
        // 从没成功过
        assertEquals(SyncTrigger.SCHEDULED, UnlockSyncPolicy.decide(now, zone, today, now - hour, lastCompleteUtcMs = null))
    }

    // ---- 过期提醒 ----

    @Test
    fun staleReminders() {
        val now = at(12)
        assertNull(StaleDataPolicy.ouraReminder(now, now - 17 * hour, hasOura = true))
        assertEquals("oura_stale", StaleDataPolicy.ouraReminder(now, now - 19 * hour, true)!!.key)
        assertEquals("oura_stale", StaleDataPolicy.ouraReminder(now, null, true)!!.key)
        assertNull(StaleDataPolicy.ouraReminder(now, null, hasOura = false))

        assertNull(StaleDataPolicy.xalgoReminder(now, now - 7 * hour, true))
        assertEquals("xalgo_stale", StaleDataPolicy.xalgoReminder(now, now - 9 * hour, true)!!.key)
        assertNull(StaleDataPolicy.xalgoReminder(now, null, hasXalgo = false))
    }

    @Test
    fun remindersRespectQuietHoursAndGap() {
        assertFalse(StaleDataPolicy.mayNotifyNow(at(23), zone, null))
        assertFalse(StaleDataPolicy.mayNotifyNow(at(7, 59), zone, null))
        assertTrue(StaleDataPolicy.mayNotifyNow(at(8, 0), zone, null))
        assertTrue(StaleDataPolicy.mayNotifyNow(at(12), zone, at(12) - 5 * hour))
        assertFalse(StaleDataPolicy.mayNotifyNow(at(12), zone, at(12) - 3 * hour))
    }

    // ---- 抢占 ----

    @Test
    fun onlyScheduledAndStreamCannotPreemptTheNightStream() {
        assertFalse(StreamPreemptPolicy.mayPreempt(SyncTrigger.SCHEDULED))
        assertFalse(StreamPreemptPolicy.mayPreempt(SyncTrigger.STREAM))
        assertTrue(StreamPreemptPolicy.mayPreempt(SyncTrigger.MANUAL))
        assertTrue(StreamPreemptPolicy.mayPreempt(SyncTrigger.WAKE))
    }

    // ---- 后台保活步骤 ----

    @Test
    fun keepAliveStepsAreBrandSpecificWithCommonTail() {
        val xiaomi = BackgroundKeepAliveGuide.stepsFor("Xiaomi")
        val redmi = BackgroundKeepAliveGuide.stepsFor("REDMI")
        assertEquals(xiaomi, redmi)
        assertTrue(xiaomi.any { it.contains("自启动") })
        assertTrue(BackgroundKeepAliveGuide.stepsFor("HUAWEI").any { it.contains("应用启动管理") })
        assertTrue(BackgroundKeepAliveGuide.stepsFor("HONOR").any { it.contains("应用启动管理") })
        assertTrue(BackgroundKeepAliveGuide.stepsFor("OPPO").any { it.contains("睡眠待机") })
        assertTrue(BackgroundKeepAliveGuide.stepsFor("vivo").any { it.contains("i 管家") })
        assertTrue(BackgroundKeepAliveGuide.stepsFor("samsung").any { it.contains("休眠应用") })
        // 未知品牌只有通用步骤，所有品牌都带"忽略电池优化"
        val unknown = BackgroundKeepAliveGuide.stepsFor("Pixel")
        assertEquals(2, unknown.size)
        assertTrue(xiaomi.size > unknown.size)
        assertTrue(xiaomi.takeLast(2) == unknown)
    }

    // ---- 日志脱敏 ----

    @Test
    fun logSanitizerRemovesLongHexAndNewlines() {
        val hex = "0102030405060708090a0b0c0d0e0f10"
        val cleaned = LogSanitizer.clean("key=$hex\nnext\tline")
        assertFalse(cleaned.contains(hex))
        assertFalse(cleaned.contains('\n'))
        assertFalse(cleaned.contains('\t'))
        assertTrue(cleaned.contains("***"))
        // 短的十六进制（如 MAC 末段、类型号）不受影响
        assertEquals("type=0A seq=1F", LogSanitizer.clean("type=0A seq=1F"))
        assertEquals("**:**:**:DD:EE:FF", LogSanitizer.maskMac("AA:BB:CC:DD:EE:FF"))
        assertEquals("**", LogSanitizer.maskMac("garbage"))
    }

    // ---- 多个 ZIP 的汇总 ----

    private fun summary(complete: Boolean, error: SyncError? = null) = SyncSummary(1, complete, error = error)

    @Test
    fun judgeImport_allGood() {
        val v = judgeImport(listOf(summary(true), summary(true)), null)
        assertTrue(v.complete)
        assertNull(v.error)
    }

    @Test
    fun judgeImport_goodWithRewriteWarningKeepsTheWarning() {
        val v = judgeImport(listOf(summary(true, SyncError.CAPTURE_FILE_REWRITTEN)), null)
        assertTrue(v.complete)
        assertEquals(SyncError.CAPTURE_FILE_REWRITTEN, v.error)
    }

    @Test
    fun judgeImport_someBadStillCompletesWithFirstBadErrorAsWarning() {
        val v = judgeImport(
            listOf(summary(false, SyncError.OURA_CAPTURE_INVALID_ARCHIVE), summary(true), summary(false, SyncError.OURA_CAPTURE_ZIP_INCOMPLETE)),
            null,
        )
        assertTrue(v.complete)
        assertEquals(SyncError.OURA_CAPTURE_INVALID_ARCHIVE, v.error)
    }

    @Test
    fun judgeImport_allBadIsIncomplete() {
        val v = judgeImport(listOf(summary(false, SyncError.OURA_CAPTURE_ZIP_INCOMPLETE), summary(false)), null)
        assertFalse(v.complete)
        assertEquals(SyncError.OURA_CAPTURE_ZIP_INCOMPLETE, v.error)
        assertFalse(v.noNewZip)
        // 坏包没带错误码时给通用的"校验未通过"
        assertEquals(SyncError.OURA_CAPTURE_INVALID_ARCHIVE, judgeImport(listOf(summary(false)), null).error)
    }

    @Test
    fun judgeImport_noZipAndFatalErrors() {
        val none = judgeImport(emptyList(), null)
        assertFalse(none.complete)
        assertEquals(SyncError.OURA_CAPTURE_NO_NEW_ZIP, none.error)
        assertTrue(none.noNewZip)

        val fatal = judgeImport(listOf(summary(true)), SyncError.OURA_CAPTURE_IMPORT_CANCELLED)
        assertFalse(fatal.complete)
        assertEquals(SyncError.OURA_CAPTURE_IMPORT_CANCELLED, fatal.error)
        assertFalse(fatal.noNewZip)
        assertTrue(judgeImport(emptyList(), SyncError.OURA_CAPTURE_NO_NEW_ZIP).noNewZip)
        assertNotNull(fatal)
    }
}
