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

package net.ankio.auto.ui.screen.about

import net.ankio.auto.R
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingEffects : AboutEffects {
    val log = mutableListOf<String>()
    override fun openUrl(url: String) { log += url }
}

class AboutControllerTest {
    private fun entry(key: String) = AboutController.sections.flatMap { it.entries }.single { it.key == key }
    private val fx = RecordingEffects()
    private val controller = AboutController({ "s$it" }, fx)

    @Test fun keysUniqueAndComplete() {
        val sections = AboutController.sections
        assertEquals(listOf(R.string.setting_category_app_info, R.string.setting_category_upstream), sections.map { it.title })
        assertEquals(listOf("openSourceCode", "updateLog", "license"), sections[0].entries.map { it.key })
        assertEquals(listOf("upstreamProject", "upstreamComponents"), sections[1].entries.map { it.key })
        assertEquals(5, sections.flatMap { it.entries }.map { it.key }.toSet().size)
    }

    @Test fun appLinksOpenSourceReleasesAndLicense() {
        listOf("openSourceCode", "updateLog", "license").forEach { controller.onClick(entry(it)) }
        val links = listOf(R.string.setting_open_source_code_url, R.string.setting_update_log_url, R.string.setting_license_url)
        assertEquals(links.map { "s$it" }, fx.log)
    }

    @Test fun bothCreditsOpenOnlyTheUpstreamProject() {
        controller.onClick(entry("upstreamProject"))
        controller.onClick(entry("upstreamComponents"))
        assertEquals(List(2) { "s${R.string.setting_upstream_project_url}" }, fx.log)
    }
}
