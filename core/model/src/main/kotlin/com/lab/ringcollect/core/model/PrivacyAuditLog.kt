package com.lab.ringcollect.core.model

/** Fixed event names and counts only: callers cannot put identifiers or payloads in this log. */
interface PrivacyAuditLog {
    enum class Event { CAMERA_TEMP_CLEANUP, ATTACHMENT_PURGE, LEGACY_EXPORT_CLEANUP, OWNERSHIP_EXCLUDED }
    fun record(event: Event, attempted: Int, failed: Int)
    object None : PrivacyAuditLog {
        override fun record(event: Event, attempted: Int, failed: Int) = Unit
    }
}
