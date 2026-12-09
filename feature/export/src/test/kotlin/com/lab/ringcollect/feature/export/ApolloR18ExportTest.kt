package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.*
import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.core.model.repo.*
import com.lab.ringcollect.core.model.session.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.ZoneId
import java.util.zip.ZipFile
import java.security.MessageDigest
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ApolloR18ExportTest {
    private val t=1_790_000_000L
    private fun b(n:Int)=ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun packet(id:Long,bytes:ByteArray,type:Int,seq:Int,offset:Int=0)=RawPacketEntity(
        id,1,1,t*1000+id,"history_$type",null,null,bytes,
        """{"legacy23":true,"packet_seq":$seq,"source_type":$type,"timestamp_offset_sec":$offset}""",
        "1.15-legacy23-c")
    private fun header(type:Int,count:Int)=b(12).put(type.toByte()).put(1).putShort(0).putInt(t.toInt()).putShort(count.toShort()).putShort(0).array()
    private fun input(root:java.io.File,packets:List<RawPacketEntity>):ExportBuildInput {
        val device=DeviceEntity(1,RingType.XALGO,"SYNTHETIC",null,null,"9.99.30",null,null,1,null)
        return ExportBuildInput(Participant("SYNTHETIC",1,null,1),1,ExportMode.FULL,t*1000,(t+60)*1000,
            listOf(device),emptyList(),emptyList(),emptyList(),packets,emptyList(),emptyMap(),filesRoot=root,
            appMeta=ExportAppMeta("test",1),phoneMeta=PhoneMeta("synthetic",33),ouraCaptureMeta=OuraCaptureMeta(),zoneId=ZoneId.of("UTC"))
    }
    private fun withZip(packets:List<RawPacketEntity>,body:(ZipFile)->Unit) {
        val root=Files.createTempDirectory("synthetic-r18-export").toFile()
        try { ZipFile(ExportZipBuilder(root).build(input(root,packets)).zipFile).use(body) } finally { root.deleteRecursively() }
    }
    private fun ZipFile.text(path:String)=getInputStream(getEntry(path)).readBytes().decodeToString().removePrefix("\uFEFF")

    @Test fun segmentedRawHasAllChannelsAxesProvenanceAndManifestHashes() {
        val record=b(658).apply {
            putInt(t.toInt());put(1);put(70);put(0);put(25)
            repeat(5) { c -> repeat(25) { i -> putInt(c*100+i) } }
            repeat(3) { a -> repeat(25) { i -> putShort((-a*100-i).toShort()) } }
        }.array()
        val next=record.copyOf();ByteBuffer.wrap(next).order(ByteOrder.LITTLE_ENDIAN).putInt((t+1).toInt())
        val bytes=record+next
        withZip(listOf(packet(1,header(16,2),16,0),packet(2,bytes.copyOfRange(0,1024),16,1),packet(3,bytes.copyOfRange(1024,bytes.size),16,2))) { z ->
            val rows=z.text("xalgo/raw_ppg_acc.csv").trim().lines()
            assertEquals(51,rows.size);assertTrue(rows.last().contains("424,-24,-124,-224,25"))
            assertTrue(rows.last().startsWith("1,2,3,history_type16_658,"))
            assertTrue(z.text("xalgo/firmware_profile.csv").contains("9.99.30,1.00.27,c5826745"))
            assertTrue(z.text("xalgo/firmware_profile.csv").contains("VERSION_NOT_MATCHED"))
            val manifest=Json.parseToJsonElement(z.text("manifest.json")).jsonObject
            val files=manifest["files"]!!.jsonArray
            val entry=files.map { it.jsonObject }.single { it["path"]!!.jsonPrimitive.content=="xalgo/raw_ppg_acc.csv" }
            val actual=z.getInputStream(z.getEntry("xalgo/raw_ppg_acc.csv")).readBytes()
            assertEquals(actual.size.toLong(),entry["bytes"]!!.jsonPrimitive.long)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(actual).joinToString("") { "%02x".format(it) },entry["sha256"]!!.jsonPrimitive.content)
        }
    }
    @Test fun invalidOrIncompleteHistoryNeverCreatesPlausibleRows() {
        val record=b(20).putInt(t.toInt()).putInt(3200).putInt(-2).putInt(120).putInt(3670).array()
        withZip(listOf(packet(1,header(17,2),17,0),packet(2,record,17,1))) { z ->
            assertEquals(1,z.text("xalgo/raw_temperature.csv").trim().lines().size)
            assertTrue(z.text("xalgo/firmware_decode_status.csv").contains("history_count_length_mismatch"))
        }
    }
    @Test fun temperatureFieldsAndSampleIndexIbiRemainDistinct() {
        val temp=b(20).putInt(t.toInt()).putInt(3210).putInt(-100).putInt(125).putInt(3670).array()
        val ibi=b(18).put(1).put(2).putShort(5).put(1).put(10).putShort(1).putInt(200).putShort(800).putShort(20).put(1).put(90).array()
        val p=RawPacketEntity(3,1,2,t*1000+3,"cmd_ff_key_32_apollo_r18_v2",null,null,ibi,"{}",ApolloR18Protocol.PROFILE)
        withZip(listOf(packet(1,header(17,1),17,0),packet(2,temp,17,1),p)) { z ->
            assertTrue(z.text("xalgo/raw_temperature.csv").contains("32.1,-100,1.25,36.7,"))
            val row=z.text("xalgo/stream_features_v2.csv").trim().lines().last()
            assertTrue(row.contains(",IBI,10,0,,200,"));assertFalse(row.contains("1970"))
        }
    }
    @Test fun nonzeroDeviceOffsetIsAppliedExactlyOnceAndRetainedAsProvenance() {
        val temp=b(20).putInt((t+28800).toInt()).putInt(3210).putInt(-100).putInt(125).putInt(3670).array()
        withZip(listOf(packet(1,header(17,1),17,0,28800),packet(2,temp,17,1,28800))) { z ->
            val row=z.text("xalgo/raw_temperature.csv").trim().lines().last()
            assertTrue(row.contains(",${t+28800},28800,${java.time.Instant.ofEpochSecond(t)},"))
        }
    }
    @Test fun repeatHistoryAndStreamRecordsDoNotMultiplyDerivedRowsButReceiptsRemainInRawArchive() {
        val temp=b(20).putInt(t.toInt()).putInt(3210).putInt(-100).putInt(125).putInt(3670).array()
        val first=listOf(packet(1,header(17,1),17,0),packet(2,temp,17,1))
        val repeated=listOf(packet(3,header(17,1),17,0).copy(sessionId=2),packet(4,temp,17,1).copy(sessionId=2))
        val ibi=b(18).put(1).put(2).putShort(5).put(1).put(10).putShort(1).putInt(200).putShort(800).putShort(20).put(1).put(90).array()
        val feature=RawPacketEntity(5,1,2,t*1000+5,"cmd_ff_key_32_apollo_r18_v2",null,null,ibi,"{}",ApolloR18Protocol.PROFILE)
        withZip(first+repeated+listOf(feature,feature.copy(id=6,hostUtcMs=t*1000+6))) { z ->
            assertEquals(2,z.text("xalgo/raw_temperature.csv").trim().lines().size)
            assertEquals(7,z.text("xalgo/raw_packets.csv").trim().lines().size)
            val native=z.text("xalgo/stream_features_v2.csv").trim().lines()
            assertEquals(3,native.size);assertTrue(native[1].endsWith(",false"));assertTrue(native[2].endsWith(",true"))
        }
    }
    @Test fun source695WaveformFeedsSessionAccelerometerAndReportsVersionTwoWithoutDuplicateSamples() {
        val root=Files.createTempDirectory("synthetic-r18-wave").toFile()
        try {
            val raw=b(695).apply {
                put(0);put(2);putShort(7);putInt(1);putInt(t.toInt());putInt(0);put(1);put(2);put(0);put(0);put(0)
                repeat(125) { putInt(0) }
                repeat(25) { i -> putShort((-1-i*3).toShort());putShort((2+i*3).toShort());putShort((-3-i*3).toShort()) }
            }.array()
            val frame=b(12+raw.size).putLong(t*1000).putInt(raw.size).put(raw).array()
            java.io.File(root,"source.bin").writeBytes(frame+frame)
            val wf=WaveformFileEntity(1,1,WaveformKind.XALGO_SLEEP_RAW,"source.bin",t*1000,t*1000+1000,2,frame.size*2)
            val session=CollectionSession(id=1,sessionUuid="synthetic",ringSessionId=1,kind=SessionKind.SLEEP,
                startUtcMs=t*1000,endUtcMs=(t+60)*1000,startTzOffsetMin=0,status=SessionStatus.ENDED,maxDurationMin=840,createdUtcMs=t*1000,updatedUtcMs=t*1000)
            val i=input(root,emptyList()).copy(waveformFiles=listOf(wf),sessionBundle=SessionExportBundle(sessions=listOf(session)))
            ZipFile(ExportZipBuilder(root).build(i).zipFile).use { z ->
                val dir=z.entries().asSequence().single { it.name.endsWith("/session.json") }.name.removeSuffix("/session.json")
                val rows=z.text("$dir/own_ring/acc_raw.csv").trim().lines()
                assertEquals(3,rows.size);assertTrue(rows[1].contains(",-1,2,-3,true"))
                val doc=Json.parseToJsonElement(z.text("$dir/session.json")).jsonObject
                assertEquals(2,doc["session"]!!.jsonObject["raw_acc_packet_version"]!!.jsonPrimitive.int)
                val slice=Json.parseToJsonElement(z.text("$dir/slice_manifest.json")).jsonObject
                assertFalse(slice["unavailable_streams"]!!.jsonObject.containsKey("own_ring/acc_raw.csv"))
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun historyWithoutTheRecordedTimeBasisCannotInventUtc() {
        val temp=b(20).putInt(t.toInt()).putInt(3210).putInt(-100).putInt(125).putInt(3670).array()
        val packets=listOf(packet(1,header(17,1),17,0),packet(2,temp,17,1)).map { p ->
            p.copy(decodedJson=p.decodedJson!!.replace(",\"timestamp_offset_sec\":0",""))
        }
        withZip(packets) { z ->
            assertEquals(1,z.text("xalgo/raw_temperature.csv").trim().lines().size)
            assertTrue(z.text("xalgo/firmware_decode_status.csv").contains("timestamp_offset_unverified"))
        }
    }
}
