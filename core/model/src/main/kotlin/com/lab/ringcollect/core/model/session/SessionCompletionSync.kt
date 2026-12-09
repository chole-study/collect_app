package com.lab.ringcollect.core.model.session

/** Notifies collection lifecycle after durable commit; completion may also enqueue history sync.
 * Implementations return immediately; scheduling is not a claim of successful sync.
 */
fun interface SessionCompletionSync {
    fun request(enrollmentId: Long)
    fun onSessionStarted(enrollmentId: Long) = Unit
    fun onSessionEnded(enrollmentId: Long, syncHistory: Boolean) { if (syncHistory) request(enrollmentId) }

    object None : SessionCompletionSync {
        override fun request(enrollmentId: Long) = Unit
    }
}
