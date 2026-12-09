package com.lab.ringcollect.oura.protocol

/** Wire discovery identifiers only. This file cannot contain UI, filenames, or error copy. */
internal object ReferenceProtocolIdentifiers {
    val broadcastId = Regex("Oura ([0-9]{16})", RegexOption.IGNORE_CASE)
    const val bondedName = "Oura"
    const val scanPrefix = "Oura Ring"
}
