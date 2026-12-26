package net.ankio.auto.http.api

import kotlinx.coroutines.CancellationException
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.YiMuAdapter
import org.ezbook.server.ledger.yimu.YiMuBillPuller
import org.ezbook.server.ledger.yimu.YiMuCatalogSyncer
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuMcpConfigParser
import org.ezbook.server.ledger.yimu.YiMuRemoteBills
import org.ezbook.server.ledger.yimu.YiMuReviewPipeline
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.log.ServerLog
import org.ezbook.server.refund.RefundCandidateFinder
import org.ezbook.server.refund.RefundExecutor
import org.ezbook.server.refund.RefundMatchTool
import org.ezbook.server.refund.saveSelection
import org.ezbook.server.refund.selectionFingerprint
import org.ezbook.server.tools.runCatchingExceptCancel

object YiMuMcpAPI {
    fun resetForTest() = YiMuConnection.resetForTest()

    suspend fun pullAndReview(config: YiMuMcpConfig, days: Int? = null) = call(config) {
        YiMuBillPuller(it, YiMuReviewPipeline(it, config.reviewMode)).pullAndReview(days)
    }

    suspend fun pendingReviews() = Db.get().externalBillDao().pending()
    suspend fun applyReview(config: YiMuMcpConfig, id: Long) = call(config) {
        YiMuReviewPipeline(it).applyReviewSuggestion(id)
    }
    suspend fun ignoreReview(id: Long) = YiMuReviewPipeline.ignoreReview(id)

    suspend fun bufferReviews(sinceMillis: Long): List<ExternalBillModel> =
        Db.get().externalBillDao().bufferReviews(sinceMillis)

    suspend fun resolveDuplicate(
        config: YiMuMcpConfig, externalBillId: Long, resolution: DuplicateResolution,
        options: LedgerSyncOptions = LedgerSyncOptions(), launcher: UriLauncher = UriLauncher { false },
    ): LedgerSyncResult = YiMuRemoteBills(config).resolve(externalBillId, resolution, options, launcher)

    suspend fun updateRemoteBill(
        config: YiMuMcpConfig, remoteId: String, editedBill: BillInfoModel, initialTags: List<String>, localBillId: Long = 0L,
    ): LedgerSyncResult = YiMuRemoteBills(config).update(remoteId, BillAPI.snapshot(editedBill), initialTags, localBillId)

    suspend fun deleteRemoteBill(
        config: YiMuMcpConfig, remoteId: String, localBillId: Long = 0L,
    ): LedgerSyncResult = YiMuRemoteBills(config).delete(remoteId, localBillId)

    suspend fun refundCandidates(bill: BillInfoModel, config: YiMuMcpConfig): List<ExternalBillModel> {
        val client = if (config.enabled) runCatchingExceptCancel { YiMuConnection.client(config) }.getOrNull() else null
        return RefundCandidateFinder(client).find(bill)
    }

    suspend fun matchRefund(bill: BillInfoModel, config: YiMuMcpConfig) = YiMuSyncBatch.run {
        RefundMatchTool().match(bill, refundCandidates(bill, config), config)
    }

    fun refundFingerprint(row: ExternalBillModel): String = row.selectionFingerprint()

    suspend fun saveRefundDraft(
        bill: BillInfoModel, matchId: Long, selectionFingerprint: String = "",
    ): Long {
        val draft = BillAPI.snapshot(bill)
        return BillAPI.putChecked(draft) { id ->
            saveSelection(draft.copy(id = id), matchId, selectionFingerprint)
        }.also { if (it > 0) YiMuSyncBatch.invalidate(it) }
    }

    /** 批次从排队开始观察解绑，避免旧快照在关联消失后被当成新账单。 */
    suspend fun syncBatchContext(): kotlin.coroutines.CoroutineContext =
        kotlin.coroutines.coroutineContext[YiMuSyncBatch] ?: kotlin.coroutines.EmptyCoroutineContext

    suspend fun <T> withSyncBatch(block: suspend () -> T) = YiMuSyncBatch.run(block)

    suspend fun executeRefund(
        bill: BillInfoModel, config: YiMuMcpConfig, options: LedgerSyncOptions = LedgerSyncOptions(),
        launcher: UriLauncher = UriLauncher { false },
    ) = RefundExecutor(config, options.isCurrent).execute(bill) {
        YiMuAdapter { config }.syncBill(bill.copy(extendData = ""), options, launcher)
    }

    fun parseConfig(text: String) = YiMuMcpConfigParser.parse(text)

    /** 试连不替换已保存配置的会话，也不写能力、游标或失败状态。 */
    suspend fun probe(config: YiMuMcpConfig): LedgerCapabilities {
        val client = try { YiMuMcpClient(config) } catch (_: SecurityException) {
            throw McpException(McpException.Kind.AUTH, "请检查一木 MCP 地址及回环限制")
        }
        try {
            client.ping()
            return client.probeCapabilities(persist = false)
        } catch (failure: McpException) {
            ServerLog.w("YiMuMcpAPI.call failed ${failure.diagnostic()}")
            throw failure
        }
    }

    suspend fun syncCatalog(config: YiMuMcpConfig) = call(config) { YiMuCatalogSyncer(it).sync() }
    suspend fun queryBills(config: YiMuMcpConfig, query: BillQuery) = call(config) { it.queryAllBills(query) }
    private suspend fun <T> call(
        config: YiMuMcpConfig, action: suspend (YiMuMcpClient) -> T,
    ): T = try {
        action(YiMuConnection.client(config))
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
