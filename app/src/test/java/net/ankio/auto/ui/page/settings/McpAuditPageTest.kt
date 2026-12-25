package net.ankio.auto.ui.page.settings

import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import kotlinx.coroutines.runBlocking
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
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
