package net.ankio.auto.ui.screen.bill

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.ui.page.BillPage
import net.ankio.auto.ui.screen.billeditor.BillEditorTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.home.home.cards.month.MonthlyCardViewModel
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LedgerBillPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private lateinit var ledger: LedgerTestServer
    private val remoteRow = SemanticsMatcher("remote bill") {
        it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("bill_row_-")
    }

    @Before fun prepare() {
        ToastUtils.init(app)
        ledger = LedgerTestServer(license)
        PrefManager.homePrivacyMode = false
        ledger.rows = """[{"id":"remote","time":${System.currentTimeMillis()},"type":"expense","amount":19.25,"category":"travel"}]"""
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun openPage() {
        val page = BillPage()
        compose.setContent { page.Render(null) }
    }

    private fun waitRemote() = await { compose.onAllNodes(remoteRow).fetchSemanticsNodes().size == 1 }

    private fun cacheLocal() = runBlocking {
        BillAPI.put(BillInfoModel(time = System.currentTimeMillis(), type = BillType.Expend, money = 88.0, state = BillState.Synced))
    }

    @Test fun offlineHintRetriesAndReplacesLocalResult() {
        val cached = cacheLocal()
        ledger.unavailable = true
        openPage()
        await { compose.onAllNodesWithTag("bill.retry").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(app.getString(R.string.yimu_ledger_offline)).assertExists()
        compose.onNodeWithTag("bill_row_$cached").assertExists()
        ledger.unavailable = false
        compose.onNodeWithTag("bill.retry").performClick()
        waitRemote()
        compose.onNodeWithTag("bill.retry").assertDoesNotExist()
        compose.onNodeWithTag("bill_row_$cached").assertDoesNotExist()
        assertNotNull(runBlocking { BillAPI.get(cached) })
    }

    @Test fun nonFiniteTotalsAndListAmountsFallBackTogetherAndRetryCleanly() {
        val cached = cacheLocal()
        val monthly = MonthlyCardViewModel()
        ledger.overview = """{"income":55,"expense":"Infinity"}"""
        monthly.refresh()
        await { monthly.expenseAmount == BillTool.formatAmount(88.0) }
        assertEquals(BillTool.formatAmount(0.0), monthly.incomeAmount)
        val valid = ledger.rows
        ledger.rows = valid.replace("19.25", "\"NaN\"")
        openPage()
        await { compose.onAllNodesWithTag("bill.retry").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("bill_row_$cached").assertExists()
        compose.onNode(remoteRow).assertDoesNotExist()
        ledger.rows = valid
        compose.onNodeWithTag("bill.retry").performClick()
        waitRemote()
        compose.onNodeWithTag("bill.retry").assertDoesNotExist()
    }

    @Test fun remoteDeletionAlwaysConfirmsAndRefusalLeavesRowVisible() {
        PrefManager.confirmDeleteBill = false
        ledger.reply = """{"success":false,"message":"permission denied"}"""
        openPage()
        waitRemote()
        fun confirm() {
            compose.onNode(remoteRow).performTouchInput { longClick() }
            compose.onNodeWithText(app.getString(R.string.yimu_remote_only_delete)).assertExists()
            compose.onNodeWithTag("bill.deleteRemote").assertDoesNotExist()
            compose.onNodeWithTag(ConfirmTags.OK).performClick()
        }
        confirm()
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_delete_denied) }
        compose.onNode(remoteRow).assertExists()
        ledger.reply = """{"success":true,"write_log_id":"w2"}"""
        confirm()
        await { ledger.tools.size == 6 && compose.onAllNodes(remoteRow).fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("query_bills", "query_bills", "delete_bill", "query_bills", "delete_bill", "query_bills"), ledger.tools)
        assertTrue(runBlocking { BillAPI.range().isEmpty() })
    }

    @Test fun transferOpensNoEditorOrLocalSave() {
        ledger.rows = ledger.rows.replace("expense", "transfer")
        openPage()
        waitRemote()
        compose.onNode(remoteRow).performClick()
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_edit_unsupported) }
        compose.onNodeWithTag(BillEditorTags.SAVE).assertDoesNotExist()
        assertEquals(listOf("query_bills"), ledger.tools)
    }

    @Test fun remoteEditorWritesOnlyAnUpdateAndRefreshes() {
        openPage()
        waitRemote()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag(BillEditorTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        compose.field(BillEditorTags.REMARK).performTextReplacement("changed")
        compose.onNodeWithTag(BillEditorTags.SAVE).performScrollTo().assertIsDisplayed().performClick()
        await { ledger.tools.size >= 4 }
        assertTrue("changed" in ledger.updated)
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills"), ledger.tools)
        assertTrue(runBlocking { BillAPI.range().isEmpty() })
    }

    private fun editWithExclusionFlag(onList: String, onRead: String, accepted: Boolean) {
        val row = ledger.rows
        ledger.rows = row.replace("}]", ",$onList}]")
        openPage()
        waitRemote()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag(BillEditorTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        ledger.rows = row.replace("}]", ",$onRead}]")
        compose.field(BillEditorTags.REMARK).performTextReplacement("changed")
        compose.onNodeWithTag(BillEditorTags.SAVE).performScrollTo().performClick()
        val failed = app.getString(R.string.yimu_edit_failed)
        await { ledger.tools.size >= 4 || ShadowToast.getTextOfLatestToast() == failed }
        if (accepted) {
            assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills"), ledger.tools)
            assertTrue("changed" in ledger.updated)
        } else {
            assertEquals(listOf("query_bills", "query_bills"), ledger.tools)
            assertEquals(failed, ShadowToast.getTextOfLatestToast())
            compose.onNodeWithTag(BillEditorTags.SAVE).assertExists()
            assertTrue(drive { db.mcpWriteAuditDao().list().isEmpty() })
        }
        assertTrue(drive { BillAPI.range().isEmpty() })
    }

    @Test fun equivalentExclusionFlagAllowsRemoteEdit() =
        editWithExclusionFlag(""""is_excluded":true""", """"excluded":1""", accepted = true)

    @Test fun changedExclusionFlagBlocksRemoteEdit() =
        editWithExclusionFlag(""""is_excluded":true""", """"is_excluded":0""", accepted = false)

    @Test fun recentUsesFreshRemoteRowsAndAlwaysKeepsLocalQueue() {
        cacheLocal()
        val pending = drive { BillAPI.put(BillInfoModel(time = System.currentTimeMillis(), money = 10.0)) }
        val first = drive { BillRepository.Default.recent() }
        val rows = first.groups.flatMap { it.bills }
        assertEquals(2, rows.size)
        assertEquals(19.25, rows.single { it.id < 0 }.money, 0.0)
        assertEquals(pending, rows.single { it.id > 0 }.id)
        ledger.rows = "[]"
        assertEquals(pending, drive { BillRepository.Default.recent() }.groups.single().bills.single().id)
        ledger.unavailable = true
        assertEquals(2, drive { BillRepository.Default.recent() }.groups.flatMap { it.bills }.size)
    }

    @Test fun disabledOrDifferentBookStaysLocalAndOverviewRecoversFromOutage() {
        val id = cacheLocal()
        val monthly = MonthlyCardViewModel()
        for ((pkg, enabled) in listOf("com.wangc.bill" to false, "com.mutangtech.qianji" to true)) {
            PrefManager.bookApp = pkg
            PrefManager.yimuMcpEnabled = enabled
            val view = drive { BillRepository.Default.ledgerView(billStates(null), null, null, "") }
            assertFalse(view.fromRemote || view.degraded)
            assertEquals(id, drive { BillRepository.Default.recent() }.groups.single().bills.single().id)
            assertEquals(id, view.groups.single().bills.single().id)
            monthly.refresh()
            await { monthly.expenseAmount == BillTool.formatAmount(88.0) }
        }
        assertEquals(0, license.requestCount)
        PrefManager.bookApp = "com.wangc.bill"
        monthly.refresh()
        await { monthly.incomeAmount == BillTool.formatAmount(35.0) }
        assertEquals(BillTool.formatAmount(14.0), monthly.expenseAmount)
        ledger.unavailable = true
        monthly.refresh()
        await { monthly.expenseAmount == BillTool.formatAmount(88.0) }
        ledger.unavailable = false
        monthly.refresh()
        await { monthly.expenseAmount == BillTool.formatAmount(14.0) }
    }
}
