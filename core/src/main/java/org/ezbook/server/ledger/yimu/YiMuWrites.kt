package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.mcp.invalidResponse

/** 一木按写入顺序维护撤销日志。跨客户端、跨账本共用写锁，网络等待不持有数据库事务。 */
abstract class YiMuWrites internal constructor(
    private val transport: McpHttpClient,
    private val isCurrent: (suspend () -> Boolean)?,
    private val filter: ReceiptIdFilter?,
    private val prepareRefund: (suspend () -> Long)? = null,
) {
    internal val binding = "bind:" + transport.connectionId.take(16)

    internal companion object {
        private val lock = Mutex()
        private val receiptFormat = Regex("[A-Za-z0-9_.-]{1,128}")
        private val textFields = listOf("remark", "account", "from_account", "to_account",
            "book", "category", "sub_category")

        // MCP 和 URI 共用这把锁。切换至 URI 或重新保存时，必须先核对上一次未完成的回执。
        suspend fun <T> guardedWrite(localBillId: Long, block: suspend () -> T): T = lock.withLock {
            if (localBillId > 0 && Db.get().mcpWriteAuditDao().hasUnconfirmedAdd(localBillId)) {
                throw McpException(McpException.Kind.AUDIT, "已有待核对的一木写入，请先查看撤销记录")
            }
            block()
        }
    }

    suspend fun addBill(bill: BillInput, localBillId: Long = 0) =
        write("add_bill", bill.params(), localBillId)

    suspend fun addBills(bills: List<BillInput>, localBillId: Long = 0): WriteResult {
        require(bills.size in 1..50)
        return write("add_bills", args("bills" to bills.map { it.params() }, "create_tags" to true), localBillId)
    }

    @Suppress("UNUSED_PARAMETER") // 保留调用签名，协议不支持账本和还款标志。
    suspend fun addTransfer(
        fromAccount: String, toAccount: String, amount: Double, fee: Double, time: Long, remark: String,
        localBillId: Long = 0, bookName: String = "", repayment: Boolean = false,
    ) = write("add_transfer", args(
        "from_account" to fromAccount, "to_account" to toAccount, "amount" to amount, "fee" to fee,
        "time" to minute(time), "remark" to remark,
    ), localBillId)

    suspend fun updateBill(id: String, patch: BillPatch, localBillId: Long = 0) =
        updateBill(id, patch, localBillId, null)

    internal suspend fun updateBill(
        id: String, patch: BillPatch, localBillId: Long, mirror: ExternalBillModel?, original: ExternalBillModel? = null,
    ): WriteResult {
        val params = with(patch) {
            args(
                "id" to id, "type" to type, "amount" to amount, "time" to time?.let(::minute),
                "category" to category, "sub_category" to subCategory, "account" to account, "book" to book,
                "remark" to remark, "is_excluded" to excluded, "is_reimburse" to reimburse,
            )
        }
        require(id.isNotBlank() && params.size() > 1)
        return write("update_bill", params, localBillId, mirror = mirror, original = original)
    }

    suspend fun setBillTags(
        ids: List<String>, add: List<String> = emptyList(), remove: List<String> = emptyList(),
        createTags: Boolean = true, localBillId: Long = 0,
    ) = setBillTags(ids, add, remove, createTags, localBillId, null)

    internal suspend fun setBillTags(
        ids: List<String>, add: List<String>, remove: List<String>, createTags: Boolean,
        localBillId: Long, mirror: ExternalBillModel?, original: ExternalBillModel? = null,
    ): WriteResult {
        require(ids.size in 1..100 && ids.none(String::isBlank))
        require(add.isNotEmpty() || remove.isNotEmpty())
        return write("set_bill_tags", args(
            "ids" to ids, "add" to add, "remove" to remove, "create_tags" to createTags,
        ), localBillId, mirror = mirror, original = original)
    }

    suspend fun deleteBill(id: String, localBillId: Long = 0): WriteResult {
        require(id.isNotBlank())
        return write("delete_bill", args("id" to id), localBillId)
    }

    // 仅使用拆包前已逐位置核对的凭证，不能从覆盖同名字段后的 data 再挑一次编号。
    private fun result(data: JsonElement, params: JsonObject, proof: YiMuWriteTarget): WriteResult {
        val ids = proof.remoteIds
        return WriteResult(
            proof.writeLogId, ids.firstOrNull().orEmpty(), "",
            transport.auditJson(data.field("before", "before_summary")),
            transport.auditJson(data.field("after", "after_summary") ?: params), ids,
        )
    }

    // 一木有时只返回日志 ID。用写入前的镜像补全可撤销字段，服务端明确提供的原值优先。
    private fun editSnapshot(action: String, row: ExternalBillModel?, remote: String): String {
        if (row == null) return remote
        val snapshot = if (action == "set_bill_tags") args("tags" to row.tagNames()) else args(
            "type" to row.type, "category" to row.category, "sub_category" to row.subCategory,
            "amount" to row.money, "time" to row.time, "account" to row.account,
            "book" to row.bookName, "remark" to row.remark, "is_excluded" to row.isExcluded,
        )
        val fields = runCatching { JsonParser.parseString(remote).asJsonObject }.getOrNull()
        fields?.entrySet()?.forEach { (key, value) -> if (!value.isJsonNull) snapshot.add(key, value) }
        return transport.auditJson(snapshot)
    }

    /** 回执编号也可能被服务端填入整段备注。不能靠隐藏界面或仅在日志里遮盖来保护审计。 */
    private fun trustedId(value: String, inputs: List<JsonElement>): Boolean {
        if (!receiptFormat.matches(value) || value.none(Char::isLetterOrDigit) ||
            value.lowercase() in setOf("null", "undefined", "true", "false", "nan", "infinity") ||
            value.contains("authorization", true) ||
            value.contains("bearer", true) || transport.redact(value) != value || filter?.echoesText(value) == true) {
            return false
        }
        return inputs.none { bill ->
            textFields.any { ReceiptIdFilter.echoes(value, bill.str(it)) } ||
                listOf("tags", "add", "remove").any { key ->
                    bill.field(key)?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.any { it.isJsonPrimitive && ReceiptIdFilter.echoes(value, it.asString) } == true
                }
        }
    }

    private suspend fun write(
        action: String, params: JsonObject, localBillId: Long, mirror: ExternalBillModel? = null,
        original: ExternalBillModel? = null,
    ): WriteResult = guardedWrite(if (action.startsWith("add_")) localBillId else 0L) {
        val db = Db.get()
        val inputs = when (action) {
            "add_bills" -> params.items("bills")
            "add_bill", "add_transfer" -> listOf(params)
            else -> emptyList()
        }
        val targets = when {
            params.has("id") -> setOf(params.str("id"))
            params.has("ids") -> params.items("ids").map { it.asString }.toSet()
            else -> emptySet()
        }
        // 退款首步在发包锁内核实原单。预检读失败前不登记写入，更不能当作拒删。
        val refundId = prepareRefund?.invoke() ?: 0L
        val intent = WriteIntent(binding, action, localBillId, targets, refundId)
        val proof = YiMuWriteTarget.forWrite(params, action)
        val data = try {
            transport.callChecked(action, params, beforeSend = {
                if (isCurrent?.invoke() == false) {
                    throw McpException(McpException.Kind.AUDIT, "本地账单已变更，已取消本次写入")
                }
                intent.reserve()
                currentCoroutineContext().ensureActive()
            }, verifyTarget = proof::check)
        } catch (e: McpException) {
            val batch = proof.writeLogId.takeIf { proof.partialBatch && trustedId(it, inputs) }
            if (batch != null && e.toolFailure == McpException.ToolFailure.TARGET_MISMATCH) {
                intent.finish(batch) { insertReceipt(action, localBillId, batch) }
            } else intent.onFailure(e)
            throw e
        }

        val result = result(data, params, proof)
        val ids = result.remoteIds
        // 已知的请求目标只比对一致性。它不是服务端新分配的回执，不能按账单正文反向匹配。
        val fields = inputs.ifEmpty { listOf(params) }
        if (!trustedId(result.writeLogId, fields)) {
            if (action in listOf("add_bill", "add_transfer") && filter != null && refundId == 0L) {
                // 没有可信撤销凭证，保留已登记的意图，拒绝将外部回显带回日志或调用者。
                val remote = result.remoteId.takeIf { trustedId(it, fields) }.orEmpty()
                return@guardedWrite WriteResult("", remote, "", "", "", emptyList(), needsReview = true)
            }
            throw McpException(McpException.Kind.AUDIT, "一木写入凭证异常，请先核对写入记录")
        }
        val complete = ids.isNotEmpty() && ids.none(String::isBlank) && ids.distinct().size == ids.size &&
            (inputs.isEmpty() || ids.size == inputs.size && ids.all { trustedId(it, fields) })
        intent.finish(result.writeLogId) {
            if (!complete) {
                insertReceipt(action, localBillId, result.writeLogId)
                return@finish
            }
            val dao = db.externalBillDao()
            for ((index, id) in ids.withIndex()) {
                val input = inputs.getOrNull(index)
                val previous = original ?: dao.find("yimu_mcp", id)
                val before = if (action == "update_bill" || action == "set_bill_tags")
                    editSnapshot(action, previous, result.beforeJson) else ""
                val after = if (input != null) transport.auditJson(input)
                    else editSnapshot(action, mirror, result.afterJson)
                insertReceipt(action, localBillId, result.writeLogId, id, before, after,
                    if (action == "update_bill") params.keySet() else emptySet(),
                    refund = previous.takeIf { refundId > 0 && action in setOf("update_bill", "set_bill_tags") })
                if (mirror != null) dao.upsert(mirror)
                if (input != null) {
                    val row = input.bill()
                    val transfer = action == "add_transfer"
                    val confirmed = data.field("after", "bill") ?: data
                    val type = if (transfer) {
                        if (confirmed.str("type") == "repayment") "repayment" else "transfer"
                    } else row.type
                    val book = if (transfer) transport.redact(confirmed.str("book", "book_name")) else row.bookName
                    dao.upsert(row.copy(remoteId = id, origin = "self_written", type = type,
                        bookName = book).withFingerprint())
                }
                YiMuSyncBatch.mirrorChanged(id)
            }
        }
        if (!complete) throw McpException(McpException.Kind.AUDIT, "一木未完整确认本次写入，请查看撤销记录并核对账单")
        result.copy(beforeJson = "", afterJson = "")
    }

    private suspend fun insertReceipt(
        action: String, localId: Long, logId: String, id: String = "", before: String = "", after: String = "",
        edited: Set<String> = emptySet(), refund: ExternalBillModel? = null,
    ) {
        Db.get().mcpWriteAuditDao().insert(McpWriteAuditModel(
            writeLogId = logId, remoteBillId = id, localBillId = localId, action = action,
            summary = "$binding|", createdAt = System.currentTimeMillis(),
            beforeJson = AuditSnapshot.seal(before, logId, id, before = true, edited, refund),
            afterJson = AuditSnapshot.seal(after, logId, id, before = false),
        ))
    }

    /** 只回滚该步修改的字段。退款由 RefundExecutor 整组结算，不能再单独冲减。 */
    private suspend fun restoreEdit(row: McpWriteAuditModel) {
        if (row.action !in listOf("update_bill", "set_bill_tags")) return
        val db = Db.get()
        if (db.refundMatchDao().hasActiveLink(row.localBillId, row.remoteBillId)) return
        val dao = db.externalBillDao()
        val current = dao.find("yimu_mcp", row.remoteBillId) ?: return
        val before = AuditSnapshot.open(row.beforeJson, row.writeLogId, row.remoteBillId, before = true)
        if (before == null) {
            // 丢失密钥时不能把已撤销的修改继续当作真值。
            dao.delete("yimu_mcp", row.remoteBillId)
            return
        }
        val original = before.bill()
        if (row.action == "set_bill_tags") {
            if (before.field("tags")?.isJsonArray == true) dao.update(current.copy(tagsJson = original.tagsJson))
            else dao.delete("yimu_mcp", row.remoteBillId)
            return
        }
        fun field(name: String, fallback: String) =
            before.field(name)?.takeIf { it.isJsonPrimitive }?.asString ?: fallback
        dao.update(current.copy(
            type = original.type.ifBlank { current.type },
            money = original.money.takeIf { it > 0 } ?: current.money,
            time = original.time.takeIf { it > 0 } ?: current.time,
            category = field("category", current.category), subCategory = field("sub_category", current.subCategory),
            bookName = field("book", current.bookName), account = field("account", if (before.flag("clearAccount")) "" else current.account),
            remark = field("remark", if (before.flag("clearRemark")) "" else current.remark),
            isExcluded = if (before.field("is_excluded") != null) original.isExcluded else current.isExcluded,
        ).withFingerprint())
    }

    suspend fun undoWrite(id: String) = undoWrites(listOf(id))

    internal suspend fun undoWrites(ids: List<String>, expected: McpWriteAuditModel? = null) = lock.withLock {
        require(ids.isNotEmpty() && ids.none(String::isBlank))
        val db = Db.get()
        val audits = db.mcpWriteAuditDao()
        LedgerBinding.requireCurrent(binding)
        // 开始整组撤销前核验所有凭证，避免中途才发现跨连接或不可信的步骤。
        val groups = ids.asReversed().distinct().associateWith { id ->
            if (McpAuditService.requiresManualReview(id)) LedgerBinding.blocked()
            McpAuditService.rowsFor(id, expected).also { rows ->
                if (rows.any { !it.boundTo(binding) }) LedgerBinding.blocked()
            }
        }
        for ((id, rows) in groups) {
            if (rows.all { it.undone }) continue
            val targets = rows.map { it.remoteBillId }.filter(String::isNotBlank).toSet()
            val intent = WriteIntent(binding, "undo_write", rows.first().localBillId, targets, undoId = id)
            val response = try {
                transport.callChecked("undo_write", args("id" to id), beforeSend = { intent.reserve() },
                    verifyTarget = YiMuWriteTarget.undoVerifier(id, targets))
            } catch (e: McpException) {
                intent.onFailure(e)
                throw e
            }
            if (!YiMuWriteTarget.confirmsUndo(response, id, targets.size)) invalidResponse()
            intent.finish(null) {
                for (row in rows.filterNot { it.undone }) {
                    check(audits.closeAudit(row.id) == 1)
                    if (row.action.startsWith("add_") && row.remoteBillId.isNotEmpty()) {
                        db.externalBillDao().delete("yimu_mcp", row.remoteBillId)
                    } else restoreEdit(row)
                    YiMuSyncBatch.invalidate(row.localBillId)
                    YiMuSyncBatch.mirrorChanged(row.remoteBillId)
                }
            }
        }
    }
}
