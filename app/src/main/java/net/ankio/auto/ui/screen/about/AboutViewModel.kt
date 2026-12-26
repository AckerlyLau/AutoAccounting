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

import androidx.annotation.StringRes
import net.ankio.auto.R

data class AboutEntry(
    val key: String,
    @param:StringRes val title: Int,
    @param:StringRes val url: Int,
    @param:StringRes val summary: Int = url,
)

data class AboutSection(@param:StringRes val title: Int, val entries: List<AboutEntry>)

fun interface AboutEffects {
    fun openUrl(url: String)
}

class AboutController(private val str: (Int) -> String, private val fx: AboutEffects) {
    fun onClick(entry: AboutEntry) = fx.openUrl(str(entry.url))

    companion object {
        val sections = listOf(
            AboutSection(R.string.setting_category_app_info, listOf(
                AboutEntry("openSourceCode", R.string.setting_open_source_code, R.string.setting_open_source_code_url),
                AboutEntry("updateLog", R.string.setting_update_log, R.string.setting_update_log_url),
                AboutEntry("license", R.string.setting_license, R.string.setting_license_url, R.string.setting_license_summary),
            )),
            AboutSection(R.string.setting_category_upstream, listOf(
                AboutEntry(
                    "upstreamProject", R.string.setting_upstream_project,
                    R.string.setting_upstream_project_url, R.string.setting_upstream_project_summary,
                ),
                AboutEntry(
                    "upstreamComponents", R.string.setting_upstream_components,
                    R.string.setting_upstream_project_url, R.string.setting_upstream_components_summary,
                ),
            )),
        )
    }
}
