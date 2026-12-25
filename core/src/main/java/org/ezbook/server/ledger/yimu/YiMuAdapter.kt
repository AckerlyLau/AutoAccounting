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

import org.ezbook.server.ledger.ExternalLedger
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerSyncOptions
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
class YiMuAdapter : ExternalLedger {
    override val capabilities = LedgerCapabilities(supportsUriFallback = true)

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

    override fun syncBill(
        billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher
    ): Boolean {
        // 按账单类型组装 URL；不支持的类型直接丢弃
        val uri = when (billInfoModel.type) {
            BillType.Expend, BillType.Income -> buildIncomeExpendUri(billInfoModel)
            BillType.Transfer, BillType.ExpendRepayment -> buildTransferRepaymentUri(billInfoModel, options.isCreditAccount)
            else -> return false
        }

        return launcher.launch(uri)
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
