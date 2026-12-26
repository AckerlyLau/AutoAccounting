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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.DesignChip
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.auto.utils.BillTool
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution

private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
private fun whenRecorded(time: Long) = timestamp.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))
private fun details(vararg values: String) = values.filter { it.isNotBlank() }.distinct().joinToString(" · ")

private fun amount(value: Double, direction: BillType?): String {
    val sign = when (direction) {
        BillType.Income -> "+"
        BillType.Expend -> "−"
        BillType.Transfer -> "⇄ "
        else -> ""
    }
    return sign + BillTool.formatAmount(value)
}

internal fun BillInfoModel.bufferSummary(): String = listOf(
    details(amount(money, BillTool.getType(type)), currency, cateName, shopName, shopItem),
    details(whenRecorded(time), bookName, accountNameFrom, accountNameTo),
    details(remark, tags, channel, ruleName),
).filter { it.isNotBlank() }.joinToString("\n")

internal fun ExternalBillModel.bufferSummary(): String {
    val tags = runCatching { JsonParser.parseString(tagsJson).asJsonArray.joinToString { it.asString } }.getOrDefault("")
    val direction = when (type) {
        "income" -> BillType.Income
        "expense" -> BillType.Expend
        "transfer" -> BillType.Transfer
        else -> null
    }
    return listOf(
        details(amount(money, direction), category, subCategory),
        details(whenRecorded(time), bookName, account, toAccount),
        details(remark, tags),
    ).filter { it.isNotBlank() }.joinToString("\n")
}

@Composable
internal fun BufferAction(label: Int, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    val d = AnkioTheme.design
    ThemeText(stringResource(label), d.type.rowSub, if (enabled) d.colors.accent else d.colors.muted,
        Modifier.testTag(tag).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 8.dp, vertical = 12.dp))
}

@Composable
private fun EntryStatus(entry: BufferEntry, duplicate: Boolean = false) {
    val colors = AnkioTheme.design.colors
    val failed = entry is BufferEntry.Local && entry.actionable && entry.bill.syncError.isNotBlank()
    val label = when {
        duplicate -> R.string.buffer_duplicate
        failed -> R.string.buffer_failed
        else -> entry.status.label
    }
    val tint = when {
        failed && !duplicate -> colors.warning
        entry.actionable -> colors.accent
        else -> colors.muted
    }
    StatusTag(stringResource(label), tint, tint.copy(alpha = .12f))
}

@Composable
private fun LocalDetails(row: BufferEntry.Local) {
    val d = AnkioTheme.design
    ThemeText(row.bill.bufferSummary(), d.type.rowSub, d.colors.text)
    if (row.actionable && row.bill.syncError.isNotBlank()) {
        ThemeText(row.bill.syncError, d.type.rowSub, d.colors.warning)
    }
}

@Composable
internal fun PendingBillRow(
    row: PendingBill, enabled: Boolean, edit: (BillInfoModel) -> Unit, submit: (BillInfoModel) -> Unit, review: () -> Unit,
) {
    val bill = row.bill
    val local = BufferEntry.Local(bill)
    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        EntryStatus(local, row.duplicate)
        LocalDetails(local)
        FlowRow {
            if (row.duplicate) BufferAction(R.string.buffer_review, "bill.review:${bill.id}", onClick = review)
            else BufferAction(submitLabel(bill), "bill.submit:${bill.id}", enabled) { submit(bill) }
            BufferAction(R.string.edit, "bill.edit:${bill.id}", enabled) { edit(bill) }
        }
    }
}

private fun submitLabel(bill: BillInfoModel) =
    if (bill.state == BillState.Wait2Edit) R.string.buffer_submit else R.string.yimu_ledger_retry

interface BufferActions {
    fun data()
    fun edit(bill: BillInfoModel)
    fun source(entry: BufferEntry)
    fun test(entry: BufferEntry)
    fun create(entry: BufferEntry)
    fun mapping()
    fun assistant()
}

@Composable
fun BillBufferScreen(vm: BillBufferViewModel, actions: BufferActions, onBack: () -> Unit) {
    var discard by remember { mutableStateOf(emptyList<BufferEntry>()) }
    var confirmRemote by remember { mutableStateOf(emptyList<BufferEntry>()) }
    fun approve(chosen: List<BufferEntry>) {
        if (chosen.any { it is BufferEntry.DuplicateReview && it.local?.state == BillState.Synced &&
                it.recommendation == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL }) {
            confirmRemote = chosen
        } else vm.process(chosen)
    }
    var compare by remember { mutableStateOf<BufferEntry.DuplicateReview?>(null) }
    val d = AnkioTheme.design
    ListPage(stringResource(R.string.buffer_title), onBack, actions = {
        ThemeIconButton(onClick = actions::data, modifier = Modifier.testTag("buffer:data")) {
            ThemeIcon(R.drawable.data_filter, stringResource(R.string.buffer_data), tint = d.colors.accent)
        }
        BufferAction(if (vm.multi) R.string.cancel else R.string.buffer_select, "buffer:multi", !vm.busy, vm::toggleMulti)
    }) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                ThemeText(stringResource(R.string.buffer_retention), d.type.rowSub, d.colors.muted, Modifier.weight(1f))
                DesignChip(stringResource(R.string.yimu_days, vm.days), true, "buffer:days") {
                    vm.setRetention(if (vm.days == 7) 30 else 7)
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (value in BufferFilter.entries) {
                    DesignChip(stringResource(value.label), vm.filter == value, "buffer:filter:$value") { vm.show(value) }
                }
            }
            val rows = vm.visible
            if (vm.failed) BufferAction(R.string.yimu_ledger_retry, "buffer:retry", onClick = vm::reload)
            if (vm.multi) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                val count = vm.selectable.size
                BufferAction(if (vm.selected.size == count && count > 0) R.string.cancel_select_all else R.string.select_all,
                    "buffer:all", count > 0 && !vm.busy, vm::toggleAll)
                ThemeText(stringResource(R.string.buffer_selected, vm.selected.size), d.type.rowSub, d.colors.muted)
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (rows.isEmpty() && !vm.failed) item {
                    ThemeText(stringResource(R.string.empty_title_default), d.type.rowSub, d.colors.muted)
                }
                items(rows, key = { it.key }) { row ->
                    val clickable = when {
                        vm.busy -> null
                        vm.multi && row.actionable -> ({ vm.toggle(row) })
                        !vm.multi && row is BufferEntry.DuplicateReview -> ({ compare = row })
                        else -> null
                    }
                    DesignCard(Modifier.testTag("buffer:${row.key}"), onClick = clickable) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (vm.multi && row.actionable) ThemeCheckbox(row.key in vm.selected, { vm.toggle(row) },
                                    Modifier.testTag("buffer:select:${row.key}"))
                                EntryStatus(row)
                            }
                            when (row) {
                                is BufferEntry.Local -> LocalDetails(row)
                                is BufferEntry.CategoryReview -> {
                                    ThemeText(row.external.bufferSummary(), d.type.rowSub, d.colors.text)
                                    if (row.actionable) ThemeText(stringResource(R.string.yimu_patch,
                                        row.suggestedPatch.changes.joinToString(" · ")), d.type.rowSub, d.colors.accent)
                                }
                                is BufferEntry.DuplicateReview -> ThemeText(row.external.bufferSummary(), d.type.rowSub, d.colors.text)
                            }
                            if (!vm.multi && !vm.busy) EntryActions(row, actions, { vm.process(listOf(row)) },
                                { if (row is BufferEntry.Local) discard = listOf(row) else vm.process(listOf(row), reject = true) },
                                { if (row is BufferEntry.DuplicateReview) compare = row })
                        }
                    }
                }
            }
            if (vm.busy) ThemeText(stringResource(R.string.buffer_processing), d.type.rowSub, d.colors.muted, Modifier.padding(16.dp))
            else if (vm.multi) {
                val chosen = vm.chosen
                FlowRow(Modifier.fillMaxWidth().background(d.colors.card).padding(horizontal = 6.dp)) {
                    BufferAction(R.string.buffer_recommend, "buffer:recommend", chosen.isNotEmpty()) { approve(chosen) }
                    BufferAction(R.string.buffer_approve, "buffer:approve", chosen.isNotEmpty()) { approve(chosen) }
                    BufferAction(R.string.buffer_reject, "buffer:reject", chosen.isNotEmpty()) { discard = chosen }
                }
            }
        }
    }
    if (discard.isNotEmpty()) ConfirmSheet(stringResource(R.string.delete_title), stringResource(R.string.buffer_discard),
        onConfirm = { vm.process(discard, reject = true); discard = emptyList() }, onDismiss = { discard = emptyList() })
    if (confirmRemote.isNotEmpty()) ConfirmSheet(stringResource(R.string.buffer_duplicate), stringResource(R.string.buffer_duplicate_synced),
        onConfirm = { vm.process(confirmRemote); confirmRemote = emptyList() }, onDismiss = { confirmRemote = emptyList() })
    compare?.let { row ->
        CompareSheet(row, onDismiss = { compare = null }, onResolve = {
            compare = null
            vm.process(listOf(row), resolution = it)
        }, onSource = { actions.source(BufferEntry.Local(it)) })
    }
}

@Composable
private fun EntryActions(row: BufferEntry, actions: BufferActions, accept: () -> Unit, reject: () -> Unit, compare: () -> Unit) {
    val key = row.key
    FlowRow {
        BufferAction(R.string.buffer_source, "buffer:source:$key") { actions.source(row) }
        when {
            !row.actionable -> {
                if (row.appDataId > 0) {
                    BufferAction(R.string.btn_test_rule, "buffer:test:$key") { actions.test(row) }
                    BufferAction(R.string.btn_create_rule, "buffer:create:$key") { actions.create(row) }
                }
                BufferAction(R.string.title_mapping, "buffer:mapping:$key", onClick = actions::mapping)
                BufferAction(R.string.agent_title, "buffer:agent:$key", onClick = actions::assistant)
            }
            row is BufferEntry.Local -> {
                BufferAction(R.string.edit, "buffer:edit:$key") { actions.edit(row.bill) }
                BufferAction(submitLabel(row.bill), "buffer:submit:$key", onClick = accept)
                BufferAction(R.string.delete, "buffer:delete:$key", onClick = reject)
            }
            row is BufferEntry.CategoryReview -> {
                BufferAction(R.string.yimu_apply, "buffer:apply:$key", onClick = accept)
                BufferAction(R.string.yimu_ignore, "buffer:ignore:$key", onClick = reject)
            }
            else -> BufferAction(R.string.buffer_compare, "buffer:compare:$key", onClick = compare)
        }
    }
}

@Composable
private fun CompareSheet(
    row: BufferEntry.DuplicateReview, onDismiss: () -> Unit,
    onResolve: (DuplicateResolution) -> Unit, onSource: (BillInfoModel) -> Unit,
) {
    val d = AnkioTheme.design
    val local = row.local
    ThemeBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ThemeText(stringResource(R.string.buffer_compare), d.type.rowTitle, d.colors.text)
            @Composable fun side(label: Int, text: String, recommended: Boolean) {
                val title = stringResource(label) + if (recommended) " · " + stringResource(R.string.buffer_best) else ""
                Column(Modifier.fillMaxWidth().background(if (recommended) d.colors.accentSoft else d.colors.bg).padding(12.dp)) {
                    ThemeText(title, d.type.rowTitle, if (recommended) d.colors.accent else d.colors.muted)
                    ThemeText(text, d.type.rowSub, d.colors.text)
                }
            }
            side(R.string.buffer_remote, row.external.bufferSummary(), row.recommendedSide != "local")
            if (local != null) {
                side(R.string.buffer_local, local.bufferSummary(), row.recommendedSide == "local")
                if (local.state == BillState.Synced) {
                    ThemeText(stringResource(R.string.buffer_duplicate_synced), d.type.rowSub, d.colors.warning)
                }
                BufferAction(R.string.buffer_source, "buffer:localSource") { onSource(local) }
            }
            for (choice in DuplicateResolution.entries) {
                val title = when (choice) {
                    DuplicateResolution.KEEP_REMOTE -> R.string.buffer_keep_remote
                    DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> R.string.buffer_keep_local
                    DuplicateResolution.KEEP_BOTH -> R.string.buffer_keep_both
                }
                val recommended = choice == row.recommendation
                ThemeSecondaryButton({ onResolve(choice) }, stringResource(title),
                    Modifier.fillMaxWidth().testTag("buffer:resolve:$choice").semantics { selected = recommended }.then(
                        if (recommended) Modifier.background(d.colors.accentSoft) else Modifier),
                    enabled = local != null || choice == DuplicateResolution.KEEP_REMOTE)
            }
        }
    }
}
