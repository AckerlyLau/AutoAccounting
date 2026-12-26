package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.Intent
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.ui.screen.bill.BufferFilter
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.ui.screen.bill.loadBuffer
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.YiMuReviewPipeline
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillNotificationTest : AppServerTestBase() {
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val bill = BillInfoModel(type = BillType.Expend, money = 25.0, cateName = "餐饮",
        shopName = "私密商户", shopItem = "私密商品", accountNameFrom = "付款账户", accountNameTo = "收款账户",
        remark = "私密备注", tags = "私密标签")
    private fun ids() = manager.activeNotifications.map { it.id }.toSet()
    private fun notice(id: Int) = manager.activeNotifications.single { it.id == id }.notification
    private fun text(id: Int) = notice(id).extras.getString(Notification.EXTRA_TEXT)
    private fun title(id: Int) = notice(id).extras.getString(Notification.EXTRA_TITLE)

    private fun attention() {
        BillNotification.showReview(app, duplicate = false)
        BillNotification.showPendingUriSync(app)
        BillNotification.showSyncFailed(app, "一木本地 MCP 连接失败或超时")
    }

    @Test fun fourIndependentNotificationsHavePrivateBodiesAndDataFreeClicks() {
        attention()
        BillNotification.showResult(app, bill)
        val actions = mapOf(
            7201 to "${app.packageName}.BILL_RESULT",
            7203 to "${app.packageName}.BILL_REVIEW",
            7204 to "${app.packageName}.SYNC_PENDING_BILLS",
            7205 to "${app.packageName}.BILL_UNCOMMITTED",
        )
        assertEquals(actions.keys, ids())
        assertEquals(app.getString(R.string.bill_result_channel), manager.getNotificationChannel("bill-result").name)
        assertEquals(app.getString(R.string.bill_attention_channel), manager.getNotificationChannel("bill-attention").name)
        assertEquals(app.getString(R.string.bill_result_title), title(7201))
        assertEquals(app.getString(R.string.bill_review_title), title(7203))
        assertEquals(app.getString(R.string.yimu_notice_body), text(7203))
        assertEquals(app.getString(R.string.pending_sync_body), text(7204))
        assertEquals(app.getString(R.string.bill_sync_failed_title), title(7205))
        assertEquals("一木本地 MCP 连接失败或超时", text(7205))
        assertEquals(4, actions.keys.map { notice(it).contentIntent }.distinct().size)
        for ((id, action) in actions) {
            val n = notice(id)
            assertEquals(if (id == 7201) "bill-result" else "bill-attention", n.channelId)
            assertEquals(if (id == 7204) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE, n.visibility)
            assertTrue(n.flags and Notification.FLAG_AUTO_CANCEL != 0)
            assertTrue(n.contentIntent.isImmutable)
            val click = shadowOf(n.contentIntent).savedIntent
            assertEquals(HomeActivity::class.java.name, click.component!!.className)
            assertEquals(action, click.action)
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            assertEquals(flags, click.flags and flags)
            assertNull(click.data)
            assertNull(click.extras)
            assertNull(click.clipData)
        }
        BillNotification.cancelReview(app)
        assertEquals(setOf(7201, 7204, 7205), ids())
        BillNotification.cancelPendingSync(app)
        assertEquals(setOf(7201), ids())
    }

    @Test fun resultShowsOnlyCategoryAndSignedOriginalCurrencyAmount() {
        fun result(row: BillInfoModel, expected: String) {
            BillNotification.showResult(app, row)
            assertEquals(expected, text(7201))
        }
        result(bill, "餐饮 · -¥25.00")
        val usd = CurrencyModel(code = "USD", rate = 7.0).toJson()
        val dollar = BillTool.currencySymbol("USD")
        result(bill.copy(type = BillType.Income, currency = usd, cateName = "工资"), "工资 · +${dollar}25.00")
        result(bill.copy(type = BillType.Transfer), "${app.getString(R.string.bill_result_transfer)} · ¥25.00")
        result(bill.copy(type = BillType.IncomeRefund, cateName = ""), "${app.getString(R.string.type_for_income)} · +¥25.00")
        PrefManager.baseCurrency = "USD"
        result(bill.copy(cateName = ""), "${app.getString(R.string.type_for_pay)} · -${dollar}25.00")
        result(bill.copy(currency = "CNY", money = -5.5), "餐饮 · -¥5.50")
    }

    @Test fun unsafeDetailsAndLongResponsesAreReplacedWithReadableFallbacks() {
        val fallback = app.getString(R.string.buffer_submit_failed)
        PrefManager.yimuMcpToken = "sample-credential-839"
        for (reason in listOf("", "Authorization: Bearer hidden", "失败 sample-credential-839",
            "连接失败 http://localhost/private", "remark=私密正文", """{"message":"原始响应"}""", "失败".repeat(60))) {
            BillNotification.showSyncFailed(app, reason)
            assertEquals(fallback, text(7205))
        }
        BillNotification.showResult(app, bill.copy(cateName = "sample-credential-839"))
        assertEquals("${app.getString(R.string.type_for_pay)} · -¥25.00", text(7201))
    }

    @Test fun notificationSwitchesAndSystemPermissionAreIndependent() {
        PrefManager.billResultNotification = false
        BillNotification.showResult(app, bill)
        attention()
        assertEquals(setOf(7203, 7204, 7205), ids())
        PrefManager.billAttentionNotification = false
        BillNotification.cancelPendingSync(app)
        BillNotification.cancelReview(app)
        PrefManager.billResultNotification = true
        attention()
        BillNotification.showResult(app, bill)
        assertEquals(setOf(7201), ids())
        manager.cancelAll()
        PrefManager.billAttentionNotification = true
        shadowOf(manager).setNotificationsEnabled(false)
        attention()
        BillNotification.showResult(app, bill)
        assertTrue(ids().isEmpty())
    }

    @Test fun revokedAccessDoesNotBreakPostingCancellationOrStartup() {
        val denied = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? {
                if (name == NOTIFICATION_SERVICE) throw SecurityException()
                return super.getSystemService(name)
            }
        }
        BillNotification.showResult(denied, bill)
        BillNotification.showSyncFailed(denied, "MCP HTTP 401")
        BillNotification.cancelPendingSync(denied)
        BillNotification.cancelReview(denied)
        BillNotification.cleanupLegacyChannels(denied)
        assertTrue(ids().isEmpty())
    }

    @Test fun startupRemovesOnlyOldChannelsAndRoutesBothReviewKinds() {
        for (id in listOf("yimu-review", "pending-sync", "foreground")) {
            manager.createNotificationChannel(NotificationChannel(id, id, NotificationManager.IMPORTANCE_LOW))
        }
        app.registerBillNotifications()
        assertNull(manager.getNotificationChannel("yimu-review"))
        assertNull(manager.getNotificationChannel("pending-sync"))
        assertNotNull(manager.getNotificationChannel("foreground"))
        val publish = checkNotNull(YiMuReviewPipeline.onPending)
        publish(ExternalBillModel(reviewState = "pending"))
        assertEquals(app.getString(R.string.bill_review_title), title(7203))
        publish(ExternalBillModel(reviewState = "duplicate_suspected"))
        assertEquals(app.getString(R.string.bill_duplicate_review_title), title(7203))
        assertEquals(setOf(7203), ids())
        assertEquals(app.getString(R.string.yimu_notice_body), text(7203))
    }

    @Test fun autoAppliedCategoryLeavesNoReviewNotification() = checkCategoryReview("auto_apply", "applied")

    @Test fun suggestedCategoryStillNeedsReview() = checkCategoryReview("suggest", "pending")

    @Test fun failedAutoApplyStillNeedsReview() = checkCategoryReview("auto_apply", "pending", refused = true)

    private fun checkCategoryReview(mode: String, expectedState: String, refused: Boolean = false) {
        val server = LedgerTestServer(license)
        val time = System.currentTimeMillis() - 60_000
        server.rows = """[{"bill_id":"R18","type":"expense","amount":21,"time":$time,"category":"餐饮"}]"""
        server.refuseWrite = refused
        server.reply = """{"success":true,"bill_id":"R18"}"""
        PrefManager.yimuReviewMode = mode
        app.registerBillNotifications()
        val result = drive {
            db.categoryMapDao().insert(CategoryMapModel().apply { name = "餐饮"; mapName = "早餐" })
            YiMuMcpAPI.pullAndReview(PrefManager.yimuConfig(), days = 7)
        }
        val row = result.newBills.single()
        assertEquals(if (mode == "suggest") listOf("query_bills") else listOf("query_bills", "update_bill"), server.tools)
        assertEquals(expectedState, row.reviewState)
        val pending = if (expectedState == "pending") 1 else 0
        assertEquals(if (pending == 1) "餐饮" else "早餐", row.category)
        assertEquals(pending, result.pending)
        assertEquals(pending, drive { YiMuMcpAPI.pendingReviews().size })
        assertEquals(pending, drive { loadBuffer(0L).count { it.filter == BufferFilter.PENDING_REVIEW } })
        assertEquals(if (pending == 1) setOf(7203) else emptySet<Int>(), ids())
    }

    @Test fun onlyAnEmptyEditedParentQueueClearsSyncNotices() = drive {
        attention()
        val pending = bill.copy(state = BillState.Edited)
        pending.id = BillAPI.put(pending)
        assertTrue(BillAPI.put(bill.copy(state = BillState.Wait2Edit)) > 0)
        assertTrue(BillAPI.put(bill.copy(state = BillState.Edited, groupId = pending.id)) > 0)
        BillNotification.cancelPendingSyncIfEmpty(app)
        assertEquals(setOf(7203, 7204, 7205), ids())
        assertTrue(BillAPI.confirmSync(pending))
        coroutineScope {
            launch {
                cancel()
                BillNotification.cancelPendingSyncIfEmpty(app)
            }
        }
        assertEquals(setOf(7203, 7204, 7205), ids())
        BillNotification.cancelPendingSyncIfEmpty(app)
        assertEquals(setOf(7203), ids())
    }

    @Test fun failedQueueReadLeavesNotificationsAlone() = drive {
        attention()
        // 模拟暂时无法打开数据库。直接 close 会取消 Room 协程，无法覆盖 Result.failure。
        val unreadable = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) = error("database unavailable")
            }).build()
        Db.useForTest(unreadable)
        try {
            assertTrue(BillAPI.syncResult().isFailure)
            BillNotification.cancelPendingSyncIfEmpty(app)
            assertEquals(setOf(7203, 7204, 7205), ids())
        } finally {
            Db.useForTest(db)
            unreadable.close()
        }
    }
}
