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

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.SettingsGroup
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.settings.LocalSettingIcons
import net.ankio.theme.settings.ThemeSettingClick

object AboutTags { fun entry(key: String) = "about_$key" }

@Composable
fun AboutScreen(controller: AboutController, onBack: () -> Unit) {
    ListPage(stringResource(R.string.setting_title_about), onBack) {
        CompositionLocalProvider(LocalSettingIcons provides false) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                AboutHero()
                AboutController.sections.forEach { section ->
                    SettingsGroup(stringResource(section.title), section.entries) { entry, pos ->
                        ThemeSettingClick(
                            title = stringResource(entry.title),
                            summary = stringResource(entry.summary),
                            onClick = { controller.onClick(entry) },
                            startAction = {},
                            position = pos,
                            modifier = Modifier.testTag(AboutTags.entry(entry.key)),
                        )
                    }
                }
            }
        }
    }
}

object AboutHeroTags {
    const val HERO = "about_hero"
    const val ICON = "about_icon"
}

@Composable
private fun AboutHero() {
    val d = AnkioTheme.design
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 20.dp).testTag(AboutHeroTags.HERO),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painterResource(R.drawable.ic_launcher),
            contentDescription = null,
            modifier = Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).testTag(AboutHeroTags.ICON),
        )
        Spacer(Modifier.height(10.dp))
        ThemeText(stringResource(R.string.app_name), d.type.rowTitle.copy(fontSize = 18.sp), d.colors.text)
        ThemeText(BuildConfig.VERSION_NAME, d.type.rowSub, d.colors.muted)
        ThemeText(
            stringResource(R.string.about_fork_notice),
            d.type.pageSubtitle.copy(textAlign = TextAlign.Center),
            d.colors.text,
            Modifier.padding(top = 6.dp),
        )
    }
}
