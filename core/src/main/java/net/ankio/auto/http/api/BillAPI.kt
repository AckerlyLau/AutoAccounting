/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package net.ankio.auto.http.api

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.ui.models.OrderGroup
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.analysis.StatisticsService
import org.ezbook.server.tools.roundAmount
import org.ezbook.server.tools.runCatchingExceptCancel
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

object BillAPI {
    private val dao get() = Db.get().billInfoDao()
    private val defaultStates = listOf(BillState.Edited.name, BillState.Synced.name, BillState.Wait2Edit.name)

    /** 严格区分空结果和导出失败，避免以空数据覆盖已有导出。 */
    suspend fun exportList(
        state: BillState, startTime: Long, endTime: Long
    ): Result<List<BillInfoModel>> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            require(startTime < endTime) { "state/start/end 参数无效" }
            dao.exportByStateAndTimeRange(state, startTime, endTime)
        }
    }

    /** 保存和同步使用同一份金额精度，防止与 Room 回读结果产生伪差异。 */
    fun snapshot(bill: BillInfoModel): BillInfoModel =
        bill.copy(money = bill.money.roundAmount(), fee = bill.fee.roundAmount())

    suspend fun put(billInfoModel: BillInfoModel): Long = coreCall(0L) {
        if (billInfoModel.id < 0) return@coreCall 0L
        val bill = snapshot(billInfoModel)
        val db = Db.get()
        val id = db.withTransaction {
            val bills = db.billInfoDao()
            if (bills.queryId(bill.id) == null) bills.insert(bill) else {
                bills.update(bill)
                bill.id
            }
        }
        BillExportSignal.notifyCommitted()
        id
    }

    suspend fun remove(id: Long) = coreCall(Unit) {
        if (id <= 0) return@coreCall
        val db = Db.get()
        db.withTransaction {
            db.billInfoDao().deleteId(id)
            db.billInfoDao().deleteGroup(id)
        }
    }

    /** 删除远端期间用户可能重新编辑，只有弹窗确认的原版本可以被一起删除。 */
    suspend fun removeIfCurrent(expected: BillInfoModel): Boolean = coreCall(false) {
        val db = Db.get()
        db.withTransaction {
            val bills = db.billInfoDao()
            if (bills.queryId(expected.id) != expected) return@withTransaction false
            bills.deleteId(expected.id)
            bills.deleteGroup(expected.id)
            true
        }
    }

    suspend fun get(id: Long): BillInfoModel? = coreCall(null) { dao.queryId(id) }

    private fun monthBounds(year: Int, month: Int): Pair<Long, Long> {
        val calendar = Calendar.getInstance().apply {
            set(year, month - 1, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = calendar.timeInMillis
        calendar.add(Calendar.MONTH, 1)
        return start to calendar.timeInMillis
    }

    suspend fun listGrouped(
        type: MutableList<String>, year: Int? = null, month: Int? = null, keyword: String = ""
    ): List<OrderGroup> = coreCall(emptyList()) {
        val states = type.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { defaultStates }
        // 区间 DAO 包含结束毫秒。按月查询只取到次月零点前一毫秒。
        val (start, end) = if (year != null && month != null) {
            val (first, next) = monthBounds(year, month)
            first to next - 1L
        } else 0L to Long.MAX_VALUE
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        dao.getBillsByTimeRange(start, end).asSequence()
            .filter { it.groupId == -1L && it.state.name in states }
            .filter {
                keyword.isEmpty() ||
                    it.shopName.contains(keyword, ignoreCase = true) ||
                    it.shopItem.contains(keyword, ignoreCase = true) ||
                    it.remark.contains(keyword, ignoreCase = true) ||
                    it.cateName.contains(keyword, ignoreCase = true) ||
                    it.tags.contains(keyword, ignoreCase = true) ||
                    it.accountNameFrom.contains(keyword, ignoreCase = true) ||
                    it.accountNameTo.contains(keyword, ignoreCase = true)
            }
            .sortedByDescending { it.time }
            .groupBy { format.format(it.time) }
            .map { (date, bills) -> OrderGroup(date, bills) }
    }

    suspend fun sync(): List<BillInfoModel> = coreCall(emptyList()) { dao.queryNoSync() }

    /** 显式提交待编辑账单时先加入待同步队列，便于被系统限制的 URI 在前台重试。 */
    suspend fun queueForSync(expected: BillInfoModel): Boolean =
        expected.state == BillState.Wait2Edit && transitionIfCurrent(expected, BillState.Edited)

    /** 仅确认实际发出的那一版。回执到达时账单可能已被删除、合并或重新编辑。 */
    suspend fun confirmSync(expected: BillInfoModel): Boolean =
        expected.state == BillState.Edited && transitionIfCurrent(expected, BillState.Synced)

    private suspend fun transitionIfCurrent(expected: BillInfoModel, next: BillState): Boolean = coreCall(false) {
        val db = Db.get()
        val committed = db.withTransaction {
            val bills = db.billInfoDao()
            if (expected.groupId != -1L || bills.queryId(expected.id) != expected) return@withTransaction false
            bills.updateStatus(expected.id, next)
            true
        }
        if (committed) BillExportSignal.notifyCommitted()
        committed
    }

    suspend fun status(id: Long, sync: Boolean) = coreCall(Unit) {
        dao.updateStatus(id, if (sync) BillState.Synced else BillState.Edited)
        BillExportSignal.notifyCommitted()
    }

    suspend fun getBillByGroup(id: Long): List<BillInfoModel> = coreCall(emptyList()) { dao.queryGroup(id) }
    suspend fun clear() = coreCall(Unit) { dao.clear() }
    suspend fun edit(): List<BillInfoModel> = coreCall(emptyList()) { dao.loadWaitEdit() }
    suspend fun unGroup(id: Long) = coreCall(Unit) { dao.unGroup(id) }

    suspend fun range(startTime: Long = 0L, endTime: Long = System.currentTimeMillis()): List<BillInfoModel> =
        coreCall(emptyList()) { dao.getBillsByTimeRange(startTime, endTime) }

    suspend fun getMonthlyStats(year: Int, month: Int): Map<String, Double>? = coreCall(null) {
        val (start, end) = monthBounds(year, month)
        mapOf("income" to dao.getMonthlyIncome(start, end), "expense" to dao.getMonthlyExpense(start, end))
    }

    suspend fun summary(startTime: Long, endTime: Long, period: String): Map<String, Any?>? =
        coreCall(null) { StatisticsService.buildSummaryForWebView(startTime, endTime, period) }
}
