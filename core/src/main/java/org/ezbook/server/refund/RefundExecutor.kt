package org.ezbook.server.refund

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.yimu.BillInput
import org.ezbook.server.ledger.yimu.BillPatch
import org.ezbook.server.ledger.yimu.WriteResult
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.consumptionDigest
import org.ezbook.server.ledger.yimu.originDigest
import org.ezbook.server.ledger.yimu.sameVersion
import org.ezbook.server.ledger.yimu.tagNames
import org.ezbook.server.ledger.yimu.withFingerprint
import org.ezbook.server.ledger.yimu.withOrigin
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.projectAmount
import org.ezbook.server.tools.roundAmount
import java.math.RoundingMode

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

    private fun failed(message: String) = LedgerSyncResult.failed(message, LedgerChannel.MCP)

    /** 无原单才走普通收入同步。已选择原单时，连接失败保留选择供重试，绝不换通道新增。 */
    suspend fun execute(
        bill: BillInfoModel,
        fallback: suspend () -> LedgerSyncResult = { LedgerSyncResult.failed("一木退款待同步") },
    ): LedgerSyncResult {
        if (bill.currency.isNotBlank() && projectAmount(bill.money, bill.currency, SettingUtils.baseCurrency()) != bill.money) {
            return failed("请先按本币确认退款金额")
        }
        if (YiMuSyncBatch.detached(bill.id)) return failed("关联已变更，请核对后重新保存")
        val previous = if (bill.id > 0) matches.byLocalBill(bill.id) else emptyList()
        previous.firstOrNull { it.status == "applied" }?.let {
            return if (it.targetRemoteId == bill.extendData && it.refundAmount == bill.money)
                LedgerSyncResult(true, LedgerChannel.MCP, it.targetRemoteId)
            else failed("该退款已经完成，请核对原单")
        }
        val ongoing = previous.firstOrNull { it.status == "confirmed" }
        if (bill.extendData.isBlank() && ongoing == null) return fallback()
        if (!config.enabled || !config.silentWrite) return failed("原单退款需要一木 MCP 静默写入，请开启后重试")
        val target = db.externalBillDao().find("yimu_mcp", bill.extendData)
            ?: return failed("未找到原消费，请刷新后重新选择")
        val choice = ongoing ?: previous.firstOrNull { it.status in setOf("suggested", "failed") }
        if (choice != null && (choice.targetRemoteId != target.remoteId || choice.refundAmount != bill.money ||
                choice.hasSelection && !choice.reason.startsWith(selectionProof(target.selectionFingerprint())))) {
            return failed("原单已变更，请核对后重新选择")
        }
        if (!RefundDetector.isRefundSignal(bill) || !target.eligible(bill)) return failed("原单不可退款或可退余额不足，请重新选择")
        val linkedIncome = db.mcpWriteAuditDao().activeForBill(bill.id).firstOrNull()
        if (linkedIncome != null && ongoing == null) return failed("已有退款收入，请核对原单")
        val applied = matches.byTarget(target.remoteId).filter { it.status == "applied" }
        val partial = bill.money + 0.005 < target.money - target.refundedAmount
        val adjusted = applied.filter { it.strategy == A }.sumOf { it.refundAmount }
        val expectedNet = (target.money - adjusted).roundAmount()
        val now = System.currentTimeMillis()
        var match = (choice ?: RefundMatchModel(createdAt = now)).copy(
            localBillId = bill.id, targetRemoteId = target.remoteId, refundAmount = bill.money,
            strategy = ongoing?.strategy ?: strategy(config), matchType = if (partial) "partial" else "full", updatedAt = now,
        )
        if (match.strategy == A && !partial && applied.any { it.strategy == B }) {
            match = match.copy(strategy = B, reason = "${match.reason} $PREVIOUS_INCOME".trim())
        }

        suspend fun stillCurrent() = isCurrent?.invoke() != false &&
            (choice?.hasSelection != true || db.billInfoDao().queryId(bill.id)?.let {
                it.extendData == bill.extendData && it.money == bill.money && it.type == bill.type
            } == true) && db.externalBillDao().find("yimu_mcp", bill.extendData)?.sameVersion(target) == true

        suspend fun save(state: String, error: String = "") {
            match = match.copy(status = state, errorMessage = error, updatedAt = System.currentTimeMillis())
            if (match.id == 0L) match = match.copy(id = matches.insert(match))
            else check(matches.update(match) == 1)
        }

        // confirmed 仅表示已成功完成第一步。失败后按原策略续做，既不重复冲减，也不重复新增收入。
        val refund = bill.money.toBigDecimal().setScale(2, RoundingMode.HALF_UP)
        val net = (expectedNet.toBigDecimal() - refund).setScale(2, RoundingMode.HALF_UP).toDouble()
        val annotated = "${target.remark} [部分退款¥$refund]".trim()
        val label = if (partial) config.partialRefundTag.ifBlank { "部分退款" } else config.refundDoneTag.ifBlank { "已退款" }
        val tagged = McpJsonRpc.gson.toJson((target.tagNames() + label).distinct())
        var firstDone = ongoing != null
        var verified = false
        return try {
            val original = listOf(target.remark, target.remark.take(100), target.category, target.subCategory,
                target.bookName, target.account, target.toAccount)
            val client = YiMuConnection.client(config).forSync(::stillCurrent, ReceiptIdFilter(bill, original))
            val remote = client.readOne(target.remoteId)
            val expected = when {
                !firstDone -> target
                match.strategy == A -> target.copy(remark = annotated)
                else -> target.copy(tagsJson = tagged)
            }
            val amount = if (firstDone && match.strategy == A) net else expectedNet
            val valid = remote.matchesSelection(expected, amount, applied) ||
                (firstDone && match.strategy == B && remote.matchesSelection(target, amount, applied))
            if (!valid || !stillCurrent()) return failed("原单已变更，请核对后重新选择")
            verified = true
            if (match.strategy == A && !partial) {
                try {
                    client.deleteBill(target.remoteId, bill.id)
                } catch (e: McpException) {
                    if (e.kind != McpException.Kind.TOOL || e.toolFailure != McpException.ToolFailure.OTHER) throw e
                    match = match.copy(strategy = B, reason = "${match.reason} $DELETE_REFUSED".trim())
                }
            }
            val removed = match.strategy == A && !partial
            if (!removed && !firstDone) {
                if (match.strategy == A) {
                    client.updateBill(target.remoteId, BillPatch(amount = net, remark = annotated), bill.id)
                } else {
                    tag(client, target, partial, bill.id)
                }
                firstDone = true
                withContext(NonCancellable) { save("confirmed") }
            }
            if (!removed) {
                if (match.strategy == A) tag(client, target, true, bill.id)
                else if (linkedIncome == null) client.addBill(income(bill, target), bill.id)
            }
            val digest = applied.firstNotNullOfOrNull { it.originDigest } ?: target.consumptionDigest()
            withContext(NonCancellable) {
                db.withTransaction {
                    if (!removed) {
                        val mirror = target.copy(refundedAmount = (target.refundedAmount + bill.money).roundAmount(),
                            remark = if (match.strategy == A) annotated else target.remark, tagsJson = tagged)
                        check(db.externalBillDao().update(mirror.withFingerprint()) == 1)
                    }
                    val balance = (target.refundedAmount + bill.money).roundAmount()
                    match = match.withOrigin(digest, target.money, balance)
                    save("applied")
                    YiMuSyncBatch.mirrorChanged(target.remoteId)
                }
            }
            ServerLog.i("YiMu refund ok localBillId=${bill.id} strategy=${if (match.strategy == A) "A" else "B"}")
            LedgerSyncResult(true, LedgerChannel.MCP, target.remoteId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = (e as? McpException)?.message ?: "一木退款失败，请检查连接或原单后重试"
            if (verified) save(if (firstDone) "confirmed" else "failed", error)
            ServerLog.w("YiMu refund failed localBillId=${bill.id} completedFirst=$firstDone")
            failed(error)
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
}
