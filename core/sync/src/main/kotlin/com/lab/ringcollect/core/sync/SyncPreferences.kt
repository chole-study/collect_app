package com.lab.ringcollect.core.sync

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 编排层的轻量状态（非敏感）：夜间流开关、"今天是否已做过醒来同步"、提醒节流、派生步数水位等。
 * 敏感信息（XALGO auth_id）不在这里，见 [XalgoCredentialStore]。
 */
@Singleton
class SyncPreferences(private val prefs: SharedPreferences) {
    fun ownedDerivedStepsWatermark(enrollmentId: Long, deviceId: Long): Long? =
        prefs.getLong("owned_derived_${enrollmentId}_$deviceId", -1L).takeIf { it >= 0 }
    fun setOwnedDerivedStepsWatermark(enrollmentId: Long, deviceId: Long, utcMs: Long) {
        prefs.edit().putLong("owned_derived_${enrollmentId}_$deviceId", utcMs).apply()
    }

    @Inject
    constructor(@ApplicationContext context: Context) :
        this(context.getSharedPreferences("ringcollect_sync", Context.MODE_PRIVATE))

    var nightStreamEnabled: Boolean
        get() = prefs.getBoolean(KEY_NIGHT_STREAM, false)
        set(value) = prefs.edit().putBoolean(KEY_NIGHT_STREAM, value).apply()

    /** 最近一次做过醒来（WAKE）同步的本地日期 "yyyy-MM-dd"。 */
    var lastWakeLocalDate: String?
        get() = prefs.getString(KEY_LAST_WAKE_DATE, null)
        set(value) = prefs.edit().putString(KEY_LAST_WAKE_DATE, value).apply()

    /** 最近一次发起同步尝试（不论成败）的时间，用于解锁触发的节流。 */
    var lastAttemptUtcMs: Long
        get() = prefs.getLong(KEY_LAST_ATTEMPT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_ATTEMPT, value).apply()

    fun latestDataUtcMs(deviceId: Long): Long? = prefs.getLong("$KEY_LATEST_DATA$deviceId", -1L).takeIf { it >= 0 }

    /** 只增不减：记录设备上已知的最新数据时间。 */
    fun bumpLatestData(deviceId: Long, utcMs: Long) {
        val key = "$KEY_LATEST_DATA$deviceId"
        if (utcMs > prefs.getLong(key, -1L)) prefs.edit().putLong(key, utcMs).apply()
    }

    fun lastReminderUtcMs(key: String): Long? = prefs.getLong("$KEY_REMINDER$key", -1L).takeIf { it >= 0 }

    fun setLastReminderUtcMs(key: String, utcMs: Long) = prefs.edit().putLong("$KEY_REMINDER$key", utcMs).apply()

    /** DERIVED 步数已经算到的窗口终点（不含）。 */
    fun derivedStepsWatermark(deviceId: Long): Long? =
        prefs.getLong("$KEY_DERIVED_WATERMARK$deviceId", -1L).takeIf { it >= 0 }

    fun setDerivedStepsWatermark(deviceId: Long, utcMs: Long) =
        prefs.edit().putLong("$KEY_DERIVED_WATERMARK$deviceId", utcMs).apply()

    private companion object {
        const val KEY_NIGHT_STREAM = "night_stream_enabled"
        const val KEY_LAST_WAKE_DATE = "last_wake_local_date"
        const val KEY_LAST_ATTEMPT = "last_attempt_utc_ms"
        const val KEY_LATEST_DATA = "latest_data_"
        const val KEY_REMINDER = "reminder_"
        const val KEY_DERIVED_WATERMARK = "derived_steps_wm_"
    }
}
