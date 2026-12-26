package net.ankio.auto.service

import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.LogAPI
import net.ankio.auto.storage.Logger
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.analysis.AssetsMap
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.PullResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class YiMuSentinelTest : AppServerTestBase() {
    @Test fun exportedDiagnosticsDescribeAttemptsWithoutPaymentTextOrCredentials() = runTest {
        PrefManager.debugMode = true
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuSentinelPayNotify = true
        db.settingDao().set(Setting.DEBUG_MODE, "true")
        db.settingDao().set(Setting.SETTING_ASSET_MANAGER, "true")
        val input = "支付 ¥25.60 收款方：保密商户，保密备注"
        db.settingDao().set(Setting.AUTO_GROUP, "true")
        val bill = BillInfoModel(time = 1_800_000L, money = 25.60, channel = "sms",
            shopName = "保密商户", remark = "保密备注", accountNameFrom = "保密账户")
        AssetsMap().setAssetsMap(bill, useAi = false)
        val parentId = db.billInfoDao().insert(bill.copy(channel = "notification"))
        bill.id = db.billInfoDao().insert(bill)
        assertEquals(parentId, DuplicateDetector.detect(bill)?.id)
        assertEquals(parentId, db.billInfoDao().queryId(bill.id)?.groupId)
        val sentinel = YiMuSentinelCoordinator(this, {
            if (currentTime == 5000L) error("Authorization: Bearer secret-diagnostic $input")
            PullResult(listOf(ExternalBillModel(reviewState = "pending", remark = "保密备注")), 1)
        }, { currentTime })
        sentinel.onResume()
        sentinel.onYiMuNotification()
        sentinel.onPaymentNotification("pay", input)
        advanceUntilIdle()
        withContext(Dispatchers.IO) {
            val expected = listOf(
                "source=yimu_notice attempt=1", "source=app_resume attempt=1",
                "source=pay_notice attempt=1 failed", "source=pay_notice attempt=2 processed=1 new=1 pending=1",
                "资产映射完成", "去重：合并完成",
            )
            withTimeout(5000) {
                while (true) {
                    LogAPI.flush()
                    val entries = LogAPI.list(1, 100)
                    if (expected.all { part -> entries.any { part in it.message } }) break
                    delay(20)
                }
            }
            val text = Logger.packageLogs(app).readText()
            expected.forEach { assertTrue(it in text) }
            listOf("¥25.60", "保密", "secret-diagnostic", "Authorization", "Bearer ").forEach {
                assertFalse(text.contains(it))
            }
        }
    }

    @Test fun notificationDebounceResumeThrottleAndFlags() = runTest {
        val calls = mutableListOf<Long>()
        val sentinel = YiMuSentinelCoordinator(this, { calls += currentTime; PullResult(emptyList(), 0) }, { currentTime })
        assertTrue(PrefManager.yimuSentinelNotify && PrefManager.yimuSyncOnAppOpen)
        assertFalse(PrefManager.yimuSentinelPayNotify || PrefManager.yimuSyncWorkEnabled)
        assertEquals(12, PrefManager.yimuSyncWorkHours)
        assertEquals("suggest", PrefManager.yimuReviewMode)
        assertEquals("strategy_b", PrefManager.yimuRefundStrategy)
        assertTrue(PrefManager.yimuRefundAiEnabled)
        assertEquals("已退款", PrefManager.yimuRefundDoneTag)
        assertEquals("部分退款", PrefManager.yimuPartialRefundTag)
        sentinel.onResume()
        sentinel.onYiMuNotification()
        advanceUntilIdle()
        assertTrue(calls.isEmpty())
        PrefManager.yimuMcpEnabled = true
        sentinel.onYiMuNotification()
        advanceTimeBy(500)
        sentinel.onYiMuNotification()
        sentinel.onPaymentNotification("pay", "支付3元")
        advanceTimeBy(1999)
        assertTrue(calls.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(2500L), calls)
        sentinel.onResume()
        sentinel.onResume()
        advanceTimeBy(120_000)
        sentinel.onResume()
        advanceUntilIdle()
        assertEquals(listOf(2500L, 2500L, 122500L), calls)
        PrefManager.yimuSentinelNotify = false
        PrefManager.yimuSyncOnAppOpen = false
        advanceTimeBy(120_000)
        sentinel.onResume()
        sentinel.onYiMuNotification()
        advanceUntilIdle()
        assertEquals(3, calls.size)
    }

    @Test fun paymentChecksAmountAtFiveThenFifteenSecondsAndNeverPolls() = runTest {
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuSentinelPayNotify = true
        val calls = mutableListOf<Long>()
        val sentinel = YiMuSentinelCoordinator(this, {
            calls += currentTime
            PullResult(listOf(ExternalBillModel(type = "expense", money = 12.5, time = 10_000)), 1)
        }, { currentTime }, { 10_000 })
        sentinel.onPaymentNotification("com.wangc.bill", "支付1元")
        advanceUntilIdle()
        assertTrue(calls.isEmpty())
        sentinel.onPaymentNotification("pay", "支付￥3.00")
        advanceUntilIdle()
        assertEquals(listOf(5000L, 15000L), calls)
        sentinel.onPaymentNotification("pay", "支付12.50元")
        advanceUntilIdle()
        assertEquals(listOf(5000L, 15000L, 20000L), calls)
        sentinel.onPaymentNotification("pay", "支付3元")
        advanceTimeBy(6000)
        PrefManager.yimuSentinelPayNotify = false
        advanceUntilIdle()
        assertEquals(25000L, calls.last())
    }

    @Test fun groupedPaymentsNeedMatchingAmountAndDirectionToCancelRetry() = runTest {
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuSentinelPayNotify = true
        val transaction = ExternalBillModel(type = "expense", money = 1234.56, time = 10_000)
        var seen = transaction.copy(money = 1.0)
        val calls = mutableListOf<Long>()
        val sentinel = YiMuSentinelCoordinator(this, {
            calls += currentTime
            PullResult(listOf(seen), 1)
        }, { currentTime }, { 10_000 })
        fun notifyPayment() = sentinel.onPaymentNotification("pay", "微信支付 支出￥1,234.56元")
        notifyPayment()
        advanceUntilIdle()
        seen = transaction.copy(type = "income")
        notifyPayment()
        advanceUntilIdle()
        seen = transaction
        notifyPayment()
        advanceUntilIdle()
        assertEquals(listOf(5000L, 15000L, 20000L, 30000L, 35000L), calls)
    }

    @Test fun counterpartyAndBalanceNeverOverrideTransactionAmountOrDirection() = runTest {
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuSentinelPayNotify = true
        fun verify(text: String, amount: Double, type: String, expectedCount: Int) {
            var count = 0
            val sentinel = YiMuSentinelCoordinator(this, {
                count++
                PullResult(listOf(ExternalBillModel(type = type, money = amount, time = 10_000)), 1)
            }, { currentTime }, { 10_000 })
            sentinel.onPaymentNotification("pay", text)
            advanceUntilIdle()
            assertEquals(text, expectedCount, count)
        }
        val notice = "微信支付 支出￥1,234.56，余额￥888.88，收款方：商店"
        verify(notice, 1234.56, "expense", 1)
        verify(notice, 1234.56, "income", 2)
        verify(notice, 888.88, "expense", 2)
        verify("余额￥200，消费金额 10.50元，收款人：商户", 10.50, "expense", 1)
        verify("支付宝 退款到账￥1，234.56，付款方：示例商户", 1234.56, "income", 1)
        verify("微信支付 收款10元，付款方：顾客", 10.0, "expense", 2)
    }

    @Test fun uniquePeriodicWorkChangesIntervalAndCancels() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val manager = WorkManager.getInstance(app)
        fun work() = manager.getWorkInfosForUniqueWork(YiMuSyncScheduler.NAME).get()
        PrefManager.yimuSyncWorkEnabled = true
        YiMuSyncScheduler.configure(app)
        assertTrue(work().isEmpty())
        PrefManager.yimuMcpEnabled = true
        for (hours in listOf(6, 12, 24)) {
            PrefManager.yimuSyncWorkHours = hours
            YiMuSyncScheduler.configure(app)
            val info = work().single()
            assertEquals(WorkInfo.State.ENQUEUED, info.state)
            assertEquals(TimeUnit.HOURS.toMillis(hours.toLong()), info.periodicityInfo?.repeatIntervalMillis)
        }
        PrefManager.yimuSyncWorkEnabled = false
        YiMuSyncScheduler.configure(app)
        assertEquals(WorkInfo.State.CANCELLED, work().single().state)
    }
}
