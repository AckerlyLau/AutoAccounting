/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package org.ezbook.server.ledger.yimu

import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.projectAmount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.constant.BillAction
import org.ezbook.server.db.model.BookBillModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.ExternalLedger
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.UriLauncher

import android.net.Uri
import net.ankio.auto.constant.BookFeatures

import org.ezbook.server.db.model.BillInfoModel

import org.ezbook.server.constant.BillType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 一木记账适配接口
 *
 * 文档：https://www.yimuapp.com/doc/import/scheme-url.html
 *
 * 收支：yimu://api/addbill?money=...&parentCategory=...&asset=...
 * 转账：yimu://api/addbill?type=transfer&money=...&fromAsset=...&toAsset=...
 * 还款：yimu://api/addbill?type=repayment&money=...&fromAsset=...&toAsset=...
 */
class YiMuAdapter(private val config: () -> YiMuMcpConfig = { YiMuMcpConfig() }) : ExternalLedger {
    override val capabilities: LedgerCapabilities get() = YiMuConnection.capabilities(config())

    override val pkg: String
        get() = "com.wangc.bill"
    override val link: String
        get() = "https://www.yimuapp.com/doc/index.html"
    override val icon: String
        get() = "https://pp.myapp.com/ma_icon/0/icon_54055885_1749720845/256"
    override val desc: String
        get() = "一木记账提供轻便、智能的记账服务。说话、打字即可快速录入、智能分类；按月查看分类统计，消费走向一目了然；支持Android、iOS、微信公众号等平台，数据实时互通，省心放心；一木记账，记录精彩生活！"
    override val name: String
        get() = "一木记账"

    override val features: List<BookFeatures> get() {
        return listOf(
            BookFeatures.MULTI_BOOK,
            // BookFeatures.FEE,
            BookFeatures.TAG, //标签
            // BookFeatures.LEADING, //债务
            BookFeatures.ASSET_MANAGE,
            //  BookFeatures.MULTI_CURRENCY, //币种
            //   BookFeatures.REIMBURSEMENT ,//报销
        )
    }

    override suspend fun syncCatalog() = mcpResult {
        val result = YiMuCatalogSyncer(it).sync()
        LedgerSyncResult(true, LedgerChannel.MCP, defaultBook = result.defaultBook)
    }

    override suspend fun queryPendingBills(billAction: BillAction, bookName: String) = mcpResult { client ->
        val book = bookName.ifBlank { null }
        val rows = when (billAction) {
            BillAction.SYNC_REIMBURSE_BILL -> client.listReimbursements(book).map { item ->
                BookBillModel().apply {
                    remoteId = item.billId
                    money = item.amount
                    remark = item.remark
                }
            }
            BillAction.SYNC_RECENT_EXPENSE_BILL -> client.queryBills(BillQuery(book = book, type = "expense")).bills.map { item ->
                BookBillModel().apply {
                    remoteId = item.remoteId
                    money = item.money
                    remark = item.remark
                    time = item.time
                    category = listOf(item.category, item.subCategory).filter(String::isNotBlank).joinToString("-")
                }
            }
            else -> emptyList()
        }
        LedgerSyncResult(true, LedgerChannel.MCP, bills = rows)
    }

    private suspend fun mcpResult(block: suspend (YiMuMcpClient) -> LedgerSyncResult): LedgerSyncResult =
        try {
            block(YiMuConnection.client(config()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LedgerSyncResult.failed((e as? McpException)?.message ?: "一木同步失败", LedgerChannel.MCP)
        }

    override suspend fun syncBill(
        billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher,
    ): LedgerSyncResult = YiMuSyncBatch.run {
        ledgerMutation.withLock { syncLocked(billInfoModel, options, launcher) }
    }

    /** 退款的降级路径已经持有 ledgerMutation，不能再次获取同一把锁。 */
    internal suspend fun syncLocked(
        billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher,
    ): LedgerSyncResult {
        val settings = config()
        val base = if (billInfoModel.currency.isBlank()) null else SettingUtils.baseCurrency()
        val amount = projectAmount(billInfoModel.money, billInfoModel.currency, base) ?: return LedgerSyncResult.failed("缺少有效汇率，请先核对外币账单")
        val fee = projectAmount(billInfoModel.fee, billInfoModel.currency, base) ?: return LedgerSyncResult.failed("缺少有效汇率")
        val source = billInfoModel.copy(money = amount, fee = fee, currency = "")
        val id = billInfoModel.id
        if (id > 0) {
            if (YiMuSyncBatch.detached(id)) {
                return LedgerSyncResult(false, LedgerChannel.MCP, remoteMissing = true,
                    reason = "关联已解除，本批次不再写入。请核对后再次保存。")
            }
            val active = Db.get().mcpWriteAuditDao().activeForBill(id)
            if (active.isNotEmpty()) {
                val link = McpAuditService.linkedBill(id, forUpdate = true)
                if (link == null || !settings.enabled || !settings.silentWrite ||
                    !runCatching { link.boundTo(settings.bindingLabel()) }.getOrDefault(false) ||
                    billInfoModel.type !in listOf(BillType.Expend, BillType.Income)) {
                    return LedgerSyncResult(false, LedgerChannel.MCP, writeLogId = active.first().writeLogId, needsReview = true,
                        reason = "请到 MCP 写入与撤销记录核对，撤销或解除关联")
                }
                // 已有远端目标时只允许原地更新，任何连接或鉴权失败都不能再走新增或 URI。
                return updateExisting(settings, source, link.remoteBillId, options)
            }
        }
        val bill = if (billInfoModel.type == BillType.IncomeRefund) {
            val tag = settings.refundTag.ifBlank { "退款" }
            source.copy(
                type = BillType.Income, cateName = settings.refundCategory.ifBlank { "退款" },
                remark = "退款 ${billInfoModel.remark}".trim(),
                tags = (billInfoModel.getTagList() + tag).distinct().joinToString(","),
            )
        } else source
        if (bill.type !in listOf(BillType.Expend, BillType.Income, BillType.Transfer, BillType.ExpendRepayment)) {
            return LedgerSyncResult.failed("一木暂不支持该账单类型")
        }
        if (settings.enabled && settings.silentWrite) {
            try {
                val client = YiMuConnection.client(settings).forSync(options.isCurrent, options.receiptIdFilter ?: ReceiptIdFilter(bill))
                val result = silentWrite(client, bill)
                client.logWrite(billInfoModel, result, options.receiptIdFilter)
                if (result.needsReview) return LedgerSyncResult(false, LedgerChannel.MCP, needsReview = true,
                    reason = "一木写入凭证异常，请先核对写入记录")
                return LedgerSyncResult(true, LedgerChannel.MCP, result.remoteId, result.writeLogId)
            } catch (e: McpException) {
                val fallback = e.safeToFallback && settings.fallbackUri
                ServerLog.w("YiMu syncBill MCP localBillId=${bill.id} fallback=${if (fallback) "URI" else "none"} ${e.diagnostic()}")
                if (bill.id > 0 && Db.get().mcpWriteAuditDao().hasUnconfirmedAdd(bill.id)) {
                    return LedgerSyncResult(false, LedgerChannel.MCP, needsReview = true,
                        reason = "未收到完整写入回执，请先核对一木账单和写入记录")
                }
                if (!fallback) return LedgerSyncResult.failed(e.message.orEmpty(), LedgerChannel.MCP)
            } catch (_: SecurityException) {
                return LedgerSyncResult.failed("请检查一木 MCP 地址及回环限制", LedgerChannel.MCP)
            }
        } else if (!settings.enabled && !settings.fallbackUri) {
            return LedgerSyncResult.failed("一木 MCP 未启用，账单待同步")
        }

        return try {
            YiMuWrites.guardedWrite(bill.id) {
                val uri = when (bill.type) {
                    BillType.Expend, BillType.Income -> buildIncomeExpendUri(bill)
                    else -> buildTransferRepaymentUri(bill, options.isCreditAccount)
                }
                val launched = launcher.launch(uri)
                if (launched) YiMuSelfWrites.remember(bill, uri.getQueryParameter("type"))
                LedgerSyncResult.uri(launched)
            }
        } catch (e: McpException) {
            LedgerSyncResult.failed(e.message.orEmpty(), LedgerChannel.URI)
        }
    }

    private suspend fun silentWrite(client: YiMuMcpClient, bill: BillInfoModel): WriteResult = with(bill) {
        if (type == BillType.Transfer || type == BillType.ExpendRepayment) {
            client.addTransfer(accountNameFrom, accountNameTo, money, if (fee < 0) -fee else 0.0, time, remark, id, bookName,
                repayment = type == BillType.ExpendRepayment)
        } else {
            client.addBill(bill.asInput(), id)
        }
    }

    private suspend fun updateExisting(
        settings: YiMuMcpConfig, bill: BillInfoModel, remoteId: String, options: LedgerSyncOptions,
    ): LedgerSyncResult = try {
        val client = YiMuConnection.client(settings).forSync(options.isCurrent, options.receiptIdFilter ?: ReceiptIdFilter(bill))
        val result = client.updateLinkedBill(remoteId, bill.id, bill.asInput(splitIncome = true), options.featureAssetManage)
        client.logWrite(bill, result, options.receiptIdFilter)
        LedgerSyncResult(true, LedgerChannel.MCP, remoteId, result.writeLogId)
    } catch (e: McpException) {
        ServerLog.w("YiMu update localBillId=${bill.id} ${e.diagnostic()} failure=${e.toolFailure}")
        if (e.toolFailure == McpException.ToolFailure.NOT_FOUND) {
            withContext(NonCancellable) { McpAuditService.remoteGone(bill.id, remoteId) }
            LedgerSyncResult(false, LedgerChannel.MCP, remoteMissing = true,
                reason = "原账单已在一木中删除，已解除关联。如需重新入账，请再次保存。")
        } else if (Db.get().mcpWriteAuditDao().unresolved().any { it.localBillId == bill.id }) {
            LedgerSyncResult(false, LedgerChannel.MCP, needsReview = true, reason = "回执未确认，请核对一木账单")
        } else LedgerSyncResult.failed(e.message.orEmpty(), LedgerChannel.MCP)
    } catch (_: SecurityException) {
        LedgerSyncResult.failed("请检查一木 MCP 地址及回环限制", LedgerChannel.MCP)
    }

    private fun Uri.Builder.appendIfNotBlank(key: String, value: String) {
        if (value.isNotBlank()) appendQueryParameter(key, value)
    }

    /**
     * 构建收支账单 URI（不传 type，沿用原协议）。
     */
    private fun buildIncomeExpendUri(billInfoModel: BillInfoModel): Uri {
        // 分类（父/子）：收入场景将父类固定为"收入"，子类使用原父类；支出保持原父/子
        val (rawParent, rawChild) = billInfoModel.categoryPair()
        val (parentCategory, childCategory) = if (billInfoModel.type == BillType.Income) {
            "收入" to rawParent
        } else {
            rawParent to rawChild
        }

        // 账户：收支只需单账户，优先转出再转入
        val asset = sequenceOf(billInfoModel.accountNameFrom, billInfoModel.accountNameTo)
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()

        return Uri.Builder()
            .scheme("yimu")
            .authority("api")
            .appendPath("addbill")
            .appendQueryParameter("money", billInfoModel.money.toString())
            .apply {
                appendIfNotBlank("parentCategory", parentCategory)
                appendIfNotBlank("childCategory", childCategory)
                appendIfNotBlank("time", formatTimeOrEmpty(billInfoModel.time))
                appendIfNotBlank("remark", billInfoModel.remark)
                appendIfNotBlank("asset", asset)
                appendIfNotBlank("bookName", billInfoModel.bookName)
                appendIfNotBlank("tags", billInfoModel.tags.trim(',', ' '))
            }
            .build()
    }

    /**
     * 构建转账/还款 URI。
     *
     * - Transfer：默认 type=transfer；目标账户为信用卡时改为 repayment
     * - ExpendRepayment：固定 type=repayment
     */
    internal fun buildTransferRepaymentUri(
        billInfoModel: BillInfoModel,
        isCredit: (String) -> Boolean = { false },
    ): Uri {
        val type = when {
            billInfoModel.type == BillType.ExpendRepayment -> "repayment"
            isCredit(billInfoModel.accountNameTo) -> "repayment"
            else -> "transfer"
        }

        return Uri.Builder()
            .scheme("yimu")
            .authority("api")
            .appendPath("addbill")
            .appendQueryParameter("type", type)
            .appendQueryParameter("money", billInfoModel.money.toString())
            .apply {
                appendIfNotBlank("fromAsset", billInfoModel.accountNameFrom)
                appendIfNotBlank("toAsset", billInfoModel.accountNameTo)
                appendIfNotBlank("bookName", billInfoModel.bookName)
                appendIfNotBlank("tags", billInfoModel.tags.trim(',', ' '))
                appendIfNotBlank("time", formatTimeOrEmpty(billInfoModel.time))
                appendIfNotBlank("remark", billInfoModel.remark)
            }
            .build()
    }

    /**
     * 将毫秒时间戳格式化为 yyyy-MM-dd HH:mm:ss；无效时间返回空串。
     */
    private fun formatTimeOrEmpty(timeMillis: Long): String {
        if (timeMillis <= 0) return ""
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return sdf.format(Date(timeMillis))
    }

    override val sleepMs = 0L
}

internal fun BillInfoModel.asInput(splitIncome: Boolean = false): BillInput {
    val (parent, child) = if (type == BillType.Income && !splitIncome) cateName to "" else categoryPair()
    return BillInput(
        if (type == BillType.Expend) "expense" else "income", money, time, parent, child,
        accountNameFrom.ifBlank { accountNameTo }, bookName, remark, getTagList().distinct(),
        excluded = flag and BillInfoModel.FLAG_NOT_COUNT != 0,
    )
}
