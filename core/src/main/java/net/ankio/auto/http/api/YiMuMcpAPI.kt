package net.ankio.auto.http.api

import org.ezbook.server.log.ServerLog
import java.io.InputStream
import kotlinx.coroutines.CancellationException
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
