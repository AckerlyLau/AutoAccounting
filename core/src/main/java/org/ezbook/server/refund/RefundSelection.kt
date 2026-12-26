package org.ezbook.server.refund

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.yimu.LedgerBinding
import org.ezbook.server.ledger.yimu.McpAuditService
import org.ezbook.server.ledger.yimu.boundTo
import org.ezbook.server.ledger.yimu.fingerprint
import org.ezbook.server.ledger.yimu.tagNames
import org.ezbook.server.ledger.yimu.selectionReason

/** 与 sameVersion 一致，包括累计退款，但排除镜像行号、拉取时间和复核状态。 */
internal fun ExternalBillModel.selectionFingerprint() = fingerprint(
    source, remoteId, bookName, type, money, refundedAmount, category, subCategory,
    account, toAccount, fee, remark, tagNames().toSortedSet(), time, isExcluded, isReimburse,
)

// v23 无单独的选单列。在建议理由前保存不可逆的来源标记，展示时只还原理由。
// 不占用回执号，未附着的后台建议（localBillId=0）本身不能授权同步。
private const val PREFIX = "selection-v1:"
internal fun selectionProof(binding: String, version: String) = PREFIX + fingerprint(binding, version) + "|"

internal val RefundMatchModel.hasSelection get() = selectionReason.startsWith(PREFIX)

internal fun RefundMatchModel.forDisplay(): RefundMatchModel {
    val text = selectionReason
    return copy(reason = if (text.startsWith(PREFIX)) text.substringAfter('|', "") else text)
}

internal fun RefundMatchModel.canReplace() =
    status == "undone" || status in setOf("suggested", "isolated", "failed") && writeIds().isEmpty()

/** 由 putChecked 的同一事务执行。任何一项失配均连同本地账单一起回滚。 */
internal suspend fun saveSelection(bill: BillInfoModel, matchId: Long, binding: String, version: String) {
    require(binding.isNotBlank() && matchId >= 0 && bill.type == BillType.IncomeRefund && bill.extendData.isNotBlank())
    LedgerBinding.requireCurrent(binding)
    val db = Db.get()
    val matches = db.refundMatchDao()
    val audit = db.mcpWriteAuditDao()
    val target = checkNotNull(db.externalBillDao().find("yimu_mcp", bill.extendData))
    check(target.eligible(bill) && target.selectionFingerprint() == version)
    check(!matches.hasUnfinishedRefund(target.remoteId) && audit.activeForBill(bill.id).isEmpty())
    check(audit.activeForRemote(target.remoteId).none {
        it.boundTo(binding) && McpAuditService.requiresManualReview(it.writeLogId)
    })
    val previous = matches.byLocalBill(bill.id)
    check(previous.all { it.canReplace() })
    val proof = selectionProof(binding, version)
    val now = System.currentTimeMillis()
    val selected = if (matchId > 0) {
        checkNotNull(matches.byId(matchId)).also {
            check(it.status == "suggested" && it.writeIds().isEmpty() && (it.localBillId == 0L || it.localBillId == bill.id))
            check(it.targetRemoteId == target.remoteId && it.refundAmount == bill.money && it.reason.startsWith(proof))
        }
    } else {
        // 手选可改选同号或另一目标。复用当前已确认来源的草稿，隔离过的行永不重新激活。
        val current = previous.firstOrNull { it.status == "suggested" && it.hasSelection }
        RefundMatchModel(id = current?.id ?: 0, targetRemoteId = target.remoteId, refundAmount = bill.money,
            reason = proof, createdAt = current?.createdAt ?: now, status = "suggested")
    }
    for (old in previous) {
        if (old.id != selected.id && old.status in setOf("suggested", "failed")) {
            check(matches.update(old.copy(status = "undone", updatedAt = now)) == 1)
        }
    }
    val row = selected.copy(localBillId = bill.id, updatedAt = now)
    if (row.id == 0L) check(matches.insert(row) > 0) else check(matches.update(row) == 1)
}
