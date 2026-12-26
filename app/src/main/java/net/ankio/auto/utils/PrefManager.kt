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

package net.ankio.auto.utils

import android.content.ComponentName
import android.content.Context.MODE_PRIVATE
import android.content.pm.PackageManager
import androidx.core.content.edit
import android.content.SharedPreferences
import com.tencent.mmkv.MMKV
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.storage.backup.BackupGate
import net.ankio.auto.storage.backup.validWebDAVUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.App
import net.ankio.auto.BuildConfig
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.SettingAPI
import net.ankio.auto.storage.Logger
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.BillCacheCleaner
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig


/**
 * 偏好设置管理器
 * 统一管理应用所有配置项，使用 Setting.kt 定义的 key 和 DefaultData.kt 定义的默认值
 * 提供类型安全的读写接口，并支持与后端同步
 */
object PrefManager {

    private const val SETTINGS_STORE_ID = "settings"
    private const val MMKV_MIGRATED_FLAG = "_mmkv_migrated_v1"

    /** 可隐藏的桌面启动器别名（需在清单中声明 activity-alias 才会生效） */
    private const val LAUNCHER_ALIAS = "LauncherAlias"

    // ======== 类型代理：统一封装 SharedPreferences 读写 ========
    // 使用 runCatching 提供容错机制，避免类型转换异常导致崩溃
    private fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        runCatching { pref.getBoolean(key, defaultValue) }.getOrDefault(defaultValue)

    private fun putBoolean(key: String, value: Boolean) {
        pref.edit { putBoolean(key, value) }
        // 异步同步到核心配置库
        App.launch { SettingAPI.set(key, value.toString()) }
    }

    private fun getInt(key: String, defaultValue: Int): Int =
        runCatching { pref.getInt(key, defaultValue) }.getOrDefault(defaultValue)

    private fun putInt(key: String, value: Int) {
        pref.edit { putInt(key, value) }
        // 异步同步到核心配置库
        App.launch { SettingAPI.set(key, value.toString()) }
    }

    private fun getLong(key: String, defaultValue: Long): Long =
        runCatching { pref.getLong(key, defaultValue) }.getOrDefault(defaultValue)

    private fun putLong(key: String, value: Long) {
        pref.edit { putLong(key, value) }
        // 异步同步到核心配置库
        App.launch { SettingAPI.set(key, value.toString()) }
    }

    private fun getString(key: String, defaultValue: String): String =
        runCatching { pref.getString(key, defaultValue) ?: defaultValue }.getOrDefault(defaultValue)

    private fun putString(key: String, value: String) {
        pref.edit { putString(key, value) }
        // 异步同步到核心配置库
        App.launch { SettingAPI.set(key, value) }
    }

    /** 配置存储实例 - 由 MMKV 提供底层存储（MMKV 实现了 SharedPreferences） */
    private val mmkv: MMKV by lazy { createMmkvPreferences() }

    /** 仅测试注入：JVM 单测无法加载 MMKV 原生库 */
    @Volatile
    private var prefOverride: SharedPreferences? = null

    private val pref: SharedPreferences
        get() {
            check(!BackupGate.closed)
            return prefOverride ?: mmkv
        }

    @androidx.annotation.VisibleForTesting
    internal fun useForTest(preferences: SharedPreferences?) {
        testSecrets.clear()
        checkedLegacyRoom = false
        prefOverride = preferences
    }

    /** 备份前刷盘，确保 MMKV 内存修改全部落入 files/mmkv */
    fun flushForBackup() {
        if (prefOverride != null) return
        mmkv.sync()
    }

    /** 恢复并即将重启前同步并关闭 MMKV，避免文件替换期间产生写入竞态 */
    fun closeForRestore() {
        if (prefOverride != null) return
        mmkv.sync()
        BackupGate.closed = true
        MMKV.onExit()
    }

    private fun createMmkvPreferences(): MMKV {
        val mmkv = MMKV.mmkvWithID(SETTINGS_STORE_ID, MMKV.MULTI_PROCESS_MODE)
        migrateLegacySharedPreferences(mmkv)
        return mmkv
    }

    /** 首次启动时把旧 settings.xml 一次性迁移到 MMKV */
    private fun migrateLegacySharedPreferences(mmkvPreferences: MMKV) {
        if (mmkvPreferences.getBoolean(MMKV_MIGRATED_FLAG, false)) return

        val legacyPreferences = autoApp.getSharedPreferences(SETTINGS_STORE_ID, MODE_PRIVATE)
        if (legacyPreferences.all.isNotEmpty()) {
            mmkvPreferences.importFromSharedPreferences(legacyPreferences)
        }

        mmkvPreferences.edit { putBoolean(MMKV_MIGRATED_FLAG, true) }
    }

    /**
     * 全量同步本地 Pref 到后端。
     * 通过 enum 枚举可同步属性，直接读取 PrefManager 属性，避免遍历 pref 所有键值对。
     * 调用方需自行节流（如使用 [Throttle]）。
     */
    suspend fun syncAllToBackend() = withContext(Dispatchers.IO) {
        SettingAPI.clearLocalSecrets()
        val settings = SyncablePref.entries.associate { entry ->
            entry.key to entry.getValue(this@PrefManager)
        }
        SettingAPI.setBatch(settings)
    }

    /** 可同步到后端的设置项，与 PrefManager 属性一一对应，通过 entries 遍历 */
    private enum class SyncablePref(val key: String, val getValue: PrefManager.() -> String) {
        RULE_VERSION(Setting.RULE_VERSION, { ruleVersion }),
        AGENT_USE_CUSTOM_MODEL(Setting.AGENT_USE_CUSTOM_MODEL, { agentUseCustomModel.toString() }),
        AGENT_API_PROVIDER(Setting.AGENT_API_PROVIDER, { agentApiProvider }),
        AGENT_API_MODEL(Setting.AGENT_API_MODEL, { agentApiModel }),
        AGENT_TEMPERATURE(Setting.AGENT_TEMPERATURE, { agentTemperature }),
        AGENT_THINKING_ENABLED(Setting.AGENT_THINKING_ENABLED, { agentThinkingEnabled.toString() }),
        AGENT_TOOL_MODE(Setting.AGENT_TOOL_MODE, { agentToolMode }),
        LOCAL_BILL_CACHE_DAYS(Setting.LOCAL_BILL_CACHE_DAYS, { localBillCacheDays.toString() }),
        YIMU_MCP_ENABLED(Setting.YIMU_MCP_ENABLED, { yimuMcpEnabled.toString() }),
        YIMU_MCP_URL(Setting.YIMU_MCP_URL, { yimuMcpUrl }),
        YIMU_MCP_LOOPBACK_ONLY(Setting.YIMU_MCP_LOOPBACK_ONLY, { yimuMcpLoopbackOnly.toString() }),
        YIMU_MCP_SILENT_WRITE(Setting.YIMU_MCP_SILENT_WRITE, { yimuMcpSilentWrite.toString() }),
        YIMU_MCP_FALLBACK_URI(Setting.YIMU_MCP_FALLBACK_URI, { yimuMcpFallbackUri.toString() }),
        YIMU_MCP_REFUND_CATEGORY(Setting.YIMU_MCP_REFUND_CATEGORY, { yimuMcpRefundCategory }),
        YIMU_MCP_REFUND_TAG(Setting.YIMU_MCP_REFUND_TAG, { yimuMcpRefundTag }),
        YIMU_SENTINEL_NOTIFY(Setting.YIMU_SENTINEL_NOTIFY, { yimuSentinelNotify.toString() }),
        YIMU_SENTINEL_PAY_NOTIFY(Setting.YIMU_SENTINEL_PAY_NOTIFY, { yimuSentinelPayNotify.toString() }),
        YIMU_SYNC_ON_APP_OPEN(Setting.YIMU_SYNC_ON_APP_OPEN, { yimuSyncOnAppOpen.toString() }),
        YIMU_SYNC_WORK_ENABLED(Setting.YIMU_SYNC_WORK_ENABLED, { yimuSyncWorkEnabled.toString() }),
        YIMU_SYNC_WORK_HOURS(Setting.YIMU_SYNC_WORK_HOURS, { yimuSyncWorkHours.toString() }),
        YIMU_REVIEW_MODE(Setting.YIMU_REVIEW_MODE, { yimuReviewMode }),
        YIMU_REFUND_AI_ENABLED(Setting.YIMU_REFUND_AI_ENABLED, { yimuRefundAiEnabled.toString() }),
        YIMU_REFUND_STRATEGY(Setting.YIMU_REFUND_STRATEGY, { yimuRefundStrategy }),
        YIMU_REFUND_DONE_TAG(Setting.YIMU_REFUND_DONE_TAG, { yimuRefundDoneTag }),
        YIMU_PARTIAL_REFUND_TAG(Setting.YIMU_PARTIAL_REFUND_TAG, { yimuPartialRefundTag }),
        BOOK_APP(Setting.BOOK_APP_ID, { bookApp }),
        ALLOW_BACKGROUND_URI_LAUNCH(Setting.ALLOW_BACKGROUND_URI_LAUNCH, { allowBackgroundUriLaunch.toString() }),
        MANUAL_SYNC(Setting.MANUAL_SYNC, { manualSync.toString() }),
        DELAYED_SYNC_THRESHOLD(Setting.DELAYED_SYNC_THRESHOLD, { delayedSyncThreshold.toString() }),
        AUTO_RECORD_BILL(Setting.AUTO_RECORD_BILL, { autoRecordBill.toString() }),
        LANDSCAPE_DND(Setting.LANDSCAPE_DND, { landscapeDnd.toString() }),
        AUTO_GROUP(Setting.AUTO_GROUP, { autoGroup.toString() }),
        AUTO_GROUP_TIME_THRESHOLD(
            Setting.AUTO_GROUP_TIME_THRESHOLD,
            { autoGroupTimeThreshold.toString() }),
        AUTO_TRANSFER_RECOGNITION(
            Setting.AUTO_TRANSFER_RECOGNITION,
            { autoTransferRecognition.toString() }),
        AUTO_TRANSFER_TIME_THRESHOLD(
            Setting.AUTO_TRANSFER_TIME_THRESHOLD,
            { autoTransferTimeThreshold.toString() }),
        AI_BILL_RECOGNITION(Setting.AI_BILL_RECOGNITION, { aiBillRecognition.toString() }),
        AI_VISION_RECOGNITION(Setting.AI_VISION_RECOGNITION, { aiVisionRecognition.toString() }),
        SHOW_RULE_NAME(Setting.SHOW_RULE_NAME, { showRuleName.toString() }),
        SETTING_FEE(Setting.SETTING_FEE, { featureFee.toString() }),
        SETTING_TAG(Setting.SETTING_TAG, { featureTag.toString() }),
        NOTE_FORMAT(Setting.NOTE_FORMAT, { noteFormat }),
        BILL_FLAG_NOT_COUNT(Setting.BILL_FLAG_NOT_COUNT, { billFlagNotCount.toString() }),
        BILL_FLAG_NOT_BUDGET(Setting.BILL_FLAG_NOT_BUDGET, { billFlagNotBudget.toString() }),
        AUTO_CREATE_CATEGORY(Setting.AUTO_CREATE_CATEGORY, { rememberCategory.toString() }),
        AI_CATEGORY_RECOGNITION(
            Setting.AI_CATEGORY_RECOGNITION,
            { aiCategoryRecognition.toString() }),
        SETTING_ASSET_MANAGER(Setting.SETTING_ASSET_MANAGER, { featureAssetManage.toString() }),
        SETTING_CURRENCY_MANAGER(
            Setting.SETTING_CURRENCY_MANAGER,
            { featureMultiCurrency.toString() }),
        SETTING_BASE_CURRENCY(Setting.SETTING_BASE_CURRENCY, { baseCurrency }),
        SETTING_SELECTED_CURRENCIES(Setting.SETTING_SELECTED_CURRENCIES, { selectedCurrencies }),
        SETTING_REIMBURSEMENT(Setting.SETTING_REIMBURSEMENT, { featureReimbursement.toString() }),
        SETTING_DEBT(Setting.SETTING_DEBT, { featureDebt.toString() }),
        AUTO_ASSET_MAPPING(Setting.AUTO_ASSET_MAPPING, { autoAssetMapping.toString() }),
        AI_ASSET_MAPPING(Setting.AI_ASSET_MAPPING, { aiAssetMapping.toString() }),
        SETTING_BOOK_MANAGER(Setting.SETTING_BOOK_MANAGER, { featureMultiBook.toString() }),
        DEFAULT_BOOK_NAME(Setting.DEFAULT_BOOK_NAME, { defaultBook }),
        FEATURE_AI_AVAILABLE(Setting.FEATURE_AI_AVAILABLE, { featureAiAvailable.toString() }),
        API_PROVIDER(Setting.API_PROVIDER, { apiProvider }),
        API_KEY(Setting.API_KEY, { apiKey }),
        API_URI(Setting.API_URI, { apiUri }),
        API_MODEL(Setting.API_MODEL, { apiModel }),
        AI_LOCAL_MODEL_PATH(Setting.AI_LOCAL_MODEL_PATH, { localModelPath }),
        AI_BILL_RECOGNITION_PROMPT(Setting.AI_BILL_RECOGNITION_PROMPT, { aiBillRecognitionPrompt }),
        AI_ASSET_MAPPING_PROMPT(Setting.AI_ASSET_MAPPING_PROMPT, { aiAssetMappingPrompt }),
        AI_CATEGORY_RECOGNITION_PROMPT(
            Setting.AI_CATEGORY_RECOGNITION_PROMPT,
            { aiCategoryRecognitionPrompt }),
        AI_SUMMARY_PROMPT(Setting.AI_SUMMARY_PROMPT, { aiSummaryPrompt }),
        AI_MONTHLY_SUMMARY(Setting.AI_MONTHLY_SUMMARY, { aiMonthlySummary.toString() }),
        RULE_MATCH_INCLUDE_DISABLED(
            Setting.RULE_MATCH_INCLUDE_DISABLED,
            { ruleMatchIncludeDisabled.toString() }),
        DEBUG_MODE(Setting.DEBUG_MODE, { debugMode.toString() }),
        LISTENER_APP_LIST(Setting.LISTENER_APP_LIST, { appWhiteList.joinToString(",") }),
        PROACTIVELY_MODEL(Setting.PROACTIVELY_MODEL, { featureLeading.toString() }),
        DATA_FILTER(Setting.DATA_FILTER, { dataFilter.replace("\n", ",") }),
        DATA_FILTER_BLACKLIST(
            Setting.DATA_FILTER_BLACKLIST,
            { dataFilterBlacklist.replace("\n", ",") }),
        SYNC_TYPE(Setting.SYNC_TYPE, { syncType }),
    }

    // ===================================================================
    // 记账设置 (settings_recording.xml)
    // ===================================================================

    // -------- 记账应用 --------
    /** 记账软件包名 - 目标记账应用的包名 */
    var bookApp: String
        get() = getString(Setting.BOOK_APP_ID, DefaultData.BOOK_APP)
        set(value) = putString(Setting.BOOK_APP_ID, value)

    /** 手动同步模式 - 开启后保存账单不主动调用同步 */
    var manualSync: Boolean
        get() = getBoolean(Setting.MANUAL_SYNC, DefaultData.MANUAL_SYNC)
        set(value) = putBoolean(Setting.MANUAL_SYNC, value)

    /** 仅在用户确认已授予后台弹出界面及关联启动权限后开启。 */
    var allowBackgroundUriLaunch: Boolean
        get() = getBoolean(Setting.ALLOW_BACKGROUND_URI_LAUNCH, false)
        set(value) = putBoolean(Setting.ALLOW_BACKGROUND_URI_LAUNCH, value)

    /** 延迟同步阈值 - 未同步账单达到此数量时自动同步（0表示实时同步） */
    var delayedSyncThreshold: Int
        get() = getInt(Setting.DELAYED_SYNC_THRESHOLD, DefaultData.DELAYED_SYNC_THRESHOLD)
        set(value) = putInt(Setting.DELAYED_SYNC_THRESHOLD, value)

    // -------- 记录方式 --------
    /** 自动记录账单开关 - 全局自动记账功能总开关 */
    var autoRecordBill: Boolean
        get() = getBoolean(Setting.AUTO_RECORD_BILL, DefaultData.AUTO_RECORD_BILL)
        set(value) = putBoolean(Setting.AUTO_RECORD_BILL, value)

    /** 横屏勿扰模式开关 - 横屏时是否暂停自动记账 */
    var landscapeDnd: Boolean
        get() = getBoolean(Setting.LANDSCAPE_DND, DefaultData.LANDSCAPE_DND)
        set(value) = putBoolean(Setting.LANDSCAPE_DND, value)

    // -------- 账单识别 --------
    /** 自动去重（去重）开关 - 是否合并相似交易记录 */
    var autoGroup: Boolean
        get() = getBoolean(Setting.AUTO_GROUP, DefaultData.AUTO_GROUP)
        set(value) = putBoolean(Setting.AUTO_GROUP, value)

    /** 自动去重时间阈值 - 前后时间阈值（秒），在此时间范围内的相似账单会被去重 */
    var autoGroupTimeThreshold: Int
        get() = getInt(Setting.AUTO_GROUP_TIME_THRESHOLD, DefaultData.AUTO_GROUP_TIME_THRESHOLD)
        set(value) = putInt(Setting.AUTO_GROUP_TIME_THRESHOLD, value)

    /** 自动识别转账账单开关 - 将短时间内发生的收入和支出账单识别为转账账单 */
    var autoTransferRecognition: Boolean
        get() = getBoolean(Setting.AUTO_TRANSFER_RECOGNITION, DefaultData.AUTO_TRANSFER_RECOGNITION)
        set(value) = putBoolean(Setting.AUTO_TRANSFER_RECOGNITION, value)

    /** 转账账单合并时间阈值 - 前后时间阈值（秒），在此时间范围内的收入和支出账单会被识别为转账 */
    var autoTransferTimeThreshold: Int
        get() = getInt(
            Setting.AUTO_TRANSFER_TIME_THRESHOLD,
            DefaultData.AUTO_TRANSFER_TIME_THRESHOLD
        )
        set(value) = putInt(Setting.AUTO_TRANSFER_TIME_THRESHOLD, value)

    /** 使用AI识别账单 - 从原始数据中提取账单信息 */
    var aiBillRecognition: Boolean
        get() = getBoolean(Setting.AI_BILL_RECOGNITION, DefaultData.AI_BILL_RECOGNITION)
        set(value) = putBoolean(Setting.AI_BILL_RECOGNITION, value)

    /** 直接将图片发给大模型识别 - 需选择支持视觉的模型（如 gpt-4o、gemini-pro-vision、qwen-vl 等） */
    var aiVisionRecognition: Boolean
        get() = getBoolean(Setting.AI_VISION_RECOGNITION, DefaultData.AI_VISION_RECOGNITION)
        set(value) = putBoolean(Setting.AI_VISION_RECOGNITION, value)

    // -------- 账单管理 --------
    /** 显示规则名称开关 - 记账时是否显示匹配的规则名 */
    var showRuleName: Boolean
        get() = getBoolean(Setting.SHOW_RULE_NAME, DefaultData.SHOW_RULE_NAME)
        set(value) = putBoolean(Setting.SHOW_RULE_NAME, value)

    /** 手续费功能开关 - 是否启用手续费记录 */
    var featureFee: Boolean
        get() = getBoolean(Setting.SETTING_FEE, DefaultData.SETTING_FEE)
        set(value) = putBoolean(Setting.SETTING_FEE, value)

    /** 标签功能开关 - 是否启用交易标签功能 */
    var featureTag: Boolean
        get() = getBoolean(Setting.SETTING_TAG, DefaultData.SETTING_TAG)
        set(value) = putBoolean(Setting.SETTING_TAG, value)

    /** 备注格式模板 - 自动记账时的备注格式（如 "【商户名称】【商品名称】"） */
    var noteFormat: String
        get() = getString(Setting.NOTE_FORMAT, DefaultData.NOTE_FORMAT)
        set(value) = putString(Setting.NOTE_FORMAT, value)

    // -------- 账单标记 --------
    /** 不计收支标记开关 - 控制是否启用不计收支的账单标记功能 */
    var billFlagNotCount: Boolean
        get() = getBoolean(Setting.BILL_FLAG_NOT_COUNT, DefaultData.BILL_FLAG_NOT_COUNT)
        set(value) = putBoolean(Setting.BILL_FLAG_NOT_COUNT, value)

    /** 不计预算标记开关 - 控制是否启用不计预算的账单标记功能 */
    var billFlagNotBudget: Boolean
        get() = getBoolean(Setting.BILL_FLAG_NOT_BUDGET, DefaultData.BILL_FLAG_NOT_BUDGET)
        set(value) = putBoolean(Setting.BILL_FLAG_NOT_BUDGET, value)

    // -------- 分类管理 --------
    /** 记住分类开关 - 手动选择分类时记住该选择，用于相似账单 */
    var rememberCategory: Boolean
        get() = getBoolean(Setting.AUTO_CREATE_CATEGORY, DefaultData.AUTO_CREATE_CATEGORY)
        set(value) = putBoolean(Setting.AUTO_CREATE_CATEGORY, value)

    /** 使用AI识别分类 - 自动分类账单 */
    var aiCategoryRecognition: Boolean
        get() = getBoolean(Setting.AI_CATEGORY_RECOGNITION, DefaultData.AI_CATEGORY_RECOGNITION)
        set(value) = putBoolean(Setting.AI_CATEGORY_RECOGNITION, value)

    // -------- 资产管理 --------
    /** 资产管理功能开关 - 是否启用资产管理模块 */
    var featureAssetManage: Boolean
        get() = getBoolean(Setting.SETTING_ASSET_MANAGER, DefaultData.SETTING_ASSET_MANAGER)
        set(value) = putBoolean(Setting.SETTING_ASSET_MANAGER, value)

    /** 多币种功能开关 - 是否支持多币种记账 */
    var featureMultiCurrency: Boolean
        get() = getBoolean(Setting.SETTING_CURRENCY_MANAGER, DefaultData.SETTING_CURRENCY_MANAGER)
        set(value) = putBoolean(Setting.SETTING_CURRENCY_MANAGER, value)

    /** 本位币 - 用户的基准记账币种，默认 CNY */
    var baseCurrency: String
        get() = getString(Setting.SETTING_BASE_CURRENCY, DefaultData.SETTING_BASE_CURRENCY)
        set(value) = putString(Setting.SETTING_BASE_CURRENCY, value)

    /** 常用币种 - 用户选中的常用币种代码，逗号分隔 */
    var selectedCurrencies: String
        get() = getString(
            Setting.SETTING_SELECTED_CURRENCIES,
            DefaultData.SETTING_SELECTED_CURRENCIES
        )
        set(value) = putString(Setting.SETTING_SELECTED_CURRENCIES, value)

    /** 获取用户选中的常用币种代码集合 */
    fun getSelectedCurrencySet(): Set<String> =
        selectedCurrencies.split(",").filter { it.isNotBlank() }.toSet()

    /** 报销功能开关 - 是否启用报销记录功能 */
    var featureReimbursement: Boolean
        get() = getBoolean(Setting.SETTING_REIMBURSEMENT, DefaultData.SETTING_REIMBURSEMENT)
        set(value) = putBoolean(Setting.SETTING_REIMBURSEMENT, value)

    /** 债务功能开关 - 是否启用借贷记录功能 */
    var featureDebt: Boolean
        get() = getBoolean(Setting.SETTING_DEBT, DefaultData.SETTING_DEBT)
        set(value) = putBoolean(Setting.SETTING_DEBT, value)

    /** 记住资产映射开关 - 自动创建资产映射规则，记住本次账单选择的资产（非AI版本） */
    var autoAssetMapping: Boolean
        get() = getBoolean(Setting.AUTO_ASSET_MAPPING, DefaultData.AUTO_ASSET_MAPPING)
        set(value) = putBoolean(Setting.AUTO_ASSET_MAPPING, value)

    /** 使用AI进行资产映射 - 将账单映射到对应资产账户 */
    var aiAssetMapping: Boolean
        get() = getBoolean(Setting.AI_ASSET_MAPPING, DefaultData.AI_ASSET_MAPPING)
        set(value) = putBoolean(Setting.AI_ASSET_MAPPING, value)

    // -------- 账本配置 --------
    /** 多账本功能开关 - 是否支持多个账本管理 */
    var featureMultiBook: Boolean
        get() = getBoolean(Setting.SETTING_BOOK_MANAGER, DefaultData.SETTING_BOOK_MANAGER)
        set(value) = putBoolean(Setting.SETTING_BOOK_MANAGER, value)

    /** 仅在同时选择一木并启用 MCP 时，使用远端账本及短期识别缓存。 */
    fun usesYiMuLedger() = yimuMcpEnabled && bookApp == "com.wangc.bill"

    // 独立密钥、端点和能力缓存仅随 MMKV 备份，不经 SettingAPI 写入 Room。
    var agentUseCustomModel: Boolean
        get() = getBoolean(Setting.AGENT_USE_CUSTOM_MODEL, DefaultData.AGENT_USE_CUSTOM_MODEL)
        set(value) = putBoolean(Setting.AGENT_USE_CUSTOM_MODEL, value)

    var agentApiProvider: String
        get() = getString(Setting.AGENT_API_PROVIDER, DefaultData.AGENT_API_PROVIDER)
        set(value) = putString(Setting.AGENT_API_PROVIDER, value)

    var agentApiUri: String
        get() = getString(Setting.AGENT_API_URI, DefaultData.AGENT_API_URI)
        set(value) = pref.edit { putString(Setting.AGENT_API_URI, value) }

    var agentApiKey: String
        get() = deviceSecret(Setting.AGENT_API_KEY)
        set(value) = putDeviceSecret(Setting.AGENT_API_KEY, value)

    var agentApiModel: String
        get() = getString(Setting.AGENT_API_MODEL, DefaultData.AGENT_API_MODEL)
        set(value) = putString(Setting.AGENT_API_MODEL, value)

    private fun validAgentTemperature(v: String) = v.takeIf { it.toDoubleOrNull()?.let { n -> n in 0.0..1.5 } == true } ?: DefaultData.AGENT_TEMPERATURE

    var agentTemperature: String
        get() = validAgentTemperature(getString(Setting.AGENT_TEMPERATURE, DefaultData.AGENT_TEMPERATURE))
        set(value) = putString(Setting.AGENT_TEMPERATURE, validAgentTemperature(value))

    var agentThinkingEnabled: Boolean
        get() = getBoolean(Setting.AGENT_THINKING_ENABLED, DefaultData.AGENT_THINKING_ENABLED)
        set(value) = putBoolean(Setting.AGENT_THINKING_ENABLED, value)

    private fun validAgentToolMode(v: String) = v.takeIf { it in setOf("auto", "native", "react") } ?: DefaultData.AGENT_TOOL_MODE

    var agentToolMode: String
        get() = validAgentToolMode(getString(Setting.AGENT_TOOL_MODE, DefaultData.AGENT_TOOL_MODE))
        set(value) = putString(Setting.AGENT_TOOL_MODE, validAgentToolMode(value))

    var agentToolsCapabilityCache: String
        get() = getString(Setting.AGENT_TOOLS_CAPABILITY_CACHE, DefaultData.AGENT_TOOLS_CAPABILITY_CACHE)
        set(value) = pref.edit { putString(Setting.AGENT_TOOLS_CAPABILITY_CACHE, value) }

    var localBillCacheDays: Int
        get() = BillCacheCleaner.retentionDays(getInt(Setting.LOCAL_BILL_CACHE_DAYS, DefaultData.LOCAL_BILL_CACHE_DAYS))
        set(value) = putInt(Setting.LOCAL_BILL_CACHE_DAYS, BillCacheCleaner.retentionDays(value))

    var yimuMcpEnabled: Boolean
        get() = getBoolean(Setting.YIMU_MCP_ENABLED, false)
        set(value) = putBoolean(Setting.YIMU_MCP_ENABLED, value)

    var yimuMcpUrl: String
        get() = getString(Setting.YIMU_MCP_URL, McpHttpClient.DEFAULT_ENDPOINT)
        set(value) = putString(Setting.YIMU_MCP_URL, value)

    // 独立 MMKV 命名空间，随设备保留。禁止写入设置表或 .pk 偏好快照。
    private val mcpSecrets by lazy {
        MMKV.nameSpace(autoApp.noBackupFilesDir.absolutePath).mmkvWithID("yimu_mcp")
    }

    // Device credentials never travel with files/mmkv or the preference snapshot.
    private var checkedLegacyRoom = false
    private val testSecrets = mutableMapOf<String, String>()
    internal fun testSecretKeys() = testSecrets.keys.toSet()

    @Synchronized
    private fun putDeviceSecret(key: String, value: String) {
        check(!BackupGate.closed)
        LogPrivacy.protect(value)
        if (prefOverride == null) {
            check(mcpSecrets.encode(key, value))
            mcpSecrets.sync()
        } else {
            testSecrets[key] = value
        }
        if (pref.contains(key)) {
            pref.edit(commit = true) { remove(key) }
            if (prefOverride == null) mmkv.trim()
        }
    }

    @Synchronized
    private fun deviceSecret(key: String): String {
        check(!BackupGate.closed)
        if (key == Setting.BILL_EXPORT_TOKEN && !checkedLegacyRoom && org.ezbook.server.db.Db.isAvailable()) {
            checkedLegacyRoom = true
            App.launchIO { SettingAPI.clearLocalSecrets() }
        }
        val current = if (prefOverride == null) mcpSecrets.getString(key, null) else testSecrets[key]
        if (!pref.contains(key)) return current.orEmpty().also(LogPrivacy::protect)
        val migrated = current ?: getString(key, "")
        putDeviceSecret(key, migrated)
        return migrated
    }

    internal fun migrateCredentials() {
        val keys = Setting.credentialKeys
        keys.forEach { deviceSecret(it) }
        val old = autoApp.getSharedPreferences(SETTINGS_STORE_ID, MODE_PRIVATE)
        if (keys.any(old::contains)) {
            val edit = old.edit()
            keys.forEach(edit::remove)
            check(edit.commit())
        }
    }

    var yimuMcpToken: String
        get() = deviceSecret(Setting.YIMU_MCP_TOKEN)
        set(value) = putDeviceSecret(Setting.YIMU_MCP_TOKEN, value)

    var yimuMcpLoopbackOnly: Boolean
        get() = getBoolean(Setting.YIMU_MCP_LOOPBACK_ONLY, true)
        set(value) = putBoolean(Setting.YIMU_MCP_LOOPBACK_ONLY, value)

    var yimuMcpSilentWrite: Boolean
        get() = getBoolean(Setting.YIMU_MCP_SILENT_WRITE, true)
        set(value) = putBoolean(Setting.YIMU_MCP_SILENT_WRITE, value)

    var yimuMcpFallbackUri: Boolean
        get() = getBoolean(Setting.YIMU_MCP_FALLBACK_URI, true)
        set(value) = putBoolean(Setting.YIMU_MCP_FALLBACK_URI, value)

    var yimuMcpRefundCategory: String
        get() = getString(Setting.YIMU_MCP_REFUND_CATEGORY, "退款")
        set(value) = putString(Setting.YIMU_MCP_REFUND_CATEGORY, value)

    var yimuMcpRefundTag: String
        get() = getString(Setting.YIMU_MCP_REFUND_TAG, "退款")
        set(value) = putString(Setting.YIMU_MCP_REFUND_TAG, value)

    var yimuSentinelNotify: Boolean
        get() = getBoolean(Setting.YIMU_SENTINEL_NOTIFY, true)
        set(value) = putBoolean(Setting.YIMU_SENTINEL_NOTIFY, value)

    var yimuSentinelPayNotify: Boolean
        get() = getBoolean(Setting.YIMU_SENTINEL_PAY_NOTIFY, false)
        set(value) = putBoolean(Setting.YIMU_SENTINEL_PAY_NOTIFY, value)

    var yimuSyncOnAppOpen: Boolean
        get() = getBoolean(Setting.YIMU_SYNC_ON_APP_OPEN, true)
        set(value) = putBoolean(Setting.YIMU_SYNC_ON_APP_OPEN, value)

    var yimuSyncWorkEnabled: Boolean
        get() = getBoolean(Setting.YIMU_SYNC_WORK_ENABLED, false)
        set(value) = putBoolean(Setting.YIMU_SYNC_WORK_ENABLED, value)

    var yimuSyncWorkHours: Int
        get() = getInt(Setting.YIMU_SYNC_WORK_HOURS, 12)
        set(value) = putInt(Setting.YIMU_SYNC_WORK_HOURS, value)

    var yimuReviewMode: String
        get() = getString(Setting.YIMU_REVIEW_MODE, "suggest")
        set(value) = putString(Setting.YIMU_REVIEW_MODE, value)

    var yimuRefundAiEnabled: Boolean
        get() = getBoolean(Setting.YIMU_REFUND_AI_ENABLED, true)
        set(value) = putBoolean(Setting.YIMU_REFUND_AI_ENABLED, value)

    var yimuRefundStrategy: String
        get() = getString(Setting.YIMU_REFUND_STRATEGY, "strategy_b")
        set(value) = putString(Setting.YIMU_REFUND_STRATEGY, value)

    var yimuRefundDoneTag: String
        get() = getString(Setting.YIMU_REFUND_DONE_TAG, "已退款")
        set(value) = putString(Setting.YIMU_REFUND_DONE_TAG, value)

    var yimuPartialRefundTag: String
        get() = getString(Setting.YIMU_PARTIAL_REFUND_TAG, "部分退款")
        set(value) = putString(Setting.YIMU_PARTIAL_REFUND_TAG, value)

    fun yimuConfig() = YiMuMcpConfig(
        endpoint = yimuMcpUrl, token = yimuMcpToken, enabled = yimuMcpEnabled,
        loopbackOnly = yimuMcpLoopbackOnly, silentWrite = yimuMcpSilentWrite,
        fallbackUri = yimuMcpFallbackUri, refundCategory = yimuMcpRefundCategory, refundTag = yimuMcpRefundTag,
        reviewMode = yimuReviewMode, refundAiEnabled = yimuRefundAiEnabled, refundStrategy = yimuRefundStrategy,
        refundDoneTag = yimuRefundDoneTag, partialRefundTag = yimuPartialRefundTag,
    )

    /** 默认账本名称 - 新建记录时的默认账本 */
    var defaultBook: String
        get() = getString(Setting.DEFAULT_BOOK_NAME, DefaultData.DEFAULT_BOOK_NAME)
        set(value) = putString(Setting.DEFAULT_BOOK_NAME, value)

    // ===================================================================
    // 交互设置 (settings_interaction.xml)
    // ===================================================================

    // -------- 提醒设置 --------
    /** 提醒位置 - top/center/bottom */
    var toastPosition: String
        get() = getString(Setting.TOAST_POSITION, DefaultData.TOAST_POSITION)
        set(value) = putString(Setting.TOAST_POSITION, value)

    /** 成功提示弹窗开关 - 记账成功后是否显示提示 */
    var showSuccessPopup: Boolean
        get() = getBoolean(Setting.SHOW_SUCCESS_POPUP, DefaultData.SHOW_SUCCESS_POPUP)
        set(value) = putBoolean(Setting.SHOW_SUCCESS_POPUP, value)

    /** 重复提示弹窗开关 - 检测到重复记录时是否提示 */
    var showDuplicatedPopup: Boolean
        get() = getBoolean(Setting.SHOW_DUPLICATED_POPUP, DefaultData.SHOW_DUPLICATED_POPUP)
        set(value) = putBoolean(Setting.SHOW_DUPLICATED_POPUP, value)

    // -------- OCR识别 --------
    /**
     * 双击背部传感器触发当前页 OCR（[BackTapOcrTriggerService]），
     * 仅依赖 [CoreService] 是否在运行。存储键仍为 [Setting.OCR_BACK_TAP_TRIGGER]（原「翻转触发」开关位）。
     */
    var ocrBackTapTrigger: Boolean
        get() = getBoolean(Setting.OCR_BACK_TAP_TRIGGER, DefaultData.OCR_BACK_TAP_TRIGGER)
        set(value) = putBoolean(Setting.OCR_BACK_TAP_TRIGGER, value)

    /** 无障碍模式下页面切换时是否自动触发OCR */
    var ocrAccessibilityAutoTrigger: Boolean
        get() = getBoolean(
            Setting.OCR_ACCESSIBILITY_AUTO_TRIGGER,
            DefaultData.OCR_ACCESSIBILITY_AUTO_TRIGGER
        )
        set(value) = putBoolean(Setting.OCR_ACCESSIBILITY_AUTO_TRIGGER, value)

    /** 是否在OCR识别期间显示动画悬浮窗 */
    var ocrShowAnimation: Boolean
        get() = getBoolean(Setting.OCR_SHOW_ANIMATION, DefaultData.OCR_SHOW_ANIMATION)
        set(value) = putBoolean(Setting.OCR_SHOW_ANIMATION, value)

    /** 常驻后台识别：开启时无障碍持续运行；关闭时 OCR 结束后自动停止无障碍 */
    var ocrAccessibilityKeepAlive: Boolean
        get() = getBoolean(
            Setting.OCR_ACCESSIBILITY_KEEP_ALIVE,
            DefaultData.OCR_ACCESSIBILITY_KEEP_ALIVE
        )
        set(value) = putBoolean(Setting.OCR_ACCESSIBILITY_KEEP_ALIVE, value)

    // -------- 弹窗风格 --------
    /** 圆角风格开关 - 是否使用圆角 UI 设计 */
    var uiRoundStyle: Boolean
        get() = getBoolean(Setting.USE_ROUND_STYLE, DefaultData.USE_ROUND_STYLE)
        set(value) = putBoolean(Setting.USE_ROUND_STYLE, value)

    /** 支出是否显示为红色 - true=支出红色/收入绿色，false=支出绿色/收入红色 */
    var isExpenseRed: Boolean
        get() = getBoolean(Setting.IS_EXPENSE_RED, DefaultData.IS_EXPENSE_RED)
        set(value) = putBoolean(Setting.IS_EXPENSE_RED, value)

    /** 收入是否显示向上箭头 - true=收入向上/支出向下，false=收入向下/支出向上 */
    var isIncomeUp: Boolean
        get() = getBoolean(Setting.IS_INCOME_UP, DefaultData.IS_INCOME_UP)
        set(value) = putBoolean(Setting.IS_INCOME_UP, value)

    // -------- 记账小面板 --------
    /** 记账小面板显示位置 - left/right/top */
    var floatGravityPosition: String
        get() = getString(Setting.FLOAT_GRAVITY_POSITION, DefaultData.FLOAT_GRAVITY_POSITION)
        set(value) = putString(Setting.FLOAT_GRAVITY_POSITION, value)

    /** 悬浮窗超时时间 - 自动关闭时间（秒，如 "10"） */
    var floatTimeoutOff: Int
        get() = getInt(Setting.FLOAT_TIMEOUT_OFF, DefaultData.FLOAT_TIMEOUT_OFF)
        set(value) = putInt(Setting.FLOAT_TIMEOUT_OFF, value)

    /** 悬浮窗超时操作 - 超时后的动作（如 "dismiss", "minimize"） */
    var floatTimeoutAction: String
        get() = getString(Setting.FLOAT_TIMEOUT_ACTION, DefaultData.FLOAT_TIMEOUT_ACTION)
        set(value) = putString(Setting.FLOAT_TIMEOUT_ACTION, value)

    /** 悬浮窗点击事件 - 单击悬浮窗的响应动作 */
    var floatClick: String
        get() = getString(Setting.FLOAT_CLICK, DefaultData.FLOAT_CLICK)
        set(value) = putString(Setting.FLOAT_CLICK, value)

    /** 悬浮窗长按事件 - 长按悬浮窗的响应动作 */
    var floatLongClick: String
        get() = getString(Setting.FLOAT_LONG_CLICK, DefaultData.FLOAT_LONG_CLICK)
        set(value) = putString(Setting.FLOAT_LONG_CLICK, value)

    // -------- 记账面板 --------
    /** 删除账单二次确认 - 删除前是否弹出确认 */
    var confirmDeleteBill: Boolean
        get() = getBoolean(Setting.CONFIRM_DELETE_BILL, DefaultData.CONFIRM_DELETE_BILL)
        set(value) = putBoolean(Setting.CONFIRM_DELETE_BILL, value)

    // ===================================================================
    // AI助理 (settings_ai_assistant.xml)
    // ===================================================================

    // -------- AI配置 --------
    /** AI功能可用性总开关 - 控制AI功能是否可用 */
    var featureAiAvailable: Boolean
        get() = getBoolean(Setting.FEATURE_AI_AVAILABLE, DefaultData.FEATURE_AI_AVAILABLE)
        set(value) = putBoolean(Setting.FEATURE_AI_AVAILABLE, value)

    /** 旧版 Provider 名称（兼容用） */
    var apiProvider: String
        get() = getString(Setting.API_PROVIDER, DefaultData.API_PROVIDER)
        set(value) = putString(Setting.API_PROVIDER, value)

    /** 统一 API Key（与核心 SettingUtils.apiKey 对齐） */
    var apiKey: String
        get() = deviceSecret(Setting.API_KEY)
        set(value) {
            putDeviceSecret(Setting.API_KEY, value)
            App.launch { SettingAPI.set(Setting.API_KEY, value) }
        }

    /** 直连 API 地址（与核心 SettingUtils.apiUri 对齐） */
    var apiUri: String
        get() = getString(Setting.API_URI, DefaultData.API_URI)
        set(value) = putString(Setting.API_URI, value)

    /** 直连模型（与核心 SettingUtils.apiModel 对齐） */
    var apiModel: String
        get() = getString(Setting.API_MODEL, DefaultData.API_MODEL)
        set(value) = putString(Setting.API_MODEL, value)

    /** 本地 LLM 模型文件路径（与核心 SettingUtils.aiLocalModelPath 对齐） */
    var localModelPath: String
        get() = getString(Setting.AI_LOCAL_MODEL_PATH, "")
        set(value) = putString(Setting.AI_LOCAL_MODEL_PATH, value)

    // -------- 提示词管理 --------
    /** AI账单识别提示词 - 用户自定义的账单识别提示词 */
    var aiBillRecognitionPrompt: String
        get() = getString(
            Setting.AI_BILL_RECOGNITION_PROMPT,
            DefaultData.AI_BILL_RECOGNITION_PROMPT
        )
        set(value) = putString(Setting.AI_BILL_RECOGNITION_PROMPT, value)

    /** AI资产映射提示词 - 用户自定义的资产映射提示词 */
    var aiAssetMappingPrompt: String
        get() = getString(Setting.AI_ASSET_MAPPING_PROMPT, DefaultData.AI_ASSET_MAPPING_PROMPT)
        set(value) = putString(Setting.AI_ASSET_MAPPING_PROMPT, value)

    /** AI分类识别提示词 - 用户自定义的分类识别提示词 */
    var aiCategoryRecognitionPrompt: String
        get() = getString(
            Setting.AI_CATEGORY_RECOGNITION_PROMPT,
            DefaultData.AI_CATEGORY_RECOGNITION_PROMPT
        )
        set(value) = putString(Setting.AI_CATEGORY_RECOGNITION_PROMPT, value)

    /** AI 总结自定义Prompt - 用户自定义的总结提示词 */
    var aiSummaryPrompt: String
        get() = getString(Setting.AI_SUMMARY_PROMPT, DefaultData.AI_SUMMARY_PROMPT)
        set(value) = putString(Setting.AI_SUMMARY_PROMPT, value)

    // -------- AI功能 --------
    /** 使用AI进行账单总结（月度） - 生成月度财务总结 */
    var aiMonthlySummary: Boolean
        get() = getBoolean(Setting.AI_MONTHLY_SUMMARY, DefaultData.AI_MONTHLY_SUMMARY)
        set(value) = putBoolean(Setting.AI_MONTHLY_SUMMARY, value)

    /** 禁用规则参与匹配开关 - 命中禁用规则时跳过AI识别 */
    var ruleMatchIncludeDisabled: Boolean
        get() = getBoolean(
            Setting.RULE_MATCH_INCLUDE_DISABLED,
            DefaultData.RULE_MATCH_INCLUDE_DISABLED
        )
        set(value) = putBoolean(Setting.RULE_MATCH_INCLUDE_DISABLED, value)

    // ===================================================================
    // 数据管理 (settings_data_management.xml)
    // ===================================================================

    // -------- 自动备份 --------
    /** 自动备份开关 - 是否定期自动备份数据 */
    var autoBackup: Boolean
        get() = getBoolean(Setting.AUTO_BACKUP, DefaultData.AUTO_BACKUP)
        set(value) = putBoolean(Setting.AUTO_BACKUP, value)

    /** 备份保留数量 - 本地和WebDAV备份都保留的文件数量 */
    var backupKeepCount: Int
        get() = getInt(Setting.BACKUP_KEEP_COUNT, DefaultData.BACKUP_KEEP_COUNT)
        set(value) = putInt(Setting.BACKUP_KEEP_COUNT, value)

    // -------- 本地备份 --------
    /** 本地备份路径 */
    var localBackupPath: String
        get() = getString(Setting.LOCAL_BACKUP_PATH, DefaultData.LOCAL_BACKUP_PATH)
        set(value) = putString(Setting.LOCAL_BACKUP_PATH, value)

    // -------- WebDAV备份 --------
    /** WebDAV 服务开关 - 是否启用 WebDAV 同步 */
    var useWebdav: Boolean
        get() = getBoolean(Setting.USE_WEBDAV, DefaultData.USE_WEBDAV)
        set(value) = putBoolean(Setting.USE_WEBDAV, value)

    /**
     * WebDAV 服务器 URL - 完整的 WebDAV 服务器地址
     *
     * 自动迁移逻辑：如果检测到旧的 host+path 配置，自动合并为 URL
     */
    var webdavUrl: String
        get() {
            // 先尝试读取新配置
            val url = getString(Setting.WEBDAV_URL, "").trim()
            if (pref.contains(Setting.WEBDAV_URL)) return url.takeIf(::validWebDAVUrl).orEmpty()

            // 兼容性：如果新配置为空，尝试从旧配置迁移
            val oldHost = runCatching {
                pref.getString("setting_webdav_host", null)
            }.getOrNull()

            val oldPath = runCatching {
                pref.getString("setting_webdav_path", null)
            }.getOrNull()

            if (!oldHost.isNullOrEmpty()) {
                // 自动迁移：合并 host 和 path
                val host = oldHost.trim().trim('/')
                val path = oldPath?.trim('/') ?: ""
                val migratedUrl = if (path.isNotEmpty()) "$host/$path" else host

                if (!validWebDAVUrl(migratedUrl)) return ""
                // 写入新配置
                putString(Setting.WEBDAV_URL, migratedUrl)

                // 清理旧配置
                pref.edit {
                    remove("setting_webdav_host")
                    remove("setting_webdav_path")
                }

                return migratedUrl
            }

            return DefaultData.WEBDAV_URL
        }
        set(value) {
            val url = value.trim()
            putString(Setting.WEBDAV_URL, url.takeIf(::validWebDAVUrl).orEmpty())
        }

    /** WebDAV 用户名 */
    var webdavUser: String
        get() = getString(Setting.WEBDAV_USER, DefaultData.WEBDAV_USER)
        set(value) = putString(Setting.WEBDAV_USER, value)

    /** WebDAV 密码 */
    var webdavPassword: String
        get() = deviceSecret(Setting.WEBDAV_PASSWORD)
        set(value) = putDeviceSecret(Setting.WEBDAV_PASSWORD, value)

    // ===================================================================
    // 系统设置 (settings_system.xml)
    // ===================================================================

    // -------- 外观设置 --------
    /** 系统语言设置 - 应用语言（"SYSTEM" 或具体语言代码） */
    var language: String
        get() = getString(Setting.SYSTEM_LANGUAGE, DefaultData.SYSTEM_LANGUAGE)
        set(value) = putString(Setting.SYSTEM_LANGUAGE, value)

    // 主题相关（colorMode/followSystemAccent/themeColor）已迁移至 ThemeManager

    // -------- 更新设置 --------
    /** 仅兼容旧版备份。定制版不按此值发起应用更新请求。 */
    var autoCheckAppUpdate: Boolean
        get() = getBoolean(Setting.CHECK_APP_UPDATE, DefaultData.CHECK_APP_UPDATE)
        set(value) = putBoolean(Setting.CHECK_APP_UPDATE, value)

    /** 自动检查规则更新开关 */
    var autoCheckRuleUpdate: Boolean
        get() = getBoolean(Setting.CHECK_RULE_UPDATE, DefaultData.CHECK_RULE_UPDATE)
        set(value) = putBoolean(Setting.CHECK_RULE_UPDATE, value)

    /**
     * 更新渠道 - 应用更新来源。
     *
     * 读取时自动迁移历史值：Stable/Beta/beta → stable、Canary/canary → preview。
     */
    var appChannel: String
        get() = when (val channel = getString(Setting.UPDATE_CHANNEL, DefaultData.UPDATE_CHANNEL)) {
            "Stable", "Beta", "beta" -> CHANNEL_STABLE
            "Canary", "canary" -> CHANNEL_PREVIEW
            else -> channel
        }
        set(value) = putString(Setting.UPDATE_CHANNEL, value)

    // -------- 高级功能 --------
    /** 调试模式开关 - 是否启用调试功能和日志 */
    var debugMode: Boolean
        get() = getBoolean(Setting.DEBUG_MODE, BuildConfig.DEBUG)
        set(value) {
            putBoolean(Setting.DEBUG_MODE, value)
        }

    // -------- 后台与保活 --------
    /** 常驻 1px 透明保活悬浮窗开关 - 关闭可消除系统「正在其他应用上方显示」常驻提醒 */
    var keepAliveOverlay: Boolean
        get() = getBoolean(Setting.KEEP_ALIVE_OVERLAY, DefaultData.KEEP_ALIVE_OVERLAY)
        set(value) = putBoolean(Setting.KEEP_ALIVE_OVERLAY, value)

    /** 隐藏后台开关 - 在系统最近任务（多任务卡片）中隐藏本应用 */
    var hideFromRecents: Boolean
        get() = getBoolean(Setting.HIDE_FROM_RECENTS, DefaultData.HIDE_FROM_RECENTS)
        set(value) = putBoolean(Setting.HIDE_FROM_RECENTS, value)

    /** 无前台服务保活模式 - 不常驻 CoreService 前台服务，依靠通知监听、静态短信广播与进程内核心运行 */
    var noForegroundService: Boolean
        get() = getBoolean(Setting.NO_FOREGROUND_SERVICE, DefaultData.NO_FOREGROUND_SERVICE)
        set(value) = putBoolean(Setting.NO_FOREGROUND_SERVICE, value)

    // ===================================================================
    // 其他设置（不在设置页面显示，但需要保留）
    // ===================================================================

    // -------- 自动记账相关（内部使用） --------
    /** 自动记账提示开关 - 是否显示记账成功提示 */
    var showAutoBillTip: Boolean
        get() = getBoolean(Setting.SHOW_AUTO_BILL_TIP, DefaultData.SHOW_AUTO_BILL_TIP)
        set(value) = putBoolean(Setting.SHOW_AUTO_BILL_TIP, value)

    /** 记账提醒开关 - 是否启用记账提醒功能 */
    var settingRemindBook: Boolean
        get() = getBoolean(Setting.SETTING_REMIND_BOOK, DefaultData.SETTING_REMIND_BOOK)
        set(value) = putBoolean(Setting.SETTING_REMIND_BOOK, value)

    /** 记住的页面特征（JSON 数组）- 用于 OCR 精准触发 */
    var pageSignatures: String
        get() = getString(Setting.PAGE_SIGNATURES, "[]")
        set(value) = putString(Setting.PAGE_SIGNATURES, value)

    /** 监听应用白名单 - 允许自动记账的应用包名列表（CSV 格式存储） */
    var appWhiteList: MutableList<String>
        get() = getString(Setting.LISTENER_APP_LIST, DefaultData.APP_FILTER)
            .split(",").filter { it.isNotEmpty() }.toMutableList()
        set(value) = putString(Setting.LISTENER_APP_LIST, value.joinToString(","))

    /** 主动模式开关 - 是否启用主动引导用户记账 */
    var featureLeading: Boolean
        get() = getBoolean(Setting.PROACTIVELY_MODEL, DefaultData.PROACTIVELY_MODEL)
        set(value) = putBoolean(Setting.PROACTIVELY_MODEL, value)

    /** 数据过滤关键字（白名单） - 匹配任一关键词才进入分析流程（每行一个关键词） */
    var dataFilter: String
        get() = getString(Setting.DATA_FILTER, DefaultData.DATA_FILTER)
            .replace(",", "\n")
        set(value) = putString(
            Setting.DATA_FILTER, value.lines()
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
        )

    /** 数据过滤关键字（黑名单） - 匹配白名单后，再排除包含这些关键词的数据（每行一个关键词） */
    var dataFilterBlacklist: String
        get() = getString(Setting.DATA_FILTER_BLACKLIST, DefaultData.DATA_FILTER_BLACKLIST)
            .replace(",", "\n")
        set(value) = putString(
            Setting.DATA_FILTER_BLACKLIST, value.lines()
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
        )

    // -------- 权限设置 --------
    /** 短信过滤规则 - 用于过滤短信内容的正则表达式或关键词 */
    var smsFilter: String
        get() = getString(Setting.SMS_FILTER, DefaultData.SMS_FILTER)
        set(value) = putString(Setting.SMS_FILTER, value)

    // -------- 同步设置 --------
    /** 同步类型 - 数据同步方式（如 "webdav", "local", "none"） */
    var syncType: String
        get() = getString(Setting.SYNC_TYPE, DefaultData.SYNC_TYPE)
        set(value) = putString(Setting.SYNC_TYPE, value)

    /** 最后同步时间 - Unix 时间戳 */
    var lastSyncTime: Long
        get() = getLong(Setting.LAST_SYNC_TIME, DefaultData.LAST_SYNC_TIME)
        set(value) = putLong(Setting.LAST_SYNC_TIME, value)

    /** 最后备份时间 - Unix 时间戳 */
    var lastBackupTime: Long
        get() = getLong(Setting.LAST_BACKUP_TIME, DefaultData.LAST_BACKUP_TIME)
        set(value) = putLong(Setting.LAST_BACKUP_TIME, value)

    // -------- 同步哈希值 --------
    /** 资产数据同步哈希值 - 用于检测数据变更 */
    var hashAsset: String
        get() = getString(Setting.HASH_ASSET, DefaultData.HASH_ASSET)
        set(value) = putString(Setting.HASH_ASSET, value)

    /** 账单数据同步哈希值 */
    var hashBill: String
        get() = getString(Setting.HASH_BILL, DefaultData.HASH_BILL)
        set(value) = putString(Setting.HASH_BILL, value)

    /** 账本数据同步哈希值 */
    var hashBook: String
        get() = getString(Setting.HASH_BOOK, DefaultData.HASH_BOOK)
        set(value) = putString(Setting.HASH_BOOK, value)

    /** 分类数据同步哈希值 */
    var hashCategory: String
        get() = getString(Setting.HASH_CATEGORY, DefaultData.HASH_CATEGORY)
        set(value) = putString(Setting.HASH_CATEGORY, value)

    /** 报销单数据同步哈希值 */
    var hashBaoxiaoBill: String
        get() = getString(Setting.HASH_BAOXIAO_BILL, DefaultData.HASH_BAOXIAO_BILL)
        set(value) = putString(Setting.HASH_BAOXIAO_BILL, value)

    // -------- UI设置（其他） --------
    /** 系统皮肤开关 - 是否跟随系统外观设置 */
    var useSystemSkin: Boolean
        get() = getBoolean(Setting.USE_SYSTEM_SKIN, DefaultData.USE_SYSTEM_SKIN)
        set(value) = putBoolean(Setting.USE_SYSTEM_SKIN, value)

    /** 显示父分类开关 - 分类显示时是否包含父级分类 */
    var categoryShowParent: Boolean
        get() = getBoolean(Setting.CATEGORY_SHOW_PARENT, DefaultData.CATEGORY_SHOW_PARENT)
        set(value) = putBoolean(Setting.CATEGORY_SHOW_PARENT, value)

    // -------- 功能模块开关（其他） --------
    /** 忽略资产开关 - 记账时是否忽略资产变动 */
    var ignoreAsset: Boolean
        get() = getBoolean(Setting.IGNORE_ASSET, DefaultData.IGNORE_ASSET)
        set(value) = putBoolean(Setting.IGNORE_ASSET, value)

    // -------- 系统设置（其他） --------
    /** 隐藏启动图标开关 - 是否在桌面隐藏应用图标 */
    var hideIcon: Boolean
        get() = getBoolean(Setting.HIDE_ICON, DefaultData.HIDE_ICON)
        set(value) {
            putBoolean(Setting.HIDE_ICON, value)
            // 原组件名「com.close.hook.ads.MainActivityLauncher」在清单中不存在（复制自其他项目），
            // 直接切换会抛出 IllegalArgumentException 导致崩溃；清单中补充启动器别名前仅保存设置并安全忽略
            runCatching {
                val component = ComponentName(autoApp.packageName, "net.ankio.auto.$LAUNCHER_ALIAS")
                // 根据设置值确定组件状态：隐藏时禁用，显示时启用
                val status =
                    if (value) PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    else PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                autoApp.packageManager.setComponentEnabledSetting(
                    component,
                    status,
                    PackageManager.DONT_KILL_APP
                )
            }.onFailure { Logger.w("hideIcon: launcher alias unavailable: ${it.message}") }
        }

    /** 引导页进度索引 - 用户完成的引导步骤 */
    var introIndex: Int
        get() = getInt(Setting.INTRO_INDEX, DefaultData.INTRO_INDEX)
        set(value) = putInt(Setting.INTRO_INDEX, value)

    /** 本地实例 ID - 设备唯一标识符 */
    var localID: String
        get() = getString(Setting.LOCAL_ID, DefaultData.LOCAL_ID)
        set(value) = putString(Setting.LOCAL_ID, value)

    /** 访问令牌 - 用于服务端认证的 Token */
    var token: String
        get() = deviceSecret(Setting.TOKEN)
        set(value) = putDeviceSecret(Setting.TOKEN, value)

    // -------- 更新设置（其他） --------
    /** 最后检查更新时间 - Unix 时间戳 */
    var lastUpdateCheckTime: Long
        get() = getLong(Setting.LAST_UPDATE_CHECK_TIME, DefaultData.LAST_UPDATE_CHECK_TIME)
        set(value) = putLong(Setting.LAST_UPDATE_CHECK_TIME, value)

    /** 更新类型设置 - 更新检查方式（如 "auto", "manual"） */
    var checkUpdateType: String
        get() = getString(Setting.CHECK_UPDATE_TYPE, DefaultData.CHECK_UPDATE_TYPE)
        set(value) = putString(Setting.CHECK_UPDATE_TYPE, value)

    /** 规则版本号 - 当前使用的记账规则版本 */
    var ruleVersion: String
        get() = getString(Setting.RULE_VERSION, DefaultData.RULE_VERSION)
        set(value) = putString(Setting.RULE_VERSION, value)

    /** 规则更新时间 - 最后更新规则的时间标识 */
    var ruleUpdate: String
        get() = getString(Setting.RULE_UPDATE_TIME, DefaultData.RULE_UPDATE_TIME)
        set(value) = putString(Setting.RULE_UPDATE_TIME, value)

    // -------- 脚本设置 --------
    /** 通用脚本内容 - 用户自定义的通用处理脚本 */
    var jsCommon: String
        get() = getString(Setting.JS_COMMON, DefaultData.JS_COMMON)
        set(value) = putString(Setting.JS_COMMON, value)

    /** 分类脚本内容 - 用户自定义的分类处理脚本 */
    var jsCategory: String
        get() = getString(Setting.JS_CATEGORY, DefaultData.JS_CATEGORY)
        set(value) = putString(Setting.JS_CATEGORY, value)

    // -------- 其他 --------
    /** 捐赠时间记录 - 用户捐赠的时间戳或标识 */
    var donateTime: String
        get() = getString(Setting.DONATE_TIME, DefaultData.DONATE_TIME)
        set(value) = putString(Setting.DONATE_TIME, value)

    // ======== Canary版本警告设置 ========
    /** 上次警告的Canary版本 - 记录已经显示过警告的版本号 */
    var lastCanaryWarningVersion: String
        get() = getString("canary_warning_version", "")
        set(value) = putString("canary_warning_version", value)

    /** 首页隐私模式 - 是否隐藏首页收支金额 */
    var homePrivacyMode: Boolean
        get() = getBoolean("home_privacy_mode", false)
        set(value) = putBoolean("home_privacy_mode", value)

    /** Side-channel bill export is opt-in and keeps its credential on device. */
    var billExportEnabled: Boolean
        get() = getBoolean("bill_export_enabled", false)
        set(value) = putBoolean("bill_export_enabled", value)

    var billExportUrl: String
        get() = getString("bill_export_url", "")
        set(value) = putString("bill_export_url", value.trim())

    var billExportToken: String
        get() = deviceSecret(Setting.BILL_EXPORT_TOKEN)
        set(value) = putDeviceSecret(Setting.BILL_EXPORT_TOKEN, value.trim())

    /**
     * 是否已通过应用内入口打开过帮助文档（与「关于 → 官网」同一地址）。
     * 为 true 时首页不再弹出阅读文档提醒。
     */
    var helpDocumentationOpened: Boolean
        get() = getBoolean("help_documentation_opened", false)
        set(value) = putBoolean("help_documentation_opened", value)

    // -------- 更新渠道常量 --------
    /** 更新渠道：稳定版 */
    const val CHANNEL_STABLE = "stable"

    /** 更新渠道：预览版 */
    const val CHANNEL_PREVIEW = "preview"

}
