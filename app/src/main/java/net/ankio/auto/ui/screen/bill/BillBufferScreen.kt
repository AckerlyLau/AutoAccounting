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
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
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
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionRow
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.DesignChip
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.DuplicateResolution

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
private fun EntryBody(
    entry: BufferEntry,
    prefs: BillRowPrefs,
    duplicate: Boolean = false,
    rowTag: String = BillRowTags.row(entry.displayBill.id),
    selection: (@Composable () -> Unit)? = null,
) {
    val d = AnkioTheme.design
    Row(
        Modifier.padding(horizontal = d.dimens.cardPadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        selection?.invoke()
        EntryStatus(entry, duplicate)
    }
    RowDivider(0.dp)
    BillRow(entry.displayBill, prefs = prefs, container = false, detailed = true, rowTag = rowTag)
    if (!entry.actionable) return
    val error = entry is BufferEntry.Local && entry.bill.syncError.isNotBlank()
    val message = when {
        error -> entry.displayBill.syncError
        entry is BufferEntry.CategoryReview && entry.suggestedPatch.changes.isNotEmpty() ->
            stringResource(R.string.yimu_patch, entry.suggestedPatch.changes.joinToString(" · "))
        else -> return
    }
    RowDivider(0.dp)
    ThemeText(message, d.type.rowSub, if (error) d.colors.warning else d.colors.accent,
        Modifier.fillMaxWidth().padding(horizontal = d.dimens.cardPadding, vertical = 8.dp)
            .background(if (error) d.colors.warningSoft else d.colors.accentSoft, RoundedCornerShape(10.dp))
            .testTag("buffer:notice:${entry.key}").padding(horizontal = 12.dp, vertical = 8.dp))
}

@Composable
private fun CardActions(content: @Composable () -> Unit) {
    RowDivider(0.dp)
    ActionRow(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), content)
}

@Composable
internal fun PendingBillRow(
    row: PendingBill, enabled: Boolean, edit: (BillInfoModel) -> Unit, submit: (BillInfoModel) -> Unit,
    review: () -> Unit, prefs: BillRowPrefs,
) {
    val bill = row.bill
    EntryBody(BufferEntry.Local(bill), prefs, row.duplicate, BillRowTags.pending(bill.id))
    CardActions {
        CompactActionButton(R.string.edit, ActionTone.SECONDARY, "bill.edit:${bill.id}", enabled) { edit(bill) }
        if (row.duplicate) CompactActionButton(R.string.buffer_review, ActionTone.PRIMARY, "bill.review:${bill.id}", onClick = review)
        else CompactActionButton(submitLabel(bill), ActionTone.PRIMARY, "bill.submit:${bill.id}", enabled) { submit(bill) }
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
    val prefs = BillRowPrefs()
    ListPage(stringResource(R.string.buffer_title), onBack, actions = {
        ThemeIconButton(onClick = actions::data, modifier = Modifier.testTag("buffer:data")) {
            ThemeIcon(Icons.Outlined.Description, stringResource(R.string.buffer_data), tint = AnkioTheme.colorScheme.onSurface)
        }
        Box(Modifier.padding(end = 8.dp)) {
            CompactActionButton(if (vm.multi) R.string.cancel else R.string.buffer_select,
                ActionTone.SECONDARY, "buffer:multi", !vm.busy, vm::toggleMulti)
        }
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
            if (vm.failed) ActionRow(Modifier.padding(horizontal = 16.dp)) {
                CompactActionButton(R.string.yimu_ledger_retry, ActionTone.PRIMARY, "buffer:retry", onClick = vm::reload)
            }
            if (vm.multi) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val count = vm.selectable.size
                CompactActionButton(if (vm.selected.size == count && count > 0) R.string.cancel_select_all else R.string.select_all,
                    ActionTone.SECONDARY, "buffer:all", count > 0 && !vm.busy, vm::toggleAll)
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
                        EntryBody(row, prefs) {
                            if (vm.multi && row.actionable) {
                                ThemeCheckbox(row.key in vm.selected, { vm.toggle(row) },
                                    Modifier.testTag("buffer:select:${row.key}"), enabled = !vm.busy)
                            }
                        }
                        if (!vm.multi && !vm.busy) EntryActions(row, actions, { vm.process(listOf(row)) },
                            { if (row is BufferEntry.Local) discard = listOf(row) else vm.process(listOf(row), reject = true) },
                            { if (row is BufferEntry.DuplicateReview) compare = row })
                    }
                }
            }
            if (vm.busy) ThemeText(stringResource(R.string.buffer_processing), d.type.rowSub, d.colors.muted, Modifier.padding(16.dp))
            else if (vm.multi) {
                val chosen = vm.chosen
                RowDivider(0.dp)
                ActionRow(Modifier.background(d.colors.card).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    CompactActionButton(R.string.buffer_recommend, ActionTone.PRIMARY, "buffer:recommend", chosen.isNotEmpty()) { approve(chosen) }
                    CompactActionButton(R.string.buffer_approve, ActionTone.SECONDARY, "buffer:approve", chosen.isNotEmpty()) { approve(chosen) }
                    CompactActionButton(R.string.buffer_reject, ActionTone.DANGER, "buffer:reject", chosen.isNotEmpty()) { discard = chosen }
                }
            }
        }
    }
    if (discard.isNotEmpty()) ConfirmSheet(stringResource(R.string.delete_title), stringResource(R.string.buffer_discard),
        onConfirm = { vm.process(discard, reject = true); discard = emptyList() }, onDismiss = { discard = emptyList() })
    if (confirmRemote.isNotEmpty()) ConfirmSheet(stringResource(R.string.buffer_duplicate), stringResource(R.string.buffer_duplicate_synced),
        onConfirm = { vm.process(confirmRemote); confirmRemote = emptyList() }, onDismiss = { confirmRemote = emptyList() })
    compare?.let { row ->
        CompareSheet(row, prefs, onDismiss = { compare = null }, onResolve = {
            compare = null
            vm.process(listOf(row), resolution = it)
        }, onSource = { actions.source(BufferEntry.Local(it)) })
    }
}

@Composable
private fun EntryActions(row: BufferEntry, actions: BufferActions, accept: () -> Unit, reject: () -> Unit, compare: () -> Unit) {
    val key = row.key
    CardActions {
        val sourceLabel = if (row.actionable) R.string.buffer_source else R.string.buffer_action_source
        CompactActionButton(sourceLabel, ActionTone.SECONDARY, "buffer:source:$key") { actions.source(row) }
        when {
            !row.actionable -> {
                if (row.appDataId > 0) {
                    CompactActionButton(R.string.btn_test_rule, ActionTone.SECONDARY, "buffer:test:$key") { actions.test(row) }
                    CompactActionButton(R.string.btn_create_rule, ActionTone.SECONDARY, "buffer:create:$key") { actions.create(row) }
                }
                CompactActionButton(R.string.title_mapping, ActionTone.SECONDARY, "buffer:mapping:$key", onClick = actions::mapping)
                CompactActionButton(R.string.buffer_action_assistant, ActionTone.SECONDARY, "buffer:agent:$key", onClick = actions::assistant)
            }
            row is BufferEntry.Local -> {
                CompactActionButton(R.string.edit, ActionTone.SECONDARY, "buffer:edit:$key") { actions.edit(row.bill) }
                CompactActionButton(submitLabel(row.bill), ActionTone.PRIMARY, "buffer:submit:$key", onClick = accept)
                CompactActionButton(R.string.delete, ActionTone.DANGER, "buffer:delete:$key", onClick = reject)
            }
            row is BufferEntry.CategoryReview -> {
                CompactActionButton(R.string.yimu_apply, ActionTone.PRIMARY, "buffer:apply:$key", onClick = accept)
                CompactActionButton(R.string.yimu_ignore, ActionTone.DANGER, "buffer:ignore:$key", onClick = reject)
            }
            else -> CompactActionButton(R.string.buffer_compare, ActionTone.PRIMARY, "buffer:compare:$key", onClick = compare)
        }
    }
}

@Composable
private fun CompareSheet(
    row: BufferEntry.DuplicateReview, prefs: BillRowPrefs, onDismiss: () -> Unit,
    onResolve: (DuplicateResolution) -> Unit, onSource: (BillInfoModel) -> Unit,
) {
    val d = AnkioTheme.design
    val local = row.local
    ThemeBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ThemeText(stringResource(R.string.buffer_compare), d.type.rowTitle, d.colors.text)
            @Composable fun side(label: Int, bill: BillInfoModel, recommended: Boolean, tag: String) {
                val outline = if (recommended) Modifier.border(1.dp, d.colors.accent, RoundedCornerShape(d.dimens.cardRadius)) else Modifier
                DesignCard(Modifier.testTag(tag).then(outline)) {
                    FlowRow(Modifier.padding(horizontal = d.dimens.cardPadding, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        ThemeText(stringResource(label), d.type.rowTitle, d.colors.text)
                        if (recommended) StatusTag(stringResource(R.string.buffer_best), d.colors.accent, d.colors.accentSoft)
                    }
                    RowDivider(0.dp)
                    BillRow(bill, prefs = prefs, container = false, detailed = true)
                }
            }
            val localBest = row.recommendation == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
            side(R.string.buffer_remote, row.displayBill, !localBest, "buffer:compare:remote")
            if (local != null) {
                side(R.string.buffer_local, local, localBest, "buffer:compare:local")
                if (local.state == BillState.Synced) {
                    ThemeText(stringResource(R.string.buffer_duplicate_synced), d.type.rowSub, d.colors.warning)
                }
                CompactActionButton(R.string.buffer_source, ActionTone.SECONDARY, "buffer:localSource") { onSource(local) }
            }
            RowDivider(0.dp)
            for (choice in DuplicateResolution.entries) {
                val title = when (choice) {
                    DuplicateResolution.KEEP_REMOTE -> R.string.buffer_keep_remote
                    DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> R.string.buffer_keep_local
                    DuplicateResolution.KEEP_BOTH -> R.string.buffer_keep_both
                }
                val recommended = choice == row.recommendation
                val modifier = Modifier.fillMaxWidth().testTag("buffer:resolve:$choice").semantics { selected = recommended }
                val enabled = local != null || choice == DuplicateResolution.KEEP_REMOTE
                if (recommended) ThemePrimaryButton({ onResolve(choice) }, stringResource(title), modifier, enabled)
                else ThemeSecondaryButton({ onResolve(choice) }, stringResource(title), modifier, enabled)
            }
        }
    }
}
