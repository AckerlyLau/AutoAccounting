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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import android.app.Activity
import android.net.Uri
import android.provider.Settings
import android.provider.Telephony
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.ankio.auto.App
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.JsAPI
import net.ankio.auto.service.api.IService
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.DataType
import java.util.concurrent.atomic.AtomicBoolean


class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        // 验证Intent的action，确保只处理SMS接收广播，防止恶意应用发送伪造Intent
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            return
        }

        val messages = runCatching {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        }.onFailure {
            Logger.e("SMS parse failed")
        }.getOrNull()
        if (messages.isNullOrEmpty()) {
            return
        }

        val sender = messages.lastOrNull { !it.displayOriginatingAddress.isNullOrBlank() }
            ?.displayOriginatingAddress.orEmpty()
        val messageBody = buildString {
            for (smsMessage in messages) {
                smsMessage?.messageBody?.let(::append)
            }
        }
        if (messageBody.isBlank()) {
            Logger.d("SMS skipped: body empty")
            return
        }
        if (!AnalysisUtils.inWhitelist(messageBody)) {
            Logger.d("SMS skipped: no keyword matched")
            return
        }
        if (AnalysisUtils.inBlackList(messageBody)) {
            Logger.d("SMS skipped: blacklist matched")
            return
        }
        val sim = intent.getIntExtra("subscription", intent.getIntExtra("slot", -1))
        val ticket = IntakeDedup.shared.sms(messageBody, sender.orEmpty(), sim,
            messages.firstOrNull()?.timestampMillis ?: 0L) ?: return
        val json = JsonObject().apply {
            addProperty("sender", sender)
            addProperty("body", messageBody)
            addProperty("t", System.currentTimeMillis())
        }

        // 申请异步广播窗口，避免无前台服务模式下在等待分析结果期间被系统提前冻结；
        // 同时用 8 秒兜底结束广播防止 ANR，不取消后台分析协程本身。
        val pendingResult = runCatching { goAsync() }.getOrNull()
        val finished = AtomicBoolean(false)
        fun finishBroadcast() {
            if (finished.compareAndSet(false, true)) {
                runCatching { pendingResult?.finish() }
            }
        }

        App.launch {
            val guard = launch {
                delay(8_000L)
                finishBroadcast()
            }
            var success = false
            try {
                val result =
                    JsAPI.analysis(DataType.DATA, Gson().toJson(json), "com.android.phone")
                success = result.data?.billInfoModel != null
                Logger.d("SMS analysis result: billId=${result.data?.billInfoModel?.id}")
            } finally {
                if (!success) IntakeDedup.shared.release(ticket)
                guard.cancel()
                finishBroadcast()
            }
        }
    }

    companion object : IService {
        override fun hasPermission(): Boolean {
            return ContextCompat.checkSelfPermission(
                autoApp,
                Manifest.permission.RECEIVE_SMS
            ) == PackageManager.PERMISSION_GRANTED
        }

        override fun startPermissionActivity(context: Context) {
            if (context is Activity) {
                ActivityCompat.requestPermissions(
                    context,
                    arrayOf(
                        Manifest.permission.RECEIVE_SMS,
                    ),
                    100
                )
            } else {
                // 否则再退回到应用详情页，让用户手动开启
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }

    }
}