/*
 * Copyright (C) 2023 ankio(ankio@ankio.net)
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

package net.ankio.auto

import net.ankio.auto.http.ClientConfig
import net.ankio.auto.http.ClientLogger
import android.app.Application
import android.content.Context
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import net.ankio.auto.http.LicenseNetwork
import net.ankio.auto.export.BillExportScheduler
import net.ankio.auto.service.YiMuSyncScheduler
import net.ankio.auto.service.BillNotification
import org.ezbook.server.ledger.yimu.YiMuReviewPipeline
import net.ankio.auto.service.OverlayService
import net.ankio.auto.service.overlay.InProcessBillOverlayHost
import net.ankio.auto.utils.AppForegroundTracker
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.CoroutineUtils
import net.ankio.auto.utils.ExceptionHandler
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.ThemeSettings
import net.ankio.auto.utils.SystemUtils
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.analysis.BillService
import org.ezbook.server.intent.BillInfoIntent
import net.ankio.auto.utils.NightMode
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** 全局App实例 */
lateinit var autoApp: App

/**
 * 应用程序主类 - 只负责核心初始化
 */
open class App : Application() {

    companion object {
        fun pruneBillCache() = CoreRuntime.pruneBillCache(
            PrefManager.usesYiMuLedger(), PrefManager.localBillCacheDays,
        )

        /** 许可证网络管理器 */
        lateinit var licenseNetwork: LicenseNetwork


        /**
         * 在主线程启动协程
         */
        fun launch(
            context: CoroutineContext = EmptyCoroutineContext,
            block: suspend CoroutineScope.() -> Unit
        ) {
            CoroutineUtils.launchOnMain(context, block)
        }

        fun launchIO(
            block: suspend CoroutineScope.() -> Unit
        ) {
            CoroutineUtils.launchOnMain(
                Dispatchers.IO,
                block
            )
        }

    }

    override fun onCreate() {
        super.onCreate()

        // 设置全局实例
        autoApp = this
        MMKV.initialize(this)
        ClientLogger.delegate = Logger
        ClientConfig.versionCode = BuildConfig.VERSION_CODE
        registerActivityLifecycleCallbacks(AppForegroundTracker)
        registerBillDispatcher()
        PrefManager.migrateCredentials()
        CoreRuntime.setApiKeyProvider { PrefManager.apiKey }
        CoreRuntime.setBoundApiKeyProvider(PrefManager::boundApiKey)
        CoreRuntime.init(this)
        launchIO { net.ankio.auto.http.api.SettingAPI.clearLocalSecrets() }
        // 初始化核心组件（优先初始化PrefManager以获取用户设置）
        initSystemComponents()
        pruneBillCache()
        ExceptionHandler.init(this)
        initUI()
        initNetwork()
        BillExportSignal.register { BillExportScheduler.enqueueImmediate(this) }
        BillExportScheduler.configure(this)
        registerBillNotifications()
        YiMuSyncScheduler.configure(this)
    }

    internal fun registerBillNotifications() {
        BillNotification.cleanupLegacyChannels(this)
        YiMuReviewPipeline.onPending = { row ->
            BillNotification.showReview(this, duplicate = row.reviewState == "duplicate_suspected")
        }
    }

    /** 分发始终在进程内完成。服务未就绪时也无需从后台启动 Activity。 */
    internal fun registerBillDispatcher() {
        BillService.inProcessIntentHandler = ::dispatchBillIntent
    }

    internal fun dispatchBillIntent(billIntent: BillInfoIntent): Boolean {
        if (PrefManager.noForegroundService || !OverlayService.dispatchInProcess(billIntent)) {
            InProcessBillOverlayHost.handleBillIntent(billIntent)
        }
        return true
    }

    /**
     * 初始化系统组件
     */
    private fun initSystemComponents() {
        ThemeSettings.init(this)
        SystemUtils.init(this)
    }


    /**
     * 初始化UI相关
     */
    private fun initUI() {
        initTheme()
        initLanguage()
        ToastUtils.init(this)
    }

    /**
     * 初始化网络
     */
    private fun initNetwork() {
        licenseNetwork = LicenseNetwork()
    }

    /**
     * 初始化主题
     */
    private fun initTheme() {
        NightMode.apply(this)
    }

    /**
     * 初始化语言
     */
    private fun initLanguage() {
        applyLocale(PrefManager.language)
    }

    /**
     * 获取语言环境
     */
    fun getLocale(tag: String): Locale {
        return if (tag == "SYSTEM") android.content.res.Resources.getSystem().configuration.locales[0]
        else Locale.forLanguageTag(tag)
    }

    /**
     * 应用语言设置
     */
    fun applyLocale(languageTag: String) {
        val locales = if (languageTag == "SYSTEM") android.os.LocaleList.getEmptyLocaleList()
            else android.os.LocaleList.forLanguageTags(languageTag)
        val manager = getSystemService(android.app.LocaleManager::class.java)
        if (manager.applicationLocales != locales) manager.applicationLocales = locales
    }
}
