package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.db.entity.ParticipantEntity
import com.lab.ringcollect.core.model.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[33])
class StreamReconnectTest {
    private class DisconnectOnce : RingAdapter {
        private val base=StubRingAdapter(emptyList())
        @Volatile var opens=0
        override val ringType get()=base.ringType
        override val capabilities get()=base.capabilities
        override fun matches(scan:ScanInfo)=true
        override suspend fun bind(gatt:GattClient,credentials:Credentials)=base.bind(gatt,credentials)
        override suspend fun openSession(gatt:GattClient,device:BoundDevice,credentials:Credentials):RingSession {
            val session=base.openSession(gatt,device,credentials);val attempt=++opens
            return object:RingSession by session {
                override fun realtimeStream(config:StreamConfig)=flow {
                    emit(StreamChunk())
                    if(attempt==1) throw java.io.IOException("synthetic disconnect")
                    awaitCancellation()
                }
            }
        }
    }
    @Test fun disconnectedStreamKeepsDemandReconnectsAndRetainsMonotonicTiming() = runBlocking {
        val adapter=DisconnectOnce();val e=SyncTestEnv(adapterOverride=adapter)
        try {
            e.insertXalgoDevice();e.orchestrator.applyStreamPolicy(true)
            awaitUntil(what="disconnect") { e.log.entries.any { it.message=="stream ended with error" } }
            assertTrue(e.orchestrator.streamRequested.value)
            awaitUntil(what="reconnect") { adapter.opens==2 && e.orchestrator.streamingDevices.value.isNotEmpty() }
            val connected=e.log.entries.filter { it.message=="stream connected" }
            assertEquals(2,connected.size)
            assertEquals(2,connected.map { it.fields["run_id"] }.distinct().size)
            connected.forEach { assertTrue(it.fields.getValue("connect_ms").toLong()>=0);assertTrue(it.fields.getValue("handshake_ms").toLong()>=0) }
            assertTrue(e.log.entries.filter { it.message=="stream first chunk" }.all { it.fields.getValue("first_chunk_ms").toLong()>=0 })
            e.orchestrator.applyStreamPolicy(false)
            assertFalse(e.orchestrator.streamRequested.value);assertTrue(e.orchestrator.streamingDevices.value.isEmpty())
        } finally { e.orchestrator.applyStreamPolicy(false);e.close() }
    }
    @Test fun retryNeverReassignsAnOldStreamToReplacementEnrollment() = runBlocking {
        val adapter=DisconnectOnce();val e=SyncTestEnv(adapterOverride=adapter)
        try {
            e.insertXalgoDevice();e.orchestrator.applyStreamPolicy(true)
            awaitUntil(what="disconnect") { e.log.entries.any { it.message=="stream ended with error" } }
            e.db.participantDao().deleteAll()
            e.db.participantDao().insert(ParticipantEntity(code="SYNTHETIC-NEW",consentAtUtcMs=2,serverUrl=null,enrolledAtUtcMs=2,enrollmentId=2))
            kotlinx.coroutines.delay(5_500)
            assertEquals(1,adapter.opens)
            assertTrue(e.orchestrator.streamingDevices.value.isEmpty())
            e.orchestrator.applyStreamPolicy(true,2)
            awaitUntil(what="new explicitly requested owner") { adapter.opens==2 }
            e.orchestrator.applyStreamPolicy(false,1)
            assertTrue(e.orchestrator.streamRequested.value)
        } finally { e.orchestrator.applyStreamPolicy(false);e.close() }
    }
}
