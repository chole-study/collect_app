package com.lab.ringcollect.ring.xalgo

/** Configuration acknowledgement, never evidence of a measured sample. */
internal object Legacy23Monitoring {
    suspend fun verify(setting: MonitorSetting, ack: ByteArray, readback: suspend () -> ByteArray): String {
        if (ack.size != 1) return "UNVERIFIED_INVALID_ACK"
        if (ack.u8(0) != 1) return "REJECTED"
        val data = readback()
        if (data.size != 8) return "UNVERIFIED_INVALID_READBACK"
        val wanted = setting.encode()
        val relevant = if (setting.window == null) 3 else 7
        return if ((0 until relevant).all { data[it] == wanted[it] }) "CONFIRMED" else "READBACK_MISMATCH"
    }

    fun failure(error: Exception): String = if (error is XalgoErrorFrameException &&
        error.code in setOf(XalgoProtocol.Err.UNKNOWN_CMD, XalgoProtocol.Err.UNKNOWN_KEY)) {
        "UNSUPPORTED_COMMAND"
    } else "UNVERIFIED_REQUEST_FAILED"
}

internal data class XalgoBattery(val pct: Int, val charging: Boolean?) {
    companion object {
        fun decode(data: ByteArray, legacy23: Boolean): XalgoBattery? = when {
            legacy23 && data.size == 1 -> data.u8(0).takeIf { it <= 100 }?.let { XalgoBattery(it, null) }
            data.size >= 4 -> XalgoBattery(data.u8(2).coerceIn(0, 100), data.u8(3) == 1 || data.u8(3) == 2)
            else -> null
        }
    }
}
