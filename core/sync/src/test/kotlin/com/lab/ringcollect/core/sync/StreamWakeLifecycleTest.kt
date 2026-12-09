package com.lab.ringcollect.core.sync

import android.Manifest
import android.app.Application
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import javax.inject.Provider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

class CollectionTestService : SyncService() {
    override fun entryPoint()=point
    override val serviceDispatcher get()=dispatcher
    companion object {
        lateinit var point:SyncEntryPoint
        lateinit var dispatcher:kotlinx.coroutines.CoroutineDispatcher
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[33])
class StreamWakeLifecycleTest {
    @Test fun leaseExpiresWithoutRenewalAndClosePreventsLateReacquire() {
        val lease=StreamWakeLease(ApplicationProvider.getApplicationContext())
        val lock=ShadowPowerManager.getLatestWakeLock()
        assertFalse(lock.isHeld);lease.update(true);assertTrue(lock.isHeld)
        assertFalse(shadowOf(lock).isReferenceCounted)
        SystemClock.sleep(StreamWakeLease.TIMEOUT_MS+1);assertFalse(lock.isHeld)
        lease.update(true);assertTrue(lock.isHeld)
        lease.update(false);assertFalse(lock.isHeld)
        lease.update(true);lease.close();lease.update(true);assertFalse(lock.isHeld)
    }
    @Test fun renewalExtendsTheBoundedLeaseWithoutReferenceCountLeaks() {
        val lease=StreamWakeLease(ApplicationProvider.getApplicationContext());val lock=ShadowPowerManager.getLatestWakeLock()
        lease.update(true);SystemClock.sleep(90_000);lease.update(true)
        SystemClock.sleep(90_000);assertTrue(lock.isHeld)
        SystemClock.sleep(30_001);assertFalse(lock.isHeld);lease.close()
    }
    @Test fun rejectedForegroundStartNeverKeepsAWakeLock() = service(failForeground=true) { _,tasks,_ ->
        tasks.runCurrent();assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }
    @Test fun stoppingCollectionReleasesTheServiceLockImmediately() = service { e,tasks,_ ->
        awaitUntil(what="service stream") { tasks.runCurrent();e.orchestrator.streamingDevices.value.isNotEmpty() }
        tasks.runCurrent();val lock=ShadowPowerManager.getLatestWakeLock();assertTrue(lock.isHeld)
        runBlocking { e.orchestrator.applyStreamPolicy(false) };tasks.runCurrent();assertFalse(lock.isHeld)
    }
    private fun service(failTick:Boolean=false,failForeground:Boolean=false,body:(SyncTestEnv,TestCoroutineScheduler,org.robolectric.android.controller.ServiceController<CollectionTestService>)->Unit) {
        val e=SyncTestEnv(adapterOverride=StubRingAdapter(emptyList()))
        val tasks=TestCoroutineScheduler();CollectionTestService.dispatcher=StandardTestDispatcher(tasks)
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,Manifest.permission.BLUETOOTH_SCAN)
        e.insertXalgoDevice();e.prefs.nightStreamEnabled=true
        val clock=Clock.fixed(Instant.parse("2026-12-02T23:00:00Z"),ZoneOffset.UTC)
        val scheduler=SyncScheduler(e.context,e.db,e.credentials,e.prefs,ZoneOffset.UTC,clock,Provider { e.orchestrator })
        var ticks=0
        CollectionTestService.point=object:SyncEntryPoint {
            override fun orchestrator()=e.orchestrator
            override fun scheduler():SyncScheduler { if(failTick && ++ticks>2) error("injected tick failure");return scheduler }
            override fun prefs()=e.prefs
            override fun database()=e.db
            override fun zone()=ZoneOffset.UTC
            override fun clock()=clock
            override fun notifications():SyncNotifications { if(failForeground) error("injected foreground failure");return SyncNotifications(e.context) }
            override fun credentials()=e.credentials
            override fun researcherLog()=e.log
        }
        val controller=Robolectric.buildService(CollectionTestService::class.java).create()
        try { body(e,tasks,controller) }
        finally { controller.destroy();tasks.runCurrent();runBlocking { e.orchestrator.applyStreamPolicy(false) };e.close() }
    }
    @Test fun activeServiceHoldsLockThroughCollectionAndDestroyReleasesIt() = service { e,tasks,controller ->
        awaitUntil(what="service stream") { tasks.runCurrent();e.orchestrator.streamingDevices.value.isNotEmpty() }
        tasks.runCurrent()
        val lock=ShadowPowerManager.getLatestWakeLock()
        assertNotNull(lock);assertTrue(lock.isHeld)
        controller.destroy();tasks.runCurrent();assertFalse(lock.isHeld)
    }
    @Test fun tickFailureReleasesLeaseAndStopPolicyDoesNotWaitForNextMinute() = service(failTick=true) { e,tasks,_ ->
        awaitUntil(what="service stream") { tasks.runCurrent();e.orchestrator.streamingDevices.value.isNotEmpty() }
        tasks.runCurrent();val lock=ShadowPowerManager.getLatestWakeLock();assertNotNull(lock);assertTrue(lock.isHeld)
        tasks.advanceTimeBy(60_000);tasks.runCurrent();assertFalse(lock.isHeld)
        runBlocking { e.orchestrator.applyStreamPolicy(false) };tasks.runCurrent();assertFalse(lock.isHeld)
    }
}
