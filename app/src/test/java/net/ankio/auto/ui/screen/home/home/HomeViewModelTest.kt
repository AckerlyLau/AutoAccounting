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

package net.ankio.auto.ui.screen.home.home

import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.ui.screen.home.home.cards.book.HomeAction
import net.ankio.auto.ui.screen.home.home.cards.book.homeActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class FakeHomeEnv(
    override val appVersion: String = "1.0",
    override var lastCanaryWarningVersion: String = "",
    override var helpDocumentationOpened: Boolean = true,
) : HomeEnv {
    override var debugMode = false
}

class HomeViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun actionsByFeatures() {
        assertEquals(
            listOf(
                HomeAction.DATA, HomeAction.RULES,
                HomeAction.CATEGORY, HomeAction.CATEGORY_MAP, HomeAction.WHITELIST, HomeAction.DATA_FILTER,
            ),
            homeActions(false, false, false),
        )
        val all = homeActions(true, true, true)
        assertEquals(HomeAction.DATA, all.first())
        assertFalse(all.any { it.name == "AI_ASSISTANT" })
        assertEquals(HomeAction.entries.toList(), all)
    }

    @Test fun canaryOnceThenDebugOnSecondary() {
        assertTrue(shouldWarnCanary("2.0-Canary", "1.9"))
        assertFalse(shouldWarnCanary("2.0-Canary", "2.0-Canary"))
        assertFalse(shouldWarnCanary("2.0", ""))
        val env = FakeHomeEnv(appVersion = "2.0-Canary")
        val vm = HomeViewModel(env)
        assertEquals(HomeNotice.Canary, vm.notice)
        assertEquals("2.0-Canary", env.lastCanaryWarningVersion)
        vm.dismiss()
        assertTrue(env.debugMode)
        assertNull(vm.notice)
    }

    @Test fun helpDocQueuedAfterCanaryAndMarksRead() {
        val env = FakeHomeEnv(appVersion = "2.0-Canary", helpDocumentationOpened = false)
        val vm = HomeViewModel(env)
        vm.onResume(); vm.onResume()
        assertFalse(vm.confirm())
        assertEquals(HomeNotice.HelpDoc, vm.notice)
        assertTrue(vm.confirm())
        assertTrue(env.helpDocumentationOpened)
        assertNull(vm.notice)
    }

    @Test fun localStartupHasNoRemoteVersionPrompt() {
        val vm = HomeViewModel(FakeHomeEnv())
        vm.onResume()
        assertNull(vm.notice)
    }
}
