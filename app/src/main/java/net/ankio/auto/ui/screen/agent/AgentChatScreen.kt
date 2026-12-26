package net.ankio.auto.ui.screen.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.BackTopBar
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeLinearProgressIndicator
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange
import java.text.DateFormat
import java.util.Date

private val corner = RoundedCornerShape(18.dp)

@Composable
internal fun AgentChatScreen(vm: AgentChatViewModel, back: () -> Unit, settings: () -> Unit) {
    val color = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val ready = !vm.running && !vm.saving
    if (vm.audits != null) {
        History(vm)
        return
    }
    val scroll = rememberLazyListState()
    val last = vm.turns.lastOrNull()
    LaunchedEffect(last, last?.text, last?.plan) {
        if (last != null) scroll.scrollToItem(vm.turns.lastIndex)
    }
    Column(Modifier.fillMaxSize().imePadding().background(color.surface)) {
        BackTopBar(stringResource(R.string.agent_title), back) {
            ThemeIconButton({ vm.history() }, Modifier.testTag("agent:history"), ready) {
                ThemeIcon(Icons.Outlined.History, stringResource(R.string.agent_history), tint = color.onSurface)
            }
            ThemeIconButton(vm::clear, Modifier.testTag("agent:clear"), !vm.saving) {
                ThemeIcon(R.drawable.menu_icon_clear, stringResource(R.string.agent_clear), tint = color.onSurface)
            }
        }
        Row(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(50))
            .background(color.primaryContainer).clickable(enabled = ready, onClick = settings)
            .testTag("agent:model").padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val source = stringResource(if (vm.custom) R.string.agent_custom else R.string.agent_shared)
            ThemeText("$source  ·  " + vm.model.ifBlank { stringResource(R.string.agent_config) } + "  ›",
                text.footnote1, color.onPrimaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("agent:list"), state = scroll,
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (vm.turns.isEmpty()) item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ThemeText(stringResource(R.string.agent_welcome), text.title3, color.onSurface)
                    ThemeText(stringResource(R.string.agent_privacy), text.body2, color.onSurfaceVariant)
                    listOf(
                        R.string.agent_example_rule, R.string.agent_example_asset,
                        R.string.agent_example_compare, R.string.agent_example_reconcile,
                    ).forEach { example ->
                        val prompt = stringResource(example)
                        ThemeText(prompt, text.body1, color.primary, Modifier.clip(corner).background(color.surfaceContainer)
                            .clickable { vm.input = prompt }.padding(14.dp))
                    }
                }
            }
            items(vm.turns, key = { it.id }) { turn ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ThemeText(turn.question, text.body1, color.onPrimaryContainer, Modifier.align(Alignment.End)
                        .padding(start = 24.dp).background(color.primaryContainer, corner).padding(14.dp))
                    if (turn.thinking.isNotBlank()) {
                        var expanded by remember(turn) { mutableStateOf(false) }
                        ThemeText(stringResource(R.string.agent_reasoning) + if (expanded) "  ▴" else "  ▾",
                            text.footnote1, color.primary, Modifier.testTag("agent:thinking")
                                .clickable { expanded = !expanded }.padding(vertical = 6.dp))
                        if (expanded) ThemeText(turn.thinking, text.body2, color.onSurfaceVariant)
                    }
                    if (turn.text.isNotEmpty()) ThemeText(turn.text, text.body1, color.onSurface)
                    if (turn.error != 0) ThemeText(stringResource(turn.error), text.body2, color.error)
                    if (turn.plan != null) PlanCard(vm, turn)
                }
            }
        }
        if (vm.running || vm.saving) {
            val progress = when (last?.tool) {
                "list_catalog" -> R.string.agent_catalog
                "search_category_rules" -> R.string.agent_rules
                "search_asset_maps", "search_category_maps" -> R.string.agent_maps
                "search_recent_bills" -> R.string.agent_samples
                "query_yimu_stats" -> R.string.agent_stats
                "query_yimu_bills" -> R.string.agent_bills
                "reconcile_ledger" -> R.string.agent_reconcile
                "propose_rule_changes" -> R.string.agent_dry_run
                else -> R.string.loading
            }
            ThemeText(stringResource(progress), text.footnote1, color.primary, Modifier.padding(horizontal = 16.dp))
            ThemeLinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            VoiceInput(ready) { vm.input = (vm.input + it).take(8000) }
            ThemeTextField(vm.input, { vm.input = it.take(8000) }, Modifier.weight(1f).testTag("agent:input"),
                placeholder = stringResource(R.string.agent_placeholder), singleLine = false, maxLines = 4)
            if (vm.running) ThemeSecondaryButton(vm::stop, stringResource(R.string.agent_stop), Modifier.testTag("agent:stop"))
            else ThemePrimaryButton(vm::send, stringResource(R.string.agent_send), Modifier.testTag("agent:send"),
                enabled = ready && vm.input.isNotBlank())
        }
    }
}

@Composable
private fun PlanCard(vm: AgentChatViewModel, turn: ChatTurn) {
    val plan = turn.plan ?: return
    val applied = turn.applied
    val ready = !vm.running && !vm.saving
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    var confirm by remember(turn.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(colors.surfaceContainer, corner).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ThemeText(plan.summary, text.title4, colors.onSurface)
        for (change in plan.changes) {
            val selected = change.id in turn.selected
            if (applied == null || selected) ChangeRow(change, selected, applied == null && ready) {
                turn.selected = if (it) turn.selected + change.id else turn.selected - change.id
            }
        }
        when {
            applied == null -> ThemePrimaryButton({ vm.apply(turn) },
                stringResource(R.string.agent_apply, turn.selected.size),
                Modifier.fillMaxWidth().testTag("agent:apply"), enabled = ready && turn.selected.isNotEmpty())
            turn.undone -> ThemeText(stringResource(R.string.agent_undone), text.body1, colors.onSurfaceVariant,
                Modifier.testTag("agent:undone"))
            else -> {
                ThemeSecondaryButton({ vm.rollback(applied.auditId) }, stringResource(R.string.agent_applied),
                    Modifier.fillMaxWidth().testTag("agent:undo"), enabled = ready)
                if (PrefManager.usesYiMuLedger() && applied.corrections.isNotEmpty()) {
                    ThemeSecondaryButton({ confirm = true }, stringResource(R.string.agent_correct, applied.corrections.size),
                        Modifier.fillMaxWidth().testTag("agent:correct"), enabled = ready)
                }
                if (confirm) {
                    val summary = applied.corrections.take(3).joinToString("\n") { "${it.previous} → ${it.category}" }
                    ConfirmSheet(stringResource(R.string.agent_correct, applied.corrections.size),
                        stringResource(R.string.agent_correct_note) + "\n" + summary,
                        { confirm = false; vm.correct(turn) }, { confirm = false })
                }
            }
        }
        turn.corrected?.let {
            val remaining = turn.applied?.corrections?.size ?: 0
            val status = if (remaining > 0) stringResource(R.string.agent_history_partial, it, remaining)
                else stringResource(R.string.agent_corrected, it)
            ThemeText(status, text.footnote1, colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun ChangeRow(change: PlannedChange, chosen: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val tint = when {
        change.destructive -> colors.semantic.error
        change.before == null -> colors.semantic.success
        else -> colors.semantic.info
    }
    val title = when (change.type) {
        ChangeType.CREATE_CATEGORY_RULE -> R.string.agent_create_rule
        ChangeType.UPDATE_CATEGORY_RULE -> R.string.agent_edit_rule
        ChangeType.TOGGLE_CATEGORY_RULE -> if (change.destructive) R.string.agent_disable_rule else R.string.agent_enable_rule
        ChangeType.REORDER_CATEGORY_RULE -> R.string.agent_sort_rule
        ChangeType.DELETE_CATEGORY_RULE -> R.string.agent_remove_rule
        ChangeType.UPSERT_CATEGORY_MAP -> R.string.agent_category_map
        ChangeType.UPSERT_ASSET_MAP -> R.string.agent_asset_map
        ChangeType.DELETE_CATEGORY_MAP -> R.string.agent_remove_category
        ChangeType.DELETE_ASSET_MAP -> R.string.agent_remove_asset
    }
    Column(Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(12.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ThemeCheckbox(chosen, select, Modifier.testTag("agent:select:${change.id}"), enabled = enabled)
            ThemeText(stringResource(title), text.subtitle, tint.text)
        }
        change.before?.let { ThemeText("−  $it", text.body2, colors.onSurfaceVariant) }
        change.after?.let { ThemeText("+  $it", text.body1, colors.onSurface) }
        val impact = change.impact
        ThemeText(stringResource(R.string.agent_impact, impact.hits, impact.changed, impact.categoryChanges),
            text.footnote1, colors.primary)
        impact.samples.forEach { sample ->
            val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(sample.time))
            ThemeText("$date  ${sample.label}  ${sample.before} → ${sample.after}", text.footnote2, colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun History(vm: AgentChatViewModel) {
    BackHandler { vm.closeHistory() }
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val rows = vm.audits.orEmpty()
    var confirm by remember { mutableStateOf<Long?>(null) }
    Column(Modifier.fillMaxSize().background(colors.surface)) {
        BackTopBar(stringResource(R.string.agent_history), vm::closeHistory)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (rows.isEmpty()) item { ThemeText(stringResource(R.string.agent_no_history), text.body1, colors.onSurfaceVariant) }
            items(rows, key = { it.id }) { row ->
                Column(Modifier.fillMaxWidth().background(colors.surfaceContainer, corner).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var expanded by remember(row.id) { mutableStateOf(false) }
                    ThemeText(row.summary + if (expanded) "  ▴" else "  ▾", text.title4, colors.onSurface,
                        Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 4.dp))
                    if (expanded) remember(row) { vm.details(row) }.forEach {
                        ThemeText(it, text.body2, colors.onSurfaceVariant)
                    }
                    ThemeText(DateFormat.getDateTimeInstance().format(Date(row.appliedAt)), text.body2, colors.onSurfaceVariant)
                    if (row.undone) ThemeText(stringResource(R.string.agent_undone), text.body2, colors.onSurfaceVariant)
                    else ThemeSecondaryButton({ confirm = row.id }, stringResource(R.string.agent_rollback),
                        Modifier.testTag("agent:rollback:${row.id}"), enabled = !vm.saving)
                }
            }
            if (vm.hasMore) item {
                ThemeSecondaryButton({ vm.history(true) }, stringResource(R.string.agent_more), enabled = !vm.saving)
            }
        }
    }
    confirm?.let { id ->
        ConfirmSheet(stringResource(R.string.agent_rollback), stringResource(R.string.agent_undo_note),
            { confirm = null; vm.rollback(id) }, { confirm = null })
    }
}
