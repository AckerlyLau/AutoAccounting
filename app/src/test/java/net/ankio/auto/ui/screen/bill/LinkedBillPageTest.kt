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
import net.ankio.auto.ui.page.BillPage
import net.ankio.auto.ui.page.settings.McpAuditPage
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LinkedBillPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private val row = BillInfoModel(time = System.currentTimeMillis(), money = 23.0, cateName = "餐饮",
        state = BillState.Synced, type = BillType.Expend)

    @Before fun prepare() {
        ToastUtils.init(app)
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuMcpUrl = license.url("/mcp").toString()
        PrefManager.yimuMcpToken = "synthetic"
        runBlocking {
            row.id = BillAPI.put(row)
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = row.id, writeLogId = "w1",
                remoteBillId = "remote1", action = "add_bill"))
            db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "remote1",
                type = "expense", money = 23.0, origin = "self_written"))
        }
    }

    private fun respond(data: String) {
        license.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
        license.enqueue(MockResponse().setResponseCode(202))
        license.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":2,"result":{"structuredContent":$data}}"""))
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun waitTag(tag: String) {
        await { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun confirmDelete(linked: Boolean) {
        val page = BillPage()
        compose.setContent { page.Render(null) }
        val tag = BillRowTags.row(row.id)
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

    @Test fun uncheckedByDefaultOnlyRemovesLocalBill() {
        confirmDelete(false)
        await { runBlocking { BillAPI.get(row.id) == null } }
        assertEquals(0, license.requestCount)
        assertNotNull(runBlocking { YiMuMcpAPI.activeWrite(row.id) })
    }

    @Test fun checkedDeletesTheLinkedRemoteAndLocalBill() {
        respond("""{"success":true,"write_log_id":"w-delete"}""")
        confirmDelete(true)
        await { runBlocking { BillAPI.get(row.id) == null } }
        assertGone()
        repeat(2) { license.takeRequest(1, TimeUnit.SECONDS) }
        val sent = requireNotNull(license.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue("delete_bill" in sent && "remote1" in sent)
        assertEquals(3, license.requestCount)
    }

    @Test fun checkedAlreadyDeletedStillRemovesLocalBill() {
        respond("""{"success":false,"message":"原账单不存在"}""")
        confirmDelete(true)
        await { runBlocking { BillAPI.get(row.id) == null } }
        assertGone()
    }

    @Test fun authenticationFailureNeverDeletesLocalRowOrFallsBackToUri() {
        license.enqueue(MockResponse().setResponseCode(401))
        confirmDelete(true)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_delete_unavailable) }
        assertEquals(1, license.requestCount)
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
        assertRefusedDeletion()
    }

    @Test fun nestedRejectionOverridesOuterDeleteSuccess() {
        respond("""{"write_log_id":"D04","success":true,"data":[{"bill_id":"remote1","success":false}]}""")
        assertRefusedDeletion()
    }

    @Test fun refusedDeletionPreservesRowAuditAndMirror() {
        respond("""{"success":false,"message":"bill cannot be deleted"}""")
        assertRefusedDeletion()
    }

    private fun assertRefusedDeletion() {
        confirmDelete(true)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_delete_denied) }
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
