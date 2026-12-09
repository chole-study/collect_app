package com.lab.ringcollect.source.ouracapture.zipimport

import android.content.Context
import android.net.Uri
import com.lab.ringcollect.core.model.BatchToken
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.SyncSummary
import com.lab.ringcollect.source.ouracapture.store.CaptureStore
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** 坏 ZIP：除 [SyncError] 外带结构化原因码（D10 #4）。 */
class ZipRejectedException(error: SyncError, val reasonCode: String) : RingException(error)

@Singleton
class CaptureZipImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val verifier: CaptureArchiveVerifier,
    private val store: CaptureStore,
) {
    private val tokenSeq = AtomicLong(1L)

    /** 最近一次 [saveIncremental] 应对应的 `sync_session.error`（§10.3）。 */
    var lastSessionError: SyncError? = null
        private set

    fun importFromUri(deviceId: Long, zipUri: Uri, enrollmentId: Long): Flow<SyncEvent> = flow {
        require(enrollmentId > 0)
        lastSessionError = null
        emit(SyncEvent.Progress(SyncStage.DOWNLOADING, 0, null))
        val stream = context.contentResolver.openInputStream(zipUri)
            ?: throw ZipRejectedException(SyncError.OURA_CAPTURE_INVALID_ARCHIVE, "STREAM_UNAVAILABLE")
        stream.use { input ->
            when (val verified = verifier.verify(input)) {
                is CaptureArchiveVerifier.Result.Failure -> throw ZipRejectedException(verified.error, verified.reasonCode)
                is CaptureArchiveVerifier.Result.Success -> {
                    emit(
                        SyncEvent.Progress(
                            SyncStage.DOWNLOADING,
                            verified.totalBytes,
                            verified.totalBytes,
                        ),
                    )
                    val save = store.saveIncremental(deviceId, verified.manifestSha256, verified, enrollmentId)
                    lastSessionError = save.sessionError()
                    if (save.idempotent) {
                        emit(
                            SyncEvent.Completed(
                                SyncSummary(
                                    deviceId = deviceId,
                                    complete = !save.quarantined,
                                    rawCount = 0,
                                    sampleCount = 0,
                                    stageReached = SyncStage.FINISHING,
                                    error = lastSessionError,
                                ),
                            ),
                        )
                        return@flow
                    }
                    val token = BatchToken(tokenSeq.getAndIncrement())
                    emit(
                        SyncEvent.Batch(
                            token = token,
                            rawPackets = emptyList(),
                            samples = emptyList(),
                            rawWaveforms = emptyList(),
                            newCursors = emptyList(),
                            captureFiles = save.newFiles,
                        ),
                    )
                }
            }
        }
    }
}
