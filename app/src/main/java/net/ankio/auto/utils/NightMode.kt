/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.auto.utils

import android.app.UiModeManager
import android.content.Context
import net.ankio.theme.ThemeSettings

/**
 * 把用户的深浅色设置同步到系统的应用级夜间模式。
 * Compose 界面本身由主题模块按 [ThemeSettings] 着色，这里只影响 values-night 资源与系统绘制的窗口部件。
 */
object NightMode {
    /** ThemeSettings（MODE_NIGHT_* 语义：1 关 / 2 开 / -1 跟随系统）→ UiModeManager 取值 */
    fun toUiMode(nightMode: Int): Int = when (nightMode) {
        2 -> UiModeManager.MODE_NIGHT_YES
        1 -> UiModeManager.MODE_NIGHT_NO
        else -> UiModeManager.MODE_NIGHT_AUTO
    }

    fun apply(context: Context) {
        val ui = context.getSystemService(UiModeManager::class.java) ?: return
        runCatching { ui.setApplicationNightMode(toUiMode(ThemeSettings.colorModeToNightMode())) }
    }
}
