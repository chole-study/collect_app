package com.lab.ringcollect.core.model.repo

data class ReferenceReadRequest(val enrollmentId: Long, val requestedAtUtcMs: Long)
data class ReferenceReadScope(val enrollmentId: Long, val startCursor: Long?, val lastSeenCursor: Long? = null)
class ReferenceEvent(val deviceTimestamp: Long, val tag: Int, val payload: ByteArray)
class ReferenceBatch internal constructor(val enrollmentId: Long, val startCursor: Long, val events: List<ReferenceEvent>) {
    val lastCursor: Long get() = events.maxOf { it.deviceTimestamp }
    val utcAlignment: String get() = "unverified"
}
enum class ReferenceUnavailableReason { RING_BUFFER_UNALIGNED_OR_RESET, NO_REFERENCE_EVENTS, NOT_BOUND, READ_FAILED }
class ReferenceUnavailableException(val reason: ReferenceUnavailableReason) : IllegalStateException("参考戒指数据暂不可用，请重新关联设备后重试")
sealed interface ReferenceReadResult {
    data class Available(val batch: ReferenceBatch) : ReferenceReadResult
    data class Unavailable(val reason: ReferenceUnavailableReason) : ReferenceReadResult
}

/** Reserved for verified hardware clock frames. Host receive time is never substituted for event time. */
fun interface ReferenceClockAligner {
    fun utcMillis(deviceTimestamp: Long): Long?
    companion object { val Unverified = ReferenceClockAligner { null } }
}

fun validateReferenceBatch(scope: ReferenceReadScope, events: List<ReferenceEvent>): ReferenceBatch {
    fun unavailable(): Nothing = throw ReferenceUnavailableException(ReferenceUnavailableReason.RING_BUFFER_UNALIGNED_OR_RESET)
    val start = scope.startCursor ?: unavailable()
    if (scope.enrollmentId <= 0 || start !in 0..0xffffffffL || events.size > 200_000) unavailable()
    var previous = -1L
    var size = 0L
    for (event in events) {
        if (event.deviceTimestamp !in 0..0xffffffffL || event.deviceTimestamp < previous || event.tag !in 0x41..0xff) unavailable()
        previous = event.deviceTimestamp
        size += event.payload.size
        if (size > 16 * 1024 * 1024) unavailable()
    }
    if (scope.lastSeenCursor != null && previous < scope.lastSeenCursor) unavailable()
    val owned = events.filter { it.deviceTimestamp >= start }
    if (owned.isEmpty()) throw ReferenceUnavailableException(
        if (start > 0) ReferenceUnavailableReason.RING_BUFFER_UNALIGNED_OR_RESET else ReferenceUnavailableReason.NO_REFERENCE_EVENTS,
    )
    return ReferenceBatch(scope.enrollmentId, start, owned.map { ReferenceEvent(it.deviceTimestamp, it.tag, it.payload.copyOf()) })
}
