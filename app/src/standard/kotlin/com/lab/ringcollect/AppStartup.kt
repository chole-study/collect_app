package com.lab.ringcollect

import android.content.Context
import com.lab.ringcollect.core.sync.SyncBootstrap
import com.lab.ringcollect.feature.export.LegacyPlainExportCleaner
import com.lab.ringcollect.core.model.PrivacyAuditLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** standard 变体的启动动作。 */
class AppStartup @Inject constructor(
    @ApplicationContext private val context: Context,
    private val syncBootstrap: SyncBootstrap,
    private val sessionStartup: SessionStartup,
    private val legacyExports: LegacyPlainExportCleaner,
    private val audit: PrivacyAuditLog,
    private val referencePairings: com.lab.ringcollect.core.model.repo.ReferencePairingStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun run() {
        CameraCaptureFiles.forContext(context).cleanColdStart()
        // Migration/Worker gates do not depend on cleanup finishing. Every cold start retries.
        scope.launch {
            try {
                val result = legacyExports.clean()
                com.lab.ringcollect.core.model.repo.PrivacyMaintenanceStatus.setCleanupPending(result.failed > 0)
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                com.lab.ringcollect.core.model.repo.PrivacyMaintenanceStatus.setCleanupPending(true)
                audit.record(PrivacyAuditLog.Event.LEGACY_EXPORT_CLEANUP, 1, 1)
            }
            try { referencePairings.purgeInactive() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { com.lab.ringcollect.core.model.repo.PrivacyMaintenanceStatus.setCleanupPending(true) }
        }
        syncBootstrap.start()
        sessionStartup.start()
        com.lab.ringcollect.reminder.CollectionReminderScheduler.ensure(context)
    }
}
