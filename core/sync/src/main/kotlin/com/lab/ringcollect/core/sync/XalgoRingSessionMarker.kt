package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.ble.BleException
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.session.*
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/** Authenticated device capability is probed on each connection, never inferred from the UI. */
@Singleton
class XalgoRingSessionMarker @Inject constructor(
    private val sync: SyncOrchestrator,
    private val log: ResearcherLog,
) : RingSessionMarker {
    // This implementation can probe the protocol. A firmware without MARK_ONLY returns Unsupported
    // after the handshake; disabling this property before probing would prevent future retry forever.
    override val supported = true
    private fun diagnostic(error: String) = log.warn("session_mark", "session command failed", mapOf("error" to error))
    private suspend fun mark(action: suspend (SessionMarkTransport) -> MarkResult): MarkResult = try {
        sync.withSessionControl { session ->
            val transport = session as? SessionMarkTransport
            if (transport?.sessionMarksSupported != true) MarkResult.Unsupported else action(transport)
        }?.also { if(it is MarkResult.Rejected) diagnostic("REJECTED_${it.code}") } ?: MarkResult.NotConnected
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        diagnostic(SyncError.TIMEOUT.name); MarkResult.NotConnected
    } catch (e: CancellationException) { throw e }
      catch (e: RingException) {
        diagnostic(e.error.name)
        if (e.error in transientErrors) MarkResult.NotConnected else MarkResult.Rejected(4)
    } catch (e: BleException) {
        diagnostic(e.kind.name); MarkResult.NotConnected
    } catch (e: IllegalArgumentException) { throw e } // Ownership/precondition conflicts are never a connection outage.
      catch (e: IllegalStateException) { throw e }
      catch (e: Exception) {
        diagnostic(e.javaClass.simpleName); MarkResult.Rejected(4)
    }
    override suspend fun start(request: MarkStartRequest) = mark { it.startMark(request) }
    override suspend fun end(request: MarkEndRequest) = mark { it.endMark(request) }
    override suspend fun backfill(request: MarkBackfillRequest) = mark { it.backfillMark(request) }
    override suspend fun extend(ringSessionId: Long,newMaxDurationMin: Int) = mark { it.extendMark(ringSessionId,newMaxDurationMin) }
    override suspend fun query(): RingSessionQuery? = try {
        sync.withSessionControl { (it as? SessionMarkTransport)?.takeIf { it.sessionMarksSupported }?.queryMark() }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) { diagnostic(SyncError.TIMEOUT.name);null }
      catch (e: CancellationException) { throw e }
      catch (e: IllegalArgumentException) { throw e }
      catch (e: IllegalStateException) { throw e }
      catch (e: Exception) { diagnostic(if(e is RingException)e.error.name else e.javaClass.simpleName);null }
    // Historical marks arrive only via the atomic SyncEvent.Batch persistence path.
    override suspend fun readMarks(): List<RingSessionMarkRecord> = emptyList()
    private companion object {
        val transientErrors = setOf(SyncError.TIMEOUT,SyncError.BATCH_INCOMPLETE,SyncError.DEVICE_BUSY,
            SyncError.DEVICE_NOT_FOUND,SyncError.BT_OFF,SyncError.PERMISSION_DENIED)
    }
}
