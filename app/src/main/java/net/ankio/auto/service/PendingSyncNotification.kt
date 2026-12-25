package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import net.ankio.auto.R
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.activity.HomeActivity

/** 只提供前台同步入口，通知及点击意图均不携带账单数据。多笔待同步共用一条通知。 */
object PendingSyncNotification {
    const val ACTION = "net.ankio.auto.SYNC_PENDING_BILLS"
    private const val CHANNEL = "pending-sync"
    private const val ID = 7204

    fun show(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        try {
            if (!manager.areNotificationsEnabled()) return
            val title = context.getString(R.string.pending_sync_title)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW).apply {
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
            val intent = Intent(context, HomeActivity::class.java)
                .setAction(ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val open = PendingIntent.getActivity(
                context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            manager.notify(ID, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.icon_auto)
                .setContentTitle(title)
                .setContentText(context.getString(R.string.pending_sync_body))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build())
        } catch (_: SecurityException) {
            // 通知权限可能在保存期间被撤销，用户仍可从首页手动同步。
            Logger.w("Pending sync notification unavailable")
        }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }
}
