package net.ankio.auto.ui.page.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.db.model.McpWriteAuditModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class McpAuditPage : ComposePage() {
    private val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

    private fun title(row: McpWriteAuditModel) = when (row.action) {
        "add_bill" -> getString(R.string.yimu_add_bill)
        "add_bills" -> getString(R.string.yimu_add_bills)
        "add_transfer" -> getString(R.string.yimu_add_transfer)
        "update_bill" -> getString(R.string.yimu_update_bill)
        "set_bill_tags" -> getString(R.string.yimu_set_bill_tags)
        "delete_bill" -> getString(R.string.yimu_delete_bill)
        else -> row.action
    }

    @Composable
    override fun Content() {
        val scope = rememberCoroutineScope()
        var entries by remember { mutableStateOf(emptyList<McpWriteAuditModel>()) }
        var more by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var target by remember { mutableStateOf<McpWriteAuditModel?>(null) }
        suspend fun load() {
            val start = entries
            val rows = YiMuMcpAPI.audits(start.size / 50 + 1)
            entries = start + rows
            more = rows.size == 50
        }
        LaunchedEffect(Unit) { load() }
        ListPage(getString(R.string.yimu_audit), ::navigateUp) {
            val text = AnkioTheme.textStyles
            val colors = AnkioTheme.colorScheme
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)) {
                if (entries.isEmpty()) item {
                    ThemeText(getString(R.string.yimu_empty), text.body1, colors.onSurface)
                }
                items(entries, key = { it.id }) { row ->
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val state = getString(when {
                            row.undone -> R.string.yimu_undone
                            row.remoteBillId.isBlank() -> R.string.yimu_check_write
                            else -> R.string.yimu_written
                        })
                        ThemeText("${title(row)} · $state", text.title2, colors.onSurface)
                        ThemeText(format.format(Instant.ofEpochMilli(row.createdAt)), text.body1, colors.onSurface)
                        if (row.summary.isNotBlank()) ThemeText(row.summary, text.body1, colors.onSurface)
                        listOf(R.string.yimu_before to row.beforeJson, R.string.yimu_after to row.afterJson)
                            .filter { it.second.isNotBlank() }.forEach { (label, detail) ->
                                ThemeText("${getString(label)}\n$detail", text.body1, colors.onSurface)
                            }
                        if (!row.undone && row.writeLogId.isNotEmpty()) {
                            ThemeSecondaryButton({ target = row }, getString(R.string.yimu_undo), enabled = !busy)
                        }
                    }
                }
                if (more) item {
                    ThemeSecondaryButton({
                        busy = true
                        scope.launch { try { load() } finally { busy = false } }
                    }, getString(R.string.yimu_more), enabled = !busy)
                }
            }
        }
        target?.let { row ->
            ConfirmSheet(getString(R.string.yimu_confirm),
                "${title(row)} ${row.summary}\n${getString(R.string.yimu_confirm_note)}",
                onConfirm = {
                    target = null
                    busy = true
                    scope.launch {
                        try {
                            YiMuMcpAPI.undo(PrefManager.yimuConfig(), row.writeLogId)
                            entries = entries.map { if (it.writeLogId == row.writeLogId) it.copy(undone = true) else it }
                            ToastUtils.info(R.string.yimu_undone)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ToastUtils.error(mcpError(e, undo = true))
                        } finally {
                            busy = false
                        }
                    }
                },
                onDismiss = { target = null }, confirmText = getString(R.string.yimu_undo))
        }
    }
}
