package com.lab.ringcollect.ring.xalgo

import timber.log.Timber

/**
 * 给研究员日志用的诊断事件（不是错误，不打扰被试）。
 *
 * @property code 稳定的事件码，研究员日志按它筛选，例如 `FEATURE_HEADER_DETECTED`。
 * @property fields 键值对，**不得包含 auth_id、密钥、令牌或原始载荷**。
 * @property warning true = 需要研究员留意（识别不出、识别结果变化）。
 */
data class XalgoEvent(
    val code: String,
    val message: String,
    val fields: Map<String, String> = emptyMap(),
    val warning: Boolean = false,
) {
    companion object {
        const val FEATURE_HEADER_DETECTED = "FEATURE_HEADER_DETECTED"
        const val FEATURE_HEADER_CHANGED = "FEATURE_HEADER_CHANGED"
        const val FEATURE_HEADER_UNRECOGNIZED = "FEATURE_HEADER_UNRECOGNIZED"
    }
}

/** 诊断事件出口。实现必须快速返回、不抛异常（适配器会吞掉异常，但会丢事件）。 */
fun interface XalgoDiagnostics {
    fun onEvent(event: XalgoEvent)

    companion object {
        /** 默认：只写 Timber（字段已脱敏）。 */
        val Logging = XalgoDiagnostics { e ->
            if (e.warning) Timber.w("XALGO event %s: %s %s", e.code, e.message, e.fields)
            else Timber.i("XALGO event %s: %s %s", e.code, e.message, e.fields)
        }
    }
}
