package com.lab.ringcollect.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.ble.AndroidGattClient
import com.lab.ringcollect.core.ble.BleException
import com.lab.ringcollect.core.ble.ConnectionState
import com.lab.ringcollect.core.ble.GattTimeouts
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import timber.log.Timber

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidGattClientCancellationTest {

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val logs = mutableListOf<String>()
    private val mac = "AA:BB:CC:DD:EE:FF"

    @Before
    fun setUp() {
        logs.clear()
        Timber.uprootAll()
        Timber.plant(object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                synchronized(logs) { logs += message }
            }
        })
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
    }

    @After
    fun tearDown() {
        Timber.uprootAll()
    }

    private fun newClient(
        timeouts: GattTimeouts = GattTimeouts(
            operationMs = 5_000,
            serviceDiscoveryMs = 5_000,
            mtuMs = 5_000,
            connectRetries = 0,
            retryDelayMs = 10,
        ),
    ): Pair<android.bluetooth.BluetoothDevice, AndroidGattClient> {
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mac)
        var mono = 1_000L
        val client = AndroidGattClient(
            context = app,
            mac = mac,
            timeouts = timeouts,
            scannedDevice = device,
            monoMs = { mono += 10L; mono },
        )
        return device to client
    }

    private suspend fun connectReady(
        device: android.bluetooth.BluetoothDevice,
        client: AndroidGattClient,
    ): BluetoothGatt {
        val gattDeferred = CompletableDeferred<BluetoothGatt>()
        shadowOf(device).setGattConnectionInterceptor { gatt ->
            shadowOf(gatt).addDiscoverableService(
                BluetoothGattService(UUID.randomUUID(), BluetoothGattService.SERVICE_TYPE_PRIMARY),
            )
            gattDeferred.complete(gatt)
        }
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            client.connect(5_000)
        }
        val gatt = withTimeout(2_000) { gattDeferred.await() }
        shadowOf(gatt).gattCallback.onConnectionStateChange(
            gatt,
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_CONNECTED,
        )
        withTimeout(2_000) { job.join() }
        assertEquals(ConnectionState.CONNECTED, client.connectionState.value)
        return gatt
    }

    @Test
    fun connectCancellationClosesNativeGattMarksDisconnectedAndIgnoresLateCallback() = runBlocking {
        val (device, client) = newClient()
        val gattDeferred = CompletableDeferred<BluetoothGatt>()
        shadowOf(device).setGattConnectionInterceptor { gatt -> gattDeferred.complete(gatt) }

        val connectJob = launch(Dispatchers.Default) { client.connect(5_000) }
        val gatt = withTimeout(2_000) { gattDeferred.await() }
        val callback = shadowOf(gatt).gattCallback

        connectJob.cancelAndJoin()

        assertEquals(ConnectionState.DISCONNECTED, client.connectionState.value)
        assertTrue(shadowOf(gatt).isClosed)
        assertTrue(logs.any { it.contains("local_connect_cancelled") })

        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        assertEquals(ConnectionState.DISCONNECTED, client.connectionState.value)
    }

    @Test
    fun connectTimeoutLogsLocalDeadlineNotHciReasonAndClosesGatt() = runBlocking {
        val (device, client) = newClient()
        var capturedGatt: BluetoothGatt? = null
        shadowOf(device).setGattConnectionInterceptor { gatt -> capturedGatt = gatt }

        val ex = runCatching { client.connect(timeoutMs = 40) }.exceptionOrNull() as? BleException

        assertEquals(BleException.Kind.TIMEOUT, ex?.kind)
        assertEquals(ConnectionState.DISCONNECTED, client.connectionState.value)
        assertTrue(capturedGatt != null && shadowOf(capturedGatt).isClosed)
        assertTrue(logs.any { it.contains("local_connect_deadline") && it.contains("not_hci_reason") })
    }

    @Test
    fun cancellingInFlightMtuRetiresPendingConnectionLogsNotHciReasonAndIgnoresLateCallback() = runBlocking {
        val (device, client) = newClient()
        val gatt = connectReady(device, client)
        val realCallback = shadowOf(gatt).gattCallback
        val mtuIssued = CompletableDeferred<Unit>()
        shadowOf(gatt).setGattCallback(object : BluetoothGattCallback() {
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                mtuIssued.complete(Unit)
            }
        })

        val mtuJob = launch(Dispatchers.Default) { client.requestMtu(247) }
        withTimeout(2_000) { mtuIssued.await() }

        mtuJob.cancelAndJoin()

        assertEquals(ConnectionState.DISCONNECTED, client.connectionState.value)
        assertTrue(shadowOf(gatt).isClosed)
        assertTrue(
            logs.any {
                it.contains("retiring_link") &&
                    it.contains("operation=mtu") &&
                    it.contains("cause=local_operation_cancelled") &&
                    it.contains("not_hci_reason")
            },
        )

        realCallback.onMtuChanged(gatt, 247, BluetoothGatt.GATT_SUCCESS)
        assertEquals(ConnectionState.DISCONNECTED, client.connectionState.value)
        assertFalse(logs.any { it.contains("mtu_changed") })
    }

    @Test
    fun inFlightMtuDeadlineRetiresPendingConnectionAndLogsNotHciReason() = runBlocking {
        val (device, client) = newClient(
            timeouts = GattTimeouts(
                operationMs = 50,
                serviceDiscoveryMs = 5_000,
                mtuMs = 40,
                connectRetries = 0,
                retryDelayMs = 10,
            ),
        )
        val gatt = connectReady(device, client)
        val realCallback = shadowOf(gatt).gattCallback
        shadowOf(gatt).setGattCallback(object : BluetoothGattCallback() {})

        val ex = runCatching { client.requestMtu(247) }.exceptionOrNull() as? BleException

        assertEquals(BleException.Kind.TIMEOUT, ex?.kind)
        assertEquals(ConnectionState.DISCONNECTED, client.connectionState.value)
        assertTrue(shadowOf(gatt).isClosed)
        assertTrue(
            logs.any {
                it.contains("retiring_link") &&
                    it.contains("operation=mtu") &&
                    it.contains("cause=local_operation_deadline") &&
                    it.contains("not_hci_reason")
            },
        )

        realCallback.onMtuChanged(gatt, 247, BluetoothGatt.GATT_SUCCESS)
        assertEquals(ConnectionState.DISCONNECTED, client.connectionState.value)
        assertFalse(logs.any { it.contains("mtu_changed") })
    }
}
