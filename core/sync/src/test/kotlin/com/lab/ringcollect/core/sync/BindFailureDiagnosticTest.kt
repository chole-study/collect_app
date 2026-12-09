package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.ble.BleException
import com.lab.ringcollect.core.ble.GattClientFactory
import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.ring.xalgo.XalgoAdapter
import javax.inject.Provider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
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
class BindFailureDiagnosticTest {
    private lateinit var env: SyncTestEnv
    private val mac = "C0:2E:84:32:05:65"
    private val secret = "synthetic-auth_id=do-not-log research_key=do-not-log upload_token=do-not-log"

    @Before fun setup() { env = SyncTestEnv(); ShadowLog.clear() }
    @After fun close() = env.close()

    private fun repo(adapter: RingAdapter = XalgoAdapter()) = DefaultDeviceRepository(
        env.db, env.orchestrator, NoCapture, adapter, GattClientFactory { env.gatt }, env.credentials,
        BluetoothPreflight { null }, object : BleScanner { override fun scan() = emptyFlow<ScanInfo>() },
        env.prefs, SyncScheduler(env.context, env.db, env.credentials, env.prefs, env.zone, env.clock, Provider { env.orchestrator }),
        env.log, env.clock, SyncScope(env.scope, Dispatchers.IO),
    )

    private fun assertSafe(expected: String) {
        val stored = env.log.entries.filter { it.tag == "bind" }.joinToString("\n") { it.message + it.fields }
        val phone = ShadowLog.getLogsForTag("RingCollectBind").joinToString("\n") { it.msg }
        assertTrue(stored.contains(expected))
        assertTrue(phone.contains(expected)) // Works without planting a Timber tree.
        for (text in listOf(stored, phone)) {
            assertFalse(text.contains(secret))
            assertFalse(text.contains("auth_id"))
            assertFalse(text.contains("research_key"))
            assertFalse(text.contains("upload_token"))
            assertFalse(text.contains(mac))
            assertFalse(text.contains("IllegalStateException")) // Nested cause is not traversed/logged.
        }
    }

    @Test fun connectTimeoutRecordsFixedConnectingCodeAndDoesNotStoreCredentials() = runBlocking {
        env.gatt.connectError = BleException(BleException.Kind.TIMEOUT, secret)
        val failure = runCatching { repo().bindXalgo(mac) }.exceptionOrNull() as RingException
        assertEquals(SyncError.DEVICE_NOT_FOUND, failure.error)
        assertFalse(env.credentials.has(mac))
        assertTrue(env.db.deviceDao().getBound().isEmpty())
        assertSafe("stage=CONNECTING error=DEVICE_NOT_FOUND type=BleException")
    }

    @Test fun otherOwnerRejectionRecordsEnumWithoutExceptionMessageOrCause() = runBlocking {
        val adapter = object : RingAdapter by XalgoAdapter() {
            override suspend fun bind(gatt: com.lab.ringcollect.core.ble.GattClient, credentials: Credentials): BindResult =
                throw RingException(SyncError.BOUND_BY_OTHER, IllegalStateException(secret))
        }
        val failure = runCatching { repo(adapter).bindXalgo(mac) }.exceptionOrNull() as RingException
        assertEquals(SyncError.BOUND_BY_OTHER, failure.error)
        assertSafe("stage=AUTHENTICATING error=BOUND_BY_OTHER type=RingException")
        assertFalse(env.credentials.has(mac))
    }

    @Test fun commandTimeoutIsNotFlattenedToConnectingError() = runBlocking {
        val adapter = object : RingAdapter by XalgoAdapter() {
            override suspend fun bind(gatt: com.lab.ringcollect.core.ble.GattClient, credentials: Credentials): BindResult =
                throw RingException(SyncError.TIMEOUT, IllegalStateException(secret))
        }
        val failure = runCatching { repo(adapter).bindXalgo(mac) }.exceptionOrNull() as RingException
        assertEquals(SyncError.TIMEOUT, failure.error)
        assertSafe("stage=AUTHENTICATING error=TIMEOUT type=RingException")
    }
}
