package com.lab.ringcollect.source.ouracapture.store

import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import com.lab.ringcollect.source.ouracapture.verify.SyntheticCaptureZip
import com.lab.ringcollect.core.model.SyncError
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class CaptureStoreIdempotencyTest {
    private val verifier = CaptureArchiveVerifier()
    private val store = InMemoryCaptureStore()

    @Test
    fun `second import of same manifest is idempotent`() = runTest {
        val v1 = verifyZip(SyntheticCaptureZip.build())
        val first = store.saveIncremental(1L, v1.manifestSha256, v1)
        assertEquals(1, first.newFiles.size)
        assertEquals(1, store.allFiles().size)

        val second = store.saveIncremental(1L, v1.manifestSha256, v1)
        assertTrue(second.idempotent)
        assertEquals(0, second.newFiles.size)
        assertEquals(1, store.allFiles().size)
    }

    @Test
    fun `append events tsv increments version with append_of_version`() = runTest {
        val base = "device/codex_ble/events.tsv"
        val v1bytes = "a".toByteArray()
        val zip1 = SyntheticCaptureZip.build(
            SyntheticCaptureZip.Spec(dataFiles = mapOf(base to v1bytes)),
        )
        val r1 = verifyZip(zip1)
        store.saveIncremental(1L, r1.manifestSha256, r1)

        val v2bytes = v1bytes + "b".toByteArray()
        val zip2 = SyntheticCaptureZip.build(
            SyntheticCaptureZip.Spec(dataFiles = mapOf(base to v2bytes)),
        )
        val r2 = verifyZip(zip2)
        val save2 = store.saveIncremental(1L, r2.manifestSha256, r2)
        assertEquals(1, save2.newFiles.size)
        val ref = save2.newFiles.single()
        assertEquals(2, ref.version)
        assertEquals(1, ref.appendOfVersion)
    }

    @Test
    fun `non-prefix append sets CAPTURE_FILE_REWRITTEN`() = runTest {
        val path = "device/codex_ble/events.tsv"
        val r1 = verifyZip(
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(dataFiles = mapOf(path to "hello".toByteArray())),
            ),
        )
        store.saveIncremental(1L, r1.manifestSha256, r1)
        val r2 = verifyZip(
            SyntheticCaptureZip.build(
                SyntheticCaptureZip.Spec(dataFiles = mapOf(path to "world".toByteArray())),
            ),
        )
        val save2 = store.saveIncremental(1L, r2.manifestSha256, r2)
        assertEquals(SyncError.CAPTURE_FILE_REWRITTEN, save2.sessionError())
        assertTrue(save2.rewrittenPaths.contains(path))
    }

    private fun verifyZip(bytes: ByteArray): CaptureArchiveVerifier.Result.Success {
        val result = verifier.verify(ByteArrayInputStream(bytes))
        assertTrue(result is CaptureArchiveVerifier.Result.Success)
        return result as CaptureArchiveVerifier.Result.Success
    }
}
