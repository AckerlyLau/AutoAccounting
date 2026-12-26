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

package org.ezbook.server.analysis

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.db.model.ExternalBillModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 去重判断规则 */
class DuplicateDetectorTest {

    @Test
    fun sameTime_differentChannel_isDuplicate_sameChannelNeedsSignals() {
        val a = BillInfoModel(time = 1000, channel = "微信", ruleName = "AI 生成")
        assertTrue(DuplicateDetector.isDuplicate(a, a.copy(channel = "招行")))
        assertFalse(DuplicateDetector.isDuplicate(a, a.copy()))
        assertTrue(DuplicateDetector.isDuplicate(a.copy(shopName = "星巴克"), a.copy(shopName = "星巴克")))
    }

    @Test
    fun bothGeneratedByAi_isNotDuplicate() {
        val a = BillInfoModel(time = 1000, channel = "微信", ruleName = "AI 生成")
        val b = BillInfoModel(time = 2000, channel = "招行", ruleName = "AI 生成")
        assertFalse(DuplicateDetector.isDuplicate(a, b))
    }

    @Test
    fun sameNonEmptyChannel_isNotDuplicate() {
        // 用户多次给同一个人转账
        val a = BillInfoModel(time = 1000, channel = "微信转账")
        val b = BillInfoModel(time = 5000, channel = "微信转账")
        assertFalse(DuplicateDetector.isDuplicate(a, b))
    }

    @Test
    fun differentChannel_isDuplicate() {
        // 微信支付通知 + 银行卡动账通知
        val a = BillInfoModel(time = 1000, channel = "微信支付")
        val b = BillInfoModel(time = 3000, channel = "招商银行")
        assertTrue(DuplicateDetector.isDuplicate(a, b))
    }

    @Test
    fun bothEmptyChannel_isDuplicate() {
        assertTrue(DuplicateDetector.isDuplicate(BillInfoModel(time = 1), BillInfoModel(time = 2)))
    }

    @Test
    fun sameChannelAsMergedParent_isNotDuplicate() {
        // 父账单已合并「微信支付 + 招商银行」，同渠道第二笔真实交易不应再并入
        val parent = BillInfoModel(time = 1000, channel = "微信支付 招商银行")
        assertFalse(DuplicateDetector.isDuplicate(BillInfoModel(time = 4000, channel = "招商银行"), parent))
        assertFalse(DuplicateDetector.isDuplicate(BillInfoModel(time = 4000, channel = "微信支付"), parent))
        assertTrue(DuplicateDetector.isDuplicate(BillInfoModel(time = 4000, channel = "支付宝"), parent))
    }

    @Test
    fun sharesChannel_tokens() {
        assertTrue(DuplicateDetector.sharesChannel("A", "A"))
        assertFalse(DuplicateDetector.sharesChannel("", ""))
        assertFalse(DuplicateDetector.sharesChannel("A", "AB"))
    }

    @Test
    fun sameMinuteSameChannel_differentMerchant_isNotDuplicate() {
        // 两条不同的银行短信：同一分钟、同金额、商户不同
        val parent = BillInfoModel(time = 60_000, channel = "工商银行[支出]", shopName = "财付通", shopItem = "美团")
        val other = BillInfoModel(time = 60_000, channel = "工商银行[支出]", shopName = "支付宝", shopItem = "滴滴出行")
        assertFalse(DuplicateDetector.isDuplicate(other, parent))
    }

    @Test
    fun sameMinuteSameChannel_sameMerchant_isDuplicate() {
        // 同一条短信重复送达
        val parent = BillInfoModel(time = 60_000, channel = "工商银行[支出]", shopName = "财付通 支付宝", shopItem = "美团")
        val repeat = BillInfoModel(time = 60_000, channel = "工商银行[支出]", shopName = "财付通", shopItem = "美团")
        assertTrue(DuplicateDetector.isDuplicate(repeat, parent))
        // 同渠道同时间但缺少商户信息：信号不足，不合并（真实重复已在入口按事件身份去除）
        assertFalse(DuplicateDetector.isDuplicate(BillInfoModel(time = 5, channel = "A"), BillInfoModel(time = 5, channel = "A", shopName = "x")))
        assertFalse(DuplicateDetector.isDuplicate(BillInfoModel(time = 5, channel = "A"), BillInfoModel(time = 5, channel = "A")))
    }

    @Test
    fun sameTimeDifferentChannel_isDuplicateEvenIfMerchantDiffers() {
        val a = BillInfoModel(time = 60_000, channel = "微信", shopName = "财付通")
        val b = BillInfoModel(time = 60_000, channel = "工商银行", shopName = "星巴克")
        assertTrue(DuplicateDetector.isDuplicate(a, b))
    }

    @Test
    fun sameMinuteSameChannel_differentCardTail_isNotDuplicate() {
        val a = BillInfoModel(time = 60_000, channel = "工商银行[支出]", shopName = "财付通", accountNameFrom = "工商银行(1234)")
        val b = BillInfoModel(time = 60_000, channel = "工商银行[支出]", shopName = "财付通", accountNameFrom = "工商银行(5678)")
        assertFalse(DuplicateDetector.isDuplicate(a, b))
        assertTrue(DuplicateDetector.isDuplicate(a, b.copy(accountNameFrom = "工商银行(1234)")))
    }

    @Test
    fun compatibleAccount_rules() {
        assertTrue(DuplicateDetector.compatibleAccount("", "工商银行(1234)"))
        assertTrue(DuplicateDetector.compatibleAccount("微信支付", "工商银行(1234)"))
        assertFalse(DuplicateDetector.compatibleAccount("工商银行(1234)", "招商银行(9999)"))
    }

    @Test fun currencySnapshotMustProjectToTheCurrentBaseWithoutInventingRates() {
        val source = BillInfoModel(
            type = BillType.Expend, money = 10.0, currency = CurrencyModel("usd", "CNY", 7.2).toJson(),
            time = 123, tags = "红, 蓝", rawAccountNameFrom = "卡尾号1234",
        )
        val local = source.toDedupCandidate("CNY")!!
        assertEquals(72.0, local.baseAmount, 0.0)
        assertEquals("卡尾号1234", local.rawAccountFrom)
        assertEquals(listOf("红", "蓝"), local.tags)
        assertNull(source.toDedupCandidate("EUR"))
        for (invalid in listOf("USD", """{"code":"USD"}""", """{"code":"USD","rate":0}""",
            """{"code":"USD","rate":-1}""", """{"code":"USD","rate":"NaN"}""", "{")) {
            assertNull(source.copy(currency = invalid).toDedupCandidate("CNY"))
        }
        val external = ExternalBillModel(
            type = "expense", money = 72.0, time = 123, account = "卡(1234)",
            category = "餐饮", subCategory = "午餐", tagsJson = """["红","蓝"]""",
        ).toDedupCandidate()!!
        assertEquals("", external.currencyCode)
        assertEquals("餐饮 - 午餐", external.cateName)
        assertEquals(local.tags, external.tags)
        assertTrue(DuplicateDetector.isPotentialDuplicate(local, external, 0))
        assertNull(ExternalBillModel(type = "unknown", money = 72.0).toDedupCandidate())
        assertNull(ExternalBillModel(type = "expense", money = Double.NaN).toDedupCandidate())
    }

    @Test fun directionWindowHalfCentAndNonDefaultBooksMatchSymmetrically() {
        val local = BillInfoModel(
            type = BillType.IncomeRefund, money = 10.0, time = 1200, bookName = "日常", currency = "CNY",
        ).toDedupCandidate("CNY")!!
        assertEquals("income", local.direction)
        assertEquals("repayment", BillInfoModel(type = BillType.ExpendRepayment).toDedupCandidate("CNY")!!.direction)
        val remote = local.copy(baseAmount = 10.005, time = 1300, bookName = "默认账本", currencyCode = "cny")
        assertTrue(DuplicateDetector.isPotentialDuplicate(local, remote, 100))
        assertTrue(DuplicateDetector.isPotentialDuplicate(remote, local, 100))
        for (other in listOf(
            remote.copy(time = 1301), remote.copy(baseAmount = 10.0051), remote.copy(baseAmount = Double.NaN),
            remote.copy(currencyCode = "USD"), remote.copy(bookName = "旅行"), remote.copy(direction = "expense"),
        )) {
            assertFalse(DuplicateDetector.isPotentialDuplicate(local, other, 100))
            assertFalse(DuplicateDetector.isPotentialDuplicate(other, local, 100))
        }
    }

    @Test fun mappedAndRawAccountsOnEitherChannelMustAgreeOnEachTransferLeg() {
        val local = DedupCandidate("transfer", 8.0, 1, accountFrom = "银行卡", rawAccountFrom = "工行尾号1234",
            accountTo = "信用卡", rawAccountTo = "交行(5678)")
        val remote = DedupCandidate("transfer", 8.0, 1, accountFrom = "工行（1234）", accountTo = "交行5678")
        assertTrue(DuplicateDetector.isPotentialDuplicate(local, remote, 0))
        for (other in listOf(
            remote.copy(accountFrom = "借记卡尾号8765"), remote.copy(accountTo = "信用卡*8765"),
            remote.copy(rawAccountFrom = "卡（4321）"), remote.copy(rawAccountTo = "卡 8765"),
        )) {
            assertFalse(DuplicateDetector.isPotentialDuplicate(local, other, 0))
            assertFalse(DuplicateDetector.isPotentialDuplicate(other, local, 0))
        }
        assertFalse(DuplicateDetector.compatibleAccount("6222 1111 2222 3333", "6222 4444 2222 3333"))
        assertTrue(DuplicateDetector.compatibleAccount("6222 1111 2222 3333", "尾号3333"))
        assertFalse(DuplicateDetector.compatibleAccount("6222****1234", "6222****5678"))
        val legacy = DedupCandidate("income", 8.0, 1, rawAccountTo = "尾号5678")
        val incoming = DedupCandidate("income", 8.0, 1, accountFrom = "借记卡尾号1234")
        assertFalse(DuplicateDetector.isPotentialDuplicate(legacy, incoming, 0))
    }

    @Test fun scoringUsesAllVisibleSignalsAndPrefersLocalEvidenceOnTies() {
        val bare = DedupCandidate("expense", 9.0, 1, bookName = "默认账本")
        for (category in listOf("", " ", "其他", "其它", "未分类")) {
            assertEquals(0, DuplicateDetector.completenessScore(bare.copy(cateName = category, tags = listOf(""))))
        }
        val complete = bare.copy(
            direction = "transfer", bookName = "日常", cateName = "出行 - 通勤", accountFrom = "现金",
            accountTo = "钱包", shopName = "车站", shopItem = "车票", remark = "单程", tags = listOf("工作"),
        )
        assertEquals(14, DuplicateDetector.completenessScore(complete))
        assertEquals(2, DuplicateDetector.completenessScore(bare.copy(shopName = "车站", remark = "车站")))
        assertEquals(3, DuplicateDetector.completenessScore(bare.copy(shopName = "中心车站", remark = "中心车站")))
        assertEquals("local", DuplicateDetector.recommendSide(bare, complete))
        assertEquals("remote", DuplicateDetector.recommendSide(complete, bare))
        assertEquals("remote", DuplicateDetector.recommendSide(bare, bare))
        assertEquals("local", DuplicateDetector.recommendSide(bare.copy(accountFrom = "现金"), bare.copy(shopName = "车站")))
    }
}
