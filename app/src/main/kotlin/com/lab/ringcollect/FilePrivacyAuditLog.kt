package com.lab.ringcollect

import com.lab.ringcollect.core.model.PrivacyAuditLog
import java.io.File
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

class FilePrivacyAuditLog(private val directory: File) : PrivacyAuditLog {
    override fun record(event: PrivacyAuditLog.Event, attempted: Int, failed: Int) {
        require(attempted >= 0 && failed in 0..attempted)
        try {
            synchronized(lock) {
                check(directory.isDirectory || directory.mkdirs())
                File(directory, "cleanup.log").appendText("${event.name} attempted=$attempted failed=$failed\n", Charsets.UTF_8)
            }
        } catch (_: Exception) {
            // Do not let a diagnostic disk failure block collection or print sensitive paths.
            timber.log.Timber.w("Privacy audit write failed")
        }
    }

    private companion object { val lock = Any() }
}

@Module
@InstallIn(SingletonComponent::class)
object PrivacyAuditModule {
    @Provides @Singleton
    fun privacyAudit(@ApplicationContext context: Context): PrivacyAuditLog =
        FilePrivacyAuditLog(File(context.filesDir, "privacy_audit"))
}
