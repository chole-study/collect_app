package com.lab.ringcollect.feature.export.upload

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 上传网络约束：默认仅不计费网络（Wi‑Fi / 不计流量），可配置为任意已连接网络。 */
interface UploadPreferences {
    fun wifiOnly(): Boolean
    fun setWifiOnly(enabled: Boolean)
}

@Singleton
class DefaultUploadPreferences @Inject constructor(
    @ApplicationContext context: Context,
) : UploadPreferences {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun wifiOnly(): Boolean = prefs.getBoolean(KEY_WIFI_ONLY, true)

    override fun setWifiOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_ONLY, enabled).apply()
    }

    private companion object {
        const val PREFS = "ringcollect_upload"
        const val KEY_WIFI_ONLY = "wifi_only"
    }
}
