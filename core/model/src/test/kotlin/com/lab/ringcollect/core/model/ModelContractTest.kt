package com.lab.ringcollect.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 守住契约里"名字不能改"的那部分：枚举成员、错误码、字节数组类型的相等性。 */
class ModelContractTest {
    @Test
    fun `metric names match contract 3-1`() {
        val expected = listOf(
            "HR", "IBI", "HRV_RMSSD", "SPO2_PCT", "SPO2_R", "SKIN_TEMP", "HEAT_FLUX", "CORE_TEMP",
            "STEPS", "DISTANCE", "CALORIE", "MET", "ACM_MAD", "MOTION", "ANGLEZ", "WEAR", "BEDTIME",
            "BATTERY", "SLEEP_STAGE", "RESP_RATE",
        )
        assertEquals(expected, Metric.entries.map { it.name })
    }

    @Test
    fun `sync stages errors and label types match contract`() {
        assertEquals(
            listOf("SCANNING", "CONNECTING", "AUTHENTICATING", "CHECKING", "TIME_SYNC", "DOWNLOADING", "FINISHING"),
            SyncStage.entries.map { it.name },
        )
        assertEquals(21, SyncError.entries.size)
        assertEquals("无法确认历史数据归属，请联系研究人员建立新的采集边界", SyncError.OWNER_BOUNDARY_REQUIRED.userMessage)
        assertEquals("蓝牙未开启", SyncError.BT_OFF.userMessage)
        assertEquals("戒指响应超时", SyncError.TIMEOUT.userMessage)
        assertEquals(
            // v3（D13）：前 7 个名字不能改；后 4 个是三模块新增，只追加不改序。
            listOf(
                "PERIOD", "PERIOD_DAILY_CHECK", "SYMPTOM", "CERVICAL_MUCUS", "SLEEP_DIARY", "EXERCISE", "NOT_WORN",
                "EXERCISE_RPE", "LH_TEST", "NOT_TESTED", "DISTURBANCE",
            ),
            LabelType.entries.map { it.name },
        )
        assertEquals(listOf(RingType.OURA, RingType.XALGO), RingType.entries)
        assertEquals(4, Capability.entries.size)
    }

    @Test
    fun `ring exception carries error code`() {
        val e = RingException(SyncError.BOUND_BY_OTHER)
        assertEquals(SyncError.BOUND_BY_OTHER, e.error)
        assertEquals("BOUND_BY_OTHER", e.message)
    }

    @Test
    fun `byte array holders compare by content and never print secrets`() {
        val a = RawPacket(1, hostUtcMs = 10, kind = "RX_NOTIFY", payload = byteArrayOf(1, 2, 3), decoderVersion = "t")
        val b = a.copy(payload = byteArrayOf(1, 2, 3))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a == a.copy(payload = byteArrayOf(9)))

        val c = Credentials.Xalgo(ByteArray(16) { 7 })
        assertEquals(c, Credentials.Xalgo(ByteArray(16) { 7 }))
        assertFalse(c.toString().contains("7"))
    }

    @Test
    fun `batch token and sample defaults`() {
        assertEquals(5L, BatchToken(5).id)
        val s = Sample(deviceId = 1, metric = Metric.HR, tsUtcMs = 1000, value = 60.0)
        assertEquals(0, s.seq)
        assertEquals(SampleSource.RING, s.source)
        assertTrue(s.rawPacketId == null && s.extraJson == null)
    }
}
