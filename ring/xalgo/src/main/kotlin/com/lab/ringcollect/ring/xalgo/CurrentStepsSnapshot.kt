package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample

/** Legacy23 GET03_24: UTC seconds + cumulative steps + opaque distance/calorie counters.
 * Caller must store the real response as a RawPacket in the same batch at rawIndex.
 * This is a current cumulative snapshot, never historical increments to sum together.
 */
internal object CurrentStepsSnapshot {
    const val SEQ = 3
    fun decode(payload: ByteArray, deviceId: Long, hostUtcMs: Long, rawIndex: Int, nowMs: Long = hostUtcMs): Sample? {
        if (payload.size != 16 || rawIndex < 0) return null
        val ts = payload.u32(0)
        val ctx = DecodeContext(deviceId, rawIndex, hostUtcMs, nowMs)
        // A current counter with a stale/wrong clock is raw-only, never relabelled as today's steps.
        if (!ctx.plausible(ts) || kotlin.math.abs(ts - hostUtcMs / 1000) > 120) return null
        return ctx.sample(Metric.STEPS, ts, SEQ, payload.u32(4).toDouble(),
            extra = "{\"cumulative\":true,\"source\":\"current_steps_snapshot\",\"distance_raw\":${payload.u32(8)},\"calorie_raw\":${payload.u32(12)}}")
    }
}
