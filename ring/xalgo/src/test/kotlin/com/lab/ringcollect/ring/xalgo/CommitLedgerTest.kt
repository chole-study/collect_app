package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.BatchToken
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommitLedgerTest {

    @Test
    fun `ack is sent only inside commit`() = runTest {
        val ledger = CommitLedger()
        val sent = ArrayList<AckAction>()
        val a = ledger.issue(AckAction.V116(0, 10))
        assertTrue(sent.isEmpty()) // issue 本身不发
        assertFalse(a.done.isCompleted)
        ledger.commit(a.token) { sent += it }
        assertEquals(listOf<AckAction>(AckAction.V116(0, 10)), sent)
        assertTrue(a.done.await())
    }

    @Test
    fun `batches without ack action never send anything`() = runTest {
        val ledger = CommitLedger()
        val sent = ArrayList<AckAction>()
        val a = ledger.issue(null)
        ledger.commit(a.token) { sent += it }
        assertTrue(sent.isEmpty())
        assertTrue(a.done.await())
    }

    @Test
    fun `commit is idempotent`() = runTest {
        val ledger = CommitLedger()
        var n = 0
        val a = ledger.issue(AckAction.V115(0, "7"))
        ledger.commit(a.token) { n++ }
        ledger.commit(a.token) { n++ }
        assertEquals(1, n)
    }

    @Test
    fun `unknown and foreign tokens are rejected and send nothing`() = runTest {
        val l1 = CommitLedger()
        val l2 = CommitLedger()
        val t = l1.issue(AckAction.V116(0, 1)).token
        var n = 0
        expectThrows<IllegalArgumentException> { l1.commit(BatchToken(42)) { n++ } }
        expectThrows<IllegalArgumentException> { l2.commit(t) { n++ } }
        assertEquals(0, n)
    }

    @Test
    fun `out of order commit is rejected`() = runTest {
        val ledger = CommitLedger()
        var n = 0
        val first = ledger.issue(null)
        val second = ledger.issue(AckAction.V116(0, 5))
        expectThrows<IllegalStateException> { ledger.commit(second.token) { n++ } }
        assertEquals(0, n)
        ledger.commit(first.token) { n++ }
        ledger.commit(second.token) { n++ }
        assertEquals(1, n)
    }

    @Test
    fun `abandoned tokens never send an ack`() = runTest {
        val ledger = CommitLedger()
        var n = 0
        val a = ledger.issue(AckAction.V116(0, 5))
        ledger.abandonAll()
        ledger.commit(a.token) { n++ }
        assertEquals(0, n)
        assertTrue(a.done.isCancelled)
    }

    @Test
    fun `failed ack is reported to the caller and the waiter`() = runTest {
        val ledger = CommitLedger()
        val a = ledger.issue(AckAction.V116(0, 5))
        expectThrows<IllegalStateException> { ledger.commit(a.token) { error("ring said no") } }
        assertFalse(a.done.await())
        // 失败后再次 commit 不会重发
        var n = 0
        ledger.commit(a.token) { n++ }
        assertEquals(0, n)
    }
}
