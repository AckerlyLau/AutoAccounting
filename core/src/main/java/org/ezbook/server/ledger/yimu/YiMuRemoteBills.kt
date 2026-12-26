package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.tools.projectAmount

/** 展示 ID 永不参与写入。直接编辑/删除只改变远端投影，缓冲区历史保持原样。 */
internal class YiMuRemoteBills(private val config: YiMuMcpConfig) {
    private val db get() = Db.get()
    private val mirrors get() = db.externalBillDao()
    private val links get() = db.mcpWriteAuditDao()

    private fun failed(message: String) = LedgerSyncResult.failed(message, LedgerChannel.MCP)
    private fun success(remoteId: String) = LedgerSyncResult(true, LedgerChannel.MCP, remoteId)

    private suspend fun attempt(action: suspend () -> LedgerSyncResult): LedgerSyncResult = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: McpException) {
        failed(e.message ?: "一木操作失败，请重试")
    } catch (_: SecurityException) {
        failed("请检查一木 MCP 地址及回环限制")
    } catch (_: Exception) {
        failed("一木账单操作失败，请刷新后重试")
    }

    private suspend fun input(bill: BillInfoModel): BillInput {
        if (bill.type !in listOf(BillType.Income, BillType.Expend)) {
            throw McpException(McpException.Kind.TOOL, "转账或还款不支持原位修改，请在一木中处理")
        }
        val amount = projectAmount(bill.money, bill.currency, SettingUtils.baseCurrency())
            ?: throw McpException(McpException.Kind.TOOL, "缺少有效汇率，请先核对外币账单")
        require(amount > 0 && amount.isFinite())
        return bill.asInput(splitIncome = true).copy(amount = amount)
    }

    suspend fun update(remoteId: String, bill: BillInfoModel, tags: List<String>, localId: Long) = attempt {
        require(remoteId.isNotBlank() && localId >= 0)
        val input = input(bill)
        val client = YiMuConnection.client(config)
        val old = client.originalForUpdate(remoteId)
        if (old.type !in setOf("expense", "income")) return@attempt failed("请在一木中编辑转账或还款记录")
        try {
            client.updateLinkedBill(remoteId, localId, input, assetEnabled = true,
                original = old.copy(tagsJson = McpJsonRpc.gson.toJson(tags)), amountIsNet = true)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            removeRemote(remoteId)
            return@attempt LedgerSyncResult(false, LedgerChannel.MCP, remoteMissing = true, reason = "一木账单已删除，请刷新")
        }
        success(remoteId)
    }

    suspend fun delete(remoteId: String, localId: Long) = attempt {
        require(remoteId.isNotBlank() && localId >= 0)
        try {
            YiMuConnection.client(config).deleteBill(remoteId, localId)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            removeRemote(remoteId)
        }
        success(remoteId)
    }

    suspend fun resolve(id: Long, resolution: DuplicateResolution, options: LedgerSyncOptions, launcher: UriLauncher) = attempt {
        val row = mirrors.byId(id)?.takeIf {
            it.source == "yimu_mcp" && it.reviewState == "duplicate_suspected" && it.remoteId.isNotBlank()
        } ?: return@attempt failed("该复核项已处理或不存在")
        val local = row.duplicateLocalId()?.let { db.billInfoDao().queryId(it) }
        val remote = row.remoteId
        val commit = local != null && local.state != BillState.Synced
        suspend fun current() = options.isCurrent?.invoke() != false &&
            mirrors.byId(id)?.suggestedPatchJson == row.suggestedPatchJson &&
            (local == null || db.billInfoDao().queryId(local.id) == local)
        val result = when (resolution) {
            DuplicateResolution.KEEP_REMOTE -> success(remote)
            DuplicateResolution.KEEP_BOTH -> {
                if (!commit) success(remote)
                // 用户明确确认了新增。与手动远端编辑相同，只用 MCP，不把调起 URI 当作复核成功。
                else YiMuAdapter { config.copy(silentWrite = true, fallbackUri = false) }.syncBill(
                    local, options.copy(skipDuplicateCheck = true, isCurrent = ::current), launcher,
                )
            }
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> {
                if (local == null) return@attempt failed("本地账单不存在，无法更新一木")
                val input = input(local)
                val client = YiMuConnection.client(config).forSync(::current, ReceiptIdFilter(local))
                val existing = links.activeForBill(local.id).firstOrNull()?.remoteBillId
                if (existing != null && existing != remote) {
                    // 哨兵撞上两笔已分别存在的一木账单。先确定要保留的原单仍在，再仅移除冗余单。
                    if (commit || links.wasAdded(remote)) return@attempt failed("关联已变化，请先核对一木账单")
                    client.readOne(existing)
                    client.deleteBill(remote)
                    return@attempt success(existing)
                }
                client.updateLinkedBill(remote, local.id, input, true, row)
                success(remote)
            }
        }
        if (!result.success) return@attempt result
        val applied = resolution == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
        val archived = withContext(NonCancellable) {
            db.withTransaction {
                val latest = mirrors.byId(id) ?: return@withTransaction false
                if (latest.reviewState != "duplicate_suspected" ||
                    latest.suggestedPatchJson != row.suggestedPatchJson) return@withTransaction false
                if (commit && db.billInfoDao().queryId(local.id) != local) return@withTransaction false
                if (local != null && (commit || applied) && resolution != DuplicateResolution.KEEP_BOTH) {
                    linkBill(local.id, remote)
                }
                if (commit) db.billInfoDao().updateStatus(local.id, BillState.Synced)
                mirrors.update(latest.copy(reviewState = if (applied) "applied" else "ignored", suggestedPatchJson = ""))
                YiMuSyncBatch.mirrorChanged(remote)
                true
            }
        }
        if (!archived) return@attempt failed("账单已变更，请刷新后核对")
        if (commit) BillExportSignal.notifyCommitted()
        result
    }
}
