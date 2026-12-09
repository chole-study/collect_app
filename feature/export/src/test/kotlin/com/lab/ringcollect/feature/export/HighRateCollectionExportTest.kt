package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.db.entity.WaveformFileEntity
import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.session.*
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.ZoneId
import java.util.zip.ZipFile
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Synthetic persisted rows / opaque waveform bytes only; no real device or participant data. */
class HighRateCollectionExportTest {
    private val start = 1_794_441_600_000L
    private val dir = "sessions/20261112_SLEEP_001"
    private val own = DeviceEntity(1, RingType.XALGO, "00:00:00:00:00:01", "SYNTHETIC", null, "1.16", null, null, 0, null)
    private val session = CollectionSession(
        id = 1, sessionUuid = "synthetic-night", ringSessionId = 7, kind = SessionKind.SLEEP,
        startUtcMs = start, endUtcMs = start + 60_000, startTzOffsetMin = 0,
        status = SessionStatus.ENDED, maxDurationMin = 840, createdUtcMs = start, updatedUtcMs = start + 60_000,
    )
    private fun sample(offset: Long, seq: Int, value: Double, quality: Int? = null, device: Long = 1) = SampleEntity(
        deviceId = device, metric = Metric.HR, tsUtcMs = start + offset, seq = seq,
        value = value, value2 = null, endUtcMs = null, quality = quality, source = SampleSource.RING,
        rawPacketId = null, extraJson = null,
    )
    private fun input(root: File, rows: List<SampleEntity>, waves: List<WaveformFileEntity> = emptyList()) = ExportBuildInput(
        participant = Participant("SYNTHETIC", 1, "https://example.invalid", 1), exportId = 1,
        mode = ExportMode.FULL, rangeStartUtcMs = start - 1_800_000, rangeEndUtcMs = start + 1_860_000,
        devices = listOf(own, own.copy(id = 2, ringType = RingType.OURA)), samples = rows, labels = emptyList(),
        sessions = emptyList(), xalgoPackets = emptyList(), captureFiles = emptyList(), captureRoots = emptyMap(),
        waveformFiles = waves, filesRoot = root, appMeta = ExportAppMeta("test", 1), phoneMeta = PhoneMeta("synthetic", 32),
        ouraCaptureMeta = OuraCaptureMeta(), zoneId = ZoneId.of("UTC"), sessionBundle = SessionExportBundle(sessions = listOf(session)),
    )
    private fun ZipFile.text(path: String) = getInputStream(getEntry(path) ?: error("Missing $path")).readBytes().decodeToString().removePrefix("\uFEFF")
    private fun ZipFile.csv(path: String) = text(path).trim().lines()
    private fun ZipFile.slice() = Json.parseToJsonElement(text("$dir/slice_manifest.json")).jsonObject
    private fun withExport(rows: List<SampleEntity>, block: (ZipFile) -> Unit) {
        val root = Files.createTempDirectory("synthetic-high-rate").toFile()
        try { ZipFile(ExportZipBuilder(root).build(input(root, rows)).zipFile).use(block) }
        finally { root.deleteRecursively() }
    }

    @Test fun oneHzRowsUseTheirStableIdentityWithoutInventingRateFromOrdinaryHr() = withExport(listOf(
        sample(0, 0, 50.0), sample(0, 1, 51.0), sample(0, 2, 70.0, 100), sample(1_000, 2, 71.0, 0),
        sample(2_000, 0, 52.0), sample(2_000, 3, 53.0), sample(1_000, 2, 99.0, 100, device = 2),
        sample(-1_800_001, 2, 98.0), sample(1_860_001, 2, 97.0),
    )) { zip ->
        val rows = zip.csv("$dir/own_ring/hr_1hz.csv")
        assertEquals(3, rows.size, "only persisted XALGO HR slot 2 belongs in the 1Hz stream")
        assertTrue(rows[1].contains(",70.0,,100,true"))
        assertTrue(rows[2].contains(",71.0,,0,true"), "low-quality real sample is retained, not fabricated or dropped")
        val stats = zip.slice()["streams"]!!.jsonObject["own_ring/hr_1hz.csv"]!!.jsonObject
        assertEquals(2, stats["rows"]!!.jsonPrimitive.int)
        assertEquals(2, stats["rows_in_session"]!!.jsonPrimitive.int)
    }

    @Test fun ordinaryHrDoesNotPretendToBeOneHzAndMissingStreamIsExplicit() = withExport(listOf(
        sample(0, 0, 60.0), sample(1_000, 0, 61.0),
    )) { zip ->
        assertEquals(1, zip.csv("$dir/own_ring/hr_1hz.csv").size)
        val missing = zip.slice()["unavailable_streams"]
        assertNotNull(missing, "export must explicitly identify missing streams")
        val unavailable = missing!!.jsonObject
        assertEquals("NO_SAMPLES_IN_WINDOW", unavailable["own_ring/hr_1hz.csv"]!!.jsonPrimitive.content)
        assertEquals("NO_REALTIME_RAW_DATA_IN_WINDOW", unavailable["own_ring/acc_raw.csv"]!!.jsonPrimitive.content)
        assertEquals(1, zip.csv("$dir/own_ring/acc_raw.csv").size, "no guessed axes or zero-filled samples")
    }

    @Test fun sessionPaddingKeepsRealOneHzRowsButCountsOnlyInsideSession() = withExport(listOf(
        sample(-1_000, 2, 60.0), sample(0, 2, 61.0), sample(61_000, 2, 62.0),
    )) { zip ->
        val rows = zip.csv("$dir/own_ring/hr_1hz.csv")
        assertEquals(4, rows.size)
        assertTrue(rows[1].endsWith(",false")); assertTrue(rows[2].endsWith(",true")); assertTrue(rows[3].endsWith(",false"))
        val stats = zip.slice()["streams"]!!.jsonObject["own_ring/hr_1hz.csv"]!!.jsonObject
        assertEquals(1, stats["rows_in_session"]!!.jsonPrimitive.int)
    }

    @Test fun encryptedExportRoundTripKeepsOneHzAndOpaqueWaveformReferenceByteExact() {
        val root = Files.createTempDirectory("synthetic-rce-rate").toFile()
        try {
            val payload = ByteArray(64) { (it * 3).toByte() } // unknown payload remains opaque; no invented axes
            val bytes = java.nio.ByteBuffer.allocate(12 + payload.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putLong(start).putInt(payload.size).put(payload).array()
            val raw = File(root, "waveforms/synthetic.bin").also { it.parentFile.mkdirs(); it.writeBytes(bytes) }
            val wf = WaveformFileEntity(1, 1, WaveformKind.XALGO_SLEEP_RAW, "waveforms/synthetic.bin", start, start + 1_000, 1, bytes.size)
            val rce = File(root, "synthetic.rce")
            val key = ByteArray(32) { it.toByte() }
            ExportEncryptor().openEncryptingStream(rce.outputStream(), key).use { out ->
                ExportZipBuilder(root).buildTo(input(root, listOf(sample(0, 2, 70.0, 100)), listOf(wf)), out)
            }
            assertFalse(rce.readBytes().decodeToString().contains("hr_1hz.csv"))
            val decoded = File(root, "decrypted.zip")
            ExportEncryptor().decryptRceToZip(rce, decoded, key)
            ZipFile(decoded).use { zip ->
                assertEquals(2, zip.csv("$dir/own_ring/hr_1hz.csv").size)
                val archived = "xalgo/waveform/sleep_raw/synthetic.bin"
                assertArrayEquals(raw.readBytes(), zip.getInputStream(zip.getEntry(archived)).readBytes())
                assertTrue(zip.csv("$dir/own_ring/waveform_refs.csv")[1].contains(archived))
                val file = Json.parseToJsonElement(zip.text("manifest.json")).jsonObject["files"]!!.jsonArray
                    .map { it.jsonObject }.single { it["path"]!!.jsonPrimitive.content == archived }
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                assertEquals(hash, file["sha256"]!!.jsonPrimitive.content)
            }
        } finally { root.deleteRecursively() }
    }
    private fun rawPacket(at: Long = start, firstIndex: Int = 100, count: Int = 25): ByteArray {
        val b = java.nio.ByteBuffer.allocate(495).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put(0, 1.toByte()); b.putShort(1, 9.toShort()); b.putInt(3, firstIndex / 25)
        b.putInt(7, (at / 1000).toInt()); b.putInt(11, firstIndex)
        b.put(15, 1.toByte()); b.put(16, count.toByte()); b.put(17, 0.toByte())
        for (i in 0 until 25) {
            b.putShort(320 + i * 6, (-32768 + i).toShort())
            b.putShort(322 + i * 6, (32767 - i).toShort())
            b.putShort(324 + i * 6, (-i).toShort())
        }
        b.put(494, 0x7f.toByte()) // opaque unassigned trailing byte retained in archived waveform
        return b.array()
    }
    private fun framed(vararg packets: ByteArray): ByteArray {
        val b = java.nio.ByteBuffer.allocate(packets.sumOf { 12 + it.size }).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (packet in packets) b.putLong(start + 50_000).putInt(packet.size).put(packet)
        return b.array()
    }
    private fun withRaw(bytes: ByteArray, recordCount: Int, block: (ExportBuildInput, File) -> Unit) {
        val root = Files.createTempDirectory("synthetic-acc-replay").toFile()
        try {
            root.resolve("waveforms/acc.bin").also { it.parentFile.mkdirs(); it.writeBytes(bytes) }
            val wave = WaveformFileEntity(1, 1, WaveformKind.XALGO_SLEEP_RAW, "waveforms/acc.bin", start, start + 1_000, recordCount, bytes.size)
            block(input(root, emptyList(), listOf(wave)), root)
        } finally { root.deleteRecursively() }
    }

    @Test fun rawReplayExportsSignedAxesAtDocumentedFortyMillisecondTimesAndDeduplicates() {
        val packet = rawPacket()
        withRaw(framed(packet, packet, rawPacket(start + 1_000, 125)), 3) { input, root ->
            ZipFile(ExportZipBuilder(root).build(input).zipFile).use { zip ->
                val rows = zip.csv("$dir/own_ring/acc_raw.csv")
                assertEquals(51, rows.size, "duplicate waveform replay does not duplicate samples")
                val first = rows[1].split(',')
                assertEquals(java.time.Instant.ofEpochMilli(start).toString(), first[0])
                assertEquals(listOf("-32768", "32767", "0"), first.subList(2, 5))
                val lastFirstPacket = rows[25].split(',')
                assertEquals(java.time.Instant.ofEpochMilli(start + 960).toString(), lastFirstPacket[0])
                assertEquals(java.time.Instant.ofEpochMilli(start + 1_000).toString(), rows[26].split(',')[0])
                assertEquals(java.time.Instant.ofEpochMilli(start + 1_960).toString(), rows.last().split(',')[0])
                assertFalse(zip.slice()["unavailable_streams"]!!.jsonObject.containsKey("own_ring/acc_raw.csv"))
                assertEquals("REALTIME_RAW_25HZ", Json.parseToJsonElement(zip.text("$dir/session.json")).jsonObject["session"]!!.jsonObject["raw_acc_source"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test fun unsupportedRawLayoutsRemainOpaqueWithoutInventedAccelerometerPoints() {
        val candidates = listOf(rawPacket().copyOf(494), rawPacket().also { it[0] = 2 },
            rawPacket(count = 26), rawPacket().also { java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(7, 0) })
        for (packet in candidates) withRaw(framed(packet), 1) { input, root ->
            ZipFile(ExportZipBuilder(root).build(input).zipFile).use { zip ->
                assertEquals(1, zip.csv("$dir/own_ring/acc_raw.csv").size)
                val unavailable = zip.slice()["unavailable_streams"]
                assertNotNull(unavailable, "unknown RAW body must be explicitly reported")
                assertEquals("UNSUPPORTED_RAW_PACKET", unavailable!!.jsonObject["own_ring/acc_raw.csv"]!!.jsonPrimitive.content)
                assertArrayEquals(framed(packet), zip.getInputStream(zip.getEntry("xalgo/waveform/sleep_raw/acc.bin")).readBytes())
            }
        }
    }

    @Test fun truncatedCommittedRawFrameFailsExportRatherThanClaimingAnEmptySuccess() {
        val bytes = framed(rawPacket()).let { it.copyOf(it.size - 1) }
        withRaw(bytes, 1) { input, root ->
            assertThrows(IllegalArgumentException::class.java) { ExportZipBuilder(root).build(input) }
        }
    }

    @Test fun validRawCountsAndWindowBoundsDoNotProducePaddingOrOutOfWindowZeros() {
        withRaw(framed(rawPacket(start - 1_860_000, 0), rawPacket(start, 100, count = 2)), 2) { input, root ->
            ZipFile(ExportZipBuilder(root).build(input).zipFile).use { zip ->
                val rows = zip.csv("$dir/own_ring/acc_raw.csv")
                assertEquals(3, rows.size, "only two declared valid points in selected window")
                assertEquals(java.time.Instant.ofEpochMilli(start + 40).toString(), rows.last().split(',')[0])
            }
        }
    }

}
