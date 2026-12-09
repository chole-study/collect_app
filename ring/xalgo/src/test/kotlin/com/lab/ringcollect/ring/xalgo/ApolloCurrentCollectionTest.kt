package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ApolloCurrentCollectionTest {
    private val t=1_790_000_000L
    private fun b(n:Int)=ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun feature(type:Int,record:ByteArray,proto:Int=3)=b(8+record.size).apply {
        put(1);put(proto.toByte());putShort(9);put(type.toByte());put(record.size.toByte());putShort(1);put(record)
    }.array()
    @Test fun protocolThreeKeepsModeEnvelopeAndAllNewSchemasAreSizeChecked() {
        val sizes=mapOf(30 to 12,31 to 14,32 to 12,33 to 20,34 to 14,35 to 16,36 to 8,37 to 18,38 to 8,39 to 12,40 to 24)
        for((type,size) in sizes) {
            val packet=feature(type,ByteArray(size))
            val decoded=requireNotNull(ApolloR18Protocol.feature(packet))
            assertEquals(size,decoded.recordBytes)
            assertEquals(size,ApolloR18FeatureFields.schema(type).last().let { it.offset+it.bytes })
            assertNull(ApolloR18Protocol.feature(packet.copyOf(packet.size-1)))
            assertTrue(XalgoStreamDecoder.legacyEnvelope(packet,false).payload.contentEquals(packet))
            assertTrue(XalgoStreamDecoder.legacyEnvelope(packet,false).sourceFormat)
        }
        assertNull(ApolloR18Protocol.feature(feature(30,ByteArray(12),4)))
    }
    @Test fun rawThreeSkinTemperatureIsLinkedAndOptOutAndInvalidValuesStayRespected() {
        fun packet(skin:Int)=b(695).apply {
            put(0);put(3);putShort(7);putInt(42);putInt(t.toInt());putInt(0)
            put(1);put(25);put(1);put(0);put(0);position(671)
            repeat(2) { putShort(skin.toShort());putInt(0);putInt(0);putShort(3100) }
        }.array()
        val good=packet(3212)
        assertNotNull(ApolloR18Protocol.streamRaw(good))
        val decoded=ApolloR18StreamDecoder.decode(good,"source",1,t*1000,t*1000,StreamConfig())
        assertEquals(32.12,decoded.samples.single().value)
        assertEquals(Metric.SKIN_TEMP,decoded.samples.single().metric)
        assertEquals(0,decoded.samples.single().rawIndex)
        assertTrue(decoded.rawPackets.single().payload.contentEquals(good))
        for(v in listOf(0,Short.MIN_VALUE.toInt())) assertTrue(ApolloR18StreamDecoder.decode(packet(v),"source",1,t*1000,t*1000,StreamConfig()).samples.isEmpty())
        assertTrue(ApolloR18StreamDecoder.decode(good,"source",1,t*1000,t*1000,StreamConfig(includeFeature=false)).samples.isEmpty())
    }
    @Test fun packedFiveByteHeartRateInSixByteSlotsRequiresErasedTailAndPlausibleDay() {
        val head=b(12).put(0).put(1).putShort(0).putInt((t-t%86_400).toInt()).putShort(2).putShort(0).array()
        val body=b(12).putInt(t.toInt()).put(71).putInt((t+60).toInt()).put(72).putShort(-1).array()
        fun decode(bytes:ByteArray)=Legacy23History.decode(0,listOf(Legacy23History.Part(0,head,t*1000),Legacy23History.Part(1,bytes,t*1000)),1,t*1000,0)
        val result=decode(body)
        assertNull(result.error);assertEquals(listOf(71.0,72.0),result.samples.map { it.value })
        assertEquals(listOf(t*1000,(t+60)*1000),result.samples.map { it.tsUtcMs })
        assertNotNull(decode(body.copyOf().also { it[it.lastIndex]=0 }).error)
        val regular=b(12).putInt(t.toInt()).put(71).put(0).putInt((t+60).toInt()).put(72).put(0).array()
        assertNull(decode(regular).error); assertEquals(2,decode(regular).samples.size)
    }
    @Test fun fullHrvFeatureNormalizesPositiveRmssdOnly() {
        val size=ApolloR18Protocol.features.getValue(21).second
        fun decode(rmssd:Int)=ApolloR18StreamDecoder.decode(feature(21,b(size).putInt(t.toInt()).putShort(rmssd.toShort()).array()),"source",1,t*1000,t*1000,StreamConfig())
        assertEquals(Metric.HRV_RMSSD,decode(42).samples.single().metric)
        assertEquals(42.0,decode(42).samples.single().value)
        assertTrue(decode(0).samples.isEmpty())
    }
}
