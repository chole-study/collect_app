package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.ble.BleException
import com.lab.ringcollect.core.db.snapshot
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.ScanInfo
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.repo.SyncTrigger
import javax.inject.Provider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** `DeviceRepository` 真实现：绑定 XALGO（假戒指）、解绑、重新绑定沿用 auth_id、设备列表。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class DeviceRepositoryE2ETest {

    private lateinit var env: SyncTestEnv
    private lateinit var repo: DefaultDeviceRepository
    private val mac = "c0:2e:84:32:05:65"   // 故意用小写：实现要统一成大写

    @Before
    fun setUp() {
        env = SyncTestEnv()
        env.ring.records[0] = SyncTestEnv.hrRecords(1, 3)
        val scheduler = SyncScheduler(env.context, env.db, env.credentials, env.prefs, env.zone, env.clock, Provider { env.orchestrator })
        val scanner = object : BleScanner {
            override fun scan(): Flow<ScanInfo> = emptyFlow()
        }
        repo = DefaultDeviceRepository(
            db = env.db, orchestrator = env.orchestrator, capture = NoCapture, xalgo = com.lab.ringcollect.ring.xalgo.XalgoAdapter(),
            gattFactory = com.lab.ringcollect.core.ble.GattClientFactory { env.gatt }, credentials = env.credentials,
            preflight = BluetoothPreflight { null }, scanner = scanner, prefs = env.prefs, scheduler = scheduler,
            log = env.log, clock = env.clock, syncScope = SyncScope(env.scope, kotlinx.coroutines.Dispatchers.IO),
        )
    }

    @After
    fun tearDown() = env.close()

    @Test
    fun bindNewEnrollmentWithoutQrHintDoesNotCopyPreviousDeviceCode() = runBlocking {
        val id=env.insertXalgoDevice()
        env.db.deviceDao().setDeviceCode(id,"A-private-code")
        // Simulate A's trusted QR binding snapshot before the first manual bind.
        env.db.enrollmentDeviceDao().insert(env.db.deviceDao().getById(id)!!.snapshot(1))
        repo.bindXalgo(mac)
        assertEquals("A-private-code",env.db.deviceDao().getById(id)!!.deviceCode)
        assertEquals("A-private-code",env.db.enrollmentDeviceDao().forEnrollment(1).single().deviceCode)
        env.db.participantHistoryDao().insert(com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity(
            code="A",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,showCyclePrediction=false,endedAtUtcMs=200,endReason="END",enrollmentId=1,
        ))
        env.db.participantDao().deleteAll()
        env.db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="B",consentAtUtcMs=300,serverUrl=null,enrolledAtUtcMs=300,enrollmentId=2))
        env.db.deviceDao().markUnbound(id,200)
        repo.bindXalgo(mac)
        assertNull(env.db.enrollmentDeviceDao().forEnrollment(2).single().deviceCode)
        assertNull(env.db.deviceDao().getById(id)!!.deviceCode)
        assertEquals("A-private-code",env.db.enrollmentDeviceDao().forEnrollment(1).single().deviceCode)
    }

    @Test
    fun bindXalgo_storesCredentialThenDevice_andDisconnects() = runBlocking {
        val result = repo.bindXalgo(mac)

        assertEquals(RingType.XALGO, result.device.ringType)
        assertEquals(mac.uppercase(), result.device.mac)
        assertTrue(result.device.deviceId > 0)
        val stored = env.credentials.get(mac)
        assertNotNull(stored)
        assertEquals(16, stored!!.size)
        val row = env.db.deviceDao().findByMac(mac.uppercase())!!
        assertEquals(result.device.deviceId, row.id)
        assertNull(row.unboundAtUtcMs)
        assertTrue("bind frame (01 01) reached the ring", env.ring.received.any { it.cmd == 1 && it.key == 1 })
        assertFalse("connection closed after bind", env.gatt.connectionState.value == com.lab.ringcollect.core.ble.ConnectionState.CONNECTED)
        // 研究员日志里没有 auth_id 与完整 MAC
        val text = env.log.entries.joinToString("\n") { "${it.message} ${it.fields}" }
        assertFalse(text.contains(stored.joinToString("") { "%02x".format(it) }, ignoreCase = true))
        assertFalse(text.contains(mac, ignoreCase = true))
    }

    @Test
    fun boundDeviceAppearsInDeviceList_andCanSyncThroughTheController() = runBlocking {
        val bound = repo.bindXalgo(mac)
        val list = repo.devices.first()
        val xalgo = list.single { it.device.ringType == RingType.XALGO }
        assertEquals(bound.device.deviceId, xalgo.device.deviceId)

        val outcome = env.orchestrator.syncXalgo(bound.device.deviceId, SyncTrigger.MANUAL)
        assertTrue(outcome.complete)
        assertTrue(env.db.sampleDao().countAll() >= 3)
    }

    @Test
    fun connectFailure_isReportedAsRingException_andStoresNothing() = runBlocking {
        env.gatt.connectError = BleException(BleException.Kind.TIMEOUT, "no ring")
        val e = runCatching { repo.bindXalgo(mac) }.exceptionOrNull()

        assertTrue("got $e", e is RingException)
        assertEquals(SyncError.DEVICE_NOT_FOUND, (e as RingException).error)
        assertFalse(env.credentials.has(mac))
        assertTrue(env.db.deviceDao().getBound().isEmpty())
    }

    @Test
    fun unbindThenRebind_reusesTheAuthIdAndTheDeviceRow() = runBlocking {
        val first = repo.bindXalgo(mac)
        val authId = env.credentials.get(mac)!!
        repo.unbind(first.device.deviceId)
        assertTrue(env.db.deviceDao().getBound().isEmpty())
        assertNotNull("row kept after unbind", env.db.deviceDao().getById(first.device.deviceId))

        val second = repo.bindXalgo(mac)

        assertEquals(first.device.deviceId, second.device.deviceId)
        assertTrue(authId.contentEquals(env.credentials.get(mac)!!))
        assertNull(env.db.deviceDao().getById(second.device.deviceId)!!.unboundAtUtcMs)
    }

    @Test
    fun preflightFailure_blocksBindBeforeAnyBluetoothTraffic() = runBlocking {
        val blocked = DefaultDeviceRepository(
            db = env.db, orchestrator = env.orchestrator, capture = NoCapture, xalgo = com.lab.ringcollect.ring.xalgo.XalgoAdapter(),
            gattFactory = com.lab.ringcollect.core.ble.GattClientFactory { env.gatt }, credentials = env.credentials,
            preflight = BluetoothPreflight { SyncError.BT_OFF }, scanner = object : BleScanner {
                override fun scan(): Flow<ScanInfo> = emptyFlow()
            },
            prefs = env.prefs,
            scheduler = SyncScheduler(env.context, env.db, env.credentials, env.prefs, env.zone, env.clock, Provider { env.orchestrator }),
            log = env.log, clock = env.clock, syncScope = SyncScope(env.scope, kotlinx.coroutines.Dispatchers.IO),
        )
        val e = runCatching { blocked.bindXalgo(mac) }.exceptionOrNull() as RingException
        assertEquals(SyncError.BT_OFF, e.error)
        assertEquals(0, env.gatt.connectCount)
    }
}
