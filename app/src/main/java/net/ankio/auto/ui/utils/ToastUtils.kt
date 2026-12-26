/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.utils

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Toast
import net.ankio.auto.autoApp
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.toast.ThemeToast

/** 默认使用系统短提示。彩色气泡由 ThemeToast 处理悬浮窗权限和回退。 */
object ToastUtils {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var appContext: Context? = null
    private val context get() = appContext ?: autoApp
    private var current: Toast? = null

    fun init(application: Application) {
        appContext = application.applicationContext
        ThemeToast.init(application)
    }

    fun success(resId: Int) = success(context.getString(resId))
    fun info(resId: Int) = info(context.getString(resId))
    fun warn(resId: Int) = warn(context.getString(resId))
    fun error(resId: Int) = error(context.getString(resId))

    fun success(msg: String) = show(msg, ThemeToast.Style.Success)
    fun info(msg: String) = show(msg, ThemeToast.Style.Info)
    fun warn(msg: String) = show(msg, ThemeToast.Style.Warning)
    fun error(msg: String) = show(msg, ThemeToast.Style.Error)

    private fun show(msg: String, style: ThemeToast.Style) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { show(msg, style) }
            return
        }
        current?.cancel()
        if (PrefManager.toastStyle == "overlay") {
            current = null
            ThemeToast.show(msg, style, ThemeToast.Config.fromPosition(PrefManager.toastPosition))
        } else {
            current = Toast.makeText(context, msg, Toast.LENGTH_SHORT).also { it.show() }
        }
    }

    /** 交互式 RepeatToast 仍遵循用户的位置设置。 */
    fun position(): Int = when (PrefManager.toastPosition) {
        "top" -> Gravity.TOP
        "center" -> Gravity.CENTER
        else -> Gravity.BOTTOM
    }
}
