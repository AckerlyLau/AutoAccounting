package net.ankio.auto.ui.screen.bill

import android.app.NotificationManager
import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.runBlocking
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.service.BillNotification
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.page.BillBufferPage
import net.ankio.auto.ui.page.BillPage
import net.ankio.auto.ui.page.DataPage
import net.ankio.auto.ui.screen.billeditor.BillEditorTags
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.data.DataTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillBufferPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private lateinit var server: LedgerTestServer
    private val now = System.currentTimeMillis()
    private var destination = 0
    private var payload: Bundle? = null
    private val nav = object : AppNavigator {
        override fun navigate(dest: Int, args: Bundle?) { destination = dest; payload = args }
        override fun back() = Unit
    }

    @Before fun setup() {
        ToastUtils.init(app)
        server = LedgerTestServer(license)
        PrefManager.yimuMcpSilentWrite = true
        PrefManager.yimuMcpFallbackUri = false
        runBlocking { db.settingDao().set(Setting.AUTO_GROUP, "false") }
    }

    private fun bill(state: BillState, error: String = "", source: Long = 0, time: Long = now) = drive {
        val row = BillInfoModel(type = BillType.Expend, time = time, state = state, money = 20.0,
            shopName = "Cafe", shopItem = "Breakfast", cateName = "Food", appDataId = source, syncError = error)
        row.apply { id = BillAPI.put(row) }
    }

    private fun review(state: String = "pending", patch: String = """{"category":"Food"}""", remoteId: String = "R1") = drive {
        db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = remoteId,
            origin = "external_auto", reviewState = state, suggestedPatchJson = patch, time = now, type = "expense",
            remark = "Morning", money = 20.0, category = "Other", tagsJson = """["Tag"]"""))
    }

    private fun notices() = app.getSystemService(NotificationManager::class.java)
        .activeNotifications.map { it.id }.toSet()

    private fun postSyncNotices() {
        BillNotification.showPendingUriSync(app)
        BillNotification.showSyncFailed(app, "Offline")
        assertTrue(notices().containsAll(listOf(7204, 7205)))
    }

    private fun open(pending: Boolean = false) {
        val page = BillBufferPage()
        if (pending) page.arguments = BillBufferPage.pendingArgs()
        compose.setContent { page.Render(nav) }
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun visible(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun await(test: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        test()
    }
    private fun click(tag: String) {
        await { visible(tag) }
        node(tag).performScrollTo().performClick()
    }

    @Test fun committedSourceAndTuningAreAvailableWithoutMutatingHistoricalBill() {
        val source = drive { db.dataDao().insert(AppDataModel().apply { data = "Original notification"; time = now }) }
        val saved = bill(BillState.Synced, source = source)
        val key = "local:${saved.id}"
        open()
        await { visible("buffer:source:$key") }
        listOf("submit", "edit", "delete").forEach { node("buffer:$it:$key").assertDoesNotExist() }
        node("buffer:test:$key").assertExists()
        click("buffer:create:$key")
        await { destination == R.id.RuleEditV3Page }
        assertTrue("Original notification" in payload!!.getString("data").orEmpty())
        click("buffer:mapping:$key")
        assertEquals(R.id.mappingPage, destination)
        click("buffer:agent:$key")
        assertEquals(R.id.aiAssistantChatPage, destination)
        click("buffer:source:$key")
        await { compose.onAllNodesWithText("Original notification").fetchSemanticsNodes().isNotEmpty() }
        node(BillEditorTags.SAVE).assertDoesNotExist()
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun bufferAndDataNavigationWorksInBothDirections() {
        val buffer = BillBufferPage()
        val data = DataPage()
        val showData = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent { if (showData.value) data.Render(nav) else buffer.Render(nav) }
        node("buffer:data").performClick()
        assertEquals(R.id.dataPage, destination)
        compose.runOnIdle { showData.value = true }
        node(DataTags.BUFFER).performClick()
        assertEquals(R.id.billBufferPage, destination)
    }

    @Test fun selectedLocalRowsCanBeSubmittedAndCommittedRowsAreSkipped() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val waiting = bill(BillState.Wait2Edit, time = now + 1000)
        val retry = bill(BillState.Edited, "Offline", time = now + 500)
        val saved = bill(BillState.Synced)
        open()
        await { visible("buffer:multi") && visible("buffer:local:${waiting.id}") }
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:select:local:${waiting.id}").assertIsOn()
        node("buffer:all").performClick()
        node("buffer:select:local:${waiting.id}").assertIsOff()
        node("buffer:all").performClick()
        node("buffer:approve").performClick()
        await { drive { BillAPI.uncommitted().isEmpty() } }
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        for (row in listOf(waiting, retry)) {
            assertEquals(row.copy(state = BillState.Synced, syncError = ""), drive { BillAPI.get(row.id) })
        }
        assertEquals(0, license.requestCount)
    }

    @Test fun batchRejectionRequiresConfirmationAndDoesNotTouchSyncedOrRemoteBills() {
        val pending = bill(BillState.Edited, time = 100L)
        val saved = bill(BillState.Synced)
        val id = review()
        postSyncNotices()
        BillNotification.showReview(app, duplicate = false)
        BillNotification.showResult(app, saved)
        open()
        await { visible("buffer:review:$id") }
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:reject").performClick()
        node(ConfirmTags.CANCEL).performClick()
        assertNotNull(drive { BillAPI.get(pending.id) })
        assertEquals(setOf(7201, 7203, 7204, 7205), notices())
        node("buffer:reject").performClick()
        node(ConfirmTags.OK).performClick()
        await { drive { BillAPI.get(pending.id) == null && db.externalBillDao().byId(id)?.reviewState == "ignored" } }
        await { notices() == setOf(7201) }
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun notificationFilterShowsReviewsAndRoutesAcceptedCategoryToItsOriginalTarget() {
        val local = bill(BillState.Wait2Edit)
        val id = review()
        open(pending = true)
        await { visible("buffer:review:$id") }
        node("buffer:local:${local.id}").assertDoesNotExist()
        click("buffer:source:review:$id")
        await { compose.onAllNodesWithText("Morning", substring = true).fetchSemanticsNodes().size >= 2 }
        compose.onNodeWithText(app.getString(R.string.close)).performClick()
        await { compose.onAllNodesWithText(app.getString(R.string.close)).fetchSemanticsNodes().isEmpty() }
        click("buffer:apply:review:$id")
        await { drive { db.externalBillDao().byId(id)?.reviewState == "applied" } }
        assertEquals(listOf("update_bill"), server.tools)
        assertTrue("R1" in server.updated && "Food" in server.updated)
        assertEquals(local, drive { BillAPI.get(local.id) })
    }

    @Test fun offlineInlineQueueCanExpandEditAndRetryAfterReconnect() {
        val row = bill(BillState.Edited, "Offline")
        postSyncNotices()
        server.unavailable = true
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        await { visible("bill.retry") && visible("bill.submit:${row.id}") }
        compose.onNodeWithText("Offline").assertExists()
        click("bill.pending.toggle")
        node("bill.submit:${row.id}").assertDoesNotExist()
        click("bill.pending.toggle")
        click("bill.edit:${row.id}")
        click(BillEditorTags.CANCEL)
        await { !visible(BillEditorTags.SAVE) }
        assertEquals(row, drive { BillAPI.get(row.id) })
        server.unavailable = false
        server.reply = """{"success":true,"bill_id":"R2"}"""
        click("bill.submit:${row.id}")
        await { !visible("bill.pending.toggle") && !visible("bill.retry") }
        assertEquals(row.copy(state = BillState.Synced, syncError = ""), drive { BillAPI.get(row.id) })
        await { 7204 !in notices() && 7205 !in notices() }
        assertEquals(listOf("add_bill"), server.tools.filterNot { it == "query_bills" })
    }

    @Test fun recommendedBatchKeepsRejectedDuplicateAndCanRetryOnlyThatReview() {
        val local = bill(BillState.Edited, "duplicate")
        val pending = bill(BillState.Wait2Edit, time = now - 1000)
        val id = review("duplicate_suspected", """{"localBillId":${local.id},"recommended":"remote"}""")
        server.refuseWrite = true
        postSyncNotices()
        BillNotification.showReview(app, duplicate = true)
        open(pending = true)
        click("buffer:compare:review:$id")
        node("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL").assertIsSelected()
        click("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL")
        await { server.tools.size == 1 && visible("buffer:compare:review:$id") }
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(setOf(7203, 7204, 7205), notices())
        server.refuseWrite = false
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:recommend").performClick()
        await { drive { BillAPI.get(local.id)?.state == BillState.Synced } }
        assertEquals(listOf("update_bill", "update_bill", "set_bill_tags"), server.tools)
        assertEquals("applied", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(pending, drive { BillAPI.get(pending.id) })
        await { notices().none { it in 7203..7205 } }
    }

    @Test fun partialBatchClearsOnlyTheQueueThatActuallyEmptied() {
        val local = bill(BillState.Edited)
        drive { BillAPI.put(local.copy(shopName = "", shopItem = "", cateName = "")) }
        val duplicate = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        val category = review(remoteId = "R2")
        postSyncNotices()
        BillNotification.showReview(app, duplicate = false)
        server.refuseWrite = true
        open(pending = true)
        await { visible("buffer:review:$category") }
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:recommend").performClick()
        await { notices() == setOf(7203) }
        assertEquals("ignored", drive { db.externalBillDao().byId(duplicate)?.reviewState })
        assertEquals("pending", drive { db.externalBillDao().byId(category)?.reviewState })
        assertEquals(BillState.Synced, drive { BillAPI.get(local.id)?.state })
        node("buffer:filter:COMMITTED").performScrollTo().performClick()
        node("buffer:review:$category").assertDoesNotExist()
        assertEquals(setOf(7203), notices())
        node("buffer:filter:PENDING_REVIEW").performScrollTo().performClick()
        click("buffer:ignore:review:$category")
        await { 7203 !in notices() }
        assertEquals(listOf("update_bill"), server.tools)
    }

    @Test fun deletingLastEditedParentFromBillPageClearsSyncNoticesOnly() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        PrefManager.confirmDeleteBill = true
        val row = bill(BillState.Edited, "Offline")
        val waiting = bill(BillState.Wait2Edit, time = 1)
        review()
        BillNotification.showReview(app, duplicate = false)
        postSyncNotices()
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        click("bill.pending.toggle")
        val tag = BillRowTags.row(row.id)
        await { visible(tag) }
        node(tag).performScrollTo().performTouchInput { longClick() }
        node(ConfirmTags.OK).performClick()
        await { notices() == setOf(7203) }
        assertNull(drive { BillAPI.get(row.id) })
        assertEquals(waiting, drive { BillAPI.get(waiting.id) })
    }

    @Test fun clearingLocalLedgerRechecksSyncQueueAndPreservesResultNotice() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val row = bill(BillState.Edited)
        BillNotification.showResult(app, bill(BillState.Synced))
        postSyncNotices()
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        await { visible("bill.submit:${row.id}") }
        node(BillTags.CLEAR).performClick()
        node(ConfirmTags.OK).performClick()
        await { notices() == setOf(7201) }
        assertNull(drive { BillAPI.get(row.id) })
    }

    @Test fun failedBufferLoadNeverClearsNotifications() {
        val row = bill(BillState.Edited)
        review()
        BillNotification.showReview(app, duplicate = false)
        postSyncNotices()
        drive { PrefManager.drainForTest() }
        // 临时打开失败后恢复原库，通过页面重试核对两个队列仍在。
        val unavailable = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) = error("unavailable")
            }).build()
        Db.useForTest(unavailable)
        try {
            open()
            await { visible("buffer:retry") }
            assertEquals(setOf(7203, 7204, 7205), notices())
        } finally {
            Db.useForTest(db)
            unavailable.close()
        }
        node("buffer:retry").performClick()
        await { !visible("buffer:retry") && visible("buffer:local:${row.id}") }
        assertEquals(setOf(7203, 7204, 7205), notices())
    }

    @Test fun duplicateBeforeInsertOpensPendingRouteAndBlocksRepeatSubmission() {
        runBlocking { db.settingDao().set(Setting.AUTO_GROUP, "true") }
        val pending = bill(BillState.Wait2Edit)
        server.rows = """[{"bill_id":"R1","time":$now,"amount":20,"type":"expense","category":"Other"}]"""
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        click("bill.submit:${pending.id}")
        click("bill.review:${pending.id}")
        assertEquals(R.id.billBufferPage, destination)
        assertEquals("pending_review", payload?.getString("filter"))
        val queued = drive { BillAPI.uncommitted().single() }
        assertTrue(queued.syncError.isNotBlank())
        assertTrue(drive { BillTool.syncBill(queued).duplicateSuspected })
        assertFalse("add_bill" in server.tools)
        val duplicate = drive { loadBuffer(0).single() as BufferEntry.DuplicateReview }
        assertEquals(queued.id, duplicate.local?.id)
        assertTrue(duplicate.appDataId > 0)
        assertEquals("com.wangc.bill", drive { db.dataDao().byId(duplicate.appDataId)?.app })
    }

    @Test fun keepRemoteArchivesDraftWithoutWriting() = resolve(DuplicateResolution.KEEP_REMOTE)
    @Test fun keepLocalUpdatesTheRemoteBill() = resolve(DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL)
    @Test fun keepBothCreatesOnlyOneAdditionalBill() = resolve(DuplicateResolution.KEEP_BOTH)

    private fun resolve(choice: DuplicateResolution) {
        val local = bill(BillState.Edited, "duplicate")
        val id = review("duplicate_suspected", """{"localBillId":${local.id},"recommended":"local"}""")
        if (choice == DuplicateResolution.KEEP_BOTH) server.reply = """{"success":true,"bill_id":"R2"}"""
        open()
        click("buffer:compare:review:$id")
        node("buffer:local:${local.id}").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.buffer_best), substring = true).assertExists()
        click("buffer:resolve:$choice")
        await { drive { BillAPI.get(local.id)?.state == BillState.Synced } }
        val expected = when (choice) {
            DuplicateResolution.KEEP_REMOTE -> emptyList()
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> listOf("update_bill", "set_bill_tags")
            DuplicateResolution.KEEP_BOTH -> listOf("add_bill")
        }
        assertEquals(expected, server.tools)
        assertEquals("", drive { BillAPI.get(local.id)!!.syncError })
        assertEquals(if (choice == DuplicateResolution.KEEP_BOTH) "R2" else "R1",
            drive { db.mcpWriteAuditDao().activeForBill(local.id).single().remoteBillId })
    }

    @Test fun expiredLocalHistoryStillParticipatesInPendingReviewAndRetentionIsConfigurable() {
        val old = bill(BillState.Synced, time = 10)
        val id = review("duplicate_suspected", """{"localBillId":${old.id},"recommended":"local"}""")
        assertEquals(old, drive { (loadBuffer(now - 1000).single() as BufferEntry.DuplicateReview).local })
        open()
        node("buffer:days").performClick()
        assertEquals(7, PrefManager.localBillCacheDays)
        await { visible("buffer:review:$id") }
        node("buffer:days").performClick()
        assertEquals(30, PrefManager.localBillCacheDays)
    }
}
