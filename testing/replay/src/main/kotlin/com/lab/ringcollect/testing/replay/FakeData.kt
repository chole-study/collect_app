package com.lab.ringcollect.testing.replay

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.repo.ExportRow
import com.lab.ringcollect.core.model.repo.SyncSessionRow
import com.lab.ringcollect.core.model.repo.SyncTrigger
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.core.model.repo.UserLabel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * 约 7 天的确定性合成数据（固定随机种子，同样的 [nowUtcMs] 永远得到同样的数据）。
 *
 * 内容：
 * - 两枚戒指（[OURA_ID]、[XALGO_ID]）的 HR、SKIN_TEMP、STEPS、ACM_MAD、BEDTIME 样本；
 * - XALGO 昨天下午有 3 小时空洞，Oura 最近 2 小时没有数据（还没同步），用来演示"数据完整度"；
 * - 一段经期标签（[PERIOD_START_DAY_OFFSET] 天前开始，持续 5 天）+ 逐日打卡、症状、睡眠日记、运动、未佩戴；
 * - 每台设备约 28 条同步记录、一条已上传的导出记录。
 */
class FakeData(
    val nowUtcMs: Long = System.currentTimeMillis(),
    val zone: ZoneId = ZoneId.of("Asia/Shanghai"),
    val days: Int = 7,
) {
    val oura = BoundDevice(
        deviceId = OURA_ID, ringType = RingType.OURA, mac = "AA:BB:CC:00:00:01",
        serial = "A1B2C3D4E5F6", model = "COR_08", firmware = "3.1.0", adNamePrefix = "Oura",
    )
    val xalgo = BoundDevice(
        deviceId = XALGO_ID, ringType = RingType.XALGO, mac = "C0:2E:84:32:05:65",
        serial = "XR0000000000A023", model = "XALGO_RING", firmware = "1.00.00", adNamePrefix = "XALGO_RING",
    )
    val devices: List<BoundDevice> = listOf(oura, xalgo)

    /** 数据起点（对齐到整点）。 */
    val startUtcMs: Long = floorToHour(nowUtcMs - days * DAY_MS)

    /** Oura 最近一次同步到的时间：2 小时前。 */
    val ouraLatestUtcMs: Long = nowUtcMs - 2 * HOUR_MS

    /** XALGO 最近一次同步到的时间：10 分钟前。 */
    val xalgoLatestUtcMs: Long = nowUtcMs - 10 * 60_000L

    /** XALGO 昨天下午的空洞 [14:00, 17:00)，本地时间。 */
    private val xalgoGapStart: Long = localTimeUtcMs(LocalDate.ofInstant(Instant.ofEpochMilli(nowUtcMs), zone).minusDays(1), 14)
    private val xalgoGapEnd: Long = xalgoGapStart + 3 * HOUR_MS

    val samples: List<Sample> = buildSamples()
    val labels: List<UserLabel> = buildLabels()
    val sessions: List<SyncSessionRow> = buildSessions()
    val exports: List<ExportRow> = buildExports()

    fun floorToHour(utcMs: Long): Long {
        val off = zone.rules.getOffset(Instant.ofEpochMilli(utcMs)).totalSeconds * 1000L
        return Math.floorDiv(utcMs + off, HOUR_MS) * HOUR_MS - off
    }

    fun localHour(utcMs: Long): Int = Instant.ofEpochMilli(utcMs).atZone(zone).hour

    fun localDate(utcMs: Long): LocalDate = Instant.ofEpochMilli(utcMs).atZone(zone).toLocalDate()

    /** 本地日期 [date] 的 [hour] 点 [minute] 分对应的 UTC 毫秒（[minute] 可以超过 59，会进位）。 */
    fun localTimeUtcMs(date: LocalDate, hour: Int, minute: Int = 0): Long =
        date.atStartOfDay(zone).toLocalDateTime().plusMinutes(hour * 60L + minute).atZone(zone).toInstant().toEpochMilli()

    private fun isAsleep(utcMs: Long): Boolean {
        val h = localHour(utcMs)
        return h >= 23 || h < 7
    }

    private fun latestFor(deviceId: Long) = if (deviceId == OURA_ID) ouraLatestUtcMs else xalgoLatestUtcMs

    private fun buildSamples(): List<Sample> {
        val rnd = Random(20261111)
        val out = ArrayList<Sample>(8000)
        val today = localDate(nowUtcMs)
        for (device in devices) {
            val id = device.deviceId
            val latest = latestFor(id)
            val isOura = device.ringType == RingType.OURA

            // HR：每 5 分钟一条；睡眠时 50–60，白天 65–95
            var t = startUtcMs
            while (t <= latest) {
                if (!inXalgoGap(id, t)) {
                    val asleep = isAsleep(t)
                    val h = localHour(t)
                    val base = if (asleep) 54.0 else 72.0 + 8.0 * sin((h - 6) / 24.0 * 2 * PI)
                    val hr = (base + rnd.nextDouble(-4.0, 4.0) + if (isOura) 1.0 else 0.0).roundToInt()
                    out += Sample(id, Metric.HR, t, value = hr.toDouble(), quality = 90 + rnd.nextInt(10))
                }
                t += 5 * 60_000L
            }

            // SKIN_TEMP：每 10 分钟一条；夜间更高；最后 3 天整体抬高 0.3℃（演示双相体温）
            t = startUtcMs
            while (t <= latest) {
                if (!inXalgoGap(id, t)) {
                    val daysAgo = (today.toEpochDay() - localDate(t).toEpochDay()).toInt()
                    val lutealShift = if (daysAgo <= 2) 0.3 else 0.0
                    val base = (if (isOura) 34.0 else 34.4) + if (isAsleep(t)) 0.8 else -0.4
                    val temp = base + lutealShift + rnd.nextDouble(-0.12, 0.12)
                    out += Sample(id, Metric.SKIN_TEMP, t, value = round2(temp))
                }
                t += 10 * 60_000L
            }

            // STEPS：每 30 分钟增量，07:00–22:00；Oura 为估算值（DERIVED）
            t = floorToHour(startUtcMs)
            while (t <= latest) {
                val h = localHour(t)
                if (h in 7..21 && t >= startUtcMs && !inXalgoGap(id, t)) {
                    val steps = if (rnd.nextInt(4) == 0) 0 else rnd.nextInt(20, 420)
                    if (steps > 0) {
                        out += Sample(
                            id, Metric.STEPS, t, value = steps.toDouble(),
                            source = if (isOura) SampleSource.DERIVED else SampleSource.RING,
                            extraJson = if (isOura) """{"estimated":true}""" else null,
                        )
                    }
                }
                t += 30 * 60_000L
            }

            // ACM_MAD：睡眠期每 5 分钟一条（实际是 30 s，这里降采样）
            t = startUtcMs
            while (t <= latest) {
                if (isAsleep(t) && !inXalgoGap(id, t)) {
                    val mad = if (rnd.nextInt(12) == 0) rnd.nextDouble(20.0, 60.0) else rnd.nextDouble(0.5, 6.0)
                    out += Sample(id, Metric.ACM_MAD, t, value = round2(mad), value2 = round2(mad * 2.5))
                }
                t += 5 * 60_000L
            }

            // BEDTIME：每晚一条，ts=入睡，end=醒来
            for (d in 0..days) {
                val wakeDate = today.minusDays(d.toLong())
                val bedStart = localTimeUtcMs(wakeDate.minusDays(1), 23, rnd.nextInt(0, 45))
                val bedEnd = localTimeUtcMs(wakeDate, 6, 30 + rnd.nextInt(0, 45))
                if (bedStart >= startUtcMs && bedEnd <= latest) {
                    out += Sample(id, Metric.BEDTIME, bedStart, endUtcMs = bedEnd)
                }
            }
        }
        return out.sortedWith(compareBy({ it.deviceId }, { it.metric }, { it.tsUtcMs }, { it.seq }))
    }

    private fun inXalgoGap(deviceId: Long, t: Long) = deviceId == XALGO_ID && t in xalgoGapStart until xalgoGapEnd

    private fun buildLabels(): List<UserLabel> {
        val today = localDate(nowUtcMs)
        val periodStartDate = today.minusDays(PERIOD_START_DAY_OFFSET.toLong())
        val periodEndDate = periodStartDate.plusDays(4)
        val out = ArrayList<UserLabel>()
        var id = 1L
        fun label(type: LabelType, start: Long, end: Long?, date: String?, json: String) =
            UserLabel(id++, type, start, end, date, json, createdUtcMs = start, updatedUtcMs = start)

        // 一段经期
        out += label(
            LabelType.PERIOD,
            localTimeUtcMs(periodStartDate, 8), localTimeUtcMs(periodEndDate, 20), null,
            """{"flow":"medium"}""",
        )
        // 逐日打卡：经期 5 天 + 之后的非经期天
        var d = periodStartDate
        while (!d.isAfter(today.minusDays(1))) {
            val inPeriod = !d.isAfter(periodEndDate)
            val flow = when ((d.toEpochDay() - periodStartDate.toEpochDay()).toInt()) {
                0 -> "heavy"; 1 -> "heavy"; 2 -> "medium"; 3 -> "light"; else -> "spotting"
            }
            out += label(
                LabelType.PERIOD_DAILY_CHECK, localTimeUtcMs(d, 21), null, d.toString(),
                if (inPeriod) """{"is_period":true,"flow":"$flow"}""" else """{"is_period":false}""",
            )
            d = d.plusDays(1)
        }
        out += label(
            LabelType.SYMPTOM, localTimeUtcMs(periodStartDate, 9), null, periodStartDate.toString(),
            """{"items":["cramps","fatigue"],"note":""}""",
        )
        // 睡眠日记（昨天）
        out += label(
            LabelType.SLEEP_DIARY, localTimeUtcMs(today, 8), null, today.toString(),
            """{"quality":4,"bed_time":"23:30","wake_time":"07:10","awakenings":1,"note":""}""",
        )
        // 一次运动
        val exerciseStart = localTimeUtcMs(today.minusDays(1), 18, 30)
        out += label(
            LabelType.EXERCISE, exerciseStart, exerciseStart + 40 * 60_000L, today.minusDays(1).toString(),
            """{"activity":"run","intensity":"mid","note":""}""",
        )
        // 一次未佩戴（XALGO 昨天下午那段空洞）
        out += label(
            LabelType.NOT_WORN, xalgoGapStart, xalgoGapEnd, null,
            """{"reason":"charging","ring":"XALGO"}""",
        )
        return out
    }

    private fun buildSessions(): List<SyncSessionRow> {
        val rnd = Random(7)
        val out = ArrayList<SyncSessionRow>()
        var id = 1L
        for (device in devices) {
            val latest = latestFor(device.deviceId)
            var t = floorToHour(startUtcMs) + 6 * HOUR_MS
            while (t <= latest) {
                val isLastXalgo = device.deviceId == XALGO_ID && t + 6 * HOUR_MS > latest
                val trigger = when (localHour(t)) {
                    in 6..8 -> SyncTrigger.WAKE
                    else -> SyncTrigger.SCHEDULED
                }
                val failed = isLastXalgo
                out += SyncSessionRow(
                    id = id++, deviceId = device.deviceId, ringType = device.ringType, trigger = trigger,
                    startedUtcMs = t, endedUtcMs = t + 25_000L,
                    stageReached = if (failed) SyncStage.DOWNLOADING else SyncStage.FINISHING,
                    error = if (failed) SyncError.BATCH_INCOMPLETE else null,
                    complete = !failed,
                    rawCount = rnd.nextInt(200, 3000), sampleCount = rnd.nextInt(100, 1500),
                    batteryPct = 80 - ((t - startUtcMs) / DAY_MS).toInt() * 4,
                    firmware = device.firmware,
                )
                t += 6 * HOUR_MS
            }
        }
        return out.sortedByDescending { it.startedUtcMs }
    }

    private fun buildExports(): List<ExportRow> = listOf(
        ExportRow(
            id = 1, createdUtcMs = nowUtcMs - 3 * DAY_MS,
            rangeStartUtcMs = startUtcMs, rangeEndUtcMs = nowUtcMs - 3 * DAY_MS,
            fileName = "P000_${compactDate(startUtcMs)}-${compactDate(nowUtcMs - 3 * DAY_MS)}_1.zip",
            bytes = 18_432_000, sha256 = "0".repeat(64),
            savedPath = "content://downloads/ringcollect/1", uploadId = "u_demo_1",
            uploadedUtcMs = nowUtcMs - 3 * DAY_MS + 600_000L, uploadStatus = UploadStatus.VERIFIED,
        ),
    )

    private fun compactDate(utcMs: Long) = localDate(utcMs).toString().replace("-", "")

    private fun round2(v: Double) = (v * 100).roundToInt() / 100.0

    companion object {
        const val OURA_ID = 1L
        const val XALGO_ID = 2L
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 24 * HOUR_MS

        /** 经期标签从几天前开始。 */
        const val PERIOD_START_DAY_OFFSET = 6
    }
}
