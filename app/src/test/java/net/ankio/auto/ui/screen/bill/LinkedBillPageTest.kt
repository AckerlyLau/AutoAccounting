package net.ankio.auto.ui.screen.bill

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.ui.screen.billeditor.BillEditorTags
import net.ankio.auto.ui.page.BillPage
import net.ankio.auto.ui.page.settings.McpAuditPage
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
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
class LinkedBillPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private lateinit var ledger: LedgerTestServer
    private val row = BillInfoModel(time = System.currentTimeMillis(), money = 23.0, cateName = "餐饮",
        state = BillState.Synced, type = BillType.Expend)

    @Before fun prepare() {
        ToastUtils.init(app)
        ledger = LedgerTestServer(license)
        ledger.rows = """[{"id":"remote1","time":${row.time},"type":"expense","amount":41.75,"remark":"revised"}]"""
        runBlocking {
            val binding = PrefManager.yimuConfig().bindingLabel()
            db.settingDao().set("yimu_active_binding", binding)
            row.id = BillAPI.put(row)
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(summary = "$binding|", localBillId = row.id, writeLogId = "w1",
                remoteBillId = "remote1", action = "add_bill"))
            db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "remote1",
                type = "expense", money = 23.0, origin = "self_written"))
        }
    }

    private fun respond(data: String) {
        ledger.reply = data
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun waitTag(tag: String) {
        await { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun confirmDelete(linked: Boolean, localId: Long = row.id) {
        val page = BillPage()
        compose.setContent { page.Render(null) }
        val tag = BillRowTags.row(localId)
        waitTag(tag)
        compose.onNodeWithTag(tag).performTouchInput { longClick() }
        waitTag(ConfirmTags.OK)
        val label = compose.onNodeWithText(app.getString(R.string.yimu_delete_linked))
        label.assertExists()
        if (linked) label.performClick()
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
    }

    private fun assertGone() = runBlocking {
        assertNull(BillAPI.get(row.id))
        assertNull(YiMuMcpAPI.activeWrite(row.id))
        assertNull(db.externalBillDao().find("yimu_mcp","remote1"))
    }

    @Test fun saveProjectedBillUsesRemoteFieldsAndLatestTagsWithOriginalLocalIdentity() {
        PrefManager.manualSync = false
        PrefManager.delayedSyncThreshold = 0
        ledger.rows = """[{"id":"remote1","type":"expense","amount":47,"time":${row.time},"tags":["current"],"category":"new"}]"""
        runBlocking {
            val local = row.copy(ruleName = "rule", shopName = "shop", app = "source", auto = true)
            BillAPI.put(local)
            val dao = db.externalBillDao()
            dao.update(dao.find("yimu_mcp", "remote1")!!.copy(tagsJson = """["stale"]"""))
        }
        val page = BillPage()
        compose.setContent { page.Render(null) }
        val tag = BillRowTags.row(row.id)
        waitTag(tag)
        compose.onNodeWithTag(tag).performClick()
        waitTag(BillEditorTags.SAVE)
        compose.field(BillEditorTags.REMARK).performTextReplacement("revised")
        compose.onNodeWithTag(BillEditorTags.SAVE).performScrollTo().assertIsDisplayed().performClick()
        await { ledger.tools.size >= 3 }
        assertEquals(listOf("query_bills", "update_bill", "query_bills"), ledger.tools)
        val saved = runBlocking { BillAPI.get(row.id)!! }
        assertEquals(47.0, saved.money, 0.0)
        assertEquals("new", saved.cateName)
        assertEquals("current", saved.tags)
        assertEquals("revised", saved.remark)
        assertEquals("rule", saved.ruleName)
        assertEquals("source", saved.app)
        assertTrue(saved.auto)
        assertEquals(BillState.Synced, saved.state)
    }

    @Test fun uncheckedByDefaultOnlyRemovesLocalBill() {
        confirmDelete(false)
        await { runBlocking { BillAPI.get(row.id) == null } }
        assertEquals(listOf("query_bills"), ledger.tools)
        assertNotNull(runBlocking { YiMuMcpAPI.activeWrite(row.id) })
    }

    @Test fun checkedDeletesTheLinkedRemoteAndLocalBill() {
        respond("""{"success":true,"write_log_id":"w-delete"}""")
        confirmDelete(true)
        await { runBlocking { BillAPI.get(row.id) == null } }
        assertGone()
        assertEquals(listOf("delete_bill"), ledger.tools.filterNot { it == "query_bills" })
        assertTrue("remote1" in ledger.updated)
    }

    @Test fun linkedDeleteRefusalWithReceiptPreservesConfirmedBill() = checkDeleteAfterSync(refused = true)

    @Test fun linkedDeleteSuccessRemovesConfirmedBill() = checkDeleteAfterSync(refused = false)

    private fun checkDeleteAfterSync(refused: Boolean) {
        PrefManager.yimuMcpSilentWrite = true
        respond("""{"success":true,"write_log_id":"W170","bill_id":"A170"}""")
        val saved = drive {
            val id = BillAPI.put(row.copy(id = 0, state = BillState.Edited))
            assertTrue(BillTool.syncBill(checkNotNull(BillAPI.get(id))).success)
            checkNotNull(BillAPI.get(id))
        }
        assertEquals(BillState.Synced, saved.state)
        val receipt = drive { checkNotNull(YiMuMcpAPI.deletableWrite(saved.id)) }
        assertEquals("W170", receipt.writeLogId)
        assertEquals("A170", receipt.remoteBillId)
        ledger.rows = """[{"id":"A170","time":${saved.time},"type":"expense","amount":${saved.money}}]"""
        respond("""{"write_log_id":"D42","bill_id":"A170","refused":$refused}""")
        confirmDelete(linked = true, localId = saved.id)
        val failures = listOf(R.string.yimu_delete_failed, R.string.yimu_delete_denied).map(app::getString)
        await { ShadowToast.getTextOfLatestToast() in failures || runBlocking { BillAPI.get(saved.id) == null } }
        assertEquals(listOf("add_bill", "delete_bill"), ledger.tools.filterNot { it == "query_bills" })
        assertEquals("A170", com.google.gson.JsonParser.parseString(ledger.updated).asJsonObject["id"].asString)
        drive {
            val unresolved = db.mcpWriteAuditDao().unresolved()
            if (refused) {
                assertTrue(BillAPI.get(saved.id) == saved)
                assertTrue(YiMuMcpAPI.activeWrite(saved.id) == receipt)
                assertNotNull(db.externalBillDao().find("yimu_mcp", "A170"))
                val pending = unresolved.single()
                assertEquals("delete_bill", pending.action)
                assertEquals(saved.id, pending.localBillId)
                assertEquals("A170", pending.remoteBillId)
            } else {
                assertNull(BillAPI.get(saved.id))
                assertNull(YiMuMcpAPI.activeWrite(saved.id))
                assertNull(db.externalBillDao().find("yimu_mcp", "A170"))
                assertTrue(unresolved.isEmpty())
            }
        }
    }

    @Test fun checkedAlreadyDeletedStillRemovesLocalBill() {
        respond("""{"success":false,"message":"原账单不存在"}""")
        confirmDelete(true)
        await { runBlocking { BillAPI.get(row.id) == null } }
        assertGone()
    }

    @Test fun authenticationFailureNeverDeletesLocalRowOrFallsBackToUri() {
        ledger.refuseWrite = true
        confirmDelete(true)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_delete_unavailable) }
        assertEquals(listOf("query_bills", "delete_bill"), ledger.tools)
        assertEquals(row, runBlocking { BillAPI.get(row.id) })
        assertNotNull(runBlocking { YiMuMcpAPI.activeWrite(row.id) })
    }

    @Test fun mismatchedDeletionDoesNotTreatOtherMissingBillAsSuccess() {
        respond("""{"success":false,"bill_id":"other","message":"原账单已删除"}""")
        confirmDelete(true)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_delete_denied) }
        assertEquals(row, runBlocking { BillAPI.get(row.id) })
        assertNotNull(runBlocking { YiMuMcpAPI.activeWrite(row.id) })
        assertEquals(1, runBlocking { db.externalBillDao().count() })
    }

    @Test fun conflictingStatusNeverClearsBillAsAlreadyDeleted() {
        respond("""{"status":"success","data":{"success":false,"message":"bill not found"}}""")
        assertRefusedDeletion(needsReview = true)
    }

    @Test fun bareNotFoundDoesNotProveTheBillWasDeleted() {
        respond("""{"success":false,"message":"not found"}""")
        assertRefusedDeletion()
    }

    @Test fun refusedDeletionPreservesRowAuditAndMirror() {
        respond("""{"success":false,"message":"bill cannot be deleted"}""")
        assertRefusedDeletion()
    }

    private fun assertRefusedDeletion(needsReview: Boolean = false) {
        confirmDelete(true)
        val reason = if (needsReview) R.string.yimu_delete_failed else R.string.yimu_delete_denied
        await { ShadowToast.getTextOfLatestToast() == app.getString(reason) }
        assertEquals(if (needsReview) 1 else 0, drive { db.mcpWriteAuditDao().unresolved().size })
        compose.onNodeWithTag(BillRowTags.row(row.id)).assertExists()
        assertEquals(row, runBlocking { BillAPI.get(row.id) })
        assertNotNull(runBlocking { YiMuMcpAPI.activeWrite(row.id) })
        assertEquals(1, runBlocking { db.externalBillDao().count() })
    }

    @Test fun refusedUndoThenExplicitLocalUnlinkRequiresConfirmationAndNoMoreRpc() {
        respond("""{"undone":false,"message":"已手动修改"}""")
        val page = McpAuditPage()
        compose.setContent { page.Render(null) }
        val undo = app.getString(R.string.yimu_undo)
        await { compose.onAllNodesWithText(undo).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(undo).performClick()
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_denied) }
        val unlink = app.getString(R.string.yimu_dismiss)
        await { compose.onAllNodes(hasText(unlink) and isEnabled()).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(unlink).performClick()
        compose.onNodeWithTag(ConfirmTags.CANCEL).performClick()
        assertNotNull(runBlocking { YiMuMcpAPI.activeWrite(row.id) })
        compose.onNodeWithText(unlink).performClick()
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        await { compose.onAllNodesWithText(unlink).fetchSemanticsNodes().isEmpty() }
        assertNull(runBlocking { YiMuMcpAPI.activeWrite(row.id) })
        assertEquals(3, license.requestCount)
    }
}
