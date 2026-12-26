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

package net.ankio.auto.ui.screen.bill

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.DesignChip
import net.ankio.auto.ui.screen.common.EmptyHint
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SearchField
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel

object BillTags {
    const val SEARCH = "bill:search"
    const val SYNC = "bill:sync"
    const val BUFFER = "bill:buffer"
    const val CLEAR = "bill:clear"
    fun chip(key: String) = "bill:chip:$key"
}

/** 月份筛选的两种动作 */
enum class TimeFilter { MONTH, ALL }

@Composable
fun BillScreen(
    vm: BillViewModel,
    onBack: (() -> Unit)?,
    onEdit: (BillInfoModel) -> Unit,
    onMore: (BillInfoModel) -> Unit,
    onPickMonth: () -> Unit,
    onSync: () -> Unit,
    prefs: BillRowPrefs = BillRowPrefs(),
    onBuffer: () -> Unit = {},
    onReview: () -> Unit = onBuffer,
    onEditPending: (BillInfoModel) -> Unit = onEdit,
) {
    val colors = AnkioTheme.colorScheme
    ListPage(stringResource(R.string.title_order), onBack, actions = {
        ThemeIconButton(onClick = { if (vm.searching) vm.closeSearch() else vm.openSearch() }, modifier = Modifier.testTag(BillTags.SEARCH)) {
            if (vm.searching) ThemeIcon(Icons.Filled.Close, stringResource(R.string.close), tint = colors.onSurface)
            else ThemeIcon(R.drawable.menu_icon_search, stringResource(R.string.item_search), tint = colors.onSurface)
        }
        ThemeIconButton(onClick = onSync, modifier = Modifier.testTag(BillTags.SYNC)) {
            ThemeIcon(R.drawable.ic_sync2, stringResource(R.string.item_sync), tint = colors.onSurface)
        }
        ThemeIconButton(onClick = onBuffer, modifier = Modifier.testTag(BillTags.BUFFER)) {
            ThemeIcon(Icons.Outlined.Inbox, stringResource(R.string.buffer_title), tint = colors.onSurface)
        }
        if (!vm.bidirectional) ThemeIconButton(onClick = vm::requestClear, modifier = Modifier.testTag(BillTags.CLEAR)) {
            ThemeIcon(R.drawable.menu_icon_clear, stringResource(R.string.item_clear), tint = colors.onSurface)
        }
    }) {
        if (vm.searching) SearchField(vm.keyword, vm::search)
        // 设计稿：胶囊筛选（月份 / 全部时间 + 同步状态）
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            val m = vm.month
            DesignChip(m?.let { monthLabel(it.first, it.second) } ?: stringResource(R.string.filter_time_month), m != null, BillTags.chip("month")) { onPickMonth() }
            DesignChip(stringResource(R.string.filter_time_all), m == null, BillTags.chip("allTime")) { vm.selectAllTime() }
            val states = listOf(
                stringResource(R.string.item_synced) to BillState.Synced,
                stringResource(R.string.item_wait_sync) to BillState.Edited,
                stringResource(R.string.item_wait_edit) to BillState.Wait2Edit,
            )
            if (!vm.bidirectional) states.forEach { (label, st) ->
                DesignChip(label, vm.state == st, BillTags.chip(st.name)) { vm.selectState(if (vm.state == st) null else st) }
            }
        }
        if (vm.degraded || vm.boundedWindow) {
            val warning = AnkioTheme.design.colors.warning
            Row(Modifier.fillMaxWidth().then(if (vm.degraded) Modifier.background(warning.copy(alpha = .16f))
                else Modifier).padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (vm.degraded) ThemeIcon(Icons.Filled.Warning, null, tint = warning)
                ThemeText(stringResource(if (vm.degraded) R.string.yimu_ledger_offline else R.string.yimu_ledger_window),
                    AnkioTheme.textStyles.body2, colors.onSurface, modifier = Modifier.weight(1f))
                if (vm.degraded) CompactActionButton(R.string.yimu_ledger_retry, ActionTone.PRIMARY, "bill.retry") { vm.reload() }
            }
        }
        val groups = vm.groups
        var expanded by remember(vm, vm.pending.isEmpty()) { mutableStateOf(true) }
        if (vm.loaded && groups.isEmpty() && vm.pending.isEmpty()) EmptyHint(
            title = stringResource(R.string.empty_bill_title), hint = stringResource(R.string.empty_bill_hint),
            icon = Icons.Outlined.ReceiptLong,
        )
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (vm.pending.isNotEmpty()) {
                item("pending") {
                    DesignCard {
                        Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).testTag("bill.pending.toggle").clickable { expanded = !expanded }
                                .padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                                ThemeText(stringResource(R.string.buffer_count, vm.pending.size), AnkioTheme.design.type.rowTitle,
                                    colors.onSurface, Modifier.weight(1f))
                                ThemeIcon(if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                                    null, tint = colors.onSurface)
                            }
                            CompactActionButton(R.string.buffer_all, ActionTone.SECONDARY, "bill.pending.all", onClick = onBuffer)
                        }
                    }
                }
                if (expanded) items(vm.pending, key = { "pending_${it.bill.id}" }) { row ->
                    DesignCard { PendingBillRow(row, vm.submitting == null, onEditPending, vm::submit, onReview, prefs) }
                }
            }
            // 设计稿：按日期分组，每天一张卡片，行间细分隔线
            groups.forEach { g ->
                item(key = "h_" + g.date) { BillDayHeaderRow(g.date, g.bills) }
                item(key = "g_" + g.date) {
                    DesignCard {
                        g.bills.forEachIndexed { i, b ->
                            if (i > 0) RowDivider(start = 66.dp)
                            BillRow(b, onClick = {
                                if (vm.canEdit(b)) onEdit(b) else ToastUtils.warn(R.string.buffer_read_only)
                            }, onLongClick = { vm.requestDelete(b) },
                                onMore = if (!vm.bidirectional && b.id > 0) ({ onMore(b) }) else null,
                                prefs = prefs, container = false)
                        }
                    }
                }
            }
        }
    }
    vm.pendingDelete?.let {
        ConfirmSheet(stringResource(R.string.delete_title),
            stringResource(if (vm.deletingRemote) R.string.yimu_remote_only_delete else R.string.delete_bill_message),
            vm::confirmDeletePending, vm::cancelDelete)
    }
    if (vm.confirmClear) {
        ConfirmSheet(stringResource(R.string.delete_data), stringResource(R.string.delete_msg), vm::clearAll, vm::cancelClear)
    }
}
