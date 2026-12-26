package net.ankio.auto.adapter

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.BillNotification
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.AppForegroundTracker
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerChannel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

internal val ledgerPackages = mapOf(
    "yimu" to "com.wangc.bill", "qianji" to "com.mutangtech.qianji",
    "yyjz" to "kylec.me.lightbookkeeping", "xxjz" to "com.cxincx.xxjz",
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class PendingSyncTest : AppServerTestBase() {
    private val notifications get() = app.getSystemService(NotificationManager::class.java)

    @Before fun configure() {
        app.registerActivityLifecycleCallbacks(AppForegroundTracker)
        ToastUtils.init(app)
        PrefManager.bookApp = "com.wangc.bill"
        PrefManager.autoCheckRuleUpdate = false
        runBlocking { db.settingDao().set(org.ezbook.server.constant.Setting.AUTO_GROUP, "false") }
        val pm = shadowOf(app.packageManager)
        for (scheme in listOf("qianji", "yimu", "yyjz", "xxjz")) {
            val component = ComponentName(ledgerPackages.getValue(scheme), "pkg.$scheme.Main")
            pm.addActivityIfNotPresent(component)
            pm.addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_VIEW).apply {
                addDataScheme(scheme)
                addCategory(Intent.CATEGORY_DEFAULT)
            })
        }
    }

    @After fun cleanup() {
        app.unregisterActivityLifecycleCallbacks(AppForegroundTracker)
        assertFalse(AppForegroundTracker.isForeground())
    }

    private suspend fun save(type: BillType = BillType.Expend) = BillInfoModel(
        type = type, money = 642.33, remark = "Private merchant", cateName = "午餐", state = BillState.Edited,
    ).also { it.id = BillAPI.put(it) }

    private fun waitForSync(bill: BillInfoModel, batch: Boolean = true) {
        val completed = app.resources.getQuantityString(R.plurals.sync_completed, 1, 1)
        drive {
            withTimeout(5000) {
                while (BillAPI.get(bill.id)?.state != BillState.Synced) delay(10)
                // 状态先于批次清理提交，需等最后的通知清理和完成提示，再关闭测试数据库。
                if (batch) while (ShadowToast.getTextOfLatestToast() != completed) delay(10)
            }
        }
        ShadowLooper.idleMainLooper()
        with(shadowOf(app).nextStartedActivity) {
            assertEquals("com.wangc.bill", `package`)
            assertEquals("yimu", data?.scheme)
        }
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun foregroundTracksOverlappingActivitiesUntilLastStop() {
        assertFalse(AppForegroundTracker.isForeground())
        val first = Robolectric.buildActivity(Activity::class.java).create().start()
        val second = Robolectric.buildActivity(Activity::class.java).create().start()
        assertTrue(AppForegroundTracker.isForeground())
        first.stop().destroy()
        assertTrue(AppForegroundTracker.isForeground())
        val bill = drive { save() }
        assertTrue(drive { BillTool.syncBill(bill) }.success)
        assertEquals(BillState.Synced, bill.state)
        waitForSync(bill, batch = false)
        second.stop().destroy()
        assertFalse(AppForegroundTracker.isForeground())
    }

    @Test fun allUriAdaptersDeferInBackgroundAndShareOnePrivateNotification() = drive {
        assertFalse(PrefManager.allowBackgroundUriLaunch)
        assertFalse(AppForegroundTracker.isForeground())
        val external = AppAdapterManager.adapterList().drop(1)
        for (adapter in external) {
            val bill = save()
            val result = adapter.syncBill(bill)
            assertFalse(result.success)
            assertEquals(LedgerChannel.URI, result.channel)
            assertEquals(app.getString(R.string.pending_sync_reason), result.reason)
            assertEquals(BillState.Edited, bill.state)
            assertEquals(BillState.Edited, BillAPI.get(bill.id)!!.state)
        }
        assertEquals(external.size, BillAPI.sync().size)
        assertNull(shadowOf(app).nextStartedActivity)
        val notice = notifications.activeNotifications.single().notification
        val channel = notifications.getNotificationChannel(notice.channelId)
        assertEquals(7204, notifications.activeNotifications.single().id)
        assertEquals("bill-attention", notice.channelId)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertEquals(app.getString(R.string.pending_sync_title), notice.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(app.getString(R.string.pending_sync_body), notice.extras.getString(Notification.EXTRA_TEXT))
        assertTrue(notice.contentIntent.isImmutable)
        val click = shadowOf(notice.contentIntent).savedIntent
        assertEquals(BillNotification.ACTION_PENDING_SYNC, click.action)
        assertEquals(HomeActivity::class.java.name, click.component!!.className)
        assertNull(click.extras)
        assertNull(click.data)
    }

    @Test fun explicitlySubmittedWaitingBillEntersPendingQueueWhenUriIsBlocked() = drive {
        val bill = BillInfoModel(state = BillState.Wait2Edit, money = 1.23, type = BillType.Expend)
        bill.id = BillAPI.put(bill)
        val result = AppAdapterManager.adapter().syncBill(bill)
        assertFalse(result.success)
        assertEquals(LedgerChannel.URI, result.channel)
        assertEquals(BillState.Edited, bill.state)
        assertEquals(bill, BillAPI.sync().single())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun optInAllowsBackgroundLaunchAndMarksSynced() = drive {
        PrefManager.allowBackgroundUriLaunch = true
        val bill = save()
        val result = AppAdapterManager.adapter().syncBill(bill)
        assertTrue(result.success)
        assertEquals(LedgerChannel.URI, result.channel)
        with(shadowOf(app).nextStartedActivity) {
            assertEquals("com.wangc.bill", `package`)
            assertEquals("yimu", data?.scheme)
        }
        assertEquals(BillState.Synced, bill.state)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    private fun enableMcp() {
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuMcpUrl = license.url("/mcp").toString()
        PrefManager.yimuMcpToken = "test-only"
    }

    private fun enqueueHandshake() {
        enableMcp()
        license.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18"}}"""))
        license.enqueue(MockResponse().setResponseCode(202))
    }

    private fun enqueueReceipt() {
        enqueueHandshake()
        license.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":2,"result":{"structuredContent":{"write_log_id":"w1","bill_id":"b1"}}}"""))
    }

    @Test fun staleBatchEntryCannotRepeatAnAlreadyAcknowledgedWrite() = drive {
        enqueueReceipt()
        val bill = save()
        val batchEntry = BillAPI.sync().single()
        assertTrue(BillTool.syncBill(bill).success)
        // 批次在实时写入回执前读到 Edited，此时才出队。
        license.enqueue(MockResponse().setResponseCode(401))
        assertTrue(AppAdapterManager.adapter().syncBill(batchEntry).success)
        assertEquals(BillState.Synced, batchEntry.state)
        assertEquals(3, license.requestCount)
        assertEquals(1, db.mcpWriteAuditDao().byLocalBill(bill.id).size)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun delayedSubmissionSkipsChangedMergedAndRemovedRows() = drive {
        PrefManager.allowBackgroundUriLaunch = true
        val queued = save()
        val edited = queued.copy(remark = "edited while waiting")
        BillAPI.put(edited)
        assertFalse(BillTool.syncBill(queued).success)
        assertEquals(edited, BillAPI.sync().single())
        val waiting = edited.copy(state = BillState.Wait2Edit)
        BillAPI.put(waiting)
        assertFalse(BillTool.syncBill(edited).success)
        assertEquals(waiting, BillAPI.get(waiting.id))
        val merged = edited.copy(groupId = 99)
        BillAPI.put(merged)
        assertFalse(BillTool.syncBill(edited).success)
        assertFalse(BillTool.syncBill(merged).success)
        BillAPI.remove(queued.id)
        assertFalse(BillTool.syncBill(queued).success)
        assertNull(BillAPI.get(queued.id))
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun featurePruningOnlyChangesOutgoingCopy() = drive {
        PrefManager.allowBackgroundUriLaunch = true
        PrefManager.featureFee = false
        PrefManager.featureAssetManage = false
        val bill = save().copy(fee = 1.25, accountNameFrom = "source-account")
        BillAPI.put(bill)
        val expected = bill.copy(state = BillState.Synced)
        assertTrue(BillTool.syncBill(bill).success)
        assertEquals(expected, BillAPI.get(bill.id))
        assertEquals(expected, bill)
        assertFalse(shadowOf(app).nextStartedActivity.data.toString().contains("source-account"))
    }

    @Test fun deletionDuringHandshakeCancelsBothMcpWriteAndUriFallback() = drive {
        PrefManager.allowBackgroundUriLaunch = true
        enableMcp()
        for (accepted in listOf(true, false)) {
            val bill = save()
            coroutineScope {
                val task = async { BillTool.syncBill(bill) }
                val init = license.takeRequest(5, TimeUnit.SECONDS)
                BillAPI.remove(bill.id)
                if (accepted) enqueueHandshake() else license.enqueue(MockResponse().setResponseCode(401))
                assertTrue(init!!.body.readUtf8().contains("initialize"))
                assertFalse(task.await().success)
            }
            if (accepted) {
                val notice = license.takeRequest(5, TimeUnit.SECONDS)
                assertTrue(notice!!.body.readUtf8().contains("notifications/initialized"))
                // 下一次连接需要重新握手。
                PrefManager.yimuMcpToken = "changed-in-test"
            }
            assertNull(shadowOf(app).nextStartedActivity)
            assertTrue(db.mcpWriteAuditDao().byLocalBill(bill.id).isEmpty())
        }
        assertEquals(3, license.requestCount)
    }

    @Test fun lateReceiptCannotConfirmAnEditOrTriggerASecondAdd() = drive {
        enqueueHandshake()
        val original = save()
        val edited = original.copy(money = 44.44)
        val result = coroutineScope {
            val task = async { BillTool.syncBill(original) }
            // 等服务端确实收到写入才改账，避免依赖线程调度或固定等待。
            repeat(2) { assertNotNull(license.takeRequest(5, TimeUnit.SECONDS)) }
            val write = license.takeRequest(5, TimeUnit.SECONDS)
            BillAPI.put(edited)
            license.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":2,"result":{"structuredContent":{"write_log_id":"w1","bill_id":"b1"}}}"""))
            assertTrue(write!!.body.readUtf8().contains("add_bill"))
            task.await()
        }
        assertFalse(result.success)
        assertEquals(edited, BillAPI.sync().single())
        PrefManager.yimuMcpEnabled = false
        PrefManager.allowBackgroundUriLaunch = true
        val retry = BillTool.syncBill(edited)
        assertFalse(retry.success)
        assertTrue(retry.reason.isNotBlank())
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(3, license.requestCount)
        PrefManager.yimuMcpEnabled = true
        toolResponse(3, """{"write_log_id":"w2","bill_id":"b1"}""")
        assertTrue(BillTool.syncBill(edited).success)
        val update = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue("update_bill" in update && "b1" in update && "44.44" in update)
        assertEquals(4, license.requestCount)
        assertEquals(BillState.Synced, BillAPI.get(edited.id)!!.state)
        assertEquals("", BillAPI.get(edited.id)!!.syncError)
    }

    private fun toolResponse(id: Int, data: String) {
        license.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":$id,"result":{"structuredContent":$data}}"""))
    }

    @Test fun editedBillUsesOriginalReceiptAndLateUpdateConfirmsOnlyTheSentVersion() = drive {
        enqueueReceipt()
        val bill = save()
        val revised = bill.copy(state = BillState.Edited, money = 44.44, remark = "edited")
        assertTrue(BillTool.syncBill(bill).success)
        BillAPI.put(revised)
        repeat(3) { assertNotNull(license.takeRequest(2, TimeUnit.SECONDS)) }
        val newer = revised.copy(money = 22.22, tags = "one")
        coroutineScope {
            val late = async { BillTool.syncBill(revised) }
            val outgoing = requireNotNull(license.takeRequest(5, TimeUnit.SECONDS)).body.readUtf8()
            assertTrue("update_bill" in outgoing && "b1" in outgoing && "44.44" in outgoing)
            BillAPI.put(newer)
            toolResponse(3, """{"write_log_id":"w2"}""")
            assertFalse(late.await().success)
        }
        assertEquals(newer, BillAPI.sync().single())
        toolResponse(4, """{"write_log_id":"w3"}""")
        toolResponse(5, """{"write_log_id":"w4"}""")
        assertTrue(BillTool.syncBill(newer).success)
        val calls = List(2) { requireNotNull(license.takeRequest(5, TimeUnit.SECONDS)).body.readUtf8() }
        assertTrue("update_bill" in calls[0] && "22.22" in calls[0])
        assertTrue("set_bill_tags" in calls[1] && "b1" in calls[1])
        assertEquals(1, db.mcpWriteAuditDao().byLocalBill(bill.id).count { it.action == "add_bill" })
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
        assertEquals(22.22, db.externalBillDao().find("yimu_mcp","b1")!!.money, 0.0)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun notFoundUpdatesOnlyUnlinkAndSecondExplicitSaveCanAdd() = drive {
        enqueueReceipt()
        val original = save(BillType.Income)
        assertTrue(BillTool.syncBill(original).success)
        val edited = original.copy(money = 3.75, state = BillState.Edited)
        BillAPI.put(edited)
        toolResponse(3, """{"success":false,"error":"bill not found"}""")
        val result = BillTool.syncBill(edited)
        assertTrue(result.remoteMissing && !result.success)
        assertEquals(result.reason, BillAPI.get(edited.id)!!.syncError)
        assertEquals(edited, BillAPI.sync().single())
        assertNull(db.externalBillDao().find("yimu_mcp", "b1"))
        assertEquals(4, license.requestCount)
        toolResponse(4, """{"write_log_id":"new","bill_id":"new-id"}""")
        assertTrue(BillTool.syncBill(edited).success)
        assertEquals("new-id", db.mcpWriteAuditDao().activeForBill(original.id).single().remoteBillId)
        assertTrue(BillAPI.sync().isEmpty())
    }

    @Test fun simultaneousBatchSharesFailedEditWithoutAutomaticAddOrRetry() = drive {
        enqueueReceipt()
        val original = save()
        assertTrue(BillTool.syncBill(original).success)
        repeat(3) { assertNotNull(license.takeRequest(2, TimeUnit.SECONDS)) }
        val edited = original.copy(state = BillState.Edited, money = 18.12)
        BillAPI.put(edited)
        for (reason in listOf("Currency not found", "原账单已删除")) {
            coroutineScope {
                val first = async { BillTool.syncBill(edited) }
                val request = requireNotNull(license.takeRequest(3, TimeUnit.SECONDS)).body.readUtf8()
                assertTrue("update_bill" in request)
                val copy = BillAPI.sync().single()
                val queued = async(start = CoroutineStart.UNDISPATCHED) { BillTool.syncBill(copy) }
                assertFalse(queued.isCompleted)
                toolResponse(license.requestCount - 1, """{"success":false,"error":"$reason"}""")
                val result = first.await()
                assertFalse(result.success)
                assertEquals(reason == "原账单已删除", result.remoteMissing)
                assertEquals(result, queued.await())
            }
            assertEquals(edited, BillAPI.sync().single())
            assertEquals(if (reason == "原账单已删除") 5 else 4, license.requestCount)
        }
        toolResponse(5, """{"write_log_id":"fresh","bill_id":"fresh-bill"}""")
        assertTrue(BillTool.syncBill(edited).success)
        assertTrue(requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8().contains("add_bill"))
    }

    @Test fun handshakeCannotClaimThatTheRemoteTargetDisappeared() = drive {
        enableMcp()
        val bill = save()
        db.mcpWriteAuditDao().insert(org.ezbook.server.db.model.McpWriteAuditModel(
            writeLogId = "linked", remoteBillId = "existing", action = "add_bill", localBillId = bill.id,
        ))
        val error = """{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"bill not found"}}"""
        license.enqueue(MockResponse().setBody(error))
        assertFalse(YiMuMcpAPI.deleteRemoteBill(PrefManager.yimuConfig(), "existing", bill.id).success)
        assertEquals("existing", db.mcpWriteAuditDao().activeForBill(bill.id).single().remoteBillId)
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals(1, license.requestCount)
    }

    @Test fun receiptDiagnosticsCheckTheOriginalAccountEvenWhenSyncOmitsIt() = drive {
        PrefManager.featureAssetManage = false
        enqueueHandshake()
        license.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":2,"result":{
            "structuredContent":{"bill_id":"BANK_782","write_log_id":"W-920"}}}"""))
        val bill = save().copy(accountNameFrom = "  Bank 782  ")
        BillAPI.put(bill)
        val result = BillTool.syncBill(bill)
        assertTrue(result.success)
        assertEquals("BANK_782", result.remoteId)
        repeat(2) { license.takeRequest(1, TimeUnit.SECONDS) }
        val request = requireNotNull(license.takeRequest(1, TimeUnit.SECONDS))
        assertFalse("Bank 782" in request.body.readUtf8())
        val line = withTimeout(5000) {
            var message: String? = null
            while (message == null) {
                delay(10)
                message = db.logDao().loadPage(100, 0).firstOrNull { "YiMu syncBill MCP ok" in it.message }?.message
            }
            checkNotNull(message)
        }
        assertTrue("BANK_782" !in line && "Bank 782" !in line && "W-920" !in line)
    }

    @Test fun silentMcpReceiptStillConfirmsInBackground() = drive {
        enqueueReceipt()
        val bill = save()
        val result = BillTool.syncBill(bill)
        assertTrue(result.reason, result.success)
        assertEquals(LedgerChannel.MCP, result.channel)
        assertEquals("b1", result.remoteId)
        assertEquals(BillState.Synced, bill.state)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
        assertTrue(notifications.activeNotifications.isEmpty())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun mcpAuthenticationFailureCannotBypassUriGuardForRefunds() = drive {
        enableMcp()
        license.enqueue(MockResponse().setResponseCode(401))
        val bill = save(BillType.IncomeRefund)
        val result = BillTool.syncBill(bill)
        assertFalse(result.success)
        assertEquals(LedgerChannel.URI, result.channel)
        assertEquals(BillState.Edited, bill.state)
        assertEquals(bill.id, BillAPI.sync().single().id)
        assertEquals(7204, notifications.activeNotifications.single().id)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun staleBufferEditorCannotRequeueDraftCommittedInTheBackground() {
        val bill = BillInfoModel(type = BillType.Expend, money = 12.34, state = BillState.Edited)
        bill.id = drive { BillAPI.put(bill) }
        val draft = bill.copy(money = 42.0)
        assertTrue(drive { BillAPI.confirmSync(bill) })
        val completed = CompletableDeferred<BillTool.SaveResult>()
        BillTool.saveBill(draft, onResult = { completed.complete(it) })
        assertEquals(BillTool.SaveResult.Changed, drive { withTimeout(5000) { completed.await() } })
        assertEquals(bill.copy(state = BillState.Synced), drive { BillAPI.get(bill.id) })
        assertTrue(drive { BillAPI.uncommitted().isEmpty() })
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, license.requestCount)
    }

    @Test fun automaticSaveRemainsPendingAndNotificationStartsForegroundSyncOnce() {
        PrefManager.showSuccessPopup = true
        PrefManager.manualSync = false
        PrefManager.delayedSyncThreshold = 0
        val bill = BillInfoModel(type = BillType.Expend, money = 12.34)
        val complete = CompletableDeferred<Unit>()
        BillTool.saveBill(bill) { complete.complete(Unit) }
        drive { withTimeout(5000) { complete.await() } }
        ShadowLooper.idleMainLooper()
        assertEquals(app.getString(R.string.pending_sync_saved, "12.34"), ShadowToast.getTextOfLatestToast())
        assertEquals(BillState.Edited, bill.state)
        assertEquals(bill.id, runBlocking { BillAPI.sync().single().id })
        assertNull(shadowOf(app).nextStartedActivity)
        notifications.activeNotifications.single().notification.contentIntent.send()
        val open = shadowOf(app).nextStartedActivity
        val home = Robolectric.buildActivity(HomeActivity::class.java, open).create().start()
        assertNull(shadowOf(app).nextStartedActivity)
        home.resume()
        waitForSync(bill)
        drive { save() }
        home.pause().resume()
        ShadowLooper.idleMainLooper()
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(1, runBlocking { BillAPI.sync().size })
        home.pause().stop().destroy()
    }

    @Test fun normalOpenAllowsManualRetryWhenNotificationsAreDenied() {
        shadowOf(notifications).setNotificationsEnabled(false)
        val bill = drive { save().also { assertFalse(BillTool.syncBill(it).success) } }
        assertTrue(notifications.activeNotifications.isEmpty())
        val home = Robolectric.buildActivity(HomeActivity::class.java).create().start().resume()
        assertTrue(AppForegroundTracker.isForeground())
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(bill.id, runBlocking { BillAPI.sync().single().id })
        BillTool.syncBills()
        waitForSync(bill)
        home.pause().stop().destroy()
    }

    @Test fun eachUriInBatchChecksWhetherTheAppIsStillVisible() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().start()
        drive { save(); save() }
        BillTool.syncBills()
        drive {
            withTimeout(5000) {
                while (BillAPI.sync().size != 1) delay(10)
            }
        }
        with(shadowOf(app).nextStartedActivity) {
            assertEquals("com.wangc.bill", `package`)
            assertEquals("yimu", data?.scheme)
        }
        activity.stop().destroy()
        ShadowLooper.idleMainLooper(3001, java.util.concurrent.TimeUnit.MILLISECONDS)
        val partial = app.getString(R.string.sync_partial, 1, 1)
        drive {
            withTimeout(5000) {
                while (ShadowToast.getTextOfLatestToast() != partial) delay(10)
            }
        }
        assertEquals(1, notifications.activeNotifications.size)
        assertEquals(BillState.Edited, runBlocking { BillAPI.sync().single().state })
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun warmHomeConsumesNewIntentOnlyAfterResuming() {
        val home = Robolectric.buildActivity(HomeActivity::class.java).create().start().resume().pause().stop()
        val bill = drive { save().also { assertFalse(BillTool.syncBill(it).success) } }
        val notice = notifications.activeNotifications.single().notification
        val click = shadowOf(notice.contentIntent).savedIntent
        assertEquals(BillNotification.ACTION_PENDING_SYNC, click.action)
        home.newIntent(click)
        ShadowLooper.idleMainLooper()
        assertNull(shadowOf(app).nextStartedActivity)
        home.restart().resume()
        assertTrue(AppForegroundTracker.isForeground())
        waitForSync(bill)
        assertTrue(notifications.activeNotifications.isEmpty())
        home.pause().stop().destroy()
    }

    private fun writableLedger() = LedgerTestServer(license).also {
        PrefManager.yimuMcpSilentWrite = true
        PrefManager.yimuMcpFallbackUri = true
        PrefManager.allowBackgroundUriLaunch = true
    }

    private fun saveAndWait(bill: BillInfoModel) {
        val saved = CompletableDeferred<BillTool.SaveResult>()
        BillTool.saveBill(bill, onResult = { saved.complete(it) })
        assertEquals(BillTool.SaveResult.Saved, drive { withTimeout(5000) { saved.await() } })
        ShadowLooper.idleMainLooper()
    }

    private fun runBatch() {
        val done = CompletableDeferred<Unit>()
        BillTool.syncBills { done.complete(Unit) }
        drive { withTimeout(5000) { done.await() } }
    }

    @Test fun immediateMcpSuccessPopupDoesNotNeedAResultNotification() {
        val ledger = writableLedger()
        ledger.reply = """{"success":true,"bill_id":"OK71"}"""
        PrefManager.billResultNotification = false
        PrefManager.showSuccessPopup = true
        val bill = BillInfoModel(type = BillType.Expend, money = 12.34, auto = true)
        saveAndWait(bill)
        assertEquals(BillState.Synced, bill.state)
        assertEquals(listOf("add_bill"), ledger.tools)
        assertEquals(app.getString(R.string.auto_success, "12.34"), ShadowToast.getTextOfLatestToast())
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun manualOrDelayedSaveIsNotAnAutomaticSuccessOrSubmissionFailure() {
        val ledger = writableLedger()
        PrefManager.showSuccessPopup = true
        PrefManager.delayedSyncThreshold = 3
        for (manual in listOf(true, false)) {
            PrefManager.manualSync = manual
            val bill = BillInfoModel(type = BillType.Expend, money = 12.34, auto = true)
            saveAndWait(bill)
            assertEquals(BillState.Edited, bill.state)
            assertEquals("", bill.syncError)
            assertEquals(app.getString(R.string.pending_sync_saved, "12.34"), ShadowToast.getTextOfLatestToast())
        }
        assertEquals(2, drive { BillAPI.sync().size })
        assertTrue(ledger.tools.isEmpty())
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun rejectedMcpSaveAndBatchRetryUseTheFailureSlotUntilQueueEmpties() {
        val ledger = writableLedger()
        PrefManager.showSuccessPopup = false
        ledger.reply = """{"success":false,"message":"private mock provider response"}"""
        val bill = BillInfoModel(type = BillType.Expend, money = 12.34, auto = true)
        saveAndWait(bill)
        assertEquals(BillState.Edited, bill.state)
        assertTrue(bill.syncError.isNotBlank())
        assertEquals(bill.syncError, drive { BillAPI.sync().single().syncError })
        val error = notifications.activeNotifications.single()
        assertEquals(7205, error.id)
        val text = error.notification.extras.getString(Notification.EXTRA_TEXT)
        assertEquals(bill.syncError, text)
        assertFalse(text.orEmpty().contains("private mock"))
        notifications.cancel(7205)
        runBatch()
        assertEquals(7205, notifications.activeNotifications.single().id)
        BillNotification.showReview(app, duplicate = false)
        BillNotification.showPendingUriSync(app)
        ledger.reply = """{"success":true,"bill_id":"OK72"}"""
        runBatch()
        assertEquals(7203, notifications.activeNotifications.single().id)
        assertTrue(drive { BillAPI.sync().isEmpty() })
        assertEquals(listOf("add_bill", "add_bill", "add_bill"), ledger.tools)
    }

    @Test fun duplicateBeforeMcpWritePostsReviewOnlyAndDoesNotResend() {
        val ledger = writableLedger()
        app.registerBillNotifications()
        drive { db.settingDao().set(org.ezbook.server.constant.Setting.AUTO_GROUP, "true") }
        val now = System.currentTimeMillis()
        ledger.rows = """[{"bill_id":"R10","time":$now,"amount":18,"type":"expense","category":"其他"}]"""
        val bill = BillInfoModel(type = BillType.Expend, money = 18.0, time = now)
        saveAndWait(bill)
        assertEquals(BillState.Edited, bill.state)
        assertEquals(app.getString(R.string.buffer_duplicate_hint), bill.syncError)
        val review = notifications.activeNotifications.single()
        assertEquals(7203, review.id)
        assertEquals(app.getString(R.string.bill_duplicate_review_title),
            review.notification.extras.getString(Notification.EXTRA_TITLE))
        BillNotification.cancelReview(app)
        runBatch()
        assertTrue(notifications.activeNotifications.isEmpty())
        assertEquals(listOf("query_bills"), ledger.tools)
    }

    @Test fun missingCategoryAllowsCorrectedBill() =
        retryAfterRejection("""{"success":false,"message":"分类「外卖」不存在"}""", "created")

    @Test fun invalidAmountAllowsCorrectedBill() =
        retryAfterRejection("""{"ok":false,"message":"金额必须大于0"}""", "saved")

    @Test fun disabledPermissionAllowsRetryAfterCorrection() =
        retryAfterRejection("""{"refused":true,"message":"未开启允许AI记账"}""", "ok")

    @Test fun ordinaryRefusalAllowsCorrectedBill() =
        retryAfterRejection("""{"status":"rejected","message":"拒绝操作"}""", "success")

    private fun retryAfterRejection(failure: String, status: String) = drive {
        val ledger = writableLedger()
        val bill = BillInfoModel(type = BillType.Expend, money = 12.0, cateName = "外卖", state = BillState.Edited)
        bill.id = BillAPI.put(bill)
        ledger.reply = failure
        val rejected = BillTool.syncBill(bill.copy())
        assertEquals(LedgerChannel.MCP, rejected.channel)
        assertFalse(rejected.success || rejected.duplicateSuspected || rejected.remoteMissing)
        assertTrue(rejected.reason.isNotBlank())
        assertEquals(bill.copy(syncError = rejected.reason), BillAPI.syncResult().getOrThrow().single())
        assertTrue(db.mcpWriteAuditDao().byLocalBill(bill.id).isEmpty())
        assertEquals(0, db.externalBillDao().count())
        assertEquals(listOf("add_bill"), ledger.tools)
        assertNull(shadowOf(app).nextStartedActivity)

        // 不做人工解绑。用户在原账单上改正分类、金额后，第二次明确提交才允许再次新增。
        val corrected = bill.copy(cateName = "餐饮", money = 18.50)
        assertEquals(bill.id, BillAPI.put(corrected))
        ledger.reply = """{"status":"$status","write_log_id":"W170","bill_id":"A170"}"""
        assertTrue(BillTool.syncBill(corrected.copy()).success)
        assertEquals(listOf("add_bill", "add_bill"), ledger.tools)
        assertTrue(BillAPI.get(bill.id) == corrected.copy(state = BillState.Synced))
        assertTrue(BillAPI.syncResult().getOrThrow().isEmpty())
        val receipt = db.mcpWriteAuditDao().byLocalBill(bill.id).single()
        assertEquals("A170", receipt.remoteBillId)
        val mirror = checkNotNull(db.externalBillDao().find("yimu_mcp", "A170"))
        assertEquals(corrected.cateName, mirror.category)
        assertEquals(corrected.money, mirror.money, 0.0)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun failureWithReceiptStaysInBufferAndAllowsExplicitRetry() = drive {
        val ledger = writableLedger()
        val bill = save()
        ledger.reply = """{"success":false,"message":"拒绝操作","write_log_id":"W170","bill_id":"A170"}"""
        assertFalse(BillTool.syncBill(bill).success)
        assertEquals(7205, notifications.activeNotifications.single().id)
        val pending = BillAPI.uncommitted().single()
        assertEquals(BillState.Edited, pending.state)
        assertTrue(pending.syncError.isNotBlank())
        assertTrue(db.mcpWriteAuditDao().activeForBill(bill.id).isEmpty())
        assertNull(shadowOf(app).nextStartedActivity)
        ledger.reply = """{"success":true,"bill_id":"A171"}"""
        assertTrue(BillTool.syncBill(pending).success)
        assertTrue(notifications.activeNotifications.isEmpty())
        assertEquals(listOf("add_bill", "add_bill"), ledger.tools)
        assertEquals("A171", db.mcpWriteAuditDao().activeForBill(bill.id).single().remoteBillId)
        assertEquals("", BillAPI.get(bill.id)!!.syncError)
    }

    @Test fun cancellingInitiatorDoesNotCancelSharedWriteAndBatchCanComplete() = drive {
        enqueueHandshake()
        val first = save()
        coroutineScope {
            val owner = async { BillTool.syncBill(first) }
            repeat(3) { assertNotNull(license.takeRequest(4, TimeUnit.SECONDS)) }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { BillTool.syncBill(first.copy()) }
            assertFalse(waiting.isCompleted)
            owner.cancel()
            withTimeout(3000) { owner.join() }
            toolResponse(2, """{"write_log_id":"w1","bill_id":"b1"}""")
            assertTrue(waiting.await().success)
        }
        assertEquals(3, license.requestCount)
        val second = save()
        toolResponse(3, """{"write_log_id":"w2","bill_id":"b2"}""")
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        BillTool.syncBills { done.complete(Unit) }
        withTimeout(5000) { done.await() }
        assertEquals(BillState.Synced, BillAPI.get(second.id)?.state)
        assertEquals(4, license.requestCount)
    }
}
