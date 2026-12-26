package org.ezbook.server.refund

import org.ezbook.server.log.ServerLog
import androidx.room.withTransaction
import org.ezbook.server.ledger.yimu.auditIds
import org.ezbook.server.ledger.yimu.boundTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.BillInput
import org.ezbook.server.ledger.yimu.BillPatch
import org.ezbook.server.ledger.yimu.McpAuditService
import org.ezbook.server.ledger.yimu.LedgerBinding
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.projectAmount
import org.ezbook.server.tools.roundAmount
import org.ezbook.server.ledger.yimu.WriteResult
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.ledgerMutation
import org.ezbook.server.ledger.yimu.consumptionDigest
import org.ezbook.server.ledger.yimu.originDigest
import org.ezbook.server.ledger.yimu.withOrigin
import org.ezbook.server.ledger.yimu.sameVersion
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import java.math.RoundingMode

fun RefundMatchModel.writeIds(): List<String> = auditIds()

class RefundExecutor(
    private val config: YiMuMcpConfig,
    private val isCurrent: (suspend () -> Boolean)? = null,
) {
    companion object {
        const val B = "strategy_b_tag_income"
        const val A = org.ezbook.server.ledger.yimu.ADJUST_ORIGIN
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
        fun reject(reason: String, message: String, review: Boolean = false): LedgerSyncResult {
            logStepResult("write", bill.id, strategy(config), 0, failure = "reason=$reason")
            return if (review) LedgerSyncResult(false, LedgerChannel.MCP, needsReview = true, reason = message)
            else LedgerSyncResult.failed(message)
        }

        suspend fun unlinked(): LedgerSyncResult {
            val result = fallback()
            logStepResult("unlinked", bill.id, strategy(config), if (result.success) 1 else 0,
                failure = if (result.success) null else "reason=pending")
            return result
        }

        if (bill.currency.isNotBlank() && projectAmount(bill.money, bill.currency, SettingUtils.baseCurrency()) != bill.money) {
            return@withLock reject("currency", "请先按本币确认退款金额")
        }
        if (YiMuSyncBatch.detached(bill.id)) {
            return@withLock reject("detached", "关联已变更，请核对后重新保存")
        }
        if (config.enabled && config.silentWrite && bill.extendData.isNotBlank()) {
            try {
                LedgerBinding.ensure(config.bindingLabel())
            } catch (_: McpException) {
                return@withLock reject("binding", "请先确认一木连接并核对旧退款")
            } catch (_: SecurityException) {
                return@withLock reject("endpoint", "请检查一木连接")
            }
        }
        // 首次绑定同样可能隔离一批只有 extendData 的老退款，须在 ensure 后重读。
        val previous = if (bill.id > 0) matches.byLocalBill(bill.id) else emptyList()
        val choice = previous.firstOrNull { it.hasSelection && it.status != "isolated" && it.status != "undone" }
        val suggestion = choice ?: previous.firstOrNull {
            it.status == "suggested" && it.targetRemoteId == bill.extendData && it.refundAmount == bill.money
        }
        val selected = bill.extendData.isNotBlank()
        if (previous.any { it.status == "isolated" && (it.writeIds().isNotEmpty() ||
                selected && it.id >= (choice?.id ?: 0L)) }) {
            return@withLock reject("binding", "请先核对已隔离的退款记录并重新选择原单",
                review = previous.any { it.status == "isolated" && it.writeIds().isNotEmpty() })
        }
        val pending = previous.firstOrNull { it.status == "confirmed" || it.status == "failed" && it.writeIds().isNotEmpty() }
        if (pending != null || bill.id > 0 && db.mcpWriteAuditDao().hasUnconfirmedAdd(bill.id)) {
            return@withLock reject("unfinished", "已有未完成的退款，请先核对或撤销写入记录", review = true)
        }
        previous.firstOrNull { it.status == "applied" }?.let {
            return@withLock if (it.targetRemoteId == bill.extendData && it.refundAmount == bill.money)
                LedgerSyncResult(true, LedgerChannel.MCP, it.targetRemoteId, it.writeIds().last())
            else reject("already_applied", "该账单已退款，请先撤销原退款", review = true)
        }
        if (bill.id > 0 && db.mcpWriteAuditDao().activeForBill(bill.id).isNotEmpty()) {
            return@withLock reject("receipt", "已有写入记录，请先核对或撤销", review = true)
        }
        if (!selected) return@withLock unlinked()
        if (choice != null && (!config.enabled || !config.silentWrite ||
                choice.targetRemoteId != bill.extendData || choice.refundAmount != bill.money)) {
            return@withLock reject("selection", "退款选择已变更，请重新选择原单")
        }
        if (!config.enabled || !config.silentWrite) return@withLock unlinked()
        val target = db.externalBillDao().find("yimu_mcp", bill.extendData)
        if (target == null || choice != null && !choice.reason.startsWith(
                selectionProof(config.bindingLabel(), target.selectionFingerprint()))) {
            return@withLock reject("selection", "原单已变更，请核对后重新选择")
        }
        if (matches.hasUnfinishedRefund(target.remoteId) || db.mcpWriteAuditDao().activeForRemote(target.remoteId)
                .any { it.boundTo(config.bindingLabel()) && McpAuditService.requiresManualReview(it.writeLogId) }) {
            return@withLock reject("unfinished_target", "原单有未完成的退款，请先核对或撤销写入记录", review = true)
        }
        if (!RefundDetector.isRefundSignal(bill) || !target.eligible(bill)) {
            return@withLock reject("ineligible", "原单不可退款或可退余额不足，请重新选择")
        }
        val partial = bill.money + 0.005 < target.money - target.refundedAmount
        val now = System.currentTimeMillis()
        var match = (suggestion ?: RefundMatchModel(createdAt = now)).copy(
            localBillId = bill.id, targetRemoteId = target.remoteId, refundAmount = bill.money, status = "confirmed",
            strategy = strategy(config), matchType = if (partial) "partial" else "full", updatedAt = now,
        )
        // 之前已记作收入的部分退款仍保留在一木。此时删除整张支出会重复冲销该部分。
        val applied = matches.byTarget(target.remoteId).filter { it.status == "applied" }
        val adjusted = applied.filter { it.strategy == A }.sumOf { it.refundAmount }
        val expectedNet = if (adjusted == 0.0) target.money else (target.money - adjusted).roundAmount()
        if (match.strategy == A && !partial && applied.any { it.strategy == B }) {
            match = match.copy(strategy = B, reason = "${match.reason} $PREVIOUS_INCOME".trim())
        }
        val original = listOf(target.remark, target.remark.take(100), target.category, target.subCategory,
            target.bookName, target.account, target.toAccount)
        val connection = YiMuConnection.client(config)
        suspend fun stillCurrent() = isCurrent?.invoke() != false &&
            (choice == null || db.billInfoDao().queryId(bill.id)?.let {
                it.extendData == bill.extendData && it.money == bill.money && it.type == bill.type
            } == true) && db.externalBillDao().find("yimu_mcp", bill.extendData)?.sameVersion(target) == true

        // 在首个业务 POST 的写锁里精确回读，不复用筛选后的候选列表，不在 Room 事务中等待网络。
        // 后续步骤已改变原单，继续使用同一次审批，不可把第一步的写入当作外部版本冲突。
        var prepared = false
        val client = connection.forRefund(::stillCurrent, ReceiptIdFilter(bill, original)) {
            if (!prepared) {
                LedgerBinding.requireCurrent(connection.binding)
                val current = connection.readOne(target.remoteId)
                LedgerBinding.requireCurrent(connection.binding)
                check(stillCurrent() && current.matchesSelection(target, expectedNet, applied))
                match = match.copy(status = "suggested")
                if (match.id == 0L) match = match.copy(id = matches.insert(match)) else check(matches.update(match) == 1)
                prepared = true
            }
            match.id
        }
        val logs = mutableListOf<String>()
        suspend fun persist(status: String, error: String = "") {
            val current = checkNotNull(matches.byId(match.id))
            logs.clear()
            logs += current.writeIds()
            match = current.copy(strategy = match.strategy, reason = match.reason, status = status,
                errorMessage = error, updatedAt = System.currentTimeMillis())
            check(matches.update(match) == 1)
        }
        fun record(write: WriteResult) {
            check(!write.needsReview)
            logs += write.writeLogId
        }
        return@withLock try {
            if (match.strategy == A) {
                if (partial) {
                    val amount = (expectedNet.toBigDecimal() - bill.money.toBigDecimal()).setScale(2, RoundingMode.HALF_UP)
                    val refund = bill.money.toBigDecimal().setScale(2, RoundingMode.HALF_UP)
                    record(client.updateBill(target.remoteId, BillPatch(amount = amount.toDouble(),
                        remark = "${target.remark} [部分退款¥$refund]".trim()), bill.id))
                    record(tag(client, target, true, bill.id))
                } else {
                    val deleted = try {
                        client.deleteBill(target.remoteId, bill.id)
                    } catch (e: McpException) {
                        if (!prepared || e.kind != McpException.Kind.TOOL ||
                            e.toolFailure != McpException.ToolFailure.OTHER) throw e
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
            // A 会改备注和标签，B 也会打标。只保存首笔退款前的完整身份摘要。
            val digest = applied.firstNotNullOfOrNull { it.originDigest } ?: target.consumptionDigest(connection.binding)
            db.withTransaction {
                match = match.withOrigin(digest)
                check(db.externalBillDao().update(target.copy(refundedAmount = target.refundedAmount + bill.money)) == 1)
                YiMuSyncBatch.mirrorChanged(target.remoteId)
                persist("applied")
            }
            logStepResult("write", bill.id, match.strategy, logs.size, strategy(config) == A && match.strategy == B)
            LedgerSyncResult(true, LedgerChannel.MCP, target.remoteId, logs.last())
        } catch (e: CancellationException) {
            // 若请求已经发出，confirmed 和持久步骤保留至人工处理。
            throw e
        } catch (e: Exception) {
            if (!prepared) return@withLock reject("recheck", "无法确认一木原消费，请核对后重新选择")
            val uncertain = matches.byId(match.id)?.writeIds()?.any(McpAuditService::requiresManualReview) == true
            val error = if (uncertain) "退款回执未知，请先核对一木账单和写入记录"
                else (e as? McpException)?.message ?: "一木退款写入失败，请核对写入记录"
            persist("failed", error)
            logStepResult("write", bill.id, match.strategy, logs.size, strategy(config) == A && match.strategy == B,
                e.diagnostic())
            if (logs.isEmpty() && e is McpException && e.safeToFallback && config.fallbackUri) unlinked()
            else if (logs.isNotEmpty()) {
                LedgerSyncResult(false, LedgerChannel.MCP, needsReview = true, reason = error)
            }
            else LedgerSyncResult.failed(error, LedgerChannel.MCP)
        }
    }

    /** 远端 amount 已扣 A，B 的退款收入不改变支出。累计退款可能只记录于本地。 */
    private fun ExternalBillModel.matchesSelection(
        target: ExternalBillModel, expectedNet: Double, applied: List<RefundMatchModel>,
    ): Boolean {
        if (money != expectedNet || applied.any { it.matchType == "full" }) return false
        val external = (target.refundedAmount - applied.sumOf { it.refundAmount }).roundAmount()
        if (external < 0 || refundedAmount != external && refundedAmount != target.refundedAmount.roundAmount()) return false
        return copy(money = target.money, refundedAmount = target.refundedAmount).sameVersion(target)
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
        try {
            LedgerBinding.requireCurrent(config.bindingLabel())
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
