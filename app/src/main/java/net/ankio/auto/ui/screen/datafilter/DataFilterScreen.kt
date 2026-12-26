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

package net.ankio.auto.ui.screen.datafilter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.BackTopBar
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeTextField

object DataFilterTags {
    const val WHITELIST = "data_filter_whitelist"
    const val BLACKLIST = "data_filter_blacklist"
    const val SAVE = "data_filter_save"
}

@Composable
fun DataFilterScreen(
    viewModel: DataFilterViewModel,
    onBack: () -> Unit,
    onSaved: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        BackTopBar(title = stringResource(R.string.title_data_filter), onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 中文与货币符号使用不同回退字体，统一行高以免滚动区裁切末行。
            val keywordStyle = AnkioTheme.textStyles.main.copy(lineHeight = 26.sp)
            ThemeTextField(
                value = viewModel.whitelist,
                onValueChange = viewModel::onWhitelistChange,
                label = stringResource(R.string.data_filter_whitelist_hint),
                singleLine = false,
                minLines = 3,
                maxLines = 6,
                textStyle = keywordStyle,
                modifier = Modifier.fillMaxWidth().testTag(DataFilterTags.WHITELIST),
            )
            ThemeTextField(
                value = viewModel.blacklist,
                onValueChange = viewModel::onBlacklistChange,
                label = stringResource(R.string.data_filter_blacklist_hint),
                singleLine = false,
                minLines = 3,
                maxLines = 6,
                textStyle = keywordStyle,
                modifier = Modifier.fillMaxWidth().testTag(DataFilterTags.BLACKLIST),
            )
        }
        ThemePrimaryButton(
            onClick = { viewModel.save(); onSaved() },
            text = stringResource(R.string.btn_save),
            modifier = Modifier.fillMaxWidth().padding(16.dp).testTag(DataFilterTags.SAVE),
        )
    }
}
