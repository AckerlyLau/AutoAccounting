package org.ezbook.server.refund

import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel

enum class RefundTier { HIGH, MEDIUM, LOW }

data class RefundJudgment(
    val candidateIndex: Int? = null, val matchType: String = "none", val confidence: Double = 0.0, val reason: String = "",
)

data class RefundMatchDecision(
    val candidates: List<ExternalBillModel>,
    val matchedCandidate: ExternalBillModel? = null,
    val matchType: String = "none",
    val confidence: Double = 0.0,
    val reason: String = "",
    val matchId: Long = 0,
) {
    val tier: RefundTier get() = when {
        matchedCandidate == null || matchType == "none" -> RefundTier.LOW
        confidence >= 0.85 -> RefundTier.HIGH
        confidence >= 0.50 -> RefundTier.MEDIUM
        else -> RefundTier.LOW
    }
}

object RefundMatchGuard {
    fun decide(bill: BillInfoModel, candidates: List<ExternalBillModel>, ai: RefundJudgment): RefundMatchDecision {
        val none = RefundMatchDecision(candidates, reason = ai.reason)
        val index = ai.candidateIndex ?: return none
        if (index !in 1..candidates.size || ai.matchType !in listOf("full", "partial") || !ai.confidence.isFinite()) return none
        val target = candidates[index - 1]
        if (!target.eligible(bill)) return none
        val type = if (bill.money + 0.005 < target.money - target.refundedAmount) "partial" else "full"
        return RefundMatchDecision(candidates, target, type, ai.confidence.coerceIn(0.0, 1.0), ai.reason)
    }
}
