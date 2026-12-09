package com.lab.ringcollect.testing.replay

import app.cash.turbine.test
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.EnrollFailure
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.core.model.repo.UserLabel
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FakeRepositoriesTest {
    /** 固定"现在"，保证数据确定：2026-11-11 14:20 北京时间。 */
    private val now = Instant.parse("2026-11-11T06:20:00Z").toEpochMilli()
    private val data = FakeData(nowUtcMs = now)
    private val from = now - 7 * FakeData.DAY_MS

    @Test
    fun `synthetic data covers both rings and all required metrics`() {
        val required = listOf(Metric.HR, Metric.SKIN_TEMP, Metric.STEPS, Metric.ACM_MAD, Metric.BEDTIME)
        for (device in data.devices) {
            for (metric in required) {
                assertTrue(
                    data.samples.any { it.deviceId == device.deviceId && it.metric == metric },
                    "${device.ringType} 缺少 $metric",
                )
            }
        }
        // 约 7 天
        val span = data.samples.maxOf { it.tsUtcMs } - data.samples.minOf { it.tsUtcMs }
        assertTrue(span > 6 * FakeData.DAY_MS, "跨度应约 7 天，实际 ${span / FakeData.DAY_MS} 天")
        // 唯一键 (device, metric, ts, seq) 不重复
        val keys = data.samples.map { listOf(it.deviceId, it.metric, it.tsUtcMs, it.seq) }
        assertEquals(keys.size, keys.toSet().size)
        // 区间型指标带 end
        assertTrue(data.samples.filter { it.metric == Metric.BEDTIME }.all { it.endUtcMs!! > it.tsUtcMs })
        // 数据是确定的
        assertEquals(data.samples, FakeData(nowUtcMs = now).samples)
    }

    @Test
    fun `participant flow emits and enroll validates QR`() = runTest {
        val repo = FakeRepositories(data, backgroundScope)
        assertEquals("P000", repo.participant.participant.first()?.code)

        repo.participant.participant.test {
            assertNotNull(awaitItem())
            repo.participant.reset()
            assertNull(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }

        val bad = repo.participant.enroll("hello")
        assertEquals(EnrollFailure.INVALID_FORMAT, (bad as EnrollResult.Failure).reason)

        val json = """{"v":2,"participant":"P023","server":"https://ring.lab.internal","upload_token":"t",""" +
            """"oura":{"serial":"A1B2C3D4E5F6","device_code":"01"},"xalgo":{"mac":"C0:2E:84:32:05:65","device_code":"01"}}"""
        val qr = "RINGCOLLECT2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        val ok = repo.participant.enroll(qr) as EnrollResult.Success
        assertEquals("P023", ok.participant.code)
        assertEquals("C0:2E:84:32:05:65", ok.xalgoMac)
        assertEquals("P023", repo.participant.participant.first()?.code)
        assertEquals(
            EnrollFailure.ALREADY_ENROLLED,
            (repo.participant.enroll(qr) as EnrollResult.Failure).reason,
        )
    }

    @Test
    fun `sample flows emit per metric and device filter works`() = runTest {
        val repo = FakeRepositories(data, backgroundScope)
        val hrAll = repo.samples.samples(Metric.HR, from, now).first()
        val hrOura = repo.samples.samples(Metric.HR, from, now, FakeData.OURA_ID).first()
        assertTrue(hrAll.isNotEmpty())
        assertTrue(hrOura.isNotEmpty() && hrOura.size < hrAll.size)
        assertTrue(hrOura.all { it.deviceId == FakeData.OURA_ID && it.metric == Metric.HR })
        assertTrue(hrAll.all { it.tsUtcMs in from until now })

        // Oura 的步数是估算值
        val ouraSteps = repo.samples.samples(Metric.STEPS, from, now, FakeData.OURA_ID).first()
        assertTrue(ouraSteps.isNotEmpty() && ouraSteps.all { it.source == SampleSource.DERIVED })

        // 追加样本后订阅者收到新值
        repo.samples.samples(Metric.WEAR, from, now).test {
            assertTrue(awaitItem().isEmpty())
            repo.samples.add(listOf(data.samples.first().copy(metric = Metric.WEAR, tsUtcMs = now - FakeData.HOUR_MS, value = 1.0)))
            assertEquals(1, awaitItem().size)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `hourly coverage shows gaps`() = runTest {
        val repo = FakeRepositories(data, backgroundScope)
        val to = data.floorToHour(now) + FakeData.HOUR_MS
        val coverage = repo.samples.hourlyCoverage(to - 24 * FakeData.HOUR_MS, to).first()
        assertEquals(48, coverage.size)                                   // 2 台设备 × 24 小时
        val oura = coverage.filter { it.ringType == RingType.OURA }.sortedBy { it.hourStartUtcMs }
        val xalgo = coverage.filter { it.ringType == RingType.XALGO }
        assertTrue(oura.take(10).all { it.hasData })
        assertFalse(oura.last().hasData)                                  // Oura 最近 2 小时没同步
        assertTrue(xalgo.last().hasData)
        assertTrue(xalgo.any { !it.hasData })                              // 昨天下午的空洞（本窗口内）
    }

    @Test
    fun `label repository emits upserts and soft deletes`() = runTest {
        val repo = FakeRepositories(data, backgroundScope)
        val period = repo.labels.labels(LabelType.PERIOD, from, now).first()
        assertEquals(1, period.size)
        assertTrue(period.single().endUtcMs != null)
        assertTrue(repo.labels.labels(LabelType.PERIOD_DAILY_CHECK, from, now).first().size >= 5)

        repo.labels.labels(LabelType.SYMPTOM, now - FakeData.DAY_MS, now + FakeData.DAY_MS).test {
            val before = awaitItem().size
            val id = repo.labels.upsert(
                UserLabel(
                    type = LabelType.SYMPTOM, startUtcMs = now, localDate = "2026-11-11",
                    valueJson = """{"items":["headache"],"note":""}""", createdUtcMs = now, updatedUtcMs = now,
                ),
            )
            assertTrue(id > 0)
            assertEquals(before + 1, awaitItem().size)
            repo.labels.softDelete(id)
            assertEquals(before, awaitItem().size)
            cancelAndIgnoreRemainingEvents()
        }
        assertTrue(repo.labels.allIncludingDeleted.any { it.deleted })    // 软删除：记录还在
    }

    @Test
    fun `device repository emits devices capture status and scan results`() = runTest {
        val repo = FakeRepositories(data, backgroundScope)
        val devices = repo.devices.devices.first()
        assertEquals(setOf(RingType.OURA, RingType.XALGO), devices.map { it.device.ringType }.toSet())
        assertTrue(devices.all { it.batteryPct != null })

        val capture = repo.devices.ouraCapture.first()
        assertTrue(capture.installed && capture.signatureMatches && capture.providerReady)
        assertEquals(data.ouraLatestUtcMs, capture.latestBleEventUtcMs)

        repo.devices.launchOura()
        assertEquals(1, repo.devices.launchOuraCount)

        val scans = repo.devices.scanXalgo().toList()
        assertEquals(listOf(0, 1, 2), scans.map { it.size })
        assertTrue(scans.last().first().matchesEnrolledMac)

        val bound = repo.devices.bindXalgo("C0:2E:84:32:05:99")
        assertEquals(0L, bound.device.deviceId)
        assertEquals(3, repo.devices.devices.first().size)
        val newId = repo.devices.devices.first().map { it.device.deviceId }.max()
        repo.devices.unbind(newId)
        assertEquals(2, repo.devices.devices.first().size)
    }

    @Test
    fun `sync controller runs through stages and finishes`() = runTest {
        val repo = FakeRepositories(data, backgroundScope)
        assertEquals(setOf(FakeData.OURA_ID, FakeData.XALGO_ID), repo.sync.state.value.keys)
        assertTrue(repo.sync.nightStreamEnabled.value)
        repo.sync.setNightStreamEnabled(false)
        assertFalse(repo.sync.nightStreamEnabled.value)

        repo.sync.state.test {
            awaitItem()                                                   // 初始状态
            repo.sync.syncNow(FakeData.XALGO_ID)
            var sawRunning = false
            while (true) {
                val s = awaitItem()[FakeData.XALGO_ID]!!
                if (s.running) sawRunning = true
                if (sawRunning && !s.running) break
            }
            cancelAndIgnoreRemainingEvents()
        }
        advanceUntilIdle()
        assertFalse(repo.sync.state.value.getValue(FakeData.XALGO_ID).running)
        assertEquals(now, repo.sync.state.value.getValue(FakeData.XALGO_ID).lastCompleteUtcMs)

        val sessions = repo.sync.recentSessions(10).first()
        assertEquals(10, sessions.size)
        assertEquals(sessions.sortedByDescending { it.startedUtcMs }, sessions)
        assertTrue(repo.sync.recentSessions().first().size > 20)
    }

    @Test
    fun `metrics repository derives nightly temperature steps and cycle prediction`() = runTest {
        val repo = FakeRepositories(data, backgroundScope)
        val nights = repo.metrics.nightlyTemperature(7).first()
        assertEquals(setOf(RingType.OURA, RingType.XALGO), nights.map { it.ringType }.toSet())
        assertTrue(nights.all { it.medianC in 30.0..40.0 && it.sampleCount > 0 })

        val steps = repo.metrics.dailySteps(7).first()
        assertTrue(steps.isNotEmpty())
        assertTrue(steps.filter { it.ringType == RingType.OURA }.all { it.estimated })
        assertTrue(steps.filter { it.ringType == RingType.XALGO }.none { it.estimated })

        val prediction = repo.metrics.cyclePrediction().first()
        assertNotNull(prediction)
        assertEquals(28.0, prediction!!.averageCycleDays)
    }

    @Test
    fun `export controller emits progress and records history`() = runTest {
        val repo = FakeRepositories(data, backgroundScope)
        val before = repo.export.history().first()
        assertEquals(1, before.size)

        val events = repo.export.export(ExportMode.INCREMENTAL, upload = true).toList()
        assertTrue(events.first() is ExportProgress.Running)
        assertTrue(events.any { it is ExportProgress.Saved })
        val done = events.last() as ExportProgress.Done
        assertEquals(UploadStatus.VERIFIED, done.row.uploadStatus)
        assertEquals(before.size + 1, repo.export.history().first().size)

        val noUpload = repo.export.export(ExportMode.FULL, upload = false).toList().last() as ExportProgress.Done
        assertEquals(UploadStatus.NONE, noUpload.row.uploadStatus)
        repo.export.retryUpload(noUpload.row.id)
        assertEquals(
            UploadStatus.VERIFIED,
            repo.export.history().first().first { it.id == noUpload.row.id }.uploadStatus,
        )

        assertTrue(repo.export.pingServer())
        repo.export.serverReachable = false
        assertFalse(repo.export.pingServer())
    }
}
