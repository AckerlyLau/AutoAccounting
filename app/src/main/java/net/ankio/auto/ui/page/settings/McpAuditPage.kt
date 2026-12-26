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
import org.ezbook.server.ledger.yimu.McpAuditService
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.refund.writeIds
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class AuditPage(
    val rows: List<McpWriteAuditModel>,
    val refunds: Map<String, RefundMatchModel>,
    val hasMore: Boolean,
    val loadedPages: Int,
)

internal suspend fun loadAuditPage(
    page: AuditPage?,
    refresh: Boolean,
    fetch: suspend (Int) -> List<McpWriteAuditModel> = { YiMuMcpAPI.audits(it) },
    matches: suspend () -> List<RefundMatchModel> = { YiMuMcpAPI.refundWrites() },
): AuditPage {
    val start = page?.rows.orEmpty()
    val loaded = page?.loadedPages ?: 0
    val from = if (refresh) 1 else loaded + 1
    val to = if (refresh) maxOf(1, loaded) else from
    val rows = (from..to).flatMap { fetch(it) }
    val refunds = matches().flatMap { match -> match.writeIds().map { it to match } }.toMap()
    val combined = if (refresh) rows else start + rows
    return AuditPage(combined.distinctBy { it.id }, refunds, rows.size == 50 * (to - from + 1), to)
}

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
        var page by remember { mutableStateOf<AuditPage?>(null) }
        var busy by remember { mutableStateOf(false) }
        var target by remember { mutableStateOf<McpWriteAuditModel?>(null) }
        var unlink by remember { mutableStateOf(false) }

        suspend fun load(refresh: Boolean = false) {
            page = loadAuditPage(page, refresh)
        }
        LaunchedEffect(Unit) { load() }
        // 在组合阶段订阅完整快照。首次查询完成前不绘制空列表或单步撤销按钮。
        val snapshot = page
        ListPage(getString(R.string.yimu_audit), ::navigateUp) {
            val text = AnkioTheme.textStyles
            val colors = AnkioTheme.colorScheme
            if (snapshot == null) {
                ThemeText(getString(R.string.loading), text.body1, colors.onSurface)
                return@ListPage
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)) {
                if (snapshot.rows.isEmpty()) item {
                    ThemeText(getString(R.string.yimu_empty), text.body1, colors.onSurface)
                }
                items(snapshot.rows, key = { it.id }) { row ->
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val state = getString(when {
                            row.undone -> R.string.yimu_closed
                            row.remoteBillId.isBlank() -> R.string.yimu_check_write
                            else -> R.string.yimu_written
                        })
                        ThemeText("${title(row)} · $state", text.title2, colors.onSurface)
                        ThemeText(format.format(Instant.ofEpochMilli(row.createdAt)), text.body1, colors.onSurface)
                        // 兼容旧记录，列表只展示操作、状态和时间，不展示自由文本或回滚快照。
                        val refund = snapshot.refunds[row.writeLogId]
                        if (refund != null) {
                            ThemeText(getString(R.string.yimu_refund_steps, refund.refundAmount, refund.writeIds().size),
                                text.body1, colors.onSurface)
                            if (refund.reason.isNotBlank()) ThemeText(refund.reason, text.body1, colors.onSurface)
                            if (refund.status == "failed") ThemeText(refund.errorMessage, text.body1, colors.error)
                        }
                        val needsFinalization = refund != null && refund.status != "undone"
                        if ((!row.undone || needsFinalization) && row.writeLogId.isNotEmpty()) {
                            val manual = (refund?.writeIds() ?: listOf(row.writeLogId))
                                .any(McpAuditService::requiresManualReview)
                            if (!manual) ThemeSecondaryButton({ unlink = false; target = row },
                                getString(if (refund != null) R.string.yimu_undo_refund else R.string.yimu_undo), enabled = !busy)
                            ThemeSecondaryButton({ unlink = true; target = row },
                                getString(R.string.yimu_dismiss), enabled = !busy)
                        }
                    }
                }
                if (snapshot.hasMore) item {
                    ThemeSecondaryButton({
                        busy = true
                        scope.launch { try { load() } finally { busy = false } }
                    }, getString(R.string.yimu_more), enabled = !busy)
                }
            }
        }
        target?.let { row ->
            val refund = snapshot?.refunds?.get(row.writeLogId)
            val dismiss = unlink
            val prompt = when {
                !dismiss -> R.string.yimu_confirm_note
                refund != null -> R.string.yimu_dismiss_refund_note
                else -> R.string.yimu_dismiss_note
            }
            ConfirmSheet(getString(when {
                dismiss -> R.string.yimu_dismiss_confirm
                refund != null -> R.string.yimu_undo_refund
                else -> R.string.yimu_confirm
            }), "${title(row)} ${row.summary}\n${getString(prompt)}",
                onConfirm = {
                    target = null
                    busy = true
                    scope.launch {
                        try {
                            when {
                                dismiss -> YiMuMcpAPI.dismiss(row.writeLogId)
                                refund != null -> YiMuMcpAPI.undoRefundMatch(PrefManager.yimuConfig(), refund.id)
                                else -> YiMuMcpAPI.undo(PrefManager.yimuConfig(), row.writeLogId)
                            }
                            ToastUtils.info(if (dismiss) R.string.yimu_dismissed else R.string.yimu_undone)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ToastUtils.error(mcpError(e, undo = true))
                        } finally {
                            try { load(refresh = true) } finally { busy = false }
                        }
                    }
                },
                onDismiss = { target = null }, confirmText = getString(if (dismiss) R.string.yimu_dismiss_confirm else R.string.yimu_undo))
        }
    }
}
