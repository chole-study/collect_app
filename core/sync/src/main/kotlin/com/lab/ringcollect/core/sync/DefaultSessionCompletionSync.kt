package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.model.repo.SyncTrigger
import com.lab.ringcollect.core.model.session.SessionCompletionSync
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Owner-bound background request; uses the same guarded pipeline as manual sync. */
@Singleton
class DefaultSessionCompletionSync @Inject constructor(
    private val orchestrator: SyncOrchestrator,
    private val log: ResearcherLog,
    private val syncScope: SyncScope,
    private val schedulerProvider: javax.inject.Provider<SyncScheduler>? = null,
) : SessionCompletionSync {
    override fun onSessionStarted(enrollmentId: Long) = updateCollection(enrollmentId, false)

    override fun onSessionEnded(enrollmentId: Long, syncHistory: Boolean) = updateCollection(enrollmentId, syncHistory)

    private fun updateCollection(enrollmentId: Long, syncHistory: Boolean) {
        if (enrollmentId <= 0) return
        syncScope.scope.launch {
            try {
                schedulerProvider?.get()?.let { scheduler ->
                    scheduler.refreshService()
                    scheduler.evaluateStreamNow(enrollmentId)
                }
                if (syncHistory) request(enrollmentId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("sync", "session stream update failed", mapOf("cause" to e.javaClass.simpleName))
                if (syncHistory) request(enrollmentId)
            }
        }
    }

    override fun request(enrollmentId: Long) {
        if (enrollmentId <= 0) return
        syncScope.scope.launch {
            try {
                val outcomes = orchestrator.syncAll(SyncTrigger.MANUAL, enrollmentId)
                if (outcomes.any { !it.complete }) {
                    log.warn("sync", "session completion sync incomplete")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("sync", "session completion sync failed", mapOf("cause" to e.javaClass.simpleName))
            }
        }
    }
}
