package com.lab.ringcollect.core.model.session

/** Authenticated session command channel. Capability belongs to this device handshake, never a global assumption. */
interface SessionMarkTransport {
    val sessionMarksSupported: Boolean
    suspend fun startMark(request: MarkStartRequest): MarkResult
    suspend fun endMark(request: MarkEndRequest): MarkResult
    suspend fun backfillMark(request: MarkBackfillRequest): MarkResult
    suspend fun queryMark(): RingSessionQuery?
    suspend fun extendMark(ringSessionId: Long, newMaxDurationMin: Int): MarkResult
}
