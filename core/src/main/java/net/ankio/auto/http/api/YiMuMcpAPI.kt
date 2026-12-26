package net.ankio.auto.http.api

import org.ezbook.server.log.ServerLog
import androidx.room.withTransaction
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.ledger.yimu.LedgerBinding
import org.ezbook.server.ledger.yimu.boundTo
import org.ezbook.server.ledger.yimu.sameVersion
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.projectAmount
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
import org.ezbook.server.refund.forDisplay
import org.ezbook.server.refund.saveSelection
import org.ezbook.server.refund.hasSelection
import org.ezbook.server.refund.selectionFingerprint
import org.ezbook.server.db.model.ExternalBillModel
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
    suspend fun deleteDuplicateRemote(config: YiMuMcpConfig, id: Long) = call(config) {
        YiMuReviewPipeline(it).resolveDuplicateDeleteRemote(id)
    }

    suspend fun refundCandidates(bill: BillInfoModel, config: YiMuMcpConfig): List<ExternalBillModel> {
        if (!config.enabled) return emptyList()
        return RefundCandidateFinder(YiMuConnection.client(config)).find(bill)
    }

    suspend fun matchRefund(bill: BillInfoModel, config: YiMuMcpConfig) = YiMuSyncBatch.run {
        RefundMatchTool().match(bill, refundCandidates(bill, config), config)
    }

    fun refundFingerprint(row: ExternalBillModel): String = row.selectionFingerprint()

    /** 只接受选取候选时捕获的连接和版本。不得从保存时的配置或同编号镜像补领。 */
    suspend fun saveRefundDraft(
        bill: BillInfoModel, matchId: Long, selectionBinding: String, selectionFingerprint: String = "",
    ): Long {
        val draft = BillAPI.snapshot(bill)
        return ledgerMutation.withLock {
            BillAPI.putChecked(draft) { id ->
                saveSelection(draft.copy(id = id), matchId, selectionBinding, selectionFingerprint)
            }.also { if (it > 0) YiMuSyncBatch.invalidate(it) }
        }
    }

    suspend fun attachRefundSuggestion(matchId: Long, bill: BillInfoModel) {
        if (matchId <= 0 || bill.id <= 0 || bill.extendData.isBlank()) return
        ledgerMutation.withLock {
            val db = Db.get()
            db.withTransaction {
                // 兼容旧版未附着建议。不能用此入口替换已经隔离或已落账的选择。
                val dao = db.refundMatchDao()
                val row = dao.byId(matchId) ?: return@withTransaction
                if (row.hasSelection || dao.byLocalBill(bill.id).isNotEmpty() ||
                    db.mcpWriteAuditDao().activeForBill(bill.id).isNotEmpty()) return@withTransaction
                dao.attachSuggestion(matchId, bill.id, bill.extendData, bill.money)
            }
        }
    }

    /** 批次从排队开始观察解绑，避免旧快照在关联消失后被当成新账单。 */
    suspend fun syncBatchContext(): kotlin.coroutines.CoroutineContext =
        kotlin.coroutines.coroutineContext[YiMuSyncBatch] ?: kotlin.coroutines.EmptyCoroutineContext

    suspend fun <T> withSyncBatch(block: suspend () -> T) = YiMuSyncBatch.run(block)

    suspend fun activeWrite(localBillId: Long) = McpAuditService.activeWrite(localBillId)
    suspend fun hasUnconfirmedAdd(localBillId: Long) =
        localBillId > 0 && Db.get().mcpWriteAuditDao().hasUnconfirmedAdd(localBillId)

    suspend fun dismiss(row: McpWriteAuditModel) = McpAuditService.dismiss(row.writeLogId, row)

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
            if (link == null || !link.boundTo(ref.binding) || link.remoteBillId != ref.remoteId || link.writeLogId != ref.writeLogId) {
                return@withTransaction 0L
            }
            // 一木中手工变更过的标签才是本次编辑的差集基准。普通浏览不创建镜像。
            ref.remoteSnapshot?.let { row ->
                val dao = db.externalBillDao()
                val old = dao.find("yimu_mcp", row.remoteId)
                if (old != ref.mirrorAtRead && (old == null || !row.sameVersion(old))) return@withTransaction 0L
                dao.upsert(row.copy(
                    origin = "self_written", refundedAmount = maxOf(old?.refundedAmount ?: 0.0, row.refundedAmount),
                    reviewState = old?.reviewState ?: "none", suggestedPatchJson = old?.suggestedPatchJson.orEmpty(),
                ))
            }
            db.billInfoDao().update(BillAPI.snapshot(bill))
            bill.id
        }.also {
            if (it > 0) {
                YiMuSyncBatch.mirrorChanged(ref.remoteId)
                BillExportSignal.notifyCommitted()
            }
        }
    }

    /** 展示 ID 永不进入写入协议、审计的本地 ID 或本地账单表。 */
    suspend fun updateRemoteOnlyBill(
        config: YiMuMcpConfig, remoteId: String, editedBill: BillInfoModel, initialTags: List<String>,
        expected: RemoteBillRef? = null,
    ) = remoteOnly(config, remoteId, expected, deleting = false) { client, original ->
        require(editedBill.id <= 0 && editedBill.type in listOf(BillType.Expend, BillType.Income))
        require(original.type in listOf("expense", "income") && initialTags.toSet() == expected?.initialTags?.toSet())
        val input = BillAPI.snapshot(editedBill).asInput(splitIncome = true)
        client.updateLinkedBill(remoteId, 0L, input.copy(amount = requireNotNull(projectAmount(editedBill.money, editedBill.currency, SettingUtils.baseCurrency()))),
            assetEnabled = true, original = original)
    }

    suspend fun deleteRemoteOnlyBill(config: YiMuMcpConfig, remoteId: String, expected: RemoteBillRef? = null) =
        remoteOnly(config, remoteId, expected, deleting = true) { client, _ -> client.deleteBill(remoteId) }

    private suspend fun remoteOnly(
        config: YiMuMcpConfig, remoteId: String, expected: RemoteBillRef?, deleting: Boolean,
        write: suspend (YiMuMcpClient, org.ezbook.server.db.model.ExternalBillModel) -> Unit,
    ) = call(config) { client ->
        ledgerMutation.withLock {
            val db = Db.get()
            val snapshot = expected?.remoteSnapshot
            if (snapshot == null || !expected.remoteOnly || expected.binding != client.binding ||
                remoteId.isBlank() || remoteId != snapshot.remoteId || expected.remoteId != remoteId ||
                db.mcpWriteAuditDao().contexts(listOf(remoteId)).isNotEmpty() ||
                db.refundMatchDao().hasActiveLink(0L, remoteId)) {
                throw McpException(McpException.Kind.AUDIT, "账单关联已变更，请刷新后重试")
            }
            LedgerBinding.ensure(client.binding)
            // 远端可能短暂返回刚写入前的旧版本。即使回读仍旧，另一编辑器更新过的镜像也不能被覆盖。
            val mirror = db.externalBillDao().find("yimu_mcp", remoteId)
            if (mirror != expected.mirrorAtRead && (mirror == null || !snapshot.sameVersion(mirror))) {
                throw McpException(McpException.Kind.AUDIT, "一木账单已变更，请刷新后重新编辑")
            }
            try {
                val current = client.recheck(snapshot)
                write(client, current)
            } catch (e: McpException) {
                if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
                if (!deleting) {
                    withContext(NonCancellable) { McpAuditService.remoteGone(0L, remoteId) }
                    throw e
                }
            }
            if (deleting) withContext(NonCancellable) { McpAuditService.remoteGone(0L, remoteId) }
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

    suspend fun refundMatches(limit: Int = 100, offset: Int = 0) = Db.get().refundMatchDao().list(limit, offset).map { it.forDisplay() }
    suspend fun refundWrites() = Db.get().refundMatchDao().withWrites().map { it.forDisplay() }

    fun parseConfig(text: String) = YiMuMcpConfigParser.parse(text)

    /** 试连不替换已保存配置的会话，也不写能力、绑定、游标或失败状态。 */
    suspend fun probe(config: YiMuMcpConfig): LedgerCapabilities = probeOnly(config).second

    private suspend fun probeOnly(config: YiMuMcpConfig): Pair<YiMuMcpClient, LedgerCapabilities> {
        val client = try { YiMuMcpClient(config) } catch (_: SecurityException) {
            throw McpException(McpException.Kind.AUTH, "请检查一木 MCP 地址及回环限制")
        }
        try {
            client.ping()
            return client to client.probeCapabilities(persist = false)
        } catch (failure: McpException) {
            ServerLog.w("YiMuMcpAPI.call failed ${failure.diagnostic()}")
            throw failure
        }
    }

    suspend fun confirmBinding(config: YiMuMcpConfig): LedgerCapabilities {
        val (client, caps) = probeOnly(config)
        LedgerBinding.confirm(client)
        YiMuConnection.install(config, client)
        return caps
    }

    suspend fun syncCatalog(config: YiMuMcpConfig) = call(config) { YiMuCatalogSyncer(it).sync() }
    suspend fun queryBills(config: YiMuMcpConfig, query: BillQuery) = call(config) { it.queryAllBills(query) }
    suspend fun importFile(input: InputStream) = YiMuFileImporter.importFile(input)
    suspend fun audits(page: Int = 1, pageSize: Int = 50) = McpAuditService.list(page, pageSize)
    suspend fun undo(config: YiMuMcpConfig, id: String) = undo(config, listOf(id))
    suspend fun undo(config: YiMuMcpConfig, ids: List<String>) = undo(config, ids, null)
    suspend fun undo(config: YiMuMcpConfig, row: McpWriteAuditModel) = undo(config, listOf(row.writeLogId), row)

    private suspend fun undo(config: YiMuMcpConfig, ids: List<String>, row: McpWriteAuditModel?) = call(config) { client ->
        ledgerMutation.withLock {
            // 关联退款走专用入口，避免撤销单步后本地可退余额仍为旧值。
            if (refundWrites().any { match -> match.status !in setOf("undone", "isolated") && match.writeIds().any { it in ids } }) {
                throw McpException(McpException.Kind.TOOL, "请从退款记录撤销整笔退款")
            }
            McpAuditService(client).undo(ids, row)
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
            Db.get().withTransaction {
                if (LedgerBinding.current() == config.bindingLabel()) {
                    Db.get().ledgerSyncStateDao().recordFailure(safe.message.orEmpty(), System.currentTimeMillis())
                }
            }
        }
        throw safe
    }
}
