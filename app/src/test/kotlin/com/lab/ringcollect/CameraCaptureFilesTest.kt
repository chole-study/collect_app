package com.lab.ringcollect

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CameraCaptureFilesTest {
    private val cache = Files.createTempDirectory("camera-privacy-test").toFile()
    @AfterEach fun cleanup() { cache.deleteRecursively() }

    @Test fun launchFailureCleanupRecordsFailedDeletionForRetry() {
        val calls = mutableListOf<Pair<Int, Int>>()
        val log = object : com.lab.ringcollect.core.model.PrivacyAuditLog {
            override fun record(event: com.lab.ringcollect.core.model.PrivacyAuditLog.Event, attempted: Int, failed: Int) {
                calls += attempted to failed
            }
        }
        val files = CameraCaptureFiles(cache, delete = { false }, audit = log)
        val capture = files.newCapture()
        assertFalse(files.discardAndAudit(capture.path))
        assertEquals(listOf(1 to 1), calls)
        assertTrue(capture.exists())
    }

    @Test fun coldStartClearsAllRemnantsButPreservesAdjacentFiles() {
        val dir = File(cache, "lh_capture").apply { mkdirs() }
        File(dir, "one.jpg").writeText("synthetic")
        File(dir, "unfinished").writeText("synthetic")
        File(dir, "nested").mkdirs()
        File(dir, "nested/two.jpg").writeText("synthetic")
        val neighbor = File(cache, "keep.rce").apply { writeText("encrypted-placeholder") }
        val result = CameraCaptureFiles(cache).cleanColdStart()
        assertEquals(0, result.failed)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertEquals("encrypted-placeholder", neighbor.readText())
    }

    @Test fun callbackAlreadyCancelledStillDeletesPlaintext() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val files = CameraCaptureFiles(cache, dispatcher)
        val capture = files.newCapture().apply { writeText("synthetic") }
        val scope = CoroutineScope(Job() + dispatcher)
        scope.cancel()
        var delivered = false
        files.receive(scope, capture.absolutePath, true, { delivered = true }).join()
        assertFalse(capture.exists())
        assertFalse(delivered)
    }

    @Test fun callbackCancelledBeforeReadStillDeletesPlaintext() = runTest {
        val files = CameraCaptureFiles(cache, StandardTestDispatcher(testScheduler))
        val capture = files.newCapture().apply { writeText("synthetic") }
        var delivered = false
        val job = files.receive(this, capture.absolutePath, true, { delivered = true })
        job.cancel()
        job.join()
        assertFalse(capture.exists())
        assertFalse(delivered)
    }

    @Test fun acceptedPhotoDeletesOriginalBeforeDelivery() = runTest {
        val files = CameraCaptureFiles(cache, StandardTestDispatcher(testScheduler))
        val capture = files.newCapture().apply { writeText("synthetic") }
        var delivered = ""
        files.receive(this, capture.absolutePath, true, {
            assertFalse(capture.exists())
            delivered = it.toString(Charsets.UTF_8)
        }).join()
        assertEquals("synthetic", delivered)
    }

    @Test fun cancelledCameraDeletesWithoutDelivering() = runTest {
        val files = CameraCaptureFiles(cache, StandardTestDispatcher(testScheduler))
        val capture = files.newCapture().apply { writeText("synthetic") }
        var delivered = false
        files.receive(this, capture.absolutePath, false, { delivered = true }).join()
        assertFalse(capture.exists())
        assertFalse(delivered)
    }

    @Test fun readFailureDeletesAndReportsWithoutLeakingMessage() = runTest {
        val files = CameraCaptureFiles(cache, StandardTestDispatcher(testScheduler), read = {
            throw java.io.IOException("synthetic sensitive path")
        })
        val capture = files.newCapture().apply { writeText("synthetic") }
        var failed = false
        files.receive(this, capture.absolutePath, true, { fail("must not deliver") }, { failed = true }).join()
        assertFalse(capture.exists())
        assertTrue(failed)
    }

    @Test fun deleteFailureRemainsRetryableOnNextStart() {
        var blocked = true
        val files = CameraCaptureFiles(cache, delete = { if (blocked) false else it.delete() })
        val capture = files.newCapture().apply { writeText("synthetic") }
        assertEquals(1, files.cleanColdStart().failed)
        assertTrue(capture.exists())
        blocked = false
        assertEquals(0, files.cleanColdStart().failed)
        assertFalse(capture.exists())
    }

    @Test fun restoredPathCannotReadOrDeleteOutsideCameraDirectory() = runTest {
        val files = CameraCaptureFiles(cache, StandardTestDispatcher(testScheduler))
        val neighbor = File(cache, "outside.jpg").apply { writeText("must-stay") }
        assertFalse(files.discard(neighbor.absolutePath))
        files.receive(this, neighbor.absolutePath, true, { fail("must not deliver") }).join()
        assertEquals("must-stay", neighbor.readText())
    }
}
