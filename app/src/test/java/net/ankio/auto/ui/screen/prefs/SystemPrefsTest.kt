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

package net.ankio.auto.ui.screen.prefs

import net.ankio.auto.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPrefsTest {
    private val log = mutableListOf<String>()
    private val fx = object : SystemPrefs.Effects {
        override fun applyLocale(tag: String) { log += "locale:$tag" }
        override fun clearDatabase() { log += "clear" }
        override fun applyHideFromRecents(enabled: Boolean) { log += "recents:$enabled" }
        override fun applyKeepAliveOverlay(enabled: Boolean) { log += "overlay:$enabled" }
        override fun applyNoForegroundService(enabled: Boolean) { log += "nofgs:$enabled" }
    }
    private val store = MapPrefStore(mutableMapOf("language" to "SYSTEM"))
    private val c = SystemPrefs.controller(store, fx, languages = { listOf("System" to "SYSTEM", "English" to "en") })

    @Test fun languageAppliesOnlyOnChange() {
        val p = c.find("language") as ChoicePref
        c.choose(p, "SYSTEM")
        assertTrue(log.isEmpty())
        c.choose(p, "en")
        assertEquals(listOf("locale:en"), log)
    }

    @Test fun backgroundAndKeepAliveSwitchesTriggerEffects() {
        c.toggle(c.find("hideFromRecents") as SwitchPref, true)
        c.toggle(c.find("keepAliveOverlay") as SwitchPref, true)
        c.toggle(c.find("noForegroundService") as SwitchPref, true)
        assertTrue(store.bool("hideFromRecents"))
        assertTrue(store.bool("keepAliveOverlay"))
        assertTrue(store.bool("noForegroundService"))
        assertEquals(listOf("recents:true", "overlay:true", "nofgs:true"), log)
    }

    @Test fun upstreamReportRequiresAnIndependentChoiceInRuleSettings() {
        val section = c.sections.single { it.title == R.string.setting_category_update }
        val report = section.items.single { it.key == "enableUpstreamRuleReport" } as SwitchPref
        assertEquals(R.string.setting_enable_upstream_rule_report, report.title)
        assertEquals(R.string.setting_enable_upstream_rule_report_summary, report.summary)
        c.toggle(c.find("autoCheckRuleUpdate") as SwitchPref, true)
        assertFalse(report.get())
        c.toggle(report, true)
        assertTrue(report.get())
        c.toggle(report, false)
        assertFalse(report.get())
        assertTrue(store.bool("autoCheckRuleUpdate"))
        assertTrue(log.isEmpty())
    }

    @Test fun ruleUpdatesStillExcludeApplicationAndChannelControls() {
        assertTrue(runCatching { c.find("autoCheckAppUpdate") }.isFailure)
        assertTrue(c.find("autoCheckRuleUpdate") is SwitchPref)
        assertTrue(runCatching { c.find("appChannel") }.isFailure)
    }

    @Test fun oldThemePrefsRemovedAndClear() {
        listOf("themeColor", "followSystemAccent", "darkTheme", "blackDarkTheme", "sendErrorReport").forEach { k ->
            assertTrue(k, runCatching { c.find(k) }.isFailure)
        }
        c.click(c.find("clearDatabase"))
        assertEquals(listOf("clear"), log)
    }
}
