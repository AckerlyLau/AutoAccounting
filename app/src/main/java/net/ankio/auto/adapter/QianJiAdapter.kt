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

package net.ankio.auto.adapter

import android.content.Intent
import android.net.Uri
import net.ankio.auto.constant.BookFeatures
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.core.net.toUri
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.SystemUtils
import net.ankio.auto.storage.Logger
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.DefaultData

class QianJiAdapter : IAppAdapter {
    override val pkg: String
        get() = "com.mutangtech.qianji"
    override val link: String
        get() = "https://qianjiapp.com/"
    override val icon: String
        get() = "https://pp.myapp.com/ma_icon/0/icon_52573842_1744768940/256"
    override val desc: String
        get() = """
钱迹，一款简洁纯粹的记账 App，是一个 “无广告、无开屏、无理财” 的 “三无” 产品。
力求极简，专注个人记账，将每一笔收支都清晰记录，消费及资产随时了然于心。
        """.trimIndent()
    override val name: String
        get() = "钱迹"


    override fun features(): List<BookFeatures> = listOf(
        BookFeatures.MULTI_BOOK,
        BookFeatures.FEE,
        BookFeatures.ASSET_MANAGE,
        BookFeatures.REIMBURSEMENT
    )

    override fun supportSyncAssets() = false

    override fun syncAssets() = Unit

    override fun syncWaitBills(billAction: BillAction, bookName: String) = Unit

    override fun syncBill(billInfoModel: BillInfoModel) {
        // 通过钱迹提供的 Uri-Scheme 完成自动化记账。
        // 文档：qianji://publicapi/addbill?type=0&money=26.5&time=2020-01-31 12:30:00&remark=备注&catename=分类&accountname=账户&accountname2=转入账户&bookname=账本&fee=手续费&showresult=0

        val uriBuilder = buildSyncUri(billInfoModel, toQianJiType(billInfoModel), QianJiSyncOptions.fromPrefs())
        val intent = Intent(Intent.ACTION_VIEW, uriBuilder.toString().toUri()).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        Logger.i("目标应用uri：${uriBuilder}")
        // 公开接口没有写入回执，成功拉起钱迹即标记同步。
        SystemUtils.startActivityIfResolvable(intent, name) {
            AppAdapterManager.markSynced(billInfoModel)
        }
    }

    /** 构建钱迹 addbill URI（纯逻辑，便于测试）；负手续费时会把手续费并入 money，与原逻辑一致 */
    internal fun buildSyncUri(billInfoModel: BillInfoModel, qjType: Int, o: QianJiSyncOptions): StringBuilder {
        // 1) 映射账单类型到钱迹类型编码

        // 2) 必填参数：type、money
        val uriBuilder = StringBuilder("qianji://publicapi/addbill")
            .append("?type=").append(qjType)


        // 3) 可选参数：时间（yyyy-MM-dd HH:mm:ss）
        if (billInfoModel.time > 0) {
            uriBuilder.append("&time=").append(formatTime(billInfoModel.time))
        }

        // 4) 备注
        if (billInfoModel.remark.isNotEmpty()) {
            uriBuilder.append("&remark=")
                .append(Uri.encode(billInfoModel.remark))
        }

        // 5) 分类：支持一二级分类，按 model 拆分后转换为 "/::/"
        val cate = buildQianJiCategory(billInfoModel)
        if (cate.isNotEmpty()) {
            uriBuilder.append("&catename=")
                .append(Uri.encode(cate))
        }

        // 6) 分类选择模式：0表示自动选择
        uriBuilder.append("&catechoose=0")

        // 7) 账本（可选）- bookName 已在 BillService.categorize() 中解析为真实名称
        if (
            o.featureMultiBook
            && billInfoModel.bookName.isNotEmpty()
            && billInfoModel.bookName != DefaultData.DEFAULT_BOOK_NAME
            && o.bookCount() > 1
        ) {

            uriBuilder.append("&bookname=")
                .append(Uri.encode(billInfoModel.bookName))
        }

        // 8) 账户信息处理（基于配置项）
        if (o.featureAssetManage) {
            if (billInfoModel.accountNameFrom.isNotEmpty()) {
                uriBuilder.append("&accountname=")
                    .append(Uri.encode(billInfoModel.accountNameFrom))
            }
            if (billInfoModel.accountNameTo.isNotEmpty()) {
                uriBuilder.append("&accountname2=")
                    .append(Uri.encode(billInfoModel.accountNameTo))
            }
        }

        // 转账或者信用卡还款的手续费，传入金额，必须>0，且 <money 。需要额外注意的是，如果想传入手续费，则 money 参数提供的金额，必须是包含 fee 参数的金额的，比如 money=2.0&fee=1.0 则代表 money 中，有 1.0 元的手续费。最终生成的账单金额为 2.0 元，且有 1.0 元的手续费，转入账户入账金额为 (money-fee)=1.0 元，转出账户扣除金额为 2.0 元

        // 9) 手续费（基于配置项）
        if (o.featureFee && billInfoModel.fee != 0.0) {

            if (billInfoModel.fee < 0) {
                uriBuilder.append("&fee=").append(-billInfoModel.fee)
                billInfoModel.money -= billInfoModel.fee
            } else {
                //billInfoModel.money += billInfoModel.fee
                uriBuilder.append("&discount=").append(billInfoModel.fee)
                //uriBuilder.append("&coupon=").append(billInfoModel.fee)
            }


        }

        uriBuilder.append("&money=").append(billInfoModel.money)

        // 10) 货币（基于配置项）
        if (o.featureMultiCurrency && billInfoModel.currency.isNotEmpty()) {
            uriBuilder.append("&currency=").append(billInfoModel.currency)
        } else {
            uriBuilder.append("&currency=CNY")
        }

        // 11) 扩展数据（自动记账添加的拓展字段）
        if (billInfoModel.extendData.isNotEmpty()) {
            uriBuilder.append("&extendData=")
                .append(Uri.encode(billInfoModel.extendData))
        }

        // 12) 账单ID（用于更新或关联）
        if (billInfoModel.id > 0) {
            uriBuilder.append("&id=").append(billInfoModel.id)
        }

        if (o.featureTag) {
            uriBuilder.append("&tag=").append(Uri.encode(billInfoModel.tags))
        }

        if (o.billFlagNotCount || o.billFlagNotBudget) {
            uriBuilder.append("&flag=").append(billInfoModel.flag)
        }

        // TODO 使用记账软件自带的记账面板


        if (!o.showSuccessPopup) {
            // 13) 统一不弹出成功提示
            uriBuilder.append("&showresult=0")
        }

        // 14) 发起隐式 Intent 调起钱迹
        return uriBuilder
    }

    /** 仅使用钱迹公开协议支持的类型编码。 */
    internal fun toQianJiType(
        billInfoModel: BillInfoModel,
        isCredit: (String) -> Boolean = AppAdapterManager::isCreditAccount,
    ): Int = when (billInfoModel.type) {
        BillType.Expend, BillType.ExpendLending, BillType.ExpendRepayment -> 0
        BillType.Income, BillType.IncomeReimbursement, BillType.IncomeLending,
        BillType.IncomeRepayment, BillType.IncomeRefund -> 1
        BillType.Transfer -> if (isCredit(billInfoModel.accountNameTo)) 3 else 2
        BillType.ExpendReimbursement -> 5
    }

    /**
     * 构造钱迹可识别的分类字符串。
     * - 使用 BillInfoModel.categoryPair() 获取 (父, 子)
     * - 有子类时输出 "父/::/子"；否则仅输出父
     */
    private fun buildQianJiCategory(model: BillInfoModel): String {
        val (parent, child) = model.categoryPair()
        if (parent.isEmpty()) return ""
        return if (child.isNotEmpty()) "${parent}/::/${child}" else parent
    }

    /**
     * 将毫秒时间戳格式化为钱迹要求的时间格式：yyyy-MM-dd HH:mm:ss。
     */
    private fun formatTime(timeMillis: Long): String {
        val date = Date(timeMillis)
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return sdf.format(date)
    }
    override fun sleep(): Long {
        return 3000L
    }

}

/** 钱迹同步 URI 所依赖的开关（从 PrefManager 读取；测试中可直接构造） */
internal data class QianJiSyncOptions(
    val featureMultiBook: Boolean = false,
    val featureAssetManage: Boolean = false,
    val featureFee: Boolean = false,
    val featureMultiCurrency: Boolean = false,
    val featureTag: Boolean = false,
    val billFlagNotCount: Boolean = false,
    val billFlagNotBudget: Boolean = false,
    val showSuccessPopup: Boolean = false,
    val bookCount: () -> Int = { 1 },
) {
    companion object {
        fun fromPrefs() = QianJiSyncOptions(
            featureMultiBook = PrefManager.featureMultiBook,
            featureAssetManage = PrefManager.featureAssetManage,
            featureFee = PrefManager.featureFee,
            featureMultiCurrency = PrefManager.featureMultiCurrency,
            featureTag = PrefManager.featureTag,
            billFlagNotCount = PrefManager.billFlagNotCount,
            billFlagNotBudget = PrefManager.billFlagNotBudget,
            showSuccessPopup = PrefManager.showSuccessPopup,
            bookCount = { AppAdapterManager.bookSize() },
        )
    }
}
