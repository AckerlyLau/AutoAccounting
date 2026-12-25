/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.screen.home.home.cards.status

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.service.CoreService
import org.ezbook.server.runtime.CoreRuntime
import net.ankio.auto.update.AppUpdateHelper
import net.ankio.auto.update.RuleUpdateHelper
import net.ankio.auto.utils.PrefManager
import java.util.Locale

class StatusCardViewModel(
    private val isCoreRunning: (Context) -> Boolean = { CoreService.isRunning(it) },
    private val isRuntimeReady: () -> Boolean = CoreRuntime::isReady,
) : ViewModel() {
    private var refreshJob: Job? = null

    val isActive = mutableStateOf(false)
    /** 悬浮窗权限缺失 */
    val missingOverlay = mutableStateOf(false)
    val versionName = mutableStateOf(BuildConfig.VERSION_NAME)
    val debugMode = mutableStateOf(PrefManager.debugMode)
    val ruleVersion = mutableStateOf(PrefManager.ruleVersion)
    val ruleUpdate = mutableStateOf(PrefManager.ruleUpdate)
    val channelValue = mutableStateOf(PrefManager.appChannel.lowercase(Locale.getDefault()))
    val channelText = mutableStateOf("")

    fun refresh(context: Context) {
        refreshServiceStatus(context.applicationContext)
        val latestChannel = PrefManager.appChannel.lowercase(Locale.getDefault())
        missingOverlay.value = !android.provider.Settings.canDrawOverlays(context)
        versionName.value = BuildConfig.VERSION_NAME
        debugMode.value = PrefManager.debugMode
        ruleVersion.value = PrefManager.ruleVersion
        ruleUpdate.value = PrefManager.ruleUpdate
        channelValue.value = latestChannel
        channelText.value = resolveChannelText(context, latestChannel)
    }

    private fun refreshServiceStatus(context: Context) {
        refreshJob?.cancel()
        val needsService = !PrefManager.noForegroundService
        val running = !needsService || isCoreRunning(context)
        isActive.value = running && isRuntimeReady()
        if (running) return

        // App.onCreate 已同步初始化核心。这里只观察前台服务，不主动启动它。
        refreshJob = viewModelScope.launch {
            val started = awaitCoreService(context)
            ensureActive()
            isActive.value = started && isRuntimeReady()
        }
    }

    private suspend fun awaitCoreService(context: Context): Boolean {
        repeat(20) {
            delay(150L)
            if (isCoreRunning(context)) return true
        }
        return false
    }

    fun checkAppUpdate(context: Context, fromUser: Boolean) {
        viewModelScope.launch {
            AppUpdateHelper.checkAndShow(context, fromUser)
        }
    }

    fun checkRuleUpdate(context: Context, fromUser: Boolean) {
        viewModelScope.launch {
            RuleUpdateHelper.checkAndShow(context, fromUser) {
                refresh(context)
            }
        }
    }

    private fun resolveChannelText(context: Context, channelValue: String): String {
        val values = context.resources.getStringArray(R.array.update_channel_values)
        val texts = context.resources.getStringArray(R.array.update_channel_texts)
        val channelIndex = values.indexOf(channelValue).coerceAtLeast(0)
        return texts.getOrElse(channelIndex) { texts.firstOrNull() ?: channelValue }
    }
}
