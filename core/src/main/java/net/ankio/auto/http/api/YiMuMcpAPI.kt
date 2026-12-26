package net.ankio.auto.http.api

import org.ezbook.server.log.ServerLog
import androidx.room.withTransaction
import org.ezbook.server.ledger.yimu.RemoteBillRef
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.BillState
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.ledger.yimu.asInput
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.McpAuditService
import org.ezbook.server.ledger.yimu.YiMuAdapter
import org.ezbook.server.ledger.yimu.YiMuBillPuller
import org.ezbook.server.ledger.yimu.YiMuCatalogSyncer
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuFileImporter
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuMcpConfigParser
import org.ezbook.server.ledger.yimu.YiMuReviewPipeline
import org.ezbook.server.ledger.yimu.ledgerMutation
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.refund.RefundCandidateFinder
import org.ezbook.server.refund.RefundExecutor
import org.ezbook.server.refund.RefundMatchTool
import org.ezbook.server.refund.writeIds
import org.ezbook.server.tools.runCatchingExceptCancel

object YiMuMcpAPI {
    suspend fun pullAndReview(config: YiMuMcpConfig, days: Int? = null) = call(config) {
        YiMuBillPuller(it, YiMuReviewPipeline(it, config.reviewMode)).pullAndReview(days)
    }

    suspend fun pendingReviews() = Db.get().externalBillDao().pending()
    suspend fun applyReview(config: YiMuMcpConfig, id: Long) = call(config) {
        YiMuReviewPipeline(it).applyReviewSuggestion(id)
    }
    suspend fun ignoreReview(id: Long) = YiMuReviewPipeline.ignoreReview(id)
    suspend fun deleteDuplicateRemote(config: YiMuMcpConfig, id: Long) = call(config) {
        YiMuReviewPipeline(it).resolveDuplicateDeleteRemote(id)
    }

    suspend fun refundCandidates(bill: BillInfoModel, config: YiMuMcpConfig) =
        RefundCandidateFinder(runCatchingExceptCancel { YiMuConnection.client(config) }.getOrNull()).find(bill)

    suspend fun matchRefund(bill: BillInfoModel, config: YiMuMcpConfig) =
        RefundMatchTool().match(bill, refundCandidates(bill, config), config)

    suspend fun attachRefundSuggestion(matchId: Long, bill: BillInfoModel) {
        if (matchId > 0 && bill.id > 0 && bill.extendData.isNotBlank()) {
            Db.get().refundMatchDao().attachSuggestion(matchId, bill.id, bill.extendData, bill.money)
        }
    }

    /** 批次从排队开始观察解绑，避免旧快照在关联消失后被当成新账单。 */
    suspend fun syncBatchContext(): kotlin.coroutines.CoroutineContext =
        kotlin.coroutines.coroutineContext[YiMuSyncBatch] ?: kotlin.coroutines.EmptyCoroutineContext

    suspend fun <T> withSyncBatch(block: suspend () -> T) = YiMuSyncBatch.run(block)

    suspend fun activeWrite(localBillId: Long) = McpAuditService.activeWrite(localBillId)
    suspend fun hasUnconfirmedAdd(localBillId: Long) =
        localBillId > 0 && Db.get().mcpWriteAuditDao().hasUnconfirmedAdd(localBillId)

    suspend fun dismiss(writeLogId: String) = McpAuditService.dismiss(writeLogId)

    suspend fun deletableWrite(localBillId: Long) = McpAuditService.linkedBill(localBillId, forUpdate = false)

    suspend fun deleteRemoteBill(
        config: YiMuMcpConfig, localBillId: Long, expectedWriteLogId: String? = null,
        isCurrent: (suspend () -> Boolean)? = null,
    ) = call(config) { client ->
        McpAuditService(client.forSync(isCurrent)).deleteRemoteBill(localBillId, expectedWriteLogId)
    }

    /** 只替换打开编辑器时的缓存版本，避免并发清理、删除或解绑后将旧投影视作新账单。 */
    suspend fun saveLinkedEdit(bill: BillInfoModel, ref: RemoteBillRef): Long = ledgerMutation.withLock {
        val db = Db.get()
        db.withTransaction {
            val expected = ref.localSnapshot ?: return@withTransaction 0L
            if (expected.id != bill.id || expected != db.billInfoDao().queryId(bill.id) ||
                expected.state != BillState.Synced) return@withTransaction 0L
            val link = McpAuditService.linkedBill(bill.id, forUpdate = true)
            if (link == null || link.remoteBillId != ref.remoteId || link.writeLogId != ref.writeLogId) {
                return@withTransaction 0L
            }
            // 一木中手工变更过的标签才是本次编辑的差集基准。普通浏览不创建镜像。
            ref.remoteSnapshot?.let { row ->
                val dao = db.externalBillDao()
                val old = dao.find("yimu_mcp", row.remoteId)
                dao.upsert(row.copy(
                    origin = "self_written", refundedAmount = maxOf(old?.refundedAmount ?: 0.0, row.refundedAmount),
                    reviewState = old?.reviewState ?: "none", suggestedPatchJson = old?.suggestedPatchJson.orEmpty(),
                ))
            }
            db.billInfoDao().update(BillAPI.snapshot(bill))
            bill.id
        }.also { if (it > 0) BillExportSignal.notifyCommitted() }
    }

    /** 展示 ID 永不进入写入协议、审计的本地 ID 或本地账单表。 */
    suspend fun updateRemoteOnlyBill(
        config: YiMuMcpConfig, remoteId: String, editedBill: BillInfoModel, initialTags: List<String>,
    ) = remoteOnly(config, remoteId, deleting = false) { client ->
        require(editedBill.id <= 0 && editedBill.type in listOf(BillType.Expend, BillType.Income))
        client.updateLinkedBill(remoteId, 0L, BillAPI.snapshot(editedBill).asInput(splitIncome = true),
            assetEnabled = true, initialTags = initialTags)
    }

    suspend fun deleteRemoteOnlyBill(config: YiMuMcpConfig, remoteId: String) =
        remoteOnly(config, remoteId, deleting = true) { it.deleteBill(remoteId) }

    private suspend fun remoteOnly(
        config: YiMuMcpConfig, remoteId: String, deleting: Boolean, write: suspend (YiMuMcpClient) -> Unit,
    ) = call(config) { client ->
        require(remoteId.isNotBlank())
        ledgerMutation.withLock {
            val db = Db.get()
            // 等待写锁期间可能已经建立本地关联或开始退款，不能绕过关联账单的版本检查。
            if (db.mcpWriteAuditDao().contexts(listOf(remoteId)).isNotEmpty() ||
                db.refundMatchDao().hasActiveLink(0L, remoteId)) {
                throw McpException(McpException.Kind.AUDIT, "账单关联已变更，请刷新后重试")
            }
            withContext(NonCancellable) {
                try {
                    write(client)
                } catch (e: McpException) {
                    if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
                    if (!deleting) {
                        McpAuditService.remoteGone(0L, remoteId)
                        throw e
                    }
                }
                if (deleting) McpAuditService.remoteGone(0L, remoteId)
            }
        }
    }

    suspend fun executeRefund(
        bill: BillInfoModel, config: YiMuMcpConfig, options: LedgerSyncOptions = LedgerSyncOptions(),
        launcher: UriLauncher = UriLauncher { false },
    ) = RefundExecutor(config, options.isCurrent).execute(bill) {
        YiMuAdapter { config }.syncLocked(bill.copy(extendData = ""), options, launcher)
    }

    suspend fun undoRefundMatch(config: YiMuMcpConfig, matchId: Long) = call(config) {
        RefundExecutor(config).undoRefundMatch(matchId)
    }

    suspend fun refundMatches(limit: Int = 100, offset: Int = 0) = Db.get().refundMatchDao().list(limit, offset)
    suspend fun refundWrites() = Db.get().refundMatchDao().withWrites()

    fun parseConfig(text: String) = YiMuMcpConfigParser.parse(text)

    suspend fun probe(config: YiMuMcpConfig): LedgerCapabilities = call(config, reconnect = true) {
        it.ping()
        it.probeCapabilities()
    }

    suspend fun syncCatalog(config: YiMuMcpConfig) = call(config) { YiMuCatalogSyncer(it).sync() }
    suspend fun queryBills(config: YiMuMcpConfig, query: BillQuery) = call(config) { it.queryAllBills(query) }
    suspend fun importFile(input: InputStream) = YiMuFileImporter.importFile(input)
    suspend fun audits(page: Int = 1, pageSize: Int = 50) = McpAuditService.list(page, pageSize)
    suspend fun undo(config: YiMuMcpConfig, id: String) = undo(config, listOf(id))
    suspend fun undo(config: YiMuMcpConfig, ids: List<String>) = call(config) { client ->
        ledgerMutation.withLock {
            // 关联退款走专用入口，避免撤销单步后本地可退余额仍为旧值。
            if (refundWrites().any { match -> match.status != "undone" && match.writeIds().any { it in ids } }) {
                throw McpException(McpException.Kind.TOOL, "请从退款记录撤销整笔退款")
            }
            McpAuditService(client).undo(ids)
        }
    }

    private suspend fun <T> call(
        config: YiMuMcpConfig, reconnect: Boolean = false, action: suspend (YiMuMcpClient) -> T,
    ): T = try {
        action(YiMuConnection.client(config, reconnect))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val safe = when (e) {
            is McpException -> e
            is SecurityException -> McpException(McpException.Kind.AUTH, "请检查一木 MCP 地址及回环限制")
            else -> McpException(McpException.Kind.PROTOCOL, "一木 MCP 操作失败，请检查配置和数据")
        }
        ServerLog.w("YiMuMcpAPI.call failed ${safe.diagnostic()}")
        runCatchingExceptCancel {
            Db.get().ledgerSyncStateDao().recordFailure(safe.message.orEmpty(), System.currentTimeMillis())
        }
        throw safe
    }
}
