package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import net.ankio.auto.R
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.utils.PrefManager

object YiMuReviewNotification {
    const val ACTION = "net.ankio.auto.YIMU_REVIEW"
    private const val CHANNEL = "yimu-review"

    fun show(context: Context) {
        try {
            post(context)
        } catch (_: SecurityException) {
            // 权限可能在检查后被撤销，待复核记录仍可在应用内查看。
        }
    }

    private fun post(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled() || PrefManager.yimuReviewMode != "popup") return
        val title = context.getString(R.string.yimu_reviews)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val intent = Intent(context, HomeActivity::class.java).setAction(ACTION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(7203, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.icon_auto).setContentTitle(title)
            .setContentText(context.getString(R.string.yimu_notice_body))
            .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build())
    }
}
