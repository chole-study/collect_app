package com.lab.ringcollect.core.ble

import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GattSupportTest {

    private fun result(status: Int = GattStatus.SUCCESS) = GattResult(status, byteArrayOf(1))

    @Test
    fun operationCompletesWhenTheCallbackArrives() = runTest {
        val q = GattOperationQueue()
        val op = async { q.execute("write", 1_000) { true } }
        runCurrent()
        q.complete(result())
        assertTrue(op.await().ok)
    }

    @Test
    fun operationTimesOutAsTimeoutKind() = runTest {
        val q = GattOperationQueue()
        val op = async { runCatching { q.execute("read", 500) { true } } }
        advanceTimeBy(501)
        runCurrent()
        val e = op.await().exceptionOrNull() as BleException
        assertEquals(BleException.Kind.TIMEOUT, e.kind)
    }

    @Test
    fun stackRejectionFailsImmediatelyAsGattError() = runTest {
        val q = GattOperationQueue()
        val e = runCatching { q.execute("write", 500) { false } }.exceptionOrNull() as BleException
        assertEquals(BleException.Kind.GATT_ERROR, e.kind)
    }

    @Test
    fun failAllWakesThePendingOperationWithDisconnected() = runTest {
        val q = GattOperationQueue()
        val op = async { runCatching { q.execute("write", 10_000) { true } } }
        runCurrent()
        q.failAll(BleException(BleException.Kind.DISCONNECTED, "link lost"))
        val e = op.await().exceptionOrNull() as BleException
        assertEquals(BleException.Kind.DISCONNECTED, e.kind)
    }

    @Test
    fun operationsAreSerialized_secondStartsOnlyAfterTheFirstFinishes() = runTest {
        val q = GattOperationQueue()
        val order = ArrayList<String>()
        val a = launch { q.execute("a", 10_000) { order += "issue-a"; true }; order += "done-a" }
        val b = launch { q.execute("b", 10_000) { order += "issue-b"; true }; order += "done-b" }
        runCurrent()
        assertEquals(listOf("issue-a"), order)
        q.complete(result())
        runCurrent()
        assertEquals(listOf("issue-a", "done-a", "issue-b"), order)
        q.complete(result())
        a.join(); b.join()
        assertEquals(listOf("issue-a", "done-a", "issue-b", "done-b"), order)
    }

    @Test
    fun lateCallbackAfterTimeoutIsIgnored() = runTest {
        val q = GattOperationQueue()
        val op = async { runCatching { q.execute("read", 100) { true } } }
        advanceTimeBy(101)
        runCurrent()
        op.await()
        q.complete(result()) // 不应抛异常，也不应影响下一次操作
        val next = async { q.execute("read2", 1_000) { true } }
        runCurrent()
        q.complete(result())
        assertTrue(next.await().ok)
    }

    @Test
    fun gattStatusClassification() {
        assertTrue(GattStatus.isRetryableConnectError(133))
        assertTrue(GattStatus.isRetryableConnectError(62))
        assertTrue(GattStatus.isRetryableConnectError(8))
        assertFalse(GattStatus.isRetryableConnectError(0))
        assertFalse(GattStatus.isRetryableConnectError(22))
        assertTrue(GattStatus.needsBonding(5))
        assertTrue(GattStatus.needsBonding(15))
        assertFalse(GattStatus.needsBonding(133))
    }

    @Test
    fun notificationHubNeverDropsSilently() {
        var overflowSignals = 0
        val hub = NotificationHub(capacity = 2) { overflowSignals++ }
        // 没有订阅者时 tryEmit 直接成功（没人要）；这里模拟订阅者很慢：先挂一个不消费的订阅
        val n = Notification(UUID.randomUUID(), byteArrayOf(1), 1L)
        kotlinx.coroutines.runBlocking {
            val blocker = kotlinx.coroutines.CompletableDeferred<Unit>()
            val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                hub.notifications.collect { blocker.await() }
            }
            kotlinx.coroutines.delay(100)
            var accepted = 0
            var rejected = 0
            repeat(10) { if (hub.offer(n)) accepted++ else rejected++ }
            assertTrue(accepted >= 2, "accepted=$accepted")
            assertTrue(rejected >= 1, "rejected=$rejected")
            // 拒绝的每一次都被计数并通知了上层，没有静默丢弃
            assertEquals(rejected.toLong(), hub.overflowCount)
            assertEquals(rejected, overflowSignals)
            blocker.complete(Unit)
            job.cancel()
        }
    }

    @Test
    fun notificationHubAcceptsEverythingWhenTheConsumerKeepsUp() = runTest {
        val hub = NotificationHub(capacity = 64)
        val got = ArrayList<Int>()
        val job = launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            hub.notifications.collect { got += it.data.first().toInt() }
        }
        repeat(50) { assertTrue(hub.offer(Notification(UUID.randomUUID(), byteArrayOf(it.toByte()), it.toLong()))) }
        assertEquals((0 until 50).toList(), got)
        assertEquals(0L, hub.overflowCount)
        job.cancel()
    }
    @Test fun lateTaggedCallbackCannotCompleteTheNextPendingRequest() = runTest {
        val q=GattOperationQueue()
        var oldId=0L; var nextId=0L
        val a=async { runCatching { q.executeTagged("mtu",100) { oldId=it; true } } }
        runCurrent(); advanceTimeBy(101); runCurrent(); a.await()
        val b=async { q.executeTagged("cccd",1000) { nextId=it; true } }
        runCurrent()
        q.complete(oldId,result())
        runCurrent()
        assertFalse(b.isCompleted,"late MTU response must not acknowledge CCCD")
        q.complete(nextId,result())
        assertTrue(b.await().ok)
    }
    @Test fun wrongOperationCallbackCannotCompletePendingCccd() = runTest {
        val q=GattOperationQueue()
        val b=async { q.execute("cccd",1000) { true } }
        runCurrent(); q.complete("mtu",result()); runCurrent()
        assertFalse(b.isCompleted)
        q.complete("cccd",result()); assertTrue(b.await().ok)
    }

    @Test fun timeoutRetiresNativeConnectionBeforeTheNextSameKindWriteCanIssue() = runTest {
        val q=GattOperationQueue();val bridge=GattCallbackBridge(q)
        val oldConnection=Any();var current:Any?=oldConnection
        val issued=ArrayList<String>()
        val a=async { runCatching {
            q.executeTagged("write",100,onTimeout={ bridge.retire(oldConnection);current=null;issued+="retired" }) { id ->
                bridge.issue(oldConnection,"write",id);issued+="a";true
            }
        } }
        val b=async { runCatching {
            q.executeTagged("write",1000) { id ->
                if (current !== oldConnection) throw BleException(BleException.Kind.DISCONNECTED,"retired")
                bridge.issue(oldConnection,"write",id);issued+="b";true
            }
        } }
        runCurrent();advanceTimeBy(101);runCurrent()
        assertEquals(BleException.Kind.TIMEOUT,(a.await().exceptionOrNull() as BleException).kind)
        assertEquals(BleException.Kind.DISCONNECTED,(b.await().exceptionOrNull() as BleException).kind)
        assertEquals(listOf("a","retired"),issued)
        val newConnection=Any();current=newConnection
        val c=async { q.executeTagged("write",1000) { id -> bridge.issue(newConnection,"write",id);true } }
        runCurrent()
        // Native callbacks do not carry ids. The retired connection cannot resolve the new write.
        bridge.complete(oldConnection,"write",result());runCurrent();assertFalse(c.isCompleted)
        bridge.complete(newConnection,"write",result());assertTrue(c.await().ok)
    }


    @Test fun cancellationRetiresConnectionBeforeNextSameKindOperation() = runTest {
        val queue = GattOperationQueue()
        val bridge = GattCallbackBridge(queue)
        val oldConnection = Any()
        var current: Any? = oldConnection
        val issued = ArrayList<String>()
        val first = launch {
            queue.executeTagged("write", 10_000, onCancelled = {
                bridge.retire(oldConnection)
                current = null
                issued += "retired"
            }) { id -> bridge.issue(oldConnection, "write", id); issued += "first"; true }
        }
        runCurrent()
        val next = async { runCatching {
            queue.executeTagged("write", 10_000) { id ->
                if (current !== oldConnection) throw BleException(BleException.Kind.DISCONNECTED, "retired")
                bridge.issue(oldConnection, "write", id); issued += "next"; true
            }
        } }
        runCurrent()
        first.cancelAndJoin()
        assertEquals(BleException.Kind.DISCONNECTED, (next.await().exceptionOrNull() as BleException).kind)
        assertEquals(listOf("first", "retired"), issued)
        val replacement = Any()
        val fresh = async { queue.executeTagged("write", 10_000) { id ->
            bridge.issue(replacement, "write", id); true
        } }
        runCurrent()
        bridge.complete(oldConnection, "write", result()); runCurrent()
        assertFalse(fresh.isCompleted, "Old native callback must not complete replacement write")
        bridge.complete(replacement, "write", result())
        assertTrue(fresh.await().ok)
    }

    @Test fun cancellationWhileWaitingForQueueDoesNotRetireActiveConnection() = runTest {
        val queue = GattOperationQueue()
        var retired = 0
        val active = async { queue.execute("write", 10_000) { true } }
        runCurrent()
        val waiting = launch {
            queue.executeTagged("cccd", 10_000, onCancelled = { retired++ }) { error("Must not issue") }
        }
        runCurrent()
        waiting.cancelAndJoin()
        assertEquals(0, retired)
        queue.complete("write", result())
        assertTrue(active.await().ok)
    }

    @Test fun operationDeadlineDoesNotRunCancellationCleanupTwice() = runTest {
        val queue = GattOperationQueue()
        var deadlines = 0
        var cancellations = 0
        val operation = async { runCatching {
            queue.executeTagged("cccd", 100, onTimeout = { deadlines++ }, onCancelled = { cancellations++ }) { true }
        } }
        advanceTimeBy(101); runCurrent()
        assertEquals(BleException.Kind.TIMEOUT, (operation.await().exceptionOrNull() as BleException).kind)
        assertEquals(1, deadlines)
        assertEquals(0, cancellations)
    }

    @Test fun rejectedOperationClearsBridgeSlotAndUnsolicitedCallbackReturnsFalse() = runTest {
        val queue = GattOperationQueue()
        val bridge = GattCallbackBridge(queue)
        val conn = Any()
        var rejectedId = 0L
        val err = runCatching {
            queue.executeTagged("write", 10_000, onRejected = { id ->
                rejectedId = id
                bridge.clear(conn, id)
            }) { id ->
                bridge.issue(conn, "write", id)
                false
            }
        }.exceptionOrNull() as BleException
        assertEquals(BleException.Kind.GATT_ERROR, err.kind)
        assertTrue(rejectedId > 0L)
        assertFalse(bridge.complete(conn, "write", result()))
        assertFalse(bridge.complete(conn, "mtu", GattResult(GattStatus.SUCCESS, intValue = 247)))
        val pending = async {
            queue.executeTagged("mtu", 10_000) { id ->
                bridge.issue(conn, "mtu", id)
                true
            }
        }
        runCurrent()
        assertTrue(bridge.complete(conn, "mtu", GattResult(GattStatus.SUCCESS, intValue = 247)))
        assertEquals(247, pending.await().intValue)
    }

    @Test fun retiredBridgeRejectsLateCallbackWithFalseReturn() = runTest {
        val queue = GattOperationQueue()
        val bridge = GattCallbackBridge(queue)
        val retiredConn = Any()
        val freshConn = Any()
        val first = async {
            runCatching {
                queue.executeTagged("mtu", 10_000, onCancelled = { bridge.retire(retiredConn) }) { id ->
                    bridge.issue(retiredConn, "mtu", id)
                    true
                }
            }
        }
        runCurrent()
        first.cancel()
        first.join()
        assertFalse(bridge.complete(retiredConn, "mtu", GattResult(GattStatus.SUCCESS, intValue = 247)))
        val second = async {
            queue.executeTagged("mtu", 10_000) { id ->
                bridge.issue(freshConn, "mtu", id)
                true
            }
        }
        runCurrent()
        assertFalse(bridge.complete(retiredConn, "mtu", GattResult(GattStatus.SUCCESS, intValue = 247)))
        assertFalse(second.isCompleted)
        assertTrue(bridge.complete(freshConn, "mtu", GattResult(GattStatus.SUCCESS, intValue = 185)))
        assertEquals(185, second.await().intValue)
    }
}
