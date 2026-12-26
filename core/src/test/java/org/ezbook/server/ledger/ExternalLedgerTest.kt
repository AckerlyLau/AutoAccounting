package org.ezbook.server.ledger

import android.app.Application
import kotlinx.coroutines.runBlocking
import android.net.Uri
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ezbook.server.ledger.local.AutoAdapter
import org.ezbook.server.ledger.qianji.QianJiAdapter
import org.ezbook.server.ledger.xiaoxin.XiaoXinAdapter
import org.ezbook.server.ledger.yimu.YiMuAdapter
import org.ezbook.server.ledger.yiyu.YiYuAdapter
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.SimpleDateFormat
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExternalLedgerTest {
    private val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).parse("2026-10-15 14:10:00")!!.time

    private fun bill(t: BillType = BillType.Expend) = BillInfoModel().apply {
        type = t; money = 12.5; cateName = "餐饮-午餐"; remark = "豆浆 油条"; this.time = this@ExternalLedgerTest.time
        accountNameFrom = "微信"; bookName = "家庭"; tags = "a,b,"
    }

    private fun sync(a: ExternalLedger, b: BillInfoModel): Uri? {
        var result: Uri? = null
        runBlocking { a.syncBill(b, LedgerSyncOptions()) { result = it; true } }
        return result
    }

    @Test fun capabilitiesAndLaunchFailures() = runBlocking {
        val local = AutoAdapter()
        assertEquals(LedgerCapabilities(supportsSilentWrite = true), local.capabilities)
        assertTrue(local.syncBill(bill(), LedgerSyncOptions()) { error("unexpected launch") }.success)
        val targets = listOf(YiMuAdapter(), YiYuAdapter(), QianJiAdapter(), XiaoXinAdapter())
        for (ledger in targets) {
            assertEquals(LedgerCapabilities(supportsUriFallback = true), ledger.capabilities)
            assertEquals(false, ledger.syncBill(bill(), LedgerSyncOptions()) { false }.success)
            assertEquals(false, ledger.syncCatalog().success)
        }
    }

    @Test fun autoAdapterLaunchesNothing() = assertNull(sync(AutoAdapter(), bill()))

    @Test fun yiMuExpendUri() {
        val u = sync(YiMuAdapter(), bill())!!
        assertEquals("yimu", u.scheme); assertEquals("/addbill", u.path)
        assertEquals("12.5", u.getQueryParameter("money"))
        assertEquals("餐饮", u.getQueryParameter("parentCategory")); assertEquals("午餐", u.getQueryParameter("childCategory"))
        assertEquals("2026-10-15 14:10:00", u.getQueryParameter("time"))
        assertEquals("微信", u.getQueryParameter("asset")); assertEquals("家庭", u.getQueryParameter("bookName"))
        assertEquals("a,b", u.getQueryParameter("tags"))
    }

    /** 收入：一木的父类固定为“收入”，原一级分类作为子类 */
    @Test fun yiMuIncomeUsesIncomeParent() {
        val u = sync(YiMuAdapter(), bill(BillType.Income))!!
        assertEquals("收入", u.getQueryParameter("parentCategory")); assertEquals("餐饮", u.getQueryParameter("childCategory"))
    }

    @Test fun yiMuTransferAndRepaymentIncludeBookAndTags() {
        for ((type, expected) in listOf(BillType.Transfer to "transfer", BillType.ExpendRepayment to "repayment")) {
            val bill = bill(type).apply { accountNameTo = "储蓄卡"; bookName = "家庭 & 日常" }
            val uri = YiMuAdapter().buildTransferRepaymentUri(bill) { false }
            assertEquals(expected, uri.getQueryParameter("type"))
            assertEquals("家庭 & 日常", uri.getQueryParameter("bookName"))
            assertEquals("a,b", uri.getQueryParameter("tags"))
            assertEquals("微信", uri.getQueryParameter("fromAsset"))
            assertEquals("储蓄卡", uri.getQueryParameter("toAsset"))
        }
    }

    @Test fun yiMuTransferToCreditCardUsesRepayment() {
        val transfer = bill(BillType.Transfer).apply { accountNameTo = "信用卡" }
        val uri = YiMuAdapter().buildTransferRepaymentUri(transfer) { it == "信用卡" }
        assertEquals("repayment", uri.getQueryParameter("type"))
        assertEquals("家庭", uri.getQueryParameter("bookName"))
        assertEquals("a,b", uri.getQueryParameter("tags"))
    }

    @Test fun yiMuBlankBookAndTagsAreOmitted() {
        val uri = sync(YiMuAdapter(), bill(BillType.ExpendRepayment).apply { bookName = " "; tags = ", " })!!
        assertNull(uri.getQueryParameter("bookName"))
        assertNull(uri.getQueryParameter("tags"))
    }

    @Test fun yiMuSkipsUnsupportedTypes() = assertNull(sync(YiMuAdapter(), bill(BillType.ExpendLending)))

    @Test fun yiYuExpendUri() {
        val u = sync(YiYuAdapter(), bill())!!
        assertEquals("yyjz", u.scheme)
        assertEquals("0", u.getQueryParameter("type")); assertEquals("12.5", u.getQueryParameter("money"))
        assertEquals("午餐", u.getQueryParameter("category")); assertEquals("家庭", u.getQueryParameter("book"))
        assertEquals("微信", u.getQueryParameter("asset1")); assertNull(u.getQueryParameter("asset2"))
        assertEquals("2026-10-15 14:10:00", u.getQueryParameter("datetime")); assertEquals("a,b", u.getQueryParameter("tags"))
    }

    @Test fun yiYuTransferCarriesBothAssetsAndAbsFee() {
        val b = bill(BillType.Transfer).apply { accountNameTo = "招商银行"; fee = -1.5 }
        val u = sync(YiYuAdapter(), b)!!
        assertEquals("2", u.getQueryParameter("type"))
        assertEquals("微信", u.getQueryParameter("asset1")); assertEquals("招商银行", u.getQueryParameter("asset2"))
        assertEquals("1.5", u.getQueryParameter("fee"))
        assertNull(u.getQueryParameter("category"))
    }

    @Test fun xiaoXinExpendUri() {
        val u = sync(XiaoXinAdapter(), bill())!!
        assertEquals("xxjz", u.scheme); assertEquals("/create", u.path)
        assertEquals("支出", u.getQueryParameter("type")); assertEquals("12.5", u.getQueryParameter("amount"))
        assertEquals("微信", u.getQueryParameter("account"))
        assertEquals("餐饮", u.getQueryParameter("parent")); assertEquals("午餐", u.getQueryParameter("child"))
        assertEquals("CNY", u.getQueryParameter("currency"))
    }

    // ===== 钱迹（纯逻辑：开关通过 LedgerSyncOptions 注入）=====
    private fun qj(b: BillInfoModel, o: LedgerSyncOptions = LedgerSyncOptions(), type: Int = 0) =
        Uri.parse(QianJiAdapter().buildSyncUri(b, type, o).toString())

    @Test fun qianJiMinimalUri() {
        val u = qj(bill())
        assertEquals("0", u.getQueryParameter("type")); assertEquals("12.5", u.getQueryParameter("money"))
        assertEquals("2026-10-15 14:10:00", u.getQueryParameter("time"))
        assertEquals("餐饮/::/午餐", u.getQueryParameter("catename")); assertEquals("0", u.getQueryParameter("catechoose"))
        assertEquals("豆浆 油条", u.getQueryParameter("remark")); assertEquals("CNY", u.getQueryParameter("currency"))
        assertEquals("0", u.getQueryParameter("showresult"))
        // 关闭的功能不应出现
        listOf("bookname", "accountname", "fee", "discount", "tag", "flag").forEach { assertNull(it, u.getQueryParameter(it)) }
    }

    @Test fun qianJiFeatureFlagsAddParams() {
        val b = bill().apply { accountNameTo = "招商银行"; currency = "USD"; id = 7 }
        val u = qj(b, LedgerSyncOptions(featureMultiBook = true, featureAssetManage = true, featureMultiCurrency = true,
            featureTag = true, billFlagNotCount = true, showSuccessPopup = true, bookCount = { 2 }))
        assertEquals("家庭", u.getQueryParameter("bookname"))
        assertEquals("微信", u.getQueryParameter("accountname")); assertEquals("招商银行", u.getQueryParameter("accountname2"))
        assertEquals("USD", u.getQueryParameter("currency")); assertEquals("a,b,", u.getQueryParameter("tag"))
        assertEquals("7", u.getQueryParameter("id")); assertTrue(u.getQueryParameter("flag") != null)
        assertNull(u.getQueryParameter("showresult"))
    }

    /** 单账本或默认账本时不传 bookname */
    @Test fun qianJiOmitsBookForSingleOrDefaultBook() {
        assertNull(qj(bill(), LedgerSyncOptions(featureMultiBook = true, bookCount = { 1 })).getQueryParameter("bookname"))
        val d = bill().apply { bookName = DefaultData.DEFAULT_BOOK_NAME }
        assertNull(qj(d, LedgerSyncOptions(featureMultiBook = true, bookCount = { 3 })).getQueryParameter("bookname"))
    }

    /** 负手续费 -> fee（并计入总额）；正值 -> 优惠 discount */
    @Test fun qianJiFeeAndDiscount() {
        val neg = qj(bill().apply { fee = -2.0 }, LedgerSyncOptions(featureFee = true))
        assertEquals("2.0", neg.getQueryParameter("fee")); assertEquals("14.5", neg.getQueryParameter("money"))
        val pos = qj(bill().apply { fee = 1.0 }, LedgerSyncOptions(featureFee = true))
        assertEquals("1.0", pos.getQueryParameter("discount")); assertEquals("12.5", pos.getQueryParameter("money"))
    }

    @Test fun qianJiTypeMapping() {
        val a = QianJiAdapter()
        fun t(bt: BillType, credit: Boolean = false) = a.toQianJiType(bill(bt)) { credit }
        assertEquals(2, t(BillType.Transfer))
        assertEquals(3, t(BillType.Transfer, credit = true))
        assertEquals(5, t(BillType.ExpendReimbursement))
        assertEquals(0, t(BillType.ExpendLending))
        assertEquals(0, t(BillType.ExpendRepayment))
        assertEquals(1, t(BillType.IncomeRefund))
        assertEquals(1, t(BillType.IncomeReimbursement))
        assertEquals(false, a.capabilities.supportsCatalogSync)
        assertEquals(3000L, a.sleepMs)
    }

    @Test fun separateCounterpartyFromIncomeAndUseLoanDirection() {
        val labels = mapOf(BillType.ExpendLending to "借出", BillType.IncomeLending to "借入",
            BillType.ExpendRepayment to "还款", BillType.IncomeRepayment to "收款")
        for ((type, child) in labels) {
            val row = bill(type).apply { accountNameFrom = "对方"; accountNameTo = "银行" }
            assertEquals(child, sync(XiaoXinAdapter(), row)!!.getQueryParameter("child"))
            if (type == BillType.IncomeLending || type == BillType.IncomeRepayment) {
                assertEquals("银行", sync(YiYuAdapter(), row)!!.getQueryParameter("asset1"))
                row.accountNameTo = ""
                assertEquals("对方", sync(YiYuAdapter(), row)!!.getQueryParameter("asset1"))
            }
        }
        val primary = sync(XiaoXinAdapter(), bill().apply { cateName = "餐饮" })!!
        assertEquals("餐饮", primary.getQueryParameter("parent"))
        assertNull(primary.getQueryParameter("child"))
        val empty = sync(XiaoXinAdapter(), bill().apply { cateName = "" })!!
        assertEquals("其他支出", empty.getQueryParameter("child"))
    }

    @Test fun qianJiSerializesOnlyCodeAndDoesNotChargeFeeTwice() {
        val row = bill(BillType.Transfer).apply {
            money = 0.1
            fee = -0.2
            currency = org.ezbook.server.db.model.CurrencyModel("USD", "CNY", 7.2).toJson()
        }
        repeat(2) {
            val uri = qj(row, LedgerSyncOptions(featureFee = true, featureMultiCurrency = true), 2)
            assertEquals("USD", uri.getQueryParameter("currency"))
            assertEquals("0.3", uri.getQueryParameter("money"))
            assertEquals(0.1, row.money, 0.0)
        }
    }
}
