package com.lab.ringcollect.core.model.session

import java.security.SecureRandom

/** Nonzero secure u32, checked against persisted records before it can reach a device. */
object RandomRingSessionId {
    private val random = SecureRandom()
    suspend fun allocate(exists: suspend (Long) -> Boolean, candidate: () -> Long = { random.nextInt().toLong() and 0xffffffffL }): Long {
        repeat(128) {
            val id = candidate()
            if (id in 1..0xffffffffL && !exists(id)) return id
        }
        error("Unable to allocate a unique ring session id")
    }
}
