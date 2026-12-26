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

package net.ankio.auto.ui.screen.common

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeText

internal enum class ActionTone { PRIMARY, SECONDARY, DANGER }

@Composable
internal fun CompactActionButton(
    @StringRes label: Int,
    tone: ActionTone,
    tag: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val d = AnkioTheme.design
    val (background, text) = when (tone) {
        ActionTone.PRIMARY -> d.colors.accent to d.colors.onAccent
        ActionTone.SECONDARY -> d.colors.accentSoft to d.colors.accent
        ActionTone.DANGER -> d.colors.dangerSoft to d.colors.danger
    }
    Box(
        Modifier.testTag(tag).alpha(if (enabled) 1f else .5f)
            .clip(RoundedCornerShape(10.dp)).background(background)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .sizeIn(minWidth = 48.dp, minHeight = 40.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        ThemeText(stringResource(label), d.type.rowSub.copy(fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center), text)
    }
}

/** 整颗按钮换行，留出相邻触控区域的间距。 */
@Composable
internal fun ActionRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}
