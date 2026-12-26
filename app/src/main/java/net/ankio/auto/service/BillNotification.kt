package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import kotlin.math.abs

/** 点击只带入口标识，具体账单由页面重新读取。四种通知分别更新、消除。 */
object BillNotification {
    const val ACTION_RESULT = "${BuildConfig.APPLICATION_ID}.BILL_RESULT"
    const val ACTION_REVIEW = "${BuildConfig.APPLICATION_ID}.BILL_REVIEW"
    const val ACTION_PENDING_SYNC = "${BuildConfig.APPLICATION_ID}.SYNC_PENDING_BILLS"
    const val ACTION_UNCOMMITTED = "${BuildConfig.APPLICATION_ID}.BILL_UNCOMMITTED"

    private const val RESULT = 7201
    private const val REVIEW = 7203
    private const val PENDING_SYNC = 7204
    private const val SYNC_FAILED = 7205

    fun showResult(context: Context, bill: BillInfoModel) =
        post(context, RESULT, ACTION_RESULT, R.string.bill_result_title) {
            val type = BillTool.getType(bill.type)
            val category = when (type) {
                BillType.Transfer -> context.getString(R.string.bill_result_transfer)
                else -> summary(bill.cateName, 32) ?: context.getString(
                    if (type == BillType.Income) R.string.type_for_income else R.string.type_for_pay
                )
            }
            val sign = when (type) {
                BillType.Transfer -> ""
                BillType.Income -> "+"
                else -> "-"
            }
            val code = if (bill.currency.isBlank()) PrefManager.baseCurrency else bill.currencyCode()
            val symbol = if (code.length == 3 && code.all { it in 'A'..'Z' }) BillTool.currencySymbol(code) else ""
            "$category · $sign$symbol${BillTool.formatAmount(abs(bill.money))}"
        }

    fun showReview(context: Context, duplicate: Boolean) {
        val title = if (duplicate) R.string.bill_duplicate_review_title else R.string.bill_review_title
        post(context, REVIEW, ACTION_REVIEW, title) { context.getString(R.string.yimu_notice_body) }
    }

    fun showPendingUriSync(context: Context) =
        post(context, PENDING_SYNC, ACTION_PENDING_SYNC, R.string.pending_sync_title) {
            context.getString(R.string.pending_sync_body)
        }

    fun showSyncFailed(context: Context, reason: String) =
        post(context, SYNC_FAILED, ACTION_UNCOMMITTED, R.string.bill_sync_failed_title) {
            summary(reason, 80) ?: context.getString(R.string.buffer_submit_failed)
        }

    // 错误来自应用已归一化的同步结果。遇到凭据、路径、结构化正文或过长内容时整段退回通用文案。
    private val unsafe = Regex("""(?i)[/\\{}]|authorization|bearer|api[_ -]?key|token\s*[:=]""")

    private fun summary(value: String, limit: Int): String? = value.trim().takeIf {
        it.isNotEmpty() && it.length <= limit && it.none(Char::isISOControl) &&
            !unsafe.containsMatchIn(it) && LogPrivacy.clean(it) == it
    }

    private inline fun post(context: Context, id: Int, action: String, title: Int, text: () -> String) {
        val result = id == RESULT
        val enabled = if (result) PrefManager.billResultNotification else PrefManager.billAttentionNotification
        if (!enabled) return
        withManager(context) { manager ->
            if (!manager.areNotificationsEnabled()) return
            val channel = if (result) "bill-result" else "bill-attention"
            val existing = manager.getNotificationChannel(channel)
            if (existing?.importance == NotificationManager.IMPORTANCE_NONE) return
            if (existing == null) {
                val name = if (result) R.string.bill_result_channel else R.string.bill_attention_channel
                manager.createNotificationChannel(
                    NotificationChannel(channel, context.getString(name), NotificationManager.IMPORTANCE_LOW).apply {
                        setSound(null, null)
                        enableVibration(false)
                    }
                )
            }
            val intent = Intent(context, HomeActivity::class.java).setAction(action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val open = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE)
            val visibility = if (id == PENDING_SYNC) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE
            manager.notify(id, Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.icon_auto)
                .setContentTitle(context.getString(title))
                .setContentText(text())
                .setVisibility(visibility)
                .setContentIntent(open)
                .setOnlyAlertOnce(id == PENDING_SYNC)
                .setAutoCancel(true)
                .build())
        }
    }

    suspend fun cancelPendingSyncIfEmpty(context: Context) {
        if (BillAPI.syncResult().getOrNull()?.isEmpty() == true) {
            currentCoroutineContext().ensureActive()
            cancelPendingSync(context)
        }
    }

    fun cancelPendingSync(context: Context) = withManager(context) {
        it.cancel(PENDING_SYNC)
        it.cancel(SYNC_FAILED)
    }

    fun cancelReview(context: Context) = withManager(context) { it.cancel(REVIEW) }

    fun cleanupLegacyChannels(context: Context) = withManager(context) {
        it.deleteNotificationChannel("yimu-review")
        it.deleteNotificationChannel("pending-sync")
    }

    private inline fun withManager(context: Context, action: (NotificationManager) -> Unit) {
        try {
            action(context.getSystemService(NotificationManager::class.java))
        } catch (_: SecurityException) {
            // 权限可在检查后撤销。系统通知不可用时，仍可在缓冲区处理账单。
        }
    }
}
