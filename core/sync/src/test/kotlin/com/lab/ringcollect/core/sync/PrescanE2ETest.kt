package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.model.repo.SyncTrigger
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** D10 #3：连接前先按 MAC 预扫描；扫不到时超时后仍直连兜底。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class PrescanE2ETest {

    private var env: SyncTestEnv? = null

    @After
    fun tearDown() {
        env?.close()
    }

    @Test
    fun prescanSeen_thenConnects_andSyncCompletes() = runBlocking {
        val asked = ArrayList<String>()
        val e = SyncTestEnv(prescanOverride = RingPrescan { mac, _ -> asked += mac; true }).also { env = it }
        e.ring.records[0] = SyncTestEnv.hrRecords(fromSeq = 1, count = 3)
        val id = e.insertXalgoDevice()

        val outcome = e.orchestrator.syncXalgo(id, SyncTrigger.MANUAL)

        assertTrue("sync should complete: ${outcome.error}", outcome.complete)
        assertEquals(listOf(e.gatt.mac), asked)
        assertTrue(e.log.entries.any { it.message.contains("prescan: ring seen") })
    }

    @Test
    fun prescanTimeout_fallsBackToDirectConnect() = runBlocking {
        val calls = AtomicInteger()
        val e = SyncTestEnv(prescanOverride = RingPrescan { _, _ -> calls.incrementAndGet(); false }).also { env = it }
        e.ring.records[0] = SyncTestEnv.hrRecords(fromSeq = 1, count = 3)
        val id = e.insertXalgoDevice()

        val outcome = e.orchestrator.syncXalgo(id, SyncTrigger.MANUAL)

        // 预扫描没看到广播，但直连仍然成功，数据照常落库
        assertEquals(1, calls.get())
        assertTrue("direct connect fallback should still sync: ${outcome.error}", outcome.complete)
        assertEquals(3, e.db.sampleDao().countAll())
        assertTrue(e.log.entries.any { it.message.contains("prescan timeout") })
    }
}
