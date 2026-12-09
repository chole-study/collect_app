package com.lab.ringcollect.feature.cycle

import com.lab.ringcollect.core.model.LabelSource
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.session.AttachmentOwnerType
import com.lab.ringcollect.testing.replay.FixedTimeSource
import com.lab.ringcollect.testing.replay.InMemoryAttachmentRepository
import com.lab.ringcollect.testing.replay.InMemoryLabelRepository
import com.lab.ringcollect.testing.replay.assertEquals
import com.lab.ringcollect.testing.replay.assertFalse
import com.lab.ringcollect.testing.replay.assertNotNull
import com.lab.ringcollect.testing.replay.assertNull
import com.lab.ringcollect.testing.replay.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

internal const val DAY = 24L * 3_600_000L

internal class CycleEnv {
    // 2026-11-10 04:00 UTC = 12:00 Asia/Shanghai
    val time = FixedTimeSource(1_794_283_200_000L)
    val labels = InMemoryLabelRepository()
    val attachments = InMemoryAttachmentRepository()
    val repo = DefaultCycleRepository(labels, attachments, time)
    val photo = SanitizedPhoto(byteArrayOf(1, 2, 3, 4), 640, 480)
}

class CycleRepositoryTest {
    @Test
    fun changingEnrollmentDuringDailyLookupCannotUpdateTheNextPersonsExistingLabel() = runTest {
        val base = InMemoryLabelRepository()
        base.enrollmentId = 2
        val time = FixedTimeSource(1_794_283_200_000L)
        val start = java.time.LocalDate.parse("2026-11-10").atStartOfDay(time.zone()).toInstant().toEpochMilli()
        base.upsert(com.lab.ringcollect.core.model.repo.UserLabel(
            enrollmentId=2,type=LabelType.PERIOD_DAILY_CHECK,startUtcMs=start,localDate="2026-11-10",
            valueJson="{\"is_period\":true,\"flow\":\"light\"}",createdUtcMs=time.now,updatedUtcMs=time.now,
        ))
        base.enrollmentId = 1
        val guarded = object : com.lab.ringcollect.core.model.repo.LabelRepository by base {
            override fun labels(type: LabelType, fromUtcMs: Long, toUtcMs: Long) = kotlinx.coroutines.flow.flow {
                base.enrollmentId = 2 // The first read suspends while A ends and B becomes current.
                emit(base.snapshot.filter { it.type == type })
            }
            override suspend fun upsert(label: com.lab.ringcollect.core.model.repo.UserLabel): Long {
                require(label.enrollmentId == base.enrollmentId)
                return base.upsert(label)
            }
        }
        val repo=DefaultCycleRepository(guarded,InMemoryAttachmentRepository(),time)
        assertTrue(runCatching { repo.setDailyFlow("2026-11-10",true,PeriodFlow.HEAVY) }.isFailure)
        assertTrue(base.snapshot.single().valueJson.contains("light"))
    }


    @Test
    fun period_startThenEnd_roundTrips_andOnlyOneOpenAtATime() = runTest {
        val e = CycleEnv()
        val id = assertNotNull(e.repo.startPeriod("2026-11-08", PeriodFlow.MEDIUM))
        assertNull(e.repo.startPeriod("2026-11-09", PeriodFlow.LIGHT), "上一段没结束不能再开始")
        var snap = e.repo.observe().first()
        assertEquals("2026-11-08", snap.openPeriod?.startLocalDate)
        assertEquals(LabelSource.BACKFILL, e.labels.snapshot.single().source) // 8 号开始、今天(10 号)才记 → 补录

        assertFalse(e.repo.endPeriod(id, "2026-11-07"), "结束早于开始无效")
        assertTrue(e.repo.endPeriod(id, "2026-11-12"))
        snap = e.repo.observe().first()
        assertNull(snap.openPeriod)
        assertEquals("2026-11-12", snap.periods.single().endLocalDate)
        assertEquals(PeriodFlow.MEDIUM, snap.periods.single().flow)
        assertNotNull(e.repo.startPeriod("2026-12-06", PeriodFlow.HEAVY))
    }

    @Test
    fun completedPeriodCanBeBackfilledBeforeExistingPeriodWithoutOverlap() = runTest {
        val e = CycleEnv()
        assertNotNull(e.repo.startPeriod("2026-11-10", PeriodFlow.MEDIUM, "2026-11-10"))
        assertNull(e.repo.startPeriod("2026-10-10", PeriodFlow.LIGHT))
        assertNull(e.repo.startPeriod("2026-10-10", PeriodFlow.LIGHT, "2026-11-10"))
        assertNotNull(e.repo.startPeriod("2026-10-10", PeriodFlow.LIGHT, "2026-10-15"))
        val snapshot = e.repo.observe().first()
        assertNull(snapshot.openPeriod)
        assertEquals(listOf("2026-11-10", "2026-10-10"), snapshot.periods.map { it.startLocalDate })
        assertTrue(e.labels.snapshot.all { it.valueJson.contains("reported_period_start") })
        assertTrue(e.labels.snapshot.all { it.valueJson.contains("end_recorded_utc_ms") })
    }

    @Test
    fun periodStartedToday_isUserSource_withTimezoneOffset() = runTest {
        val e = CycleEnv()
        e.repo.startPeriod("2026-11-10", PeriodFlow.SPOTTING)
        val l = e.labels.snapshot.single()
        assertEquals(LabelSource.USER, l.source)
        assertEquals(480, l.tzOffsetMin)
        assertNull(l.sessionId, "女性模块的标签不挂会话")
        assertEquals(LabelType.PERIOD, l.type)
    }

    @Test
    fun dailyFlow_oneRowPerDay_overwrites() = runTest {
        val e = CycleEnv()
        val a = e.repo.setDailyFlow("2026-11-10", true, PeriodFlow.LIGHT)
        val b = e.repo.setDailyFlow("2026-11-10", true, PeriodFlow.HEAVY)
        assertEquals(a, b)
        val d = e.repo.observe().first().dailyFlow.single()
        assertEquals(PeriodFlow.HEAVY, d.flow)
        e.repo.setDailyFlow("2026-11-10", false, null)
        assertEquals(false, e.repo.observe().first().dailyFlow.single().isPeriod)
    }

    @Test
    fun earlierDailyFlowMovesOpenPeriodStartAndKeepsFormerFirstDaysFlow() = runTest {
        val e = CycleEnv()
        val id = assertNotNull(e.repo.startPeriod("2026-11-10", PeriodFlow.MEDIUM))
        val earlier = e.repo.setDailyFlow("2026-11-09", true, PeriodFlow.LIGHT)
        assertEquals(earlier, e.repo.setDailyFlow("2026-11-09", true, PeriodFlow.LIGHT))
        val snapshot = e.repo.observe().first()
        assertEquals(id, snapshot.openPeriod?.labelId)
        assertEquals("2026-11-09", snapshot.openPeriod?.startLocalDate)
        assertEquals(PeriodFlow.LIGHT, snapshot.openPeriod?.flow)
        assertEquals(mapOf("2026-11-09" to PeriodFlow.LIGHT, "2026-11-10" to PeriodFlow.MEDIUM),
            snapshot.dailyFlow.associate { it.localDate to it.flow })
    }

    @Test
    fun updatingDailyFlowInClosedPeriodDoesNotMoveCurrentPeriod() = runTest {
        val e = CycleEnv()
        val closed = assertNotNull(e.repo.startPeriod("2026-10-01", PeriodFlow.MEDIUM))
        assertTrue(e.repo.endPeriod(closed, "2026-10-05"))
        e.repo.startPeriod("2026-11-10", PeriodFlow.LIGHT)
        e.repo.setDailyFlow("2026-10-04", true, PeriodFlow.HEAVY)
        assertEquals("2026-11-10", e.repo.observe().first().openPeriod?.startLocalDate)
    }

    @Test
    fun lhTest_withPhoto_attachesToLabel_andStoresHashOnlyReferences() = runTest {
        val e = CycleEnv()
        val rec = e.repo.recordLhTest(LhRead.POS, e.time.now, e.photo, qualityFlag = "dim")
        assertFalse(rec.noPhoto)
        val att = assertNotNull(e.attachments.get(assertNotNull(rec.attachmentId)))
        assertEquals(AttachmentOwnerType.LABEL, att.ownerType)
        assertEquals(rec.labelId, att.ownerId)
        assertTrue(att.exifStripped)

        val label = e.labels.snapshot.single()
        assertEquals(LabelType.LH_TEST, label.type)
        assertEquals("2026-11-10", label.localDate)
        assertTrue(label.valueJson.contains("\"self_read\":\"POS\""))
        assertTrue(label.valueJson.contains("\"attachment_id\":${att.id}"))
        assertTrue(label.valueJson.contains("\"no_photo\":false"))
        val read = e.repo.observe().first().lhTests.single()
        assertEquals(LhRead.POS, read.read)
        assertEquals("dim", read.qualityFlag)
    }

    @Test
    fun lhTest_withoutPhoto_isFlaggedNoPhoto() = runTest {
        val e = CycleEnv()
        val rec = e.repo.recordLhTest(LhRead.NEG, e.time.now, null)
        assertTrue(rec.noPhoto)
        assertNull(rec.attachmentId)
        assertTrue(e.labels.snapshot.single().valueJson.contains("\"no_photo\":true"))
        assertEquals(0, e.attachments.allForExport().size)
    }

    @Test
    fun lhTest_deleteSoftDeletesLabelAndAttachment() = runTest {
        val e = CycleEnv()
        val rec = e.repo.recordLhTest(LhRead.PEAK, e.time.now, e.photo)
        e.repo.deleteLhTest(rec.labelId)
        assertEquals(0, e.repo.observe().first().lhTests.size)
        assertTrue(e.labels.snapshot.single().deleted)
        assertTrue(e.attachments.get(rec.attachmentId!!)!!.deleted)
    }

    @Test
    fun lhTest_forEarlierTime_isBackfill() = runTest {
        val e = CycleEnv()
        e.repo.recordLhTest(LhRead.NEG, e.time.now - DAY, null)
        val l = e.labels.snapshot.single()
        assertEquals(LabelSource.BACKFILL, l.source)
        assertEquals("2026-11-09", l.localDate)
    }

    @Test
    fun notTested_oneRowPerDay_andNotWornRange() = runTest {
        val e = CycleEnv()
        val a = e.repo.markNotTested("2026-11-10", "出差")
        val b = e.repo.markNotTested("2026-11-10", "忘了")
        assertEquals(a, b)
        assertEquals("忘了", e.repo.observe().first().notTested.single().reason)

        val id = e.repo.markNotWorn(e.time.now - 3 * 3_600_000L, e.time.now, "charging")
        val worn = e.labels.snapshot.single { it.id == id }
        assertEquals(LabelType.NOT_WORN, worn.type)
        assertTrue(worn.valueJson.contains("charging"))
        assertEquals(e.time.now, worn.endUtcMs)
    }

    @Test
    fun observe_windowDropsOldLhButKeepsOpenPeriod() = runTest {
        val e = CycleEnv()
        e.repo.startPeriod("2026-05-01", PeriodFlow.MEDIUM) // 远超 120 天，仍未结束
        e.repo.recordLhTest(LhRead.NEG, e.time.now - 200 * DAY, null)
        val snap = e.repo.observe(days = 120).first()
        assertEquals("2026-05-01", snap.openPeriod?.startLocalDate)
        assertEquals(0, snap.lhTests.size)
    }
}
