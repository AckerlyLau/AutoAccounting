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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.ui.models.OrderGroup
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.analysis.StatisticsService
import org.ezbook.server.analysis.PeriodFigures
import org.ezbook.server.tools.roundAmount
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

object BillAPI {
    private val dao get() = Db.get().billInfoDao()
    private val defaultStates = listOf(BillState.Edited.name, BillState.Synced.name, BillState.Wait2Edit.name)

    /** 失败不能伪装成空列表，框架异常也不能带入导出或同步日志。 */
    private suspend fun readBills(block: suspend () -> List<BillInfoModel>): Result<List<BillInfoModel>> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(block())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Result.failure(IllegalStateException("Bill query failed"))
            }
        }

    suspend fun exportList(
        state: BillState, startTime: Long, endTime: Long
    ): Result<List<BillInfoModel>> = readBills {
        require(startTime < endTime)
        dao.exportByStateAndTimeRange(state, startTime, endTime)
    }

    /** 三种状态一起读取，避免导出过程中状态变化引起重复或漏记。 */
    suspend fun exportDaySnapshot(start: Long, end: Long): Result<List<BillInfoModel>> = readBills {
        require(start < end)
        val db = Db.get()
        db.withTransaction { db.billInfoDao().exportDaySnapshot(start, end) }
    }

    /** 保存和同步使用同一份金额精度，防止与 Room 回读结果产生伪差异。 */
    fun snapshot(bill: BillInfoModel): BillInfoModel =
        bill.copy(money = bill.money.roundAmount(), fee = bill.fee.roundAmount())

    suspend fun put(billInfoModel: BillInfoModel): Long = putChecked(billInfoModel) {}

    /** 只在写入成功的同一事务内核验并保存关联。回调只做本地操作，抛错时账单也一起回滚。 */
    internal suspend fun putChecked(
        billInfoModel: BillInfoModel,
        afterWrite: suspend (Long) -> Unit,
    ): Long = coreCall(0L) {
        if (billInfoModel.id < 0) return@coreCall 0L
        val bill = snapshot(billInfoModel)
        if (!bill.money.isFinite() || bill.money <= 0 || !bill.fee.isFinite()) return@coreCall 0L
        val db = Db.get()
        val id = db.withTransaction {
            val bills = db.billInfoDao()
            val savedId = if (bill.id == 0L) bills.insert(bill)
            else if (bills.update(bill) == 1) bill.id else 0L
            if (savedId > 0) afterWrite(savedId)
            savedId
        }
        if (id > 0) BillExportSignal.notifyCommitted()
        id
    }

    suspend fun remove(id: Long) {
        check(removeConfirmed(id)) { "Bill deletion failed" }
    }

    suspend fun removeConfirmed(id: Long): Boolean = delete(id, null)

    suspend fun removeIfCurrent(expected: BillInfoModel): Boolean = delete(expected.id, expected)

    private suspend fun delete(id: Long, expected: BillInfoModel?): Boolean = coreCall(false) {
        if (id <= 0) return@coreCall false
        val db = Db.get()
        db.withTransaction {
            val bills = db.billInfoDao()
            if (expected != null && bills.queryId(id) != expected) return@withTransaction false
            if (bills.deleteId(id) != 1) return@withTransaction false
            bills.deleteGroup(id)
            true
        }
    }

    suspend fun get(id: Long): BillInfoModel? = coreCall(null) { dao.queryId(id) }

    suspend fun uncommitted(): List<BillInfoModel> = coreCall(emptyList()) { dao.loadUncommitted() }

    suspend fun bufferBills(sinceMillis: Long): List<BillInfoModel> =
        coreCall(emptyList()) { dao.loadBuffer(sinceMillis) }

    suspend fun setSyncError(id: Long, error: String) = coreCall(Unit) { dao.updateSyncError(id, error) }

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

    suspend fun syncResult(): Result<List<BillInfoModel>> = readBills { dao.queryNoSync() }

    suspend fun sync(): List<BillInfoModel> = syncResult().getOrThrow()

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
        val totals = PeriodFigures.load(start, end - 1)
        buildMap {
            put("income", totals.income)
            put("expense", totals.expense)
            if (totals.missingRateCount > 0) put("missingRateCount", totals.missingRateCount.toDouble())
        }
    }

    suspend fun summary(startTime: Long, endTime: Long, period: String): Map<String, Any?>? =
        coreCall(null) { StatisticsService.buildSummaryForWebView(startTime, endTime, period) }
}
