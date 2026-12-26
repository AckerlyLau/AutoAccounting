package net.ankio.auto.utils

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.R
import net.ankio.auto.ui.screen.prefs.ChoicePref
import net.ankio.auto.ui.screen.prefs.InteractionPrefs
import net.ankio.auto.ui.screen.prefs.SystemPrefs
import org.ezbook.server.constant.Setting
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Method
import java.util.Locale

/**
 * 逐个设置项写入非默认值再读回：发现 getter/setter 键或类型不一致（复制粘贴错误），
 * 以及多个设置项误用同一个键。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PrefManagerTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs by lazy { app.getSharedPreferences("pref_test", Context.MODE_PRIVATE) }

    @Before fun inject() {
        prefs.edit().clear().commit()
        PrefManager.useForTest(prefs)
    }

    @After fun reset() = PrefManager.useForTest(null)

    private data class Prop(val name: String, val getter: Method, val setter: Method)

    private fun props(): List<Prop> {
        val methods = PrefManager::class.java.declaredMethods.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }
        return methods.filter { it.name.startsWith("set") && it.parameterCount == 1 }.mapNotNull { s ->
            val base = s.name.removePrefix("set")
            val g = methods.firstOrNull { (it.name == "get$base" || it.name == "is$base") && it.parameterCount == 0 }
                ?: return@mapNotNull null
            val t = s.parameterTypes[0]
            if (t != Boolean::class.javaPrimitiveType && t != Int::class.javaPrimitiveType &&
                t != Long::class.javaPrimitiveType && t != String::class.java) return@mapNotNull null
            Prop(base, g, s)
        }
    }

    private fun next(p: Prop, current: Any?): Any = when (p.setter.parameterTypes[0]) {
        Boolean::class.javaPrimitiveType -> !(current as Boolean)
        Int::class.javaPrimitiveType -> if (p.name == "LocalBillCacheDays") 7 else (current as Int) + 7
        Long::class.javaPrimitiveType -> (current as Long) + 11L
        else -> when (p.name) {
            "WebdavUrl" -> "https://example.org/dav"
            "AgentTemperature" -> "1.1"
            "AgentToolMode" -> "react"
            "ToastStyle" -> "overlay"
            else -> "v_${p.name}"
        }
    }

    @Test fun everySettingRoundTripsAndUsesItsOwnKey() {
        val all = props()
        assertTrue("应发现大量设置项，实际 ${all.size}", all.size > 40)
        val mismatched = mutableListOf<String>()
        val keyOwners = mutableMapOf<String, MutableList<String>>()
        for (p in all) {
            val before = prefs.all.keys + PrefManager.testSecretKeys()
            val value = next(p, p.getter.invoke(PrefManager))
            p.setter.invoke(PrefManager, value)
            if (p.getter.invoke(PrefManager) != value) mismatched += p.name
            (prefs.all.keys + PrefManager.testSecretKeys() - before).forEach { keyOwners.getOrPut(it) { mutableListOf() } += p.name }
            // 再次写入同值时没有新键，说明该项复用了已有键
            if ((prefs.all.keys + PrefManager.testSecretKeys() - before).isEmpty()) keyOwners.getOrPut("<reused by ${p.name}>") { mutableListOf() } += p.name
        }
        assertEquals("getter/setter 不一致的设置项", emptyList<String>(), mismatched)
        val reused = keyOwners.keys.filter { it.startsWith("<reused") }
        assertEquals("与其他设置项共用存储键的设置项", emptyList<String>(), reused)
    }

    @Test fun upstreamReportsAreOptInEvenWithRuleDownloadsEnabled() {
        val store = SystemPrefs.store()
        assertTrue(store.bool("autoCheckRuleUpdate"))
        assertEquals(false, store.bool("enableUpstreamRuleReport"))
        assertEquals(false, prefs.contains(Setting.ENABLE_UPSTREAM_RULE_REPORT))
        store.setBool("enableUpstreamRuleReport", true)
        assertTrue(prefs.getBoolean(Setting.ENABLE_UPSTREAM_RULE_REPORT, false))
        PrefManager.useForTest(prefs)
        assertTrue(PrefManager.enableUpstreamRuleReport)
        store.setBool("enableUpstreamRuleReport", false)
        assertEquals(false, PrefManager.enableUpstreamRuleReport)
        assertTrue(store.bool("autoCheckRuleUpdate"))
    }

    @Test fun notificationPreferencesKeepLegacyFlagsAndPersistIndependently() {
        assertEquals("system", PrefManager.toastStyle)
        assertTrue(PrefManager.showSuccessPopup)
        assertTrue(PrefManager.billResultNotification)
        assertTrue(PrefManager.billAttentionNotification)

        prefs.edit()
            .putBoolean("setting_show_success_popup", false)
            .putBoolean("show_duplicated_popup", false)
            .putString("setting_toast_position", "top")
            .commit()
        val store = InteractionPrefs.store()
        assertEquals(false, store.bool("showSuccessPopup"))
        assertEquals(false, store.bool("showDuplicatedPopup"))
        assertEquals("top", store.str("toastPosition"))
        assertTrue(store.bool("billResultNotification"))
        assertTrue(store.bool("billAttentionNotification"))
        store.setStr("toastStyle", "overlay")
        store.setBool("billResultNotification", false)
        assertTrue(store.bool("billAttentionNotification"))
        store.setBool("billAttentionNotification", false)
        assertEquals("overlay", prefs.getString("setting_toast_style", null))
        assertEquals(false, prefs.getBoolean("setting_bill_result_notification", true))
        assertEquals(false, prefs.getBoolean("setting_bill_attention_notification", true))

        PrefManager.useForTest(prefs)
        assertEquals("overlay", PrefManager.toastStyle)
        assertEquals("top", PrefManager.toastPosition)
        assertEquals(false, PrefManager.billResultNotification)
        assertEquals(false, PrefManager.billAttentionNotification)
        PrefManager.showSuccessPopup = true
        assertEquals(false, PrefManager.billResultNotification)
    }

    @Test fun localizedBubbleChoicesStoreTheSameStyleValues() {
        val controller = InteractionPrefs.controller(InteractionPrefs.store(), {}, {})
        val pref = controller.find("toastStyle") as ChoicePref
        for (locale in listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE)) {
            val context = app.createConfigurationContext(Configuration().apply { setLocale(locale) })
            val options = pref.options(context)
            assertEquals(listOf(
                context.getString(R.string.toast_style_system) to "system",
                context.getString(R.string.toast_style_overlay) to "overlay",
            ), options)
            for ((_, value) in options) {
                controller.choose(pref, value)
                assertEquals(value, prefs.getString(Setting.TOAST_STYLE, null))
            }
        }
    }

    @Test fun unknownToastStylesAlwaysUseTheSystemDefault() {
        prefs.edit().putString(Setting.TOAST_STYLE, "future").commit()
        assertEquals("system", PrefManager.toastStyle)
        prefs.edit().putBoolean(Setting.TOAST_STYLE, true).commit()
        assertEquals("system", PrefManager.toastStyle)
        PrefManager.toastStyle = "overlay"
        PrefManager.toastStyle = "unknown"
        assertEquals("system", PrefManager.toastStyle)
        assertEquals("system", prefs.getString(Setting.TOAST_STYLE, null))
    }

    @Test fun independentAgentDefaultsAndBounds() {
        assertEquals(false, PrefManager.agentUseCustomModel)
        assertEquals(true, PrefManager.agentThinkingEnabled)
        assertEquals("", PrefManager.agentApiKey)
        PrefManager.agentTemperature = "NaN"
        PrefManager.agentToolMode = "other"
        assertEquals("auto", PrefManager.agentToolMode)
        assertEquals("0.2", PrefManager.agentTemperature)
    }

    @Test fun assistantBudgetPersistsAsIntsAndRecoversInvalidOrRestoredValues() {
        with(PrefManager) {
            assertEquals(128000, agentContextLength)
            assertEquals(8192, agentMaxOutputTokens)
            assertEquals(85, agentCompactThreshold)
            saveAgentBudget(2_000_000, 1_999_999, 95)
            assertEquals(2_000_000, prefs.getInt(Setting.AGENT_CONTEXT_LENGTH, -1))
            assertEquals(1_999_999, prefs.getInt(Setting.AGENT_MAX_OUTPUT_TOKENS, -1))
            assertEquals(95, prefs.getInt(Setting.AGENT_COMPACT_THRESHOLD, -1))

            agentContextLength = 4096
            assertEquals(0, agentMaxOutputTokens)
            agentMaxOutputTokens = 4095
            agentCompactThreshold = 50
            useForTest(prefs)
            assertEquals(4096, agentContextLength)
            assertEquals(4095, agentMaxOutputTokens)
            assertEquals(50, agentCompactThreshold)
            agentMaxOutputTokens = 4096
            assertEquals(0, agentMaxOutputTokens)

            prefs.edit().putInt(Setting.AGENT_CONTEXT_LENGTH, 4095)
                .putInt(Setting.AGENT_MAX_OUTPUT_TOKENS, -1)
                .putString(Setting.AGENT_COMPACT_THRESHOLD, "85%").commit()
            assertEquals(128000, agentContextLength)
            assertEquals(0, agentMaxOutputTokens)
            assertEquals(85, agentCompactThreshold)
        }
    }

    @Test fun defaultsAreReturnedWhenUnset() {
        // 每个设置项在未写入时都能读取（不抛异常），类型错误的旧值回退到默认值
        props().forEach { it.getter.invoke(PrefManager) }
        prefs.edit().putString(org.ezbook.server.constant.Setting.SETTING_BASE_CURRENCY, "USD").commit()
        assertEquals("USD", PrefManager.baseCurrency)
        PrefManager.selectedCurrencies = "CNY, ,USD"
        assertEquals(setOf("CNY", " ", "USD").filter { it.isNotBlank() }.toSet(), PrefManager.getSelectedCurrencySet())
    }

    @Test fun cacheDaysAcceptOnlySevenOrThirtyEvenAfterRestoringAnOldPreference() {
        assertEquals(30, PrefManager.localBillCacheDays)
        PrefManager.localBillCacheDays = 7
        assertEquals(7, PrefManager.localBillCacheDays)
        PrefManager.localBillCacheDays = -1
        assertEquals(30, PrefManager.localBillCacheDays)
        prefs.edit().putInt("setting_local_bill_cache_days", 14).commit()
        assertEquals(30, PrefManager.localBillCacheDays)
    }

    @Test fun appChannelDefaultsAndMigratesLegacyValues() {
        assertEquals(PrefManager.CHANNEL_STABLE, PrefManager.appChannel)
        prefs.edit().putString(org.ezbook.server.constant.Setting.UPDATE_CHANNEL, "Stable").commit()
        assertEquals(PrefManager.CHANNEL_STABLE, PrefManager.appChannel)
        prefs.edit().putString(org.ezbook.server.constant.Setting.UPDATE_CHANNEL, "beta").commit()
        assertEquals(PrefManager.CHANNEL_STABLE, PrefManager.appChannel)
        prefs.edit().putString(org.ezbook.server.constant.Setting.UPDATE_CHANNEL, "canary").commit()
        assertEquals(PrefManager.CHANNEL_PREVIEW, PrefManager.appChannel)
        prefs.edit().putString(org.ezbook.server.constant.Setting.UPDATE_CHANNEL, "preview").commit()
        assertEquals(PrefManager.CHANNEL_PREVIEW, PrefManager.appChannel)
    }
}
