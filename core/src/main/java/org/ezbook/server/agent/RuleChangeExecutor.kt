package org.ezbook.server.agent

import kotlinx.coroutines.CancellationException

import androidx.room.withTransaction
import com.google.gson.JsonParser
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.RuleChangeAuditModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.ledgerMutation

/** 只由确认按钮调用。工具注册表没有对该执行器的引用。 */
class RuleChangeExecutor(
    private val db: AppDatabase = Db.get(),
    private val validator: RuleChangeValidator = RuleChangeValidator(db),
) {
    suspend fun history(offset: Int = 0, limit: Int = 50) =
        db.ruleChangeAuditDao().list(limit = limit, offset = offset)

    fun details(row: RuleChangeAuditModel): List<String> = buildList {
        val before = snapshot(row.beforeJson).associateBy { it.key }
        val after = snapshot(row.afterJson).associateBy { it.key }
        for (key in before.keys + after.keys) {
            before[key]?.let { add("−  ${it.description()}") }
            after[key]?.let { add("+  ${it.description()}") }
        }
    }

    suspend fun apply(plan: RuleChangePlan, selectedIds: Set<Int>): AppliedChanges {
        val approved = plan.mutations.filter { it.index in selectedIds }
        if (approved.isEmpty() || approved.size != selectedIds.size) invalid("selection")
        val state = db.withTransaction { db.ruleState() }
        val changes = validator.revalidate(state.rows, state.catalog, approved)
        // 取消勾选可能改变覆盖关系，不能沿用整份草案的一木候选。
        val preview = validator.evaluator.compare(db, state, changes)
        return db.withTransaction {
            if (!state.matches(db.ruleState())) invalid("stale")
            val before = changes.mapNotNull { it.before }
            before.forEach { it.remove(db) }
            val after = changes.mapNotNull { it.after }.map { row -> row.copy(id = row.insert(db)) }
            val audit = RuleChangeAuditModel(
                summary = plan.summary,
                operationsJson = json.toJson(changes.map { JsonParser.parseString(it.input) }),
                beforeJson = json.toJson(before), afterJson = json.toJson(after),
            )
            AppliedChanges(db.ruleChangeAuditDao().insert(audit), preview.corrections, state.binding)
        }
    }

    suspend fun rollback(auditId: Long) = db.withTransaction {
        val dao = db.ruleChangeAuditDao()
        val audit = dao.get(auditId) ?: invalid("audit")
        if (audit.undone) return@withTransaction
        val before = snapshot(audit.beforeJson)
        val after = snapshot(audit.afterJson)
        val rows = db.ruleRows()
        // 回滚不会覆盖之后的人工作业，也不允许 REPLACE 悄悄挤掉同名资产。
        val affected = (before + after).map { it.key }.toSet()
        if (rows.filter { it.key in affected }.toSet() != after.toSet()) invalid("stale")
        if (before.any { original -> original.table != RuleTable.RULE && rows.any {
                it.key !in affected && it.table == original.table && original.name == it.name
            } }) invalid("duplicate")
        after.forEach { it.remove(db) }
        before.forEach { it.insert(db) }
        check(dao.markUndone(auditId) == 1)
    }

    private fun snapshot(value: String) = json.fromJson(value, Array<RuleRow>::class.java).toList()

    /** 单独确认后才联网；按试跑时的输入分别核对镜像、远端和本地识别上下文。 */
    suspend fun correctHistory(applied: AppliedChanges, config: YiMuMcpConfig): HistoryResult {
        var updated = 0
        var processed = 0
        try {
            val client = YiMuConnection.client(config)
            if (applied.binding != client.binding) return HistoryResult(0, applied)
            for (group in applied.corrections.chunked(50)) {
                val bills = client.queryAllBills(BillQuery(ids = group.map { it.remoteId }, includeExcluded = true))
                for (target in group) {
                    ledgerMutation.withLock {
                        val mirror = db.externalBillDao().byId(target.mirrorId) ?: return@withLock
                        val remote = bills.singleOrNull { it.remoteId == target.remoteId } ?: return@withLock
                        val now = System.currentTimeMillis()
                        if (target.time !in (now - 7 * DAY)..now || mirror.source != "yimu_mcp" ||
                            !target.matches(mirror) || !target.matches(remote)) return@withLock
                        suspend fun contextCurrent(): Boolean {
                            val context = db.mcpWriteAuditDao().contexts(listOf(target.remoteId)).firstOrNull()?.local
                            return target.matchesContext(context)
                        }
                        var stale = false
                        try {
                            client.forSync {
                                val audit = db.ruleChangeAuditDao().get(applied.auditId)
                                stale = audit == null || audit.undone || target.time < System.currentTimeMillis() - 7 * DAY ||
                                    db.externalBillDao().byId(target.mirrorId) != mirror || !contextCurrent()
                                !stale
                            }.correctCategory(mirror, target.category)
                            updated++
                        } catch (e: McpException) {
                            // 仅跳过本地写前校验已经淘汰的候选，真正的审计异常或远端失败仍须报告。
                            if (!stale || e.kind != McpException.Kind.AUDIT) throw e
                        }
                    }
                    processed++
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 已成功和复核时失效的项目都不再提交。仅保留中断项及尚未处理的项目。
        }
        return HistoryResult(updated, AppliedChanges(applied.auditId, applied.corrections.drop(processed), applied.binding))
    }
}

class HistoryResult internal constructor(val updated: Int, val remaining: AppliedChanges)
