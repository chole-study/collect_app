package com.lab.ringcollect.feature.export

import kotlinx.serialization.json.*

/** Only the new explicit marker is cumulative; historical steps retain their semantics. */
internal fun isCurrentStepSnapshot(extra: String?): Boolean = runCatching {
    val obj = Json.parseToJsonElement(extra ?: return false).jsonObject
    val cumulative = obj["cumulative"]?.jsonPrimitive ?: return false
    val source = obj["source"]?.jsonPrimitive ?: return false
    !cumulative.isString && cumulative.booleanOrNull == true && source.isString && source.content == "current_steps_snapshot"
}.getOrDefault(false)
