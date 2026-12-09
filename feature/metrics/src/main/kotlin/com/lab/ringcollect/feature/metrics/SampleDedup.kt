package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.Sample

/** 按库唯一键去重，保留首次出现（契约 §5.1）。 */
fun dedupeSamples(samples: List<Sample>): List<Sample> =
    samples.distinctBy { Triple(it.deviceId, it.metric, it.tsUtcMs) to it.seq }
