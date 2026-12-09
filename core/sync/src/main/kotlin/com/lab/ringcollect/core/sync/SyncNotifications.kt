package com.lab.ringcollect.core.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.lab.ringcollect.core.ble.PermissionChecker
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 通知渠道与通知构造：前台服务常驻通知（低打扰）+ 数据久未更新的提醒。 */
@Singleton
class SyncNotifications @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val manager: NotificationManager
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun ensureChannels() {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "戒指数据采集", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保持与戒指的连接，在后台自动同步数据"
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_REMINDER, "同步提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "戒指数据太久没有更新时提醒你"
            },
        )
    }

    fun foregroundNotification(text: String = "正在后台采集戒指数据"): Notification {
        ensureChannels()
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("戒指采集运行中")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(launchIntent())
            .build()
    }

    /** @return 是否真的发出（没有通知权限时不发）。 */
    fun showReminder(notificationId: Int, title: String, text: String): Boolean {
        if (!PermissionChecker(context).hasNotifications()) return false
        ensureChannels()
        val n = NotificationCompat.Builder(context, CHANNEL_REMINDER)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(launchIntent())
            .build()
        manager.notify(notificationId, n)
        return true
    }

    private fun launchIntent(): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP) }
            ?: return null
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val CHANNEL_SERVICE = "ringcollect_service"
        const val CHANNEL_REMINDER = "ringcollect_reminder"
        const val NOTIFICATION_SERVICE_ID = 4101
        const val NOTIFICATION_REMINDER_OURA = 4102
        const val NOTIFICATION_REMINDER_XALGO = 4103
    }
}
