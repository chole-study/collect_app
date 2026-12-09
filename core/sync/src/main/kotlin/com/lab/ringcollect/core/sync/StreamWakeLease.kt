package com.lab.ringcollect.core.sync

import android.content.Context
import android.os.PowerManager

/** Renewable CPU lease for collection and reconnect; never an unbounded acquire. */
internal class StreamWakeLease(context: Context) {
    private val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ringcollect:stream").apply { setReferenceCounted(false) }
    private var closed = false
    @Synchronized fun update(active: Boolean) {
        if (closed) return
        // Reset the previous timeout before renewal; overlapping timeout callbacks must not release a new lease.
        if (lock.isHeld) lock.release()
        if (active) lock.acquire(TIMEOUT_MS)
    }
    @Synchronized fun close() {
        closed = true
        if (lock.isHeld) lock.release()
    }
    companion object { const val TIMEOUT_MS = 120_000L }
}
