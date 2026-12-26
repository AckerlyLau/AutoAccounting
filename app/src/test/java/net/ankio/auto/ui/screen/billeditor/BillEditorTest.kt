/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.screen.billeditor

import org.ezbook.server.db.model.BookBillModel

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.compose.foundation.layout.Box
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.refund.RefundMatchDecision
import androidx.compose.ui.test.onNodeWithText
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private fun bill(t: BillType = BillType.Expend) = BillInfoModel().apply { type = t; money = 12.5; accountNameFrom = "A"; accountNameTo = "B"; cateName = "餐饮" }

class BillEditorLogicTest {
    @Test fun types() {
        val all = BillEditorFeatures()
        assertEquals(listOf(BillType.Expend, BillType.Income), BillEditorLogic.mainTypes(all.copy(assetManage = false)))
        assertEquals(listOf(BillType.ExpendReimbursement, BillType.ExpendLending, BillType.ExpendRepayment), BillEditorLogic.subTypes(BillType.Expend, all))
        assertEquals(listOf(BillType.IncomeRefund), BillEditorLogic.subTypes(BillType.Income, all.copy(reimbursement = false, debt = false)))
        assertTrue(BillEditorLogic.subTypes(BillType.Transfer, all).isEmpty())
        assertFalse(BillEditorLogic.showFee(BillType.Income, all))
        assertFalse(BillEditorLogic.showTags(BillType.IncomeLending, all))
    }

    @Test fun accounts() {
        val b = bill(BillType.IncomeLending)
        BillEditorLogic.setAccount(b, true, "X"); assertEquals("A", b.accountNameFrom)
        BillEditorLogic.setAccount(b, false, "X"); assertEquals("X", b.accountNameTo)
        BillEditorLogic.swap(b); assertEquals("X", b.accountNameFrom)
        val t = bill(BillType.Transfer).apply { rawAccountNameFrom = "raw"; rawAccountNameTo = "B" }
        assertEquals(listOf("raw" to "A"), BillEditorLogic.assetMapPairs(t))
        assertEquals(listOf("1", "2"), BillEditorLogic.chosenBills(BillInfoModel().apply { extendData = "1, 2, " }))
    }

    @Test fun rememberCategoryUsesTheSameNumericMerchantAsTheRuleEngine() {
        val name = "便利店7-11 ¥8.00"
        val keyword = org.ezbook.server.analysis.sanitizeCategoryMetaForRule(name)
        assertEquals("便利店7 11", keyword)
        val rule = BillEditorLogic.autoCategoryRule(bill().apply { shopName = name })!!
        assertTrue(rule.js.contains(keyword))
        assertTrue(rule.element.contains(keyword))
        assertTrue(BillEditorLogic.autoCategoryRule(bill().apply { shopName = "12306" })!!.js.contains("12306"))
    }

    @Test fun autoRule() {
        assertEquals("星巴克 咖啡", BillEditorLogic.sanitizeForRule("星巴克-咖啡 ¥35.00"))
        assertNull(BillEditorLogic.autoCategoryRule(bill().apply { shopName = "123" }))
        val r = BillEditorLogic.autoCategoryRule(bill().apply { shopName = "KFC\"x"; shopItem = "鸡翅"; bookName = "默认账本" })!!
        assertEquals("if(shopName.indexOf(\"KFC\\\"x\")!==-1 && shopItem.indexOf(\"鸡翅\")!==-1 && type === 'Expend'){ return { book:'默认账本',category:'餐饮'} }", r.js)
        assertEquals("system", r.creator)
        assertEquals("支付宝收款", BillEditorLogic.ruleSearchKey("通知·支付宝收款 "))
    }

    @Test fun unchangedMatchingInputsKeepUserChoiceUnlinkAndAutoLinkAcrossParentHandoff() {
        for (mode in listOf("choice", "unlink", "auto")) {
            val row = bill(BillType.IncomeRefund).apply { id = 77 }
            val parent = row.copy(remark = "已合并", fee = -1.0, extendData = if (mode == "unlink") "old" else "")
            val state = BillEditorState(row, BillEditorFeatures(yiMu = true), false, false)
            val manual = BookBillModel().apply { remoteId = "original" }
            val target = ExternalBillModel(remoteId = "suggestion")
            when (mode) {
                "choice" -> state.chooseRefund("original", manual)
                "unlink" -> state.chooseRefund("")
                else -> state.recommend(row.copy(), RefundMatchDecision(listOf(target), target, "full", 0.96))
            }
            state.reload(parent)
            state.prepareSave()
            assertEquals("已合并", state.bill.remark)
            assertEquals("-1", state.feeText)
            val expected = when (mode) {
                "choice" -> "original"
                "unlink" -> ""
                else -> "suggestion"
            }
            assertEquals(expected, state.bill.extendData)
            if (mode == "choice") assertEquals(manual, state.manualExpense)
        }
    }

    @Test fun handoffThatChangesRefundAmountInvalidatesThePreviouslySelectedId() {
        val row = bill(BillType.IncomeRefund)
        val state = BillEditorState(row, BillEditorFeatures(yiMu = true), false, false)
        state.chooseRefund("old")
        state.reload(row.copy(money = 44.0))
        assertEquals("", state.bill.extendData)
        assertEquals(false, state.chosenByUser)
        assertEquals("44", state.amountText)
        state.chooseRefund("new")
        state.edit { shopItem = "不同的商品" }
        state.prepareSave()
        assertEquals("", state.bill.extendData)
        assertEquals(false, state.chosenByUser)
    }

    @Test fun mergedRowAndSignedFeeRefreshWithoutAcceptingInvalidMoney() {
        val row = bill().apply { id = 6 }
        val state = BillEditorState(row, BillEditorFeatures(), false, false)
        state.reload(row.copy(id = 7, money = 1.0))
        assertEquals("12.5", state.amountText)
        state.reload(row.copy(money = 25.0, shopName = "合并", fee = -3.0))
        assertEquals("合并", state.bill.shopName)
        assertEquals("-3", state.feeText)
        listOf("-2", "NaN", "Infinity", "1e999").forEach { state.onAmount(it) }
        assertEquals("25", state.amountText)
        assertEquals(25.0, state.bill.money, 0.0)
        state.onFee("-"); state.onFee("-0.25")
        assertEquals(-0.25, state.bill.fee, 0.0)
    }

    @Test fun state() {
        val b = bill()
        val s = BillEditorState(b, BillEditorFeatures(), true, false)
        s.onAmount("20."); assertEquals(20.0, s.bill.money, 0.0)
        s.onAmount("abc"); assertEquals(20.0, s.bill.money, 0.0)
        s.onFee("-2"); assertEquals(-2.0, s.bill.fee, 0.0)
        s.toggleSubType(BillType.ExpendLending); assertEquals(BillType.ExpendLending, s.bill.type)
        s.toggleSubType(BillType.ExpendLending); assertEquals(BillType.Expend, s.bill.type)
        s.setMainType(BillType.Income); assertEquals(BillType.Income, s.bill.type)
        assertFalse(s.shouldRememberCategory())
        s.bill.cateName = "交通"; assertTrue(s.shouldRememberCategory())
        assertEquals(12.5, b.money, 0.0)
        assertEquals(BillType.Expend, b.type)
    }
}

private class FakeHost : BillEditorHost {
    val calls = mutableListOf<String>()
    override fun pickBook() { calls += "book" }
    override fun pickCategory() { calls += "category" }
    override fun pickTime() { calls += "time" }
    override fun pickTags() { calls += "tags" }
    override fun pickCurrency() { calls += "currency" }
    override fun pickAsset(first: Boolean) { calls += "asset$first" }
    override fun pickBills() { calls += "bills" }
    override fun disableRule() { calls += "disable" }
    override fun cancel() { calls += "cancel" }
    override fun confirm() { calls += "confirm" }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BillEditorScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun emptyRefundCardShowsFirstSelectionAndSwitchesAndUnlinksWithoutARecommendation() {
        val row = bill(BillType.IncomeRefund).apply { id = 39 }
        val state = BillEditorState(row, BillEditorFeatures(yiMu = true), false, false)
        val incoming = row.copy(remark = "已合并")
        val host = FakeHost()
        compose.setContent { TestTheme { BillEditor(state, host) } }
        val unlink = compose.onNodeWithTag("refund:unlink")
        unlink.assertDoesNotExist()
        fun select(id: String, description: String) {
            val original = BookBillModel().apply {
                remoteId = id
                time = 1700000000000L
                money = 23.75
                category = "餐饮"
                remark = description
            }
            compose.runOnIdle { state.chooseRefund(id, original) }
            unlink.assertExists()
            compose.onNodeWithText("¥23.75 · 餐饮 · $description", substring = true).assertExists()
        }
        select("first", "早餐")
        compose.runOnIdle { state.reload(incoming) }
        compose.onNodeWithText("早餐", substring = true).assertExists()
        select("second", "午餐")
        compose.onNodeWithText("早餐", substring = true).assertDoesNotExist()
        unlink.performSemanticsAction(SemanticsActions.OnClick)
        unlink.assertDoesNotExist()
        compose.onNodeWithText("午餐", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("", state.bill.extendData)
            assertNull(state.manualExpense)
        }
        select("again", "晚餐")
        compose.runOnIdle { assertEquals("again", state.bill.extendData) }
    }

    @Test fun firstManualSelectionAfterInitialCompositionCanReplaceAnAutomaticMatch() {
        val row = bill(BillType.IncomeRefund)
        val state = BillEditorState(row, BillEditorFeatures(yiMu = true), false, false)
        val host = FakeHost()
        compose.setContent { TestTheme { BillEditor(state, host) } }
        compose.onNodeWithTag("refund:unlink").assertDoesNotExist()
        val suggested = ExternalBillModel(remoteId = "suggested", money = 40.0, remark = "推荐订单")
        compose.runOnIdle {
            state.recommend(row.copy(), RefundMatchDecision(listOf(suggested), suggested, "full", 0.99))
        }
        compose.onNodeWithText("推荐订单", substring = true).assertExists()
        val selected = BookBillModel().apply {
            remoteId = "chosen"
            money = 32.0
            remark = "手选订单"
        }
        compose.runOnIdle { state.chooseRefund(selected.remoteId, selected) }
        compose.onNodeWithText("手选订单", substring = true).assertExists()
        compose.onNodeWithText("推荐订单", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("refund:unlink").assertExists()
    }

    @Test fun manualOriginalShowsSummaryAndSurvivesNotesAndTags() {
        val row = bill(BillType.IncomeRefund)
        val state = BillEditorState(row, BillEditorFeatures(yiMu = true), false, false)
        val remote = BookBillModel().apply {
            time = 1700000000000L
            money = 88.5
            category = "食品"
            remark = "原消费摘要"
            remoteId = "manual"
        }
        val before = state.refundInput
        state.chooseRefund(remote.remoteId, remote)
        state.edit { remark = "changed"; cateName = "其他"; tags = "一"; bookName = "新账本" }
        assertEquals(before, state.refundInput)
        assertEquals(false, state.beginMatch())
        assertEquals("manual", state.bill.extendData)
        compose.setContent { TestTheme { BillEditor(state, FakeHost()) } }
        compose.onNodeWithText("¥88.5 · 食品 · 原消费摘要", substring = true).assertExists()
        compose.runOnIdle {
            state.onAmount("9")
            assertTrue(state.beginMatch())
            assertEquals("", state.bill.extendData)
            assertEquals(null, state.manualExpense)
        }
    }

    @Test fun lateRefundIgnoresNotesButRejectsMatchingInputChange() {
        val row = bill(BillType.IncomeRefund)
        val state = BillEditorState(row, BillEditorFeatures(yiMu = true), false, false)
        val remote = ExternalBillModel(remoteId = "r")
        val result = RefundMatchDecision(listOf(remote), remote, "full", 0.99)
        val snapshot = row.copy()
        state.edit { remark = "修改"; cateName = "食品" }
        state.recommend(snapshot, result)
        assertEquals("r", state.bill.extendData)
        state.edit { shopItem = "新商品" }
        state.beginMatch()
        state.recommend(snapshot, result)
        assertEquals("", state.bill.extendData)
    }

    @Test fun highRefundRecommendationCanBeUnlinkedAndLateResultCannotOverwriteUser() {
        val bill = bill(BillType.IncomeRefund)
        val state = BillEditorState(bill, BillEditorFeatures(yiMu = true), false, false)
        val remote = ExternalBillModel(remoteId = "original", category = "交通", remark = "车票", money = 23.0)
        val result = RefundMatchDecision(listOf(remote), remote, "partial", 0.92, "同一笔车票")
        state.recommend(bill.copy(), result)
        assertEquals("original", state.bill.extendData)
        compose.setContent { TestTheme { BillEditor(state, FakeHost()) } }
        compose.onNodeWithText("同一笔车票").assertExists()
        compose.onNodeWithTag("refund:unlink").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("", state.bill.extendData)
        state.recommend(bill.copy(), result)
        assertEquals("", state.bill.extendData)
        state.chooseRefund("manual")
        state.recommend(bill.copy(), result)
        assertEquals("manual", state.bill.extendData)
    }

    @Test fun mediumAndLowNeverPreselectAndManualIncomeLinkPersistsAsRefund() {
        val bill = bill(BillType.Income).apply { remark = "原路退回" }
        val state = BillEditorState(bill, BillEditorFeatures(yiMu = true), false, false)
        val remote = ExternalBillModel(remoteId = "original")
        for (c in listOf(0.49, 0.62)) {
            state.recommend(bill.copy(), RefundMatchDecision(listOf(remote), remote, "full", c))
            assertEquals("", state.bill.extendData)
        }
        state.chooseRefund("original")
        state.prepareSave()
        assertEquals(BillType.IncomeRefund, state.bill.type)
        assertEquals("original", state.bill.extendData)
    }

    @Test fun editFlow() {
        val b = bill().apply { ruleName = "通知·微信" }
        val s = BillEditorState(b, BillEditorFeatures(), false, false)
        val host = FakeHost()
        compose.setContent { TestTheme { BillEditor(s, host, listOf("张三", "李四")) } }
        compose.field(BillEditorTags.AMOUNT).performTextClearance()
        compose.field(BillEditorTags.AMOUNT).performTextInput("88")
        assertEquals(88.0, s.bill.money, 0.0)
        compose.onNodeWithTag(BillEditorTags.NOT_COUNT).performSemanticsAction(SemanticsActions.OnClick)
        assertTrue(s.bill.hasFlag(BillInfoModel.FLAG_NOT_COUNT))
        assertFalse(b.hasFlag(BillInfoModel.FLAG_NOT_COUNT))
        listOf(BillEditorTags.BOOK, BillEditorTags.CATEGORY, BillEditorTags.TIME, BillEditorTags.ACCOUNT1, BillEditorTags.RULE_CLOSE, BillEditorTags.SAVE)
            .forEach { compose.onNodeWithTag(it).performSemanticsAction(SemanticsActions.OnClick) }
        s.bill.accountNameTo = ""
        compose.onNodeWithTag(BillEditorTags.sub(BillType.ExpendLending)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(BillType.ExpendLending, s.bill.type)
        compose.onNodeWithTag(BillEditorTags.suggestion("李四")).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("李四", s.bill.accountNameTo)
        compose.onNodeWithTag(BillEditorTags.main(BillType.Transfer)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        compose.onNodeWithTag(BillEditorTags.SWAP).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("李四", s.bill.accountNameFrom)
        assertEquals(listOf("book", "category", "time", "assettrue", "disable", "confirm"), host.calls)
        assertEquals(12.5, b.money, 0.0)
        assertEquals(BillType.Expend, b.type)
    }

    /** 窄屏下分段等宽，不截断转账标签，读屏仍可听到信用卡还款说明。 */
    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun mainTypeChipsStaySingleLineOnNarrowWidth() {
        val s = BillEditorState(bill(), BillEditorFeatures(), false, false)
        compose.setContent { TestTheme { Box(Modifier.width(300.dp)) { BillEditor(s, FakeHost(), emptyList()) } } }
        val ref = compose.onNodeWithTag(BillEditorTags.main(BillType.Expend)).getUnclippedBoundsInRoot()
        val transfer = compose.onNodeWithTag(BillEditorTags.main(BillType.Transfer))
        transfer.assertTextEquals("转账/还款").assertContentDescriptionEquals("转账（信用卡还款）")
        val layouts = mutableListOf<TextLayoutResult>()
        transfer.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(1, layouts.single().lineCount)
        assertFalse(layouts.single().isLineEllipsized(0))
        val tr = transfer.getUnclippedBoundsInRoot()
        assertEquals(ref.height.value, tr.height.value, 0.5f)
        assertEquals(ref.width.value, tr.width.value, 1.5f)
        assertEquals(ref.top.value, tr.top.value, 0.5f)
    }
}
