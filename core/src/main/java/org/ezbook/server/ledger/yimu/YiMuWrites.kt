package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse

/** 一木按写入顺序维护撤销日志。跨客户端、跨账本共用写锁，网络等待不持有数据库事务。 */
abstract class YiMuWrites internal constructor(
    private val transport: McpHttpClient,
    private val isCurrent: (suspend () -> Boolean)?,
    private val filter: ReceiptIdFilter?,
) {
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

    suspend fun addTransfer(
        fromAccount: String, toAccount: String, amount: Double, fee: Double, time: Long, remark: String,
        localBillId: Long = 0, bookName: String = "", repayment: Boolean = false,
    ) = write("add_transfer", args(
        "from_account" to fromAccount, "to_account" to toAccount, "amount" to amount, "fee" to fee,
        "time" to minute(time), "remark" to remark,
    ), localBillId, bookName, repayment)

    suspend fun updateBill(id: String, patch: BillPatch, localBillId: Long = 0) =
        updateBill(id, patch, localBillId, null)

    protected suspend fun updateBill(
        id: String, patch: BillPatch, localBillId: Long, mirror: ExternalBillModel?,
    ): WriteResult {
        val params = with(patch) {
            args(
                "id" to id, "type" to type, "amount" to amount, "time" to time?.let(::minute),
                "category" to category, "sub_category" to subCategory, "account" to account, "book" to book,
                "remark" to remark, "is_excluded" to excluded, "is_reimburse" to reimburse,
            )
        }
        require(id.isNotBlank() && params.size() > 1)
        return write("update_bill", params, localBillId, mirror = mirror)
    }

    suspend fun setBillTags(
        ids: List<String>, add: List<String> = emptyList(), remove: List<String> = emptyList(),
        createTags: Boolean = true, localBillId: Long = 0,
    ) = setBillTags(ids, add, remove, createTags, localBillId, null)

    protected suspend fun setBillTags(
        ids: List<String>, add: List<String>, remove: List<String>, createTags: Boolean,
        localBillId: Long, mirror: ExternalBillModel?,
    ): WriteResult {
        require(ids.size in 1..100 && ids.none(String::isBlank))
        require(add.isNotEmpty() || remove.isNotEmpty())
        return write("set_bill_tags", args(
            "ids" to ids, "add" to add, "remove" to remove, "create_tags" to createTags,
        ), localBillId, mirror = mirror)
    }

    suspend fun deleteBill(id: String, localBillId: Long = 0): WriteResult {
        require(id.isNotBlank())
        return write("delete_bill", args("id" to id), localBillId)
    }

    /** 成功 ID 数组与明细可能同时出现。任意一项被拒绝或两者不一致时只保留整批撤销凭证。 */
    private fun receiptIds(data: JsonElement, params: JsonObject): List<String> {
        fun id(value: JsonElement?): String {
            if (value == null || !value.isJsonPrimitive || value.asJsonPrimitive.isBoolean) return ""
            return value.asString.trim()
        }

        val arrays = listOf("bill_ids", "remoteIds", "ids", "bills", "results", "data")
            .mapNotNull { key -> data.field(key)?.takeIf { it.isJsonArray } }
        if (arrays.isNotEmpty()) {
            val groups = arrays.map { array ->
                array.asJsonArray.map { item ->
                    if (!item.isJsonObject) id(item) else {
                        val row = try {
                            McpJsonRpc.toolData(item.asJsonObject)
                        } catch (_: McpException) {
                            return emptyList()
                        }
                        id(row.field("bill_id", "remoteId", "remote_id", "id"))
                    }
                }
            }
            return groups.first().takeIf { ids -> groups.all { it == ids } }.orEmpty()
        }
        val returned = data.field("bill_id", "remoteId", "remote_id", "id")
            ?: data.field("after", "bill")?.field("bill_id", "remoteId", "remote_id", "id")
            ?: params.field("id")
        return if (returned != null) listOf(id(returned)) else params.field("ids")?.items()?.map(::id).orEmpty()
    }

    private fun result(data: JsonElement, params: JsonObject): WriteResult {
        val logId = data.field("write_log_id", "writeLogId")?.takeIf {
            it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean
        }?.asString?.trim().orEmpty()
        // 没有有效日志编号时，仍须经过 write 的核对分支，不能在写入核对记录前抛出。
        // 单笔编辑、删除与标签操作的目标由请求确定，响应中的通用 id 可能是日志 ID。
        val ids = when {
            params.has("ids") -> params.items("ids").map { it.asString }
            params.has("id") -> listOf(params.str("id"))
            else -> receiptIds(data, params)
        }
        return WriteResult(
            logId, ids.firstOrNull().orEmpty(), "",
            transport.auditJson(data.field("before", "before_summary")),
            transport.auditJson(data.field("after", "after_summary") ?: params), ids,
        )
    }

    // 发出写请求后，即使页面销毁也要完成本地审计；已提交的操作绝不因本地落库失败再次调起 URI。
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
        action: String, params: JsonObject, localBillId: Long, book: String = "", repayment: Boolean = false,
        mirror: ExternalBillModel? = null,
    ): WriteResult = guardedWrite(if (action.startsWith("add_")) localBillId else 0L) {
        withContext(NonCancellable) {
            val db = Db.get()
            val data = transport.callChecked(action, params, beforeSend = {
                // 写锁和握手都可能耗时。失效的本地版本不能发出，也不能按连接故障降级至 URI。
                if (isCurrent?.invoke() == false) {
                    throw McpException(McpException.Kind.AUDIT, "本地账单已变更，已取消本次写入")
                }
            }, verifyTarget = YiMuWriteTarget.verifier(params, action, mirror?.tagNames()))
            val result = result(data, params)
            val now = System.currentTimeMillis()
            val inputs = when (action) {
                "add_bills" -> params.items("bills")
                "add_bill", "add_transfer" -> listOf(params)
                else -> emptyList()
            }
            val ids = result.remoteIds
            val complete = ids.isNotEmpty() && ids.none(String::isBlank) &&
                ids.distinct().size == ids.size && (inputs.isEmpty() || ids.size == inputs.size)
            val fields = inputs.ifEmpty { listOf(params) }
            val logTrusted = trustedId(result.writeLogId, fields)
            val billsTrusted = ids.all { it.isBlank() || trustedId(it, fields) }
            if (!logTrusted || !billsTrusted) {
                // 保留可撤销的真实凭证或本地核对入口，不存可疑编号，不把回显作为镜像主键。
                val log = McpAuditService.requireReview(localBillId, action, result.writeLogId.takeIf { logTrusted })
                if (complete && (action == "add_bill" || action == "add_transfer")) {
                    return@withContext WriteResult(log, if (billsTrusted) result.remoteId else "",
                        "", "", "", emptyList(), needsReview = true)
                }
                throw McpException(McpException.Kind.AUDIT, "一木写入凭证异常，请先核对写入记录")
            }
            try {
                db.withTransaction {
                    // 已收到写入日志却缺少账单 ID 时，仅保留可撤销凭证，不猜测账单映射。
                    // 编辑每一步都在同一事务内写审计和镜像，打标失败不影响已提交的字段。
                    val previous = mirror?.let { db.externalBillDao().find("yimu_mcp", it.remoteId) }
                    if (mirror != null) db.externalBillDao().upsert(mirror)
                    val count = if (complete) ids.size else 1
                    repeat(count) { index ->
                        val id = if (complete) ids[index] else ""
                        val input = inputs.getOrNull(index)
                        val before = if (action == "update_bill" || action == "set_bill_tags")
                            editSnapshot(action, previous, result.beforeJson) else "***"
                        val after = if (complete && action == "add_bills" && input != null && data.field("after") == null)
                            transport.auditJson(input) else editSnapshot(action, mirror, result.afterJson)
                        db.mcpWriteAuditDao().insert(McpWriteAuditModel(
                            writeLogId = result.writeLogId, remoteBillId = id, localBillId = localBillId,
                            action = action, createdAt = now,
                            beforeJson = AuditSnapshot.seal(before, result.writeLogId, id, before = true),
                            afterJson = AuditSnapshot.seal(after, result.writeLogId, id, before = false),
                        ))
                        if (input != null && id.isNotBlank()) {
                            val row = input.bill()
                            val type = if (action != "add_transfer") row.type
                                else if (repayment || data.str("type") == "repayment") "repayment" else "transfer"
                            db.externalBillDao().upsert(row.copy(
                                remoteId = id, origin = "self_written", type = type, bookName = book.ifBlank { row.bookName },
                            ).withFingerprint())
                        }
                    }
                }
            } catch (_: Exception) {
                throw McpException(McpException.Kind.AUDIT, "一木已写入，本地记录保存失败，请核对后再操作")
            }
            if (mirror != null) YiMuSyncBatch.mirrorChanged(mirror.remoteId)
            if (!complete) {
                throw McpException(McpException.Kind.AUDIT, "一木未完整确认本次写入，请查看撤销记录并核对账单")
            }
            result.copy(beforeJson = "", afterJson = "")
        }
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
            if (row.beforeJson.startsWith("***")) dao.delete("yimu_mcp", row.remoteBillId)
            return
        }
        val original = before.bill()
        if (row.action == "set_bill_tags") {
            if (before.field("tags") != null) dao.update(current.copy(tagsJson = original.tagsJson))
            return
        }
        fun field(name: String, fallback: String) =
            before.field(name)?.takeIf { it.isJsonPrimitive }?.asString ?: fallback
        dao.update(current.copy(
            type = original.type.ifBlank { current.type },
            money = original.money.takeIf { it > 0 } ?: current.money,
            time = original.time.takeIf { it > 0 } ?: current.time,
            category = field("category", current.category), subCategory = field("sub_category", current.subCategory),
            bookName = field("book", current.bookName), account = field("account", current.account),
            remark = field("remark", current.remark),
            isExcluded = if (before.field("is_excluded") != null) original.isExcluded else current.isExcluded,
        ).withFingerprint())
    }

    suspend fun undoWrite(id: String) = undoWrites(listOf(id))

    internal suspend fun undoWrites(ids: List<String>) = lock.withLock {
        require(ids.isNotEmpty() && ids.none(String::isBlank))
        if (ids.any(McpAuditService::requiresManualReview)) {
            throw McpException(McpException.Kind.AUDIT, "未收到写入回执，请在一木核对后手动解除关联")
        }
        val db = Db.get()
        val audits = db.mcpWriteAuditDao()
        for (id in ids.asReversed().distinct()) {
            val rows = audits.forWrite(id)
            if (rows.isNotEmpty() && rows.all { it.undone }) continue
            withContext(NonCancellable) {
                val targets = rows.map { it.remoteBillId }.filter(String::isNotBlank).toSet()
                val response = transport.callChecked(
                    "undo_write", args("id" to id), verifyTarget = YiMuWriteTarget.undoVerifier(id, targets),
                )
                val confirmed = response.flag("undone", "success", "ok") ||
                    response.str("status").lowercase() in setOf("ok", "undone", "success") ||
                    response.str("undone_write_log_id") == id
                if (!confirmed) invalidResponse()
                db.withTransaction {
                    audits.markUndone(id)
                    for (row in rows) {
                        if (row.action.startsWith("add_") && row.remoteBillId.isNotEmpty()) {
                            db.externalBillDao().delete("yimu_mcp", row.remoteBillId)
                        } else if (!row.undone) restoreEdit(row)
                    }
                }
                rows.forEach {
                    YiMuSyncBatch.invalidate(it.localBillId)
                    YiMuSyncBatch.mirrorChanged(it.remoteBillId)
                }
            }
        }
    }
}
