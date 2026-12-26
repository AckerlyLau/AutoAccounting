package org.ezbook.server.refund

import org.ezbook.server.log.ServerLog
import androidx.room.withTransaction
import org.ezbook.server.ledger.yimu.auditIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.yimu.BillInput
import org.ezbook.server.ledger.yimu.BillPatch
import org.ezbook.server.ledger.yimu.McpAuditService
import org.ezbook.server.ledger.yimu.WriteResult
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.ledgerMutation
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import java.math.RoundingMode

fun RefundMatchModel.writeIds(): List<String> = auditIds()

class RefundExecutor(
    private val config: YiMuMcpConfig,
    private val isCurrent: (suspend () -> Boolean)? = null,
) {
    companion object {
        const val B = "strategy_b_tag_income"
        const val A = "strategy_a_adjust_origin"
        private const val PREVIOUS_INCOME = "已有退款收入，沿用策略 B 保留原单"
        private const val DELETE_REFUSED = "一木拒绝删除原单，已回退策略 B"
        fun strategy(config: YiMuMcpConfig) = if (config.refundStrategy in listOf("strategy_a", A)) A else B
    }

    private val db get() = Db.get()
    private val matches get() = db.refundMatchDao()

    private fun logStepResult(
        action: String, billId: Long, strategy: String, steps: Int,
        fallbackToB: Boolean = false, failure: String? = null,
    ) {
        val summary = "YiMu refund action=$action localBillId=$billId strategy=${if (strategy == A) "A" else "B"} " +
            "fallbackToB=$fallbackToB steps=$steps"
        if (failure == null) ServerLog.i("$summary ok") else ServerLog.w("$summary failed $failure")
    }

    private fun Exception.diagnostic() = (this as? McpException)?.diagnostic() ?: "kind=internal"

    /** 与 URI 同步共用入口。只有尚未写入任何一步的连接故障才可降级。 */
    suspend fun execute(
        bill: BillInfoModel,
        fallback: suspend () -> LedgerSyncResult = { LedgerSyncResult.failed("一木退款待同步") },
    ): LedgerSyncResult = ledgerMutation.withLock {
        fun reject(reason: String, message: String): LedgerSyncResult {
            logStepResult("write", bill.id, strategy(config), 0, failure = "reason=$reason")
            return LedgerSyncResult.failed(message)
        }

        suspend fun unlinked(): LedgerSyncResult {
            val result = fallback()
            logStepResult("unlinked", bill.id, strategy(config), if (result.success) 1 else 0,
                failure = if (result.success) null else "reason=pending")
            return result
        }

        if (YiMuSyncBatch.detached(bill.id)) {
            return@withLock reject("detached", "关联已变更，请核对后重新保存")
        }
        val previous = if (bill.id > 0) matches.byLocalBill(bill.id) else emptyList()
        val pending = previous.firstOrNull { it.status == "confirmed" || it.status == "failed" && it.writeIds().isNotEmpty() }
        if (pending != null || bill.id > 0 && db.mcpWriteAuditDao().hasUnconfirmedAdd(bill.id)) {
            return@withLock reject("unfinished", "已有未完成的退款，请先核对或撤销写入记录")
        }
        previous.firstOrNull { it.status == "applied" }?.let {
            return@withLock if (it.targetRemoteId == bill.extendData && it.refundAmount == bill.money)
                LedgerSyncResult(true, LedgerChannel.MCP, it.targetRemoteId, it.writeIds().last())
            else reject("already_applied", "该账单已退款，请先撤销原退款")
        }
        if (!config.enabled || !config.silentWrite || bill.extendData.isBlank()) return@withLock unlinked()
        val target = db.externalBillDao().find("yimu_mcp", bill.extendData) ?: return@withLock unlinked()
        if (matches.hasUnfinishedRefund(target.remoteId)) {
            return@withLock reject("unfinished_target", "原单有未完成的退款，请先核对或撤销写入记录")
        }
        if (!RefundDetector.isRefundSignal(bill) || !target.eligible(bill)) {
            return@withLock reject("ineligible", "原单不可退款或可退余额不足，请重新选择")
        }
        val partial = bill.money + 0.005 < target.money - target.refundedAmount
        val suggested = previous.firstOrNull {
            it.status == "suggested" && it.targetRemoteId == target.remoteId && it.refundAmount == bill.money
        }
        val now = System.currentTimeMillis()
        var match = (suggested ?: RefundMatchModel(createdAt = now)).copy(
            localBillId = bill.id, targetRemoteId = target.remoteId, refundAmount = bill.money, status = "confirmed",
            strategy = strategy(config), matchType = if (partial) "partial" else "full", updatedAt = now,
        )
        // 之前已记作收入的部分退款仍保留在一木。此时删除整张支出会重复冲销该部分。
        if (match.strategy == A && !partial && matches.byTarget(target.remoteId).any {
                it.strategy == B && it.status == "applied"
            }) {
            match = match.copy(strategy = B, reason = "${match.reason} $PREVIOUS_INCOME".trim())
        }
        val client = try {
            // 两个步骤都可能收到原消费正文的回显，不能只检查退款单和拼接后的说明。
            val original = listOf(target.remark, target.remark.take(100), target.category, target.subCategory,
                target.bookName, target.account, target.toAccount)
            YiMuConnection.client(config).forSync(isCurrent, ReceiptIdFilter(bill, original))
        } catch (_: SecurityException) {
            return@withLock reject("endpoint", "请检查一木 MCP 地址及回环限制")
        }
        withContext(NonCancellable) {
            if (match.id == 0L) match = match.copy(id = matches.insert(match)) else matches.update(match)
            val logs = mutableListOf<String>()
            suspend fun persist(status: String, error: String = "") {
                match = match.copy(status = status, writeLogIdsJson = McpJsonRpc.gson.toJson(logs),
                    errorMessage = error, updatedAt = System.currentTimeMillis())
                matches.update(match)
            }
            suspend fun record(write: WriteResult) {
                logs += write.writeLogId
                if (write.needsReview) throw McpException(McpException.Kind.AUDIT, "退款写入凭证异常，请先核对写入记录")
                persist("confirmed")
            }
            try {
                if (match.strategy == A) {
                    if (partial) {
                        val previousAdjustments = matches.adjustments(target.remoteId).sumOf { it.refundAmount }
                        val amount = (target.money.toBigDecimal() - previousAdjustments.toBigDecimal() -
                            bill.money.toBigDecimal()).setScale(2, RoundingMode.HALF_UP)
                        val refund = bill.money.toBigDecimal().setScale(2, RoundingMode.HALF_UP)
                        record(client.updateBill(target.remoteId, BillPatch(amount = amount.toDouble(),
                            remark = "${target.remark} [部分退款¥$refund]".trim()), bill.id))
                        record(tag(client, target, true, bill.id))
                    } else {
                        val deleted = try {
                            client.deleteBill(target.remoteId, bill.id)
                        } catch (e: McpException) {
                            if (e.kind != McpException.Kind.TOOL ||
                                e.toolFailure == McpException.ToolFailure.TARGET_MISMATCH) throw e
                            match = match.copy(strategy = B, reason = "${match.reason} $DELETE_REFUSED".trim())
                            persist("confirmed")
                            null
                        }
                        if (deleted != null) record(deleted)
                    }
                }
                if (match.strategy == B) {
                    record(tag(client, target, partial, bill.id))
                    record(client.addBill(income(bill, target), bill.id))
                }
                db.withTransaction {
                    db.externalBillDao().update(target.copy(refundedAmount = target.refundedAmount + bill.money))
                    persist("applied")
                }
                logStepResult("write", bill.id, match.strategy, logs.size, strategy(config) == A && match.strategy == B)
                LedgerSyncResult(true, LedgerChannel.MCP, target.remoteId, logs.last())
            } catch (e: Exception) {
                val uncertain = e is McpException && e.uncertainWrite
                val error = if (uncertain) "退款回执未知，请先核对一木账单和写入记录"
                    else (e as? McpException)?.message ?: "一木退款写入失败，请核对写入记录"
                if (uncertain) {
                    // 首步或后续步骤可能已生效。整组冻结至人工核对，不能自动改走无关联收入。
                    val action = when {
                        match.strategy == B && logs.isNotEmpty() -> "add_bill"
                        match.strategy == B || logs.isNotEmpty() -> "set_bill_tags"
                        partial -> "update_bill"
                        else -> "delete_bill"
                    }
                    logs += McpAuditService.requireReview(bill.id, action)
                }
                if (e is McpException && e.kind == McpException.Kind.AUDIT) {
                    // 远端已分配写入日志但新增账单 ID 不完整时，也要把凭证纳入整组撤销。
                    db.mcpWriteAuditDao().byLocalBill(bill.id).firstOrNull {
                        !it.undone && it.remoteBillId.isEmpty() && it.createdAt >= now && it.writeLogId !in logs
                    }?.let { logs += it.writeLogId }
                }
                persist("failed", error)
                logStepResult("write", bill.id, match.strategy, logs.size, strategy(config) == A && match.strategy == B,
                    e.diagnostic())
                if (logs.isEmpty() && e is McpException && e.safeToFallback && config.fallbackUri) unlinked()
                else if (uncertain || e is McpException && e.kind == McpException.Kind.AUDIT && logs.isNotEmpty()) {
                    LedgerSyncResult(false, LedgerChannel.MCP, needsReview = true, reason = error)
                }
                else LedgerSyncResult.failed(error, LedgerChannel.MCP)
            }
        }
    }

    private suspend fun tag(client: YiMuMcpClient, target: ExternalBillModel, partial: Boolean, id: Long): WriteResult {
        val label = if (partial) config.partialRefundTag.ifBlank { "部分退款" } else config.refundDoneTag.ifBlank { "已退款" }
        return client.setBillTags(listOf(target.remoteId), add = listOf(label), createTags = true, localBillId = id)
    }

    private suspend fun income(bill: BillInfoModel, target: ExternalBillModel): BillInput {
        val book = target.bookName.ifBlank { bill.bookName }
        val bookId = db.bookNameDao().load().find { it.name == book }?.remoteId
        val category = db.categoryDao().getByName(bookId, BillType.Income.name, config.refundCategory)?.name ?: "其他"
        val summary = target.remark.ifBlank { target.category }.take(100)
        return BillInput("income", bill.money, bill.time, category, book = book,
            account = bill.accountNameFrom.ifBlank { bill.accountNameTo },
            remark = "原消费退款: $summary (#${target.remoteId})", tags = listOf(config.refundTag.ifBlank { "退款" }))
    }

    suspend fun undoRefundMatch(matchId: Long) = ledgerMutation.withLock {
        val match = requireNotNull(matches.byId(matchId))
        if (match.status == "undone") return@withLock
        val ids = match.writeIds()
        val fallbackToB = match.strategy == B &&
            (match.reason.endsWith(PREVIOUS_INCOME) || match.reason.endsWith(DELETE_REFUSED))
        withContext(NonCancellable) {
            try {
                require(match.status in listOf("applied", "failed", "confirmed") && ids.isNotEmpty())
                McpAuditService(YiMuConnection.client(config)).undo(ids)
                db.withTransaction {
                    McpAuditService.finishRefund(match)
                }
                logStepResult("undo", match.localBillId, match.strategy, ids.size, fallbackToB)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logStepResult("undo", match.localBillId, match.strategy, ids.size, fallbackToB, e.diagnostic())
                throw e
            }
        }
    }
}
