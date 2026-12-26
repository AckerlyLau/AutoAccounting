package net.ankio.auto.ui.screen.bill

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.ui.screen.billeditor.BillEditorTags
import net.ankio.auto.ui.page.BillPage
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
            row.id = BillAPI.put(row)
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = row.id,
                remoteBillId = "remote1", action = "add_bill"))
            db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "remote1",
                type = "expense", money = 23.0, origin = "self_written"))
        }
    }

    private val remoteRow = SemanticsMatcher("remote bill") {
        it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { "" }.startsWith("bill_row_-")
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun page() {
        val page = BillPage()
        compose.setContent { page.Render(null) }
        await { compose.onAllNodes(remoteRow).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(BillTags.CLEAR).assertDoesNotExist()
        compose.onNodeWithTag(BillRowTags.row(row.id)).assertDoesNotExist()
    }

    @Test fun linkedBillUsesLiveRemoteDataAndEditsOnlyTheRemoteBill() {
        ledger.rows = """[{"id":"remote1","type":"expense","amount":47,"time":${row.time},"tags":["current"],"category":"new"}]"""
        page()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag(BillEditorTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        compose.field(BillEditorTags.REMARK).performTextReplacement("updated")
        compose.onNodeWithTag(BillEditorTags.SAVE).performScrollTo().performClick()
        await { ledger.tools.size >= 3 }
        assertEquals(listOf("query_bills", "update_bill", "query_bills"), ledger.tools)
        val args = com.google.gson.JsonParser.parseString(ledger.updated).asJsonObject
        assertEquals("remote1", args["id"].asString)
        // 金额与最新镜像一致，只应补丁修改备注；不能把本地历史的 23 元写回。
        assertFalse(args.has("amount"))
        assertEquals(47.0, drive { db.externalBillDao().find("yimu_mcp", "remote1")!!.money }, 0.0)
        assertEquals("updated", args["remark"].asString)
        assertEquals(row, drive { BillAPI.get(row.id) })
    }

    @Test fun remoteDeleteKeepsLocalHistory() = deleteRemote("""{"success":true,"bill_id":"remote1"}""", true)
    @Test fun remoteAlreadyDeletedKeepsHistory() = deleteRemote("""{"success":false,"message":"bill not found"}""", true)
    @Test fun refusedDeleteKeepsLinkAndMirror() = deleteRemote("""{"success":false,"message":"permission denied"}""", false)
    @Test fun bareNotFoundKeepsLinkAndMirror() = deleteRemote("""{"success":false,"message":"not found"}""", false)

    private fun deleteRemote(reply: String, deleted: Boolean) {
        PrefManager.confirmDeleteBill = false
        page()
        ledger.reply = reply
        compose.onNode(remoteRow).performTouchInput { longClick() }
        compose.onNodeWithText(app.getString(R.string.yimu_remote_only_delete)).assertExists()
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        if (deleted) {
            await { ledger.tools.size == 3 && compose.onAllNodes(remoteRow).fetchSemanticsNodes().isEmpty() }
        } else {
            await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_delete_failed) }
            compose.onNode(remoteRow).assertExists()
        }
        assertEquals(1, ledger.tools.count { it == "delete_bill" })
        assertTrue("remote1" in ledger.updated)
        assertEquals(row, drive { BillAPI.get(row.id) })
        assertEquals(deleted, drive { db.mcpWriteAuditDao().activeForBill(row.id).isEmpty() })
        assertEquals(deleted, drive { db.externalBillDao().find("yimu_mcp", "remote1") == null })
        assertNull(shadowOf(app).nextStartedActivity)
    }
}
