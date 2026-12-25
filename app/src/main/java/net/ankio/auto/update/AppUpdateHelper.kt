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

package net.ankio.auto.update

import android.content.Context
import androidx.core.net.toUri
import net.ankio.auto.R
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.CoroutineUtils.withMain
import net.ankio.auto.utils.CustomTabsHelper

/** 定制版只提供手动发布页入口，不使用旧备份里的应用更新开关。 */
object AppUpdateHelper {
    private const val RELEASES = "https://github.com/AckerlyLau/AutoAccounting/releases"

    fun isAutoCheckEnabled(): Boolean = false

    suspend fun check(): UpdateModel? = null

    suspend fun checkAndShow(context: Context, fromUser: Boolean) {
        if (!fromUser) return
        withMain {
            if (CustomTabsHelper.launchUrl(context, RELEASES.toUri(), appendNightMode = false)) {
                ToastUtils.info(R.string.custom_releases)
            } else {
                ToastUtils.warn(R.string.custom_releases_unavailable)
            }
        }
    }
}
