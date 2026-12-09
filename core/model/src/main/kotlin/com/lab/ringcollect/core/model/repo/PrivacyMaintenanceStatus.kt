package com.lab.ringcollect.core.model.repo

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object PrivacyMaintenanceStatus {
    private val pending = MutableStateFlow(false)
    val cleanupPending = pending.asStateFlow()
    fun setCleanupPending(value: Boolean) { pending.value = value }
}
