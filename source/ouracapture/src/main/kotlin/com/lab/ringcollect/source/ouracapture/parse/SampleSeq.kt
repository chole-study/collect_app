package com.lab.ringcollect.source.ouracapture.parse

import com.lab.ringcollect.core.model.Metric

/** 契约 §5.1：`seq` 对同一输入必须稳定。 */
internal object SampleSeq {
    fun beat(eventKey: String, index: Int): Int =
        stable(Metric.HR, 0, eventKey, index)

    fun stable(metric: Metric, tsUtcMs: Long, discriminator: String, index: Int): Int {
        var h = metric.name.hashCode()
        h = 31 * h + tsUtcMs.hashCode()
        h = 31 * h + discriminator.hashCode()
        h = 31 * h + index
        return h and 0x7fffffff
    }
}
