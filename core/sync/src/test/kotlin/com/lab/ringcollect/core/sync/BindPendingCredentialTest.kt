package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.ble.GattClientFactory
import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.ring.xalgo.XalgoAdapter
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Provider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class BindPendingCredentialTest {
    private class Store : XalgoCredentialStore {
        private val memory = InMemoryXalgoCredentialStore()
        val durablePending = HashMap<String, ByteArray>()
        var pendingWrites = 0
        var confirmedWrites = 0
        var failPendingAfterCaching = false
        var failConfirmation = false
        override fun get(mac: String) = memory.get(mac)
        override fun getPending(mac: String) = memory.getPending(mac)
        override fun savePending(mac: String, authId: ByteArray) {
            pendingWrites++
            memory.savePending(mac, authId) // Models commit(false)'s already-mutated memory.
            check(!failPendingAfterCaching) { "synthetic persistence failure" }
            durablePending[normalizeMac(mac)] = authId.copyOf()
        }
        override fun save(mac: String, authId: ByteArray) {
            confirmedWrites++
            check(!failConfirmation) { "synthetic confirmation failure" }
            memory.save(mac, authId)
            durablePending.remove(normalizeMac(mac))
        }
        override fun remove(mac: String) { memory.remove(mac); durablePending.remove(normalizeMac(mac)) }
        fun seedConfirmed(mac: String, id: ByteArray) = memory.save(mac, id)
    }

    private class Device(private val store: Store) : RingAdapter by XalgoAdapter() {
        val received = Collections.synchronizedList(mutableListOf<ByteArray>())
        val durableWhenReceived = Collections.synchronizedList(mutableListOf<Boolean>())
        var accepted: ByteArray? = null
        var failInfo = false
        var reject = false
        var entered: CompletableDeferred<Unit>? = null
        var release: CompletableDeferred<Unit>? = null
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        override suspend fun bind(gatt: GattClient, credentials: Credentials): BindResult {
            val id = (credentials as Credentials.Xalgo).authId.copyOf()
            received += id
            val concurrent = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, concurrent) }
            try {
                // Observe ordering without changing the fake device's acceptance behavior.
                durableWhenReceived += store.get(gatt.mac)?.contentEquals(id) == true ||
                    store.durablePending[normalizeMac(gatt.mac)]?.contentEquals(id) == true
                if (reject) throw RingException(SyncError.BOUND_BY_OTHER)
                if (accepted == null) accepted = id.copyOf()
                if (accepted?.contentEquals(id) != true) throw RingException(SyncError.BOUND_BY_OTHER)
                entered?.complete(Unit)
                release?.await()
                if (failInfo) throw RingException(SyncError.PROTOCOL_ERROR,
                    IllegalStateException("synthetic post-ACK read failure ${id.joinToString("") { "%02x".format(it) }} ${gatt.mac}"))
                return BindResult(BoundDevice(0, RingType.XALGO, gatt.mac, "SYNTHETIC", null, "test", null),
                    DeviceInfo("SYNTHETIC", null, "test", gatt.mac, null, null))
            } finally { active.decrementAndGet() }
        }
    }

    private lateinit var env: SyncTestEnv
    private lateinit var store: Store
    private lateinit var device: Device
    private lateinit var repo: DefaultDeviceRepository
    private var created = 0
    private val mac = "c0:2e:84:32:05:65"

    @Before fun setup() {
        env = SyncTestEnv(); store = Store(); device = Device(store)
        val scheduler = SyncScheduler(env.context, env.db, store, env.prefs, env.zone, env.clock, Provider { env.orchestrator })
        repo = DefaultDeviceRepository(env.db, env.orchestrator, NoCapture, device,
            GattClientFactory { created++; env.gatt }, store, BluetoothPreflight { null },
            object : BleScanner { override fun scan(): Flow<ScanInfo> = emptyFlow() }, env.prefs, scheduler,
            env.log, env.clock, SyncScope(env.scope, Dispatchers.IO))
        ShadowLog.clear()
    }
    @After fun close() = env.close()

    @Test fun acceptedDeviceThenMetadataFailureRetainsIntentAndRetryUsesSameId() = runBlocking {
        device.failInfo = true
        assertTrue(runCatching { repo.bindXalgo(mac) }.exceptionOrNull() is RingException)
        val accepted = device.accepted!!.copyOf()
        assertFalse(store.has(mac))
        assertTrue(store.getPending(mac)?.contentEquals(accepted) == true)
        assertTrue(env.db.deviceDao().getBound().isEmpty())
        assertEquals(com.lab.ringcollect.core.ble.ConnectionState.DISCONNECTED, env.gatt.connectionState.value)
        device.failInfo = false
        val result = repo.bindXalgo(mac)
        assertTrue(result.device.deviceId > 0)
        assertTrue(store.get(mac)!!.contentEquals(accepted))
        assertNull(store.getPending(mac))
        assertEquals(2, store.pendingWrites)
        assertEquals(1, store.confirmedWrites)
        assertTrue(device.received.all { it.contentEquals(accepted) })
        assertTrue(device.durableWhenReceived.all { it })
    }

    @Test fun cancellationAfterDeviceAcceptancePreservesUnconfirmedIntentForRetry() = runBlocking {
        device.entered = CompletableDeferred(); device.release = CompletableDeferred()
        val first = launch(Dispatchers.IO) { repo.bindXalgo(mac) }
        withTimeout(10_000) { device.entered!!.await() }
        val accepted = device.accepted!!.copyOf()
        first.cancelAndJoin()
        assertFalse(store.has(mac))
        assertTrue(store.getPending(mac)?.contentEquals(accepted) == true)
        assertTrue(env.db.deviceDao().getBound().isEmpty())
        device.release!!.complete(Unit)
        repo.bindXalgo(mac)
        assertTrue(store.get(mac)!!.contentEquals(accepted))
    }

    @Test fun failedPendingCommitCannotCreateGattConnectOrBindAndCachedRetryMustResave() = runBlocking {
        store.failPendingAfterCaching = true
        assertTrue(runCatching { repo.bindXalgo(mac) }.isFailure)
        val cached = store.getPending(mac)!!.copyOf()
        assertEquals(0, created)
        assertEquals(0, env.gatt.connectCount)
        assertTrue(device.received.isEmpty())
        assertFalse(store.has(mac))
        assertTrue(env.db.deviceDao().getBound().isEmpty())
        store.failPendingAfterCaching = false
        repo.bindXalgo(mac)
        assertEquals(2, store.pendingWrites)
        assertTrue(device.received.single().contentEquals(cached))
    }

    @Test fun sameMacConcurrentAttemptsAreSerializedAndNeverUseDifferentIds() = runBlocking {
        device.entered = CompletableDeferred(); device.release = CompletableDeferred()
        val first = async(Dispatchers.IO) { runCatching { repo.bindXalgo(mac) } }
        withTimeout(10_000) { device.entered!!.await() }
        val second = async(Dispatchers.IO) { runCatching { repo.bindXalgo(mac.uppercase().replace(':', '-')) } }
        delay(50)
        assertEquals(1, created)
        assertEquals(1, device.received.size)
        device.release!!.complete(Unit)
        first.await().getOrThrow(); second.await().getOrThrow()
        assertEquals(1, device.maxActive.get())
        assertTrue(device.received[0].contentEquals(device.received[1]))
        assertTrue(device.durableWhenReceived.all { it })
        assertEquals(1, store.pendingWrites)
        assertEquals(1, store.confirmedWrites)
        assertEquals(1, env.db.deviceDao().getBound().size)
    }

    @Test fun existingConfirmedIdIsReusedWithoutPendingOrCredentialOverwrite() = runBlocking {
        val original = ByteArray(16) { (it + 1).toByte() }
        store.seedConfirmed(mac, original)
        device.accepted = original.copyOf()
        repo.bindXalgo(mac)
        assertTrue(device.received.single().contentEquals(original))
        assertTrue(store.get(mac)!!.contentEquals(original))
        assertEquals(0, store.pendingWrites)
        assertEquals(0, store.confirmedWrites)
    }

    @Test fun failedConfirmationKeepsPendingAndCannotPublishBoundDevice() = runBlocking {
        store.failConfirmation = true
        assertTrue(runCatching { repo.bindXalgo(mac) }.isFailure)
        val accepted = device.accepted!!.copyOf()
        assertFalse(store.has(mac))
        assertTrue(store.getPending(mac)?.contentEquals(accepted) == true)
        assertTrue(env.db.deviceDao().getBound().isEmpty())
        store.failConfirmation = false
        repo.bindXalgo(mac)
        assertTrue(store.get(mac)!!.contentEquals(accepted))
    }

    @Test fun protocolRejectionNeverBecomesConfirmedOrBound() = runBlocking {
        device.reject = true
        val error = runCatching { repo.bindXalgo(mac) }.exceptionOrNull() as RingException
        assertEquals(SyncError.BOUND_BY_OTHER, error.error)
        assertFalse(store.has(mac))
        assertNotNull(store.getPending(mac))
        assertTrue(env.db.deviceDao().getBound().isEmpty())
    }

    @Test fun failureDiagnosticsDoNotIncludePendingIdOrUnmaskedMac() = runBlocking {
        device.failInfo = true
        runCatching { repo.bindXalgo(mac) }
        val id = device.accepted!!
        val text = env.log.entries.joinToString { "${it.message} ${it.fields}" } +
            ShadowLog.getLogsForTag("RingCollectBind").joinToString { it.msg }
        assertFalse(text.contains(id.joinToString("") { "%02x".format(it) }, ignoreCase = true))
        assertFalse(text.contains(mac, ignoreCase = true))
        assertFalse(text.contains("synthetic post-ACK read failure"))
    }
}
