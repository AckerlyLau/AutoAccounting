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
import com.google.gson.JsonParser
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class YiMuReviewPage : ComposePage() {
    private enum class Action(val label: Int) {
        APPLY(R.string.yimu_apply), DELETE(R.string.yimu_delete_remote), IGNORE(R.string.yimu_ignore)
    }

    private val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

    private fun changes(row: ExternalBillModel): String {
        val patch = JsonParser.parseString(row.suggestedPatchJson).asJsonObject
        val labels = mapOf(
            "category" to R.string.yimu_category, "sub_category" to R.string.yimu_subcategory,
            "account" to R.string.yimu_account, "book" to R.string.yimu_book, "tags" to R.string.yimu_tags,
            "type" to R.string.yimu_type, "time" to R.string.yimu_time, "remark" to R.string.yimu_remark,
            "localBillId" to R.string.yimu_local, "amount" to R.string.yimu_amount,
        )
        return patch.entrySet().joinToString(" · ") { (key, value) ->
            val label = labels[key]?.let { getString(it) }.orEmpty()
            val detail = if (value.isJsonArray) value.asJsonArray.joinToString { it.asString } else value.asString
            "$label ${detail.ifBlank { "—" }}"
        }
    }

    @Composable
    override fun Content() {
        val scope = rememberCoroutineScope()
        var reviews by remember { mutableStateOf<List<ExternalBillModel>?>(null) }
        var busy by remember { mutableStateOf(false) }
        var target by remember { mutableStateOf<Pair<ExternalBillModel, Action>?>(null) }
        LaunchedEffect(Unit) { reviews = YiMuMcpAPI.pendingReviews() }
        val rows = reviews
        ListPage(getString(R.string.yimu_reviews), ::navigateUp) {
            val text = AnkioTheme.textStyles
            val colors = AnkioTheme.colorScheme
            if (rows == null) {
                ThemeText(getString(R.string.loading), text.body1, colors.onSurface)
                return@ListPage
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                if (rows.isEmpty()) item { ThemeText(getString(R.string.yimu_clear), text.body1, colors.onSurface) }
                for ((state, group) in rows.groupBy { it.reviewState }) {
                    val duplicate = state == "duplicate_suspected"
                    val primary = if (duplicate) Action.DELETE else Action.APPLY
                    item { ThemeText(getString(if (duplicate) R.string.yimu_collision else R.string.yimu_suggestions),
                        text.title2, colors.onSurface) }
                    items(group, key = { it.id }) { row ->
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ThemeText("${format.format(Instant.ofEpochMilli(row.time))} · ${row.money}", text.title2, colors.onSurface)
                            val current = listOf(row.type, row.bookName, row.category, row.subCategory, row.account,
                                row.remark, JsonParser.parseString(row.tagsJson).asJsonArray.joinToString { it.asString })
                                .filter(String::isNotBlank).joinToString(" · ")
                            ThemeText(getString(R.string.yimu_original, current), text.body1, colors.onSurface)
                            ThemeText(getString(if (duplicate) R.string.yimu_compare else R.string.yimu_patch, changes(row)),
                                text.body1, colors.onSurface)
                            for (action in listOf(primary, Action.IGNORE)) {
                                ThemeSecondaryButton({ target = row to action }, getString(action.label), enabled = !busy)
                            }
                        }
                    }
                }
            }
        }
        target?.let { (row, action) ->
            val detail = if (action == Action.DELETE) getString(R.string.yimu_delete_note) else changes(row)
            ConfirmSheet(getString(action.label), "${row.money} · ${row.remark}\n$detail",
                onDismiss = { target = null }, onConfirm = {
                    target = null
                    busy = true
                    scope.launch {
                        try {
                            when (action) {
                                Action.APPLY -> YiMuMcpAPI.applyReview(PrefManager.yimuConfig(), row.id)
                                Action.IGNORE -> YiMuMcpAPI.ignoreReview(row.id)
                                Action.DELETE -> YiMuMcpAPI.deleteDuplicateRemote(PrefManager.yimuConfig(), row.id)
                            }
                            ToastUtils.info(R.string.yimu_processed)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val refused = action == Action.DELETE && (e as? McpException)?.kind == McpException.Kind.TOOL
                            ToastUtils.error(if (refused) R.string.yimu_delete_refused else mcpError(e))
                        } finally {
                            busy = false
                            reviews = YiMuMcpAPI.pendingReviews()
                        }
                    }
                }, confirmText = getString(action.label))
        }
    }
}
