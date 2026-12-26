package net.ankio.auto.ui.page.settings

import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.runBlocking
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.common.ConfirmTags
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class McpAuditPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    @Test fun undoAndUnlinkConfirmationsShowOnlyActionAndPrompt() {
        drive {
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(writeLogId = "w", action = "add_bill",
                remoteBillId = "b", summary = "bind:synthetic|private-summary"))
        }
        val screen = McpAuditPage()
        compose.setContent { screen.Render(null) }
        compose.waitUntil(5000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(app.getString(R.string.yimu_undo)).fetchSemanticsNodes().isNotEmpty()
        }
        for ((button, prompt) in listOf(R.string.yimu_undo to R.string.yimu_confirm_note,
            R.string.yimu_dismiss to R.string.yimu_dismiss_note)) {
            compose.onNodeWithText(app.getString(button)).performClick()
            compose.onNodeWithText(app.getString(R.string.yimu_add_bill) + "\n" + app.getString(prompt)).assertExists()
            for (marker in listOf("bind:", "private-summary")) {
                compose.onAllNodesWithText(marker, substring = true, useUnmergedTree = true).assertCountEquals(0)
            }
            compose.onNodeWithTag(ConfirmTags.CANCEL).performClick()
        }
    }

    @Test fun firstAsyncReadDisplaysBothReceiptsAsARefund() {
        runBlocking {
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(writeLogId = "a", action = "set_bill_tags", remoteBillId = "target"))
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(writeLogId = "b", action = "add_bill", remoteBillId = "income"))
            db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = "target", refundAmount = 12.5,
                status = "applied", writeLogIdsJson = """["a","b"]"""))
        }
        val screen = McpAuditPage()
        val summary = app.getString(R.string.yimu_refund_steps, 12.5, 2)
        compose.setContent { screen.Render(null) }
        compose.waitUntil(5000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(summary).fetchSemanticsNodes().size == 2
        }
    }
}
