package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Capability
import com.lab.ringcollect.core.model.Credentials
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.ScanInfo
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import timber.log.Timber

class AdapterTest {

    @AfterEach
    fun uproot() = Timber.uprootAll()

    private fun scan(vararg ids: Int) =
        ScanInfo("AA:BB:CC:DD:EE:FF", "XALGO_RING", ids.associateWith { byteArrayOf(1, 2, 3, 4, 5, 6) })

    @Test
    fun `matches by company id 0x5258`() {
        val a = XalgoAdapter()
        assertTrue(a.matches(scan(0x5258)))
        assertTrue(a.matches(scan(0x004C, 0x5258)))
        assertFalse(a.matches(scan(0x004C)))
        assertFalse(a.matches(ScanInfo("AA:BB:CC:DD:EE:FF", "XALGO_RING")))
    }

    @Test
    fun `type and capabilities`() {
        val a = XalgoAdapter()
        assertEquals(RingType.XALGO, a.ringType)
        assertEquals(
            setOf(Capability.HISTORY_SYNC, Capability.REALTIME_STREAM, Capability.STEPS_NATIVE, Capability.RAW_PPG),
            a.capabilities,
        )
    }

    @Test
    fun `bind on a V1_15 ring returns a device with deviceId 0`() = runTest {
        val ring = FakeRing(RingProtocol.V115)
        val gatt = FakeGattClient(ring)
        val res = XalgoAdapter(testConfig(this)).bind(gatt, CREDENTIALS)
        assertEquals(0L, res.device.deviceId)
        assertEquals(RingType.XALGO, res.device.ringType)
        assertEquals("AA:BB:CC:DD:EE:FF", res.device.mac)
        assertEquals("SN0123456789ABCD", res.device.serial)
        assertEquals("XALGO_RING", res.device.model)
        assertEquals("1.0.3", res.device.firmware)
        assertEquals(77, res.info.batteryPct)
        assertEquals("V115", res.info.extra["protocol"])
        // 绑定只发 01 01，不对戒指做任何别的写入
        assertEquals(listOf(1), ring.received.map { it.cmd }.filter { it == 1 }.distinct())
        assertTrue(ring.received.none { it.cmd == 2 || it.cmd == 4 || it.cmd == 0xFF })
    }

    @Test
    fun `bind on a V1_16 ring authenticates before reading the full info`() = runTest {
        val ring = FakeRing(RingProtocol.V116)
        val gatt = FakeGattClient(ring)
        val res = XalgoAdapter(testConfig(this)).bind(gatt, CREDENTIALS)
        assertEquals("V116", res.info.extra["protocol"])
        assertEquals("1.16.0", res.info.extra["protocol_version"])
        assertEquals(1, ring.frames(1, 3).size)
    }

    @Test
    fun `bind result codes map to errors`() = runTest {
        for ((code, expected) in listOf(
            3 to SyncError.BOUND_BY_OTHER, 2 to SyncError.BOUND_BY_OTHER, 0 to SyncError.PROTOCOL_ERROR,
        )) {
            val ring = FakeRing(RingProtocol.V115).also { it.bindResult = code }
            val ex = runCatching { XalgoAdapter(testConfig(this)).bind(FakeGattClient(ring), CREDENTIALS) }.exceptionOrNull()
            assertEquals(expected, (ex as RingException).error, "code=$code")
        }
    }

    @Test
    fun `silent ring times out`() = runTest {
        val ring = FakeRing(RingProtocol.V115).also { it.silent += (1 to 1) }
        val ex = runCatching { XalgoAdapter(testConfig(this)).bind(FakeGattClient(ring), CREDENTIALS) }.exceptionOrNull()
        assertEquals(SyncError.TIMEOUT, (ex as RingException).error)
    }

    @Test
    fun `wrong credentials type or length is rejected before touching the ring`() = runTest {
        val ring = FakeRing(RingProtocol.V115)
        val gatt = FakeGattClient(ring)
        val a = XalgoAdapter(testConfig(this))
        runCatching { a.bind(gatt, Credentials.Oura(ByteArray(16))) }.exceptionOrNull().let {
            assertTrue(it is IllegalArgumentException)
        }
        runCatching { a.bind(gatt, Credentials.Xalgo(ByteArray(5))) }.exceptionOrNull().let {
            assertTrue(it is IllegalArgumentException)
        }
        assertTrue(ring.received.isEmpty())
    }

    @Test
    fun `logs never contain the auth id`() = runTest {
        val logs = ArrayList<String>()
        Timber.plant(object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                logs += message + (t?.let { " " + it.stackTraceToString() } ?: "")
            }
        })
        val key = ByteArray(16) { (0x70 + it).toByte() }
        val cred = Credentials.Xalgo(key)
        val ring = FakeRing(RingProtocol.V116).also { it.v116Records[0] = listOf(1L to hrRec(T0, 60)) }
        val gatt = FakeGattClient(ring)
        val session = XalgoAdapter(testConfig(this)).openSession(gatt, DEVICE, cred)
        session.syncHistoryPersistThenCommit(emptyList()) { }
        session.close()
        assertTrue(logs.isNotEmpty())
        val hex = key.hex()
        for (l in logs) {
            assertFalse(l.contains(hex), l)
            assertFalse(l.contains("707172"), l)
            assertFalse(l.contains(key.joinToString(",")), l)
        }
        assertEquals("Credentials.Xalgo(authId=***)", cred.toString())
    }

    @Test
    fun `mtu timeout retiring link fails immediately without calling enableNotify`() = runTest {
        val ring = FakeRing(RingProtocol.V116)
        val base = FakeGattClient(ring)
        var notifyCalls = 0
        val gatt = object : com.lab.ringcollect.core.ble.GattClient by base {
            override suspend fun requestMtu(mtu: Int): Int {
                base.disconnect()
                throw com.lab.ringcollect.core.ble.BleException(
                    com.lab.ringcollect.core.ble.BleException.Kind.TIMEOUT,
                    "mtu timed out after 5000ms",
                )
            }
            override suspend fun enableNotify(service: java.util.UUID, characteristic: java.util.UUID) {
                notifyCalls++
                base.enableNotify(service, characteristic)
            }
        }
        val ex = runCatching { XalgoAdapter(testConfig(this)).openSession(gatt, DEVICE, CREDENTIALS) }.exceptionOrNull()
        assertTrue(ex is com.lab.ringcollect.core.ble.BleException)
        assertEquals(com.lab.ringcollect.core.ble.BleException.Kind.TIMEOUT, (ex as com.lab.ringcollect.core.ble.BleException).kind)
        assertEquals(0, notifyCalls)
    }

    @Test
    fun `non-fatal mtu error while still connected falls back to mtu 23`() = runTest {
        val ring = FakeRing(RingProtocol.V116)
        val base = FakeGattClient(ring)
        val gatt = object : com.lab.ringcollect.core.ble.GattClient by base {
            override suspend fun requestMtu(mtu: Int): Int {
                throw com.lab.ringcollect.core.ble.BleException(
                    com.lab.ringcollect.core.ble.BleException.Kind.GATT_ERROR,
                    "mtu rejected by stack",
                )
            }
        }
        val session = XalgoAdapter(testConfig(this)).openSession(gatt, DEVICE, CREDENTIALS)
        assertEquals("V116", session.info.extra["protocol"])
        assertTrue(base.notifyEnabled.contains(XalgoProtocol.NOTIFY_UUID))
        session.close()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `handshake and realtime stream emit monotonic diagnostics without secrets`() = runTest {
        val logs = ArrayList<String>()
        Timber.plant(object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                logs += message
            }
        })
        var mono = 1_000L
        val key = ByteArray(16) { (0x70 + it).toByte() }
        val cred = Credentials.Xalgo(key)
        val ring = FakeRing(RingProtocol.V116)
        val gatt = FakeGattClient(ring)
        val cfg = testConfig(this) {
            it.copy(monoMs = { mono += 25L; mono })
        }
        val session = XalgoAdapter(cfg).openSession(gatt, DEVICE, cred)
        assertTrue(logs.any { it.contains("XALGO handshake op=session protocol=V116 mtu=247") })

        val chunks = ArrayList<com.lab.ringcollect.core.model.StreamChunk>()
        val job = launch {
            session.realtimeStream(com.lab.ringcollect.core.model.StreamConfig(includeRaw = true, includeFeature = false))
                .collect { chunks += it }
        }
        runCurrent()
        val rawPayload = ByteArray(3 + XalgoAssumptions.RAW_STREAM_BYTES).also { it[2] = 1 }
        gatt.emitFromRing(XalgoFrameCodec.encodeFromRing(9, XalgoProtocol.CMD_RESEARCH, XalgoProtocol.KEY_RESEARCH_DATA, rawPayload))
        runCurrent()
        job.cancel()
        job.join()
        session.close()

        assertTrue(logs.any { it.contains("XALGO stream_started protocol=V116") })
        assertTrue(logs.any { it.contains("XALGO stream_first_frame protocol=V116") && it.contains("cmd=06 key=02") })
        assertTrue(logs.any { it.contains("XALGO stream_ended protocol=V116 frames=1 first_frame_seen=true") })
        val hex = key.hex()
        for (l in logs) {
            assertFalse(l.contains(hex))
            assertFalse(l.contains("707172"))
        }
    }
}

class MergedCsvTest {

    private val off = 8 * 3600

    @Test
    fun `header and local time format`() {
        val csv = XalgoMergedCsv.render(
            listOf(XalgoMergedCsv.TempRow(T0, 3089, 437650)),
            listOf(XalgoMergedCsv.HrRow(T0 + 1, 72)),
            off,
        )
        assertEquals(
            "Datetime,skintemp_C,heatflux_uV,heart_rate,code\n" +
                "11/11/2026 04:00:00,30.89,4376.5,,0\n" +
                "11/11/2026 04:00:01,,,72,1\n",
            csv,
        )
    }

    @Test
    fun `sorted by time, tie keeps both rows, zero hr stays zero, empty is not zero`() {
        val csv = XalgoMergedCsv.render(
            listOf(XalgoMergedCsv.TempRow(T0 + 10, 3000, 437600), XalgoMergedCsv.TempRow(T0 + 5, 3100, 0)),
            listOf(XalgoMergedCsv.HrRow(T0 + 10, 0), XalgoMergedCsv.HrRow(T0, 65)),
            off,
        )
        val lines = csv.trim().lines().drop(1)
        assertEquals(
            listOf(
                "11/11/2026 04:00:00,,,65,1",
                "11/11/2026 04:00:05,31.00,0,,0",
                "11/11/2026 04:00:10,30.00,4376,,0",
                "11/11/2026 04:00:10,,,0,1",
            ),
            lines,
        )
    }

    @Test
    fun `built from decoded samples only uses type 17 and type 0 sources`() {
        val ctx = DecodeContext(7, 0, 0, NOW_MS)
        val samples = ArrayList<com.lab.ringcollect.core.model.Sample>()
        samples += XalgoHistoryDecoder.decodeRecord(17, tempRaw17Rec(T0, 3089, 1, 437650, 3650), ctx)!!.samples
        samples += XalgoHistoryDecoder.decodeRecord(0, hrRec(T0 + 1, 0), ctx)!!.samples
        samples += XalgoHistoryDecoder.decodeRecord(0x42, hrRec(T0 + 2, 99), ctx)!!.samples // FEATURE HR：不进 5 列文件
        samples += XalgoHistoryDecoder.decodeRecord(3, tempRec(T0 + 3, 3600), ctx)!!.samples // 类型 3 皮温：不进
        val csv = XalgoMergedCsv.fromSamples(samples, off)
        assertEquals(
            "Datetime,skintemp_C,heatflux_uV,heart_rate,code\n" +
                "11/11/2026 04:00:00,30.89,4376.5,,0\n" +
                "11/11/2026 04:00:01,,,0,1\n",
            csv,
        )
        assertTrue(samples.any { it.metric == Metric.CORE_TEMP })
    }
}
