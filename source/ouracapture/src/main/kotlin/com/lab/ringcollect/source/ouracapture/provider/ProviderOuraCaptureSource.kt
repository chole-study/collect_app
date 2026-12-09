package com.lab.ringcollect.source.ouracapture.provider

import android.content.Context
import android.content.Intent
import com.lab.ringcollect.core.model.BatchToken
import com.lab.ringcollect.core.model.CaptureSource
import com.lab.ringcollect.core.model.CaptureStatus
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncEvent
import com.lab.ringcollect.source.ouracapture.saf.SafZipCaptureSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject

/**
 * 契约 §10.1 次路径占位：签名未对齐前不读 ContentProvider，接口齐全供 DI 切换。
 */
class ProviderOuraCaptureSource @Inject constructor(
    @ApplicationContext private val context: Context,
) : CaptureSource {

    override suspend fun probe(): CaptureStatus {
        val installed = runCatching {
            context.packageManager.getPackageInfo(SafZipCaptureSource.OURA_PACKAGE, 0)
        }.isSuccess
        return CaptureStatus(
            installed = installed,
            versionName = null,
            signatureMatches = false,
            providerReady = false,
            rawStatus = mapOf(
                "implementation" to "provider_stub",
                "authority" to "com.ouraring.oura.codex.export",
            ),
        )
    }

    override fun import(): Flow<SyncEvent> = flow {
        throw RingException(SyncError.OURA_CAPTURE_NO_PERMISSION)
    }

    override suspend fun commit(token: BatchToken) = Unit

    override fun launchOura() {
        if (runCatching {
                context.packageManager.getPackageInfo(SafZipCaptureSource.OURA_PACKAGE, 0)
            }.isFailure
        ) {
            throw RingException(SyncError.OURA_CAPTURE_NOT_INSTALLED)
        }
        val intent = Intent().setClassName(
            SafZipCaptureSource.OURA_PACKAGE,
            SafZipCaptureSource.LAUNCHER_ACTIVITY,
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
