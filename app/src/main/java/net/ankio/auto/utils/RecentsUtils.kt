/*
 * Copyright (C) 2026 AutoAccounting Custom Contributors
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.auto.utils

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import net.ankio.auto.storage.Logger

/**
 * 控制当前主任务栈是否在系统「最近任务（多任务卡片）」中隐藏，复刻一木记账「隐藏后台」。
 *
 * 仅作用于传入 [activity] 对应的 taskId，避免误改透明触发页等独立任务栈的隐藏属性。
 */
object RecentsUtils {
    fun apply(activity: Activity, exclude: Boolean = PrefManager.hideFromRecents) {
        runCatching {
            val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val targetTaskId = activity.taskId
            am.appTasks.forEach { appTask ->
                val id = runCatching { appTask.taskInfo?.taskId ?: -1 }.getOrDefault(-1)
                if (id == targetTaskId) {
                    appTask.setExcludeFromRecents(exclude)
                }
            }
        }.onFailure {
            Logger.w("RecentsUtils.apply failed: ${it.message}")
        }
    }
}
