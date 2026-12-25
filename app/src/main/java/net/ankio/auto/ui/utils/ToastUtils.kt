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

/** 非交互提示只使用系统文字 Toast，不为提示创建悬浮窗。 */
object ToastUtils {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var appContext: Context? = null
    private val context get() = appContext ?: autoApp
    private var current: Toast? = null

    fun init(application: Application) {
        appContext = application.applicationContext
        ThemeToast.init(application)
    }

    fun info(resId: Int) = info(context.getString(resId))
    fun warn(resId: Int) = warn(context.getString(resId))
    fun error(resId: Int) = error(context.getString(resId))

    fun info(msg: String) = show(msg)
    fun warn(msg: String) = show(msg)
    fun error(msg: String) = show(msg)

    private fun show(msg: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { show(msg) }
            return
        }
        current?.cancel()
        current = Toast.makeText(context, msg, Toast.LENGTH_SHORT).also { it.show() }
    }

    /** 交互式 RepeatToast 仍遵循用户的位置设置。 */
    fun position(): Int = when (PrefManager.toastPosition) {
        "top" -> Gravity.TOP
        "center" -> Gravity.CENTER
        else -> Gravity.BOTTOM
    }
}
