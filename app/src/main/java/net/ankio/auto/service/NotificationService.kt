/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.google.gson.Gson
import com.google.gson.JsonObject
import net.ankio.auto.App
import net.ankio.auto.BuildConfig
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.JsAPI
import net.ankio.auto.service.api.IService
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.DataType

class NotificationService : NotificationListenerService() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        //获取用户通知
        runCatching {
            val notification = sbn?.notification!!
            val app = sbn.packageName
            val title = runCatching {
                notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            }.getOrElse { "" }
            val text = runCatching {
                notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.takeIf { it.isNotBlank() }
                    ?: notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()  // 如果没有大文本，则获取普通文本
                    ?: ""  // 如果都没有，返回空字符串
            }.getOrElse { "" }

            checkNotification(app!!, title, text, sbn.key, notification.`when`)
        }.onFailure {
            Logger.e("Notification processing failed")
        }
    }

    /** 系统绑定通知监听（如开机后）时按保活设置初始化核心 */
    override fun onListenerConnected() {
        super.onListenerConnected()
        CoreService.startFromBackground(this, "listener connected")
    }

    /**
     * 监听断开
     */
    override fun onListenerDisconnected() {
        // 通知侦听器断开连接 - 请求重新绑定本服务实现类
        super.onListenerDisconnected()
        runCatching { requestRebind(ComponentName(this, NotificationService::class.java)) }
            .onFailure { Logger.w("Notification listener rebind unavailable") }
    }

    private fun checkNotification(
        pkg: String,
        title: String,
        text: String,
        sbnKey: String? = null,
        whenMs: Long = 0L,
    ) {
        if (pkg == YiMuSentinelCoordinator.PACKAGE && PrefManager.yimuMcpEnabled && PrefManager.yimuSentinelNotify) {
            YiMuSentinelCoordinator.shared.onYiMuNotification()
            return
        }
        val apps = PrefManager.appWhiteList

        if (title.isEmpty() && text.isEmpty()) {
            Logger.d("Notification skipped: pkg=$pkg, title and text empty")
            return
        }

        // 短信应用的通知与短信广播共享同一身份（按正文），避免同一条短信被识别两次
        if (!apps.contains(pkg)) {
            Logger.d("Notification skipped: pkg=$pkg not in app whitelist")
            return
        }
        val content = "$title $text".trim()
        if (!AnalysisUtils.inWhitelist(content)) {
            Logger.d("Notification skipped: pkg=$pkg, no keyword matched")
            return
        }
        if (AnalysisUtils.inBlackList(content)) {
            Logger.d("Notification skipped: pkg=$pkg, blacklist matched")
            return
        }

        // 只有确定接收的通知才占用与 SmsReceiver 共用的正文指纹。
        val sms = pkg in smsPackages
        if (sms && text.isBlank()) return
        val first = if (sms) IntakeDedup.shared.firstSms(text)
        else IntakeDedup.shared.firstNotice(pkg, sbnKey, whenMs, title, text)
        if (!first) return

        YiMuSentinelCoordinator.shared.onPaymentNotification(pkg, content)
        if (sms) {
            val json = JsonObject().apply {
                addProperty("sender", "")
                addProperty("body", text)
                addProperty("t", System.currentTimeMillis())
            }
            App.launch {
                val result = JsAPI.analysis(DataType.DATA, Gson().toJson(json), "com.android.phone")
                Logger.d("SMS analysis result: billId=${result.data?.billInfoModel?.id}")
            }
        } else {
            val json = JsonObject()
            json.addProperty("title", title)
            json.addProperty("text", text)
            json.addProperty("t", System.currentTimeMillis())
            App.launch {
                val result = JsAPI.analysis(DataType.NOTICE, Gson().toJson(json), pkg)
                Logger.d("Notice analysis result: pkg=$pkg, billId=${result.data?.billInfoModel?.id}")
            }
        }

    }

    companion object : IService {
        private val smsPackages = setOf(
            "com.android.mms", "com.google.android.apps.messaging", "com.samsung.android.messaging"
        )

        /**
         * 是否启用通知监听服务
         * @return
         */
        override fun hasPermission(): Boolean {
            val packageNames = NotificationManagerCompat.getEnabledListenerPackages(autoApp)
            return packageNames.contains(BuildConfig.APPLICATION_ID)
        }

        override fun startPermissionActivity(context: Context) {
            val intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }


    }
}