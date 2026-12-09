package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.SyncError
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Legacy23SegmentedHistoryTest {
    private fun header(type: Int, n: Int) = LeWriter(12).u8(type).u8(1).u16(0).u32(T0).u16(n).u16(0).toByteArray()
    private fun part(seq: Int, bytes: ByteArray) = Legacy23History.Part(seq, bytes, NOW_MS)
    private fun decode(type: Int, vararg parts: Legacy23History.Part) = Legacy23History.decode(type, parts.toList(), 1, NOW_MS, 0)
    private fun record(six: Boolean = true) = LeWriter(6).u32(T0).u8(72).apply { if(six) u8(30) }.toByteArray()

    @Test fun separateHeaderAndSixByteHrKeepRealRawIndexAndDuration() {
        val result = decode(0, part(0, header(0,1)), part(1,record()))
        assertNull(result.error); val sample = result.samples.single()
        assertEquals(Metric.HR, sample.metric); assertEquals(72.0, requireNotNull(sample.value))
        assertEquals(1, sample.rawIndex); assertTrue(sample.extraJson!!.contains("\"duration_s\":30"))
    }
    @Test fun exactFiveByteHrIsSelectedByDeclaredCount() {
        val result = decode(0, part(0,header(0,1)), part(1,record(false)))
        assertNull(result.error); assertEquals(1,result.samples.size)
        assertFalse(result.samples.single().extraJson!!.contains("duration_s"))
    }
    @Test fun unsignedCentiDegreeBodyTemperatureIsCoreTemperature() {
        val body = LeWriter(6).u32(T0).u16(3650).toByteArray()
        val result = decode(3,part(0,header(3,1)),part(1,body))
        assertNull(result.error); assertEquals(Metric.CORE_TEMP,result.samples.single().metric)
        assertEquals(36.5,requireNotNull(result.samples.single().value))
    }
    @Test fun recordCrossing1024ByteBoundaryKeepsBothFrameIndexes() {
        val body = (0 until 171).flatMap { record().asIterable() }.toByteArray()
        val result = decode(0,part(0,header(0,171)),part(1,body.copyOfRange(0,1024)),part(2,body.copyOfRange(1024,body.size)))
        assertNull(result.error); assertEquals(171,result.samples.size)
        val last = result.samples.last(); assertEquals(1,last.rawIndex)
        assertTrue(last.extraJson!!.contains("\"raw_frame_end\":2"))
    }
    @Test fun explicitEmptyNeedsNoRecordFrame() {
        assertNull(decode(1,part(0,byteArrayOf(1,0,0,0))).error)
    }
    @Test fun missingTailIsNotSuccessful() {
        assertEquals(SyncError.BATCH_INCOMPLETE,decode(0,part(0,header(0,2)),part(1,record())).error)
    }
    @Test fun duplicateOrMissingPacketAndWrongTypeAreRejected() {
        assertEquals(SyncError.PROTOCOL_ERROR,decode(0,part(0,header(0,1)),part(2,record())).error)
        assertEquals(SyncError.PROTOCOL_ERROR,decode(0,part(0,header(0,2)),part(1,record()),part(1,record())).error)
        assertEquals(SyncError.PROTOCOL_ERROR,decode(0,part(0,header(1,1)),part(1,record())).error)
    }
    @Test fun extraBodyBytesAndCompletelyMissingResponseFail() {
        assertEquals(SyncError.PROTOCOL_ERROR,decode(0,part(0,header(0,1)),part(1,record()+byteArrayOf(0))).error)
        assertEquals(SyncError.TIMEOUT,decode(0).error)
    }
    @Test fun onePlausibleTimestampCannotValidateFiveInvalidRecords() {
        val invalid = LeWriter(6).u32(1).u8(72).u8(30).toByteArray()
        val body = record() + (0 until 5).flatMap { invalid.asIterable() }.toByteArray()
        val result = decode(0,part(0,header(0,6)),part(1,body))
        assertEquals(SyncError.PROTOCOL_ERROR,result.error)
        assertTrue(result.samples.isEmpty())
        assertNull(result.maxTs)
        assertEquals("record_layout_or_timestamp_unverified",result.diagnostic)
    }
}
