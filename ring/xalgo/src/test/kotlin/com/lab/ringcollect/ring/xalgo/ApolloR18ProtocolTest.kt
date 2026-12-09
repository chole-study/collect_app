package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.core.model.ApolloR18Protocol as Wire
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ApolloR18ProtocolTest {
    private val t = 1_790_000_000L
    private fun buffer(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun historyPpg(): ByteArray = buffer(658).apply {
        putInt(t.toInt()); put(2); put(71); put(0); put(25)
        repeat(5) { channel -> repeat(25) { i -> putInt(channel*1000+i-10) } }
        repeat(3) { axis -> repeat(25) { i -> putShort((axis*100+i-20).toShort()) } }
    }.array()
    private fun temp(): ByteArray = buffer(20).putInt(t.toInt()).putInt(3212).putInt(-12345).putInt(-250).putInt(3678).array()
    private fun feature(type: Int, rec: ByteArray) = buffer(8+rec.size).apply {
        put(1); put(2); putShort(9); put(type.toByte()); put(rec.size.toByte()); putShort(1); put(rec)
    }.array()

    @Test fun all29NativeFeatureSchemasExactlyCoverFirmwareRecordSizesAndPreserveSignedFields() {
        Wire.features.forEach { (type,spec) ->
            val fields=ApolloR18FeatureFields.schema(type)
            assertEquals(spec.second,fields.last().let { it.offset+it.bytes },"feature $type")
            val values=requireNotNull(ApolloR18FeatureFields.decode(type,ByteArray(spec.second) { 0xff.toByte() }))
            fields.forEach { f ->
                assertEquals(if(f.kind.startsWith("i")) -1L else (1L shl (f.bytes*8))-1,values[f.name],"$type ${f.name}")
            }
            assertNull(ApolloR18FeatureFields.decode(type,ByteArray(spec.second-1)))
        }
        assertEquals("peak_sample_index",ApolloR18FeatureFields.schema(1).first().name)
        assertEquals("i8",ApolloR18FeatureFields.schema(19).single { it.name=="rows[0].rc" }.kind)
    }

    @Test fun firmwareColumnMajorHistoryRetainsAllFiveOpticalChannelsAndSignedAxes() {
        val r = requireNotNull(Wire.historyPpg(historyPpg()))
        assertEquals(t,r.timestamp); assertEquals(25,r.points.size)
        val p = r.points[24]
        assertEquals(listOf(14,1014,2014,3014,4014,4,104,204),listOf(p.red,p.ir,p.env,p.green,p.uv,p.x,p.y,p.z))
        assertEquals(960,p.offsetMs); assertEquals(-20,r.points.first().x)
        assertNull(Wire.historyPpg(historyPpg().copyOf(657)))
        val invalid = historyPpg(); invalid[7]=26; assertNull(Wire.historyPpg(invalid))
    }
    @Test fun rawTemperatureUsesSigned32BitFieldsAndDistinctPhysicalMeanings() {
        val v = requireNotNull(Wire.historyTemperature(temp())).temperatures.single()
        assertEquals(32.12,v.skinC); assertEquals(-12345,v.heatRaw); assertEquals(-2.5,v.heatUv); assertEquals(36.78,v.coreC)
    }
    @Test fun twoRawRecordsAcross1024AreAcceptedAndProduceNoFabricatedMotionScalar() {
        val body = historyPpg()+historyPpg()
        val head = buffer(12).put(16).put(1).putShort(0).putInt(t.toInt()).putShort(2).putShort(0).array()
        val result = Legacy23History.decode(16,listOf(Legacy23History.Part(0,head,t*1000),
            Legacy23History.Part(1,body.copyOfRange(0,1024),t*1000),Legacy23History.Part(2,body.copyOfRange(1024,body.size),t*1000)),1,t*1000,0)
        assertNull(result.error); assertTrue(result.samples.isEmpty()); assertEquals(t,result.maxTs)
    }
    @Test fun temperatureRawProducesLinkedSkinHeatAndCoreWithCorrectUnits() {
        val head = buffer(12).put(17).put(1).putShort(0).putInt(t.toInt()).putShort(1).putShort(0).array()
        val r = Legacy23History.decode(17,listOf(Legacy23History.Part(0,head,t*1000),Legacy23History.Part(1,temp(),t*1000)),1,t*1000,0)
        assertNull(r.error); assertEquals(3,r.samples.size); assertTrue(r.samples.all { it.rawIndex == 1 })
        assertEquals(-2.5,r.samples.single { it.metric==Metric.HEAT_FLUX }.value)
        assertEquals(36.78,r.samples.single { it.metric==Metric.CORE_TEMP }.value)
        val shifted=temp();ByteBuffer.wrap(shifted).order(ByteOrder.LITTLE_ENDIAN).putInt((t+28800).toInt())
        val local=Legacy23History.decode(17,listOf(Legacy23History.Part(0,head,t*1000),Legacy23History.Part(1,shifted,t*1000)),1,t*1000,28800)
        assertNull(local.error);assertTrue(local.samples.all { it.tsUtcMs==t*1000 })
    }
    @Test fun rawV2UsesItsFullHeaderInterleavedArraysAndGapMetadata() {
        val b = buffer(695).apply {
            put(0); put(2); putShort(7); putInt(42); putInt(t.toInt()); putInt(300); put(1); put(25); put(1); put(3); put(5)
            repeat(25) { i -> repeat(5) { c -> putInt(i*10+c) } }
            repeat(25) { i -> putShort((-i).toShort()); putShort((i+100).toShort()); putShort((-300-i).toShort()) }
            repeat(2) { putShort(3200); putInt(-5); putInt(125); putShort(3100) }
        }.array()
        val r = requireNotNull(Wire.streamRaw(b)); val p = r.points[24]
        assertEquals(244,p.uv); assertEquals(-324,p.z); assertEquals(42L,r.seq); assertEquals(300L,r.sampleIndex)
        assertEquals(3,r.flags); assertEquals(5,r.dropCount); assertEquals(1.25,r.temperatures.single().heatUv)
        val chunk = XalgoStreamDecoder.decode(b,null,"cmd_ff_key_32",1,t*1000,t*1000,StreamConfig(),FeatureHeaderMode.EIGHT)
        assertEquals(1,chunk.rawPackets.size); assertEquals(695,chunk.rawWaveforms.single().payload.size)
        assertTrue(chunk.rawPackets.single().payload.contentEquals(b))
        b[17]=26; assertNull(Wire.streamRaw(b))
    }
    @Test fun sourceFeatureHeaderIsNotTheOldEightByteLayout() {
        val b = feature(4,buffer(5).putInt(t.toInt()).put(98).array())
        val f = requireNotNull(Wire.feature(b)); assertEquals(9,f.session); assertEquals("SPO2",f.name)
        val chunk = XalgoStreamDecoder.decode(b,null,"cmd_ff_key_32",1,t*1000,t*1000,StreamConfig(),FeatureHeaderMode.EIGHT)
        assertEquals(98.0,chunk.samples.single().value); assertEquals(0,chunk.samples.single().rawIndex)
        b[5]=6; assertNull(Wire.feature(b))
    }
    @Test fun oldProtoOneSessionTwoCannotBeMistakenForModeOneProtoTwo() {
        val old=buffer(13).put(1).putShort(2).put(2).put(5).putShort(1).put(0).putInt(t.toInt()).put(73).array()
        val chunk=XalgoStreamDecoder.decode(old,null,"legacy",1,t*1000,t*1000,StreamConfig(),FeatureHeaderMode.EIGHT)
        assertEquals(73.0,chunk.samples.single().value)
        assertFalse(chunk.rawPackets.single().decoderVersion==Wire.PROFILE)
    }
    @Test fun verifiedSourceProfileNeverFallsBackToTheOldFeatureLayout() {
        val old=buffer(13).put(1).putShort(2).put(2).put(5).putShort(1).put(0).putInt(t.toInt()).put(73).array()
        val chunk=XalgoStreamDecoder.decode(old,null,"source",1,t*1000,t*1000,StreamConfig(),FeatureHeaderMode.EIGHT,
            apolloSourceProfile=true)
        assertTrue(chunk.samples.isEmpty());assertTrue(chunk.rawPackets.single().payload.contentEquals(old))
        assertTrue(chunk.rawPackets.single().decodedJson!!.contains("\"layout_valid\":false"))
    }
    @Test fun sourceStreamHonorsFeatureOptOutWithoutManufacturingRecords() {
        val p=feature(4,buffer(5).putInt(t.toInt()).put(98).array())
        val chunk=ApolloR18StreamDecoder.decode(p,"source",1,t*1000,t*1000,StreamConfig(includeRaw=true,includeFeature=false))
        assertTrue(chunk.samples.isEmpty());assertTrue(chunk.rawPackets.isEmpty());assertTrue(chunk.rawWaveforms.isEmpty())
    }
    @Test fun sourceModeByteIsPreservedEvenForMalformedPacketsAndOldProtoOneStillLosesOnlyItsEnvelope() {
        val p=feature(4,buffer(5).putInt(t.toInt()).put(98).array())
        assertTrue(XalgoStreamDecoder.parseFeature(p.copyOfRange(1,p.size),FeatureHeaderMode.SEVEN) is FeatureParse.Bad)
        p[5]=6
        val bad=XalgoStreamDecoder.legacyEnvelope(p,false)
        assertTrue(bad.sourceFormat);assertTrue(bad.payload.contentEquals(p))
        val old=buffer(13).put(1).putShort(2).put(2).put(5).putShort(1).put(0).putInt(t.toInt()).put(73).array()
        val framed=byteArrayOf(1)+old;val legacy=XalgoStreamDecoder.legacyEnvelope(framed,false)
        assertFalse(legacy.sourceFormat);assertTrue(legacy.payload.contentEquals(old))
    }
    @Test fun sourceOneHzUsesTheExistingHighRateExportIdentityAndInvalidSkinStaysRawOnly() {
        fun decode(p:ByteArray)=ApolloR18StreamDecoder.decode(p,"source",1,t*1000,t*1000,StreamConfig())
        val hr=decode(feature(16,buffer(6).putInt(t.toInt()).put(74).put(1).array())).samples.single()
        assertEquals(XalgoSampleIdentity.HR_1HZ_SEQ,hr.seq);assertEquals(100,hr.quality)
        for(value in listOf(0,Short.MIN_VALUE.toInt())) {
            val p=feature(12,buffer(6).putInt(t.toInt()).putShort(value.toShort()).array())
            assertTrue(decode(p).samples.isEmpty());assertTrue(decode(p).rawPackets.single().payload.contentEquals(p))
        }
    }
    @Test fun sourceSpo2SqiUsesTheStandardZeroToHundredQualityScaleAndKeepsNativeScore() {
        for ((native,expected) in listOf(900 to 90,1000 to 100,65535 to null)) {
            val p=feature(27,buffer(8).putInt(t.toInt()).put(98).put(0).putShort(native.toShort()).array())
            val chunk=ApolloR18StreamDecoder.decode(p,"source",1,t*1000,t*1000,StreamConfig())
            val sample=chunk.samples.single()
            assertEquals(expected,sample.quality)
            assertTrue(sample.extraJson!!.contains("\"quality_source_raw\":$native"))
            assertTrue(chunk.rawPackets.single().payload.contentEquals(p))
        }
    }
    @Test fun ibiUsesSampleIndexAndEndedOrInvalidHeartRateNeverBecomesAStandardSample() {
        val ibi=feature(1,buffer(10).putInt(200).putShort(800).putShort(5).put(1).put(90).array())
        fun decode(b:ByteArray)=ApolloR18StreamDecoder.decode(b,"cmd_ff_key_32",1,t*1000,t*1000,StreamConfig())
        assertTrue(decode(ibi).samples.isEmpty()); assertEquals(1,decode(ibi).rawPackets.size)
        val ended=feature(18,buffer(12).putInt(t.toInt()).put(70).put(2).put(90).put(0).putShort(900).put(1).put(3).array())
        assertTrue(decode(ended).samples.isEmpty())
        ended[ended.lastIndex]=2; assertEquals(70.0,decode(ended).samples.single().value)
        val badHr=feature(16,buffer(6).putInt(t.toInt()).put(70).put(0).array())
        assertTrue(decode(badHr).samples.isEmpty())
    }
}
