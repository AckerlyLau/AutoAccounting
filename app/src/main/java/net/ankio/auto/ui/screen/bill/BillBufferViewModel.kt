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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParser
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.App
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.autoApp
import net.ankio.auto.service.BillNotification
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.yimu.toDisplayBill
import org.ezbook.server.tools.runCatchingExceptCancel

enum class BufferFilter(val label: Int) {
    ALL(R.string.data_filter_all), PENDING_REVIEW(R.string.buffer_reviews),
    UNCOMMITTED(R.string.buffer_uncommitted), COMMITTED(R.string.buffer_committed),
}

enum class BufferStatus(val label: Int) {
    UNCOMMITTED(R.string.buffer_waiting), FAILED(R.string.buffer_retry_pending), COMMITTED(R.string.buffer_committed),
    CATEGORY(R.string.buffer_category), DUPLICATE(R.string.buffer_duplicate),
    APPLIED(R.string.buffer_applied), IGNORED(R.string.buffer_ignored),
}

data class ReviewPatch(
    val localBillId: Long = 0,
    val appDataId: Long = 0,
    val recommended: String = "",
    val changes: List<String> = emptyList(),
)

/** 只展示业务字段，保留旧版没有来源编号的复核。 */
internal fun ExternalBillModel.reviewPatch(): ReviewPatch? = runCatching {
    val patch = JsonParser.parseString(suggestedPatchJson).asJsonObject
    fun id(name: String) = patch[name]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull() ?: 0L
    ReviewPatch(
        id("localBillId"), id("appDataId"), patch["recommended"]?.asString.orEmpty(),
        buildList {
            fun change(before: String, after: String?) {
                if (!after.isNullOrBlank() && before != after) add(if (before.isBlank()) after else "$before → $after")
            }
            fun categoryPath(parent: String, child: String) =
                listOf(parent, child).filter(String::isNotBlank).joinToString(" - ")
            change(bookName, patch["book"]?.asString)
            change(categoryPath(category, subCategory),
                categoryPath(patch["category"]?.asString ?: category, patch["sub_category"]?.asString ?: subCategory))
            change(account, patch["account"]?.asString)
            change(type, patch["type"]?.asString)
            patch["tags"]?.asJsonArray?.forEach { add("+ ${it.asString}") }
        },
    )
}.getOrNull()

sealed class BufferEntry(
    val key: String, val displayBill: BillInfoModel, val appDataId: Long, val status: BufferStatus,
) {
    val time get() = displayBill.time
    val filter get() = when (status) {
        BufferStatus.UNCOMMITTED, BufferStatus.FAILED -> BufferFilter.UNCOMMITTED
        BufferStatus.DUPLICATE, BufferStatus.CATEGORY -> BufferFilter.PENDING_REVIEW
        else -> BufferFilter.COMMITTED
    }
    val actionable get() = filter != BufferFilter.COMMITTED

    class Local(val bill: BillInfoModel) : BufferEntry("local:${bill.id}", bill, bill.appDataId, when (bill.state) {
        BillState.Synced -> BufferStatus.COMMITTED
        BillState.Wait2Edit -> BufferStatus.UNCOMMITTED
        BillState.Edited -> BufferStatus.FAILED
    })

    class CategoryReview(val external: ExternalBillModel, val suggestedPatch: ReviewPatch) :
        BufferEntry("review:${external.id}", external.toDisplayBill(), suggestedPatch.appDataId, when (external.reviewState) {
            "ignored" -> BufferStatus.IGNORED
            "applied" -> BufferStatus.APPLIED
            else -> BufferStatus.CATEGORY
        })

    class DuplicateReview(
        val external: ExternalBillModel, val local: BillInfoModel?, val recommendedSide: String, sourceId: Long,
    ) : BufferEntry("review:${external.id}", external.toDisplayBill(), sourceId, BufferStatus.DUPLICATE) {
        val recommendation get() = if (local != null && recommendedSide == "local")
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL else DuplicateResolution.KEEP_REMOTE
    }
}

internal suspend fun loadBuffer(since: Long): List<BufferEntry> {
    val locals = BillAPI.bufferBills(since).associateBy { it.id }
    val folded = mutableSetOf<Long>()
    val entries = mutableListOf<BufferEntry>()
    for (row in YiMuMcpAPI.bufferReviews(since)) {
        val patch = row.reviewPatch() ?: ReviewPatch()
        if (row.reviewState == "duplicate_suspected") {
            val id = patch.localBillId
            val local = locals[id] ?: if (id > 0) BillAPI.get(id) else null
            if (local != null) folded += id
            val remoteInfo = row.toDedupCandidate()
            val localInfo = local?.toDedupCandidate(PrefManager.baseCurrency)
            val side = when {
                local == null -> "remote"
                remoteInfo != null && localInfo != null -> DuplicateDetector.recommendSide(remoteInfo, localInfo)
                else -> patch.recommended
            }
            entries += BufferEntry.DuplicateReview(row, local, side, patch.appDataId)
        } else entries += BufferEntry.CategoryReview(row, patch)
    }
    locals.values.filterNot { it.id in folded }.mapTo(entries) { BufferEntry.Local(it) }
    return entries.sortedByDescending { it.time }
}

class BillBufferViewModel(initialFilter: BufferFilter = BufferFilter.ALL) : ViewModel() {
    var days by mutableStateOf(PrefManager.localBillCacheDays); private set
    var filter by mutableStateOf(initialFilter); private set
    var entries by mutableStateOf(emptyList<BufferEntry>()); private set
    var multi by mutableStateOf(false); private set
    var selected by mutableStateOf(emptySet<String>()); private set
    var busy by mutableStateOf(false); private set
    var failed by mutableStateOf(false); private set
    private var loading: Job? = null
    val visible get() = entries.filter { filter == BufferFilter.ALL || it.filter == filter }
    val selectable get() = visible.filter { it.actionable }
    val chosen get() = selectable.filter { it.key in selected }

    fun reload() {
        if (busy) return
        loading?.cancel()
        days = PrefManager.localBillCacheDays
        loading = viewModelScope.launch {
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days.toLong())
            val result = runCatchingExceptCancel { withContext(Dispatchers.IO) { loadBuffer(cutoff) } }
            ensureActive()
            failed = result.isFailure
            entries = result.getOrDefault(emptyList())
            selected = selected.intersect(selectable.map { it.key }.toSet())
            // 完整查询包含跨保留期的全部待复核项。折叠的本地草稿仍要按真实同步队列核对。
            if (result.isSuccess) {
                if (entries.none { it.filter == BufferFilter.PENDING_REVIEW }) BillNotification.cancelReview(autoApp)
                BillNotification.cancelPendingSyncIfEmpty(autoApp)
            }
        }
    }

    fun setRetention(value: Int) {
        if (busy || days == value) return
        PrefManager.localBillCacheDays = value
        App.pruneBillCache()
        reload()
    }

    fun show(value: BufferFilter) {
        if (busy) return
        filter = value
        selected = emptySet()
    }

    fun toggleMulti() {
        if (busy) return
        multi = !multi
        selected = emptySet()
    }

    fun toggle(row: BufferEntry) {
        if (busy || !multi || !row.actionable) return
        selected = if (row.key in selected) selected - row.key else selected + row.key
    }

    fun toggleAll() {
        if (busy || !multi) return
        val keys = selectable.map { it.key }.toSet()
        selected = if (selected == keys) emptySet() else keys
    }

    /** 单笔和批量共用一条执行路径。只处理用户确认时可操作的记录，逐笔保留失败项。 */
    fun process(
        rows: List<BufferEntry>, reject: Boolean = false, resolution: DuplicateResolution? = null,
    ) {
        if (busy) return
        val current = entries.toHashSet()
        val targets = rows.filter { it.actionable && it in current }.distinctBy { it.key }
        if (targets.isEmpty()) return
        busy = true
        loading?.cancel()
        viewModelScope.launch {
            try {
                var failedResult: LedgerSyncResult? = null
                for (entry in targets) {
                    val result = runCatchingExceptCancel { apply(entry, reject, resolution) }
                        .getOrElse { LedgerSyncResult(false) }
                    if (!result.success) failedResult = result
                }
                failedResult?.let {
                    if (targets.size == 1 && it.reason.isNotBlank()) ToastUtils.warn(it.reason)
                    else ToastUtils.warn(R.string.buffer_action_failed)
                }
                selected = emptySet()
                multi = false
            } finally {
                busy = false
                reload()
            }
        }
    }

    private suspend fun apply(entry: BufferEntry, reject: Boolean, resolution: DuplicateResolution?): LedgerSyncResult {
        return when (entry) {
            is BufferEntry.Local -> if (reject) LedgerSyncResult(BillAPI.removeIfCurrent(entry.bill))
                else BillTool.syncBill(entry.bill.copy())
            is BufferEntry.CategoryReview -> {
                if (reject) YiMuMcpAPI.ignoreReview(entry.external.id)
                else {
                    if (!PrefManager.usesYiMuLedger()) return LedgerSyncResult(false)
                    YiMuMcpAPI.applyReview(PrefManager.yimuConfig(), entry.external.id)
                }
                LedgerSyncResult(true)
            }
            is BufferEntry.DuplicateReview -> AppAdapterManager.resolveDuplicate(
                entry.external.id, if (reject) DuplicateResolution.KEEP_REMOTE else resolution ?: entry.recommendation,
            )
        }
    }
}
