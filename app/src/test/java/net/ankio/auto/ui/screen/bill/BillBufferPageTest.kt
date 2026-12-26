package net.ankio.auto.ui.screen.bill

import android.app.NotificationManager
import android.os.Bundle
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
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
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.page.BillBufferPage
import net.ankio.auto.ui.page.BillPage
import net.ankio.auto.ui.page.DataPage
import net.ankio.auto.ui.screen.billeditor.BillEditorTags
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.data.DataTags
import net.ankio.auto.ui.screen.sheet.SheetTags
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
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.yimu.toDisplayBill
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

    private val buttonRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun detail(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
    private fun visible(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun await(test: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        test()
    }
    private fun click(tag: String) {
        await { visible(tag) }
        node(tag).performScrollTo().performClick()
    }

    @Test fun fallbackSourceAndTagsKeepCurrencyJsonOffTheCardAndOutOfTheDialog() {
        val row = bill(BillState.Synced).copy(currency = CurrencyModel(code = "USD", rate = 7.0).toJson(),
            channel = "Card channel", ruleName = "Matching rule", accountNameFrom = "Wallet",
            tags = "Tag A,Tag B", bookName = "Home", remark = "Before work")
        drive { BillAPI.put(row) }
        open()
        val key = "local:${row.id}"
        await { visible("buffer:$key") }
        detail(BillRowTags.row(row.id)).assertHasNoClickAction()
        for (label in listOf("Food", "Home", "Tag A", "Tag B", "Card channel", "Matching rule")) {
            compose.onNodeWithText(label).assertExists()
        }
        compose.onNodeWithText("Wallet", substring = true).assertTextContains("Before work", substring = true)
        detail(BillRowTags.icon(row.id)).assertWidthIsEqualTo(26.dp).assertHeightIsEqualTo(26.dp)
        val amount = "${BillTool.formatAmount(row.money)} USD"
        compose.onNodeWithText("-$amount").assertExists()
        click("buffer:source:$key")
        await { visible(SheetTags.NEGATIVE) }
        compose.onAllNodesWithText(amount, substring = true).assertCountEquals(2)
        compose.onAllNodesWithText("baseCurrency", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("timestamp", substring = true, useUnmergedTree = true).assertCountEquals(0)
        node(SheetTags.NEGATIVE).performClick()
        node(BillEditorTags.SAVE).assertDoesNotExist()
        assertEquals(row, drive { BillAPI.get(row.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun touchingTheBillBodySelectsOnceAndNeverSubmitsOrEditsIt() {
        val row = bill(BillState.Wait2Edit)
        val key = "local:${row.id}"
        open()
        await { visible("buffer:$key") }
        node("buffer:multi").assert(buttonRole).performClick()
        for (tag in listOf("buffer:approve", "buffer:recommend", "buffer:reject")) {
            node(tag).assert(buttonRole).assertIsNotEnabled()
        }
        val body = detail(BillRowTags.row(row.id))
        body.assertHasNoClickAction().performTouchInput { click(center) }
        node("buffer:select:$key").assertIsOn()
        node("buffer:approve").assertIsEnabled().assertIsDisplayed().assertHeightIsEqualTo(28.dp)
        node("buffer:select:$key").performClick()
        node("buffer:select:$key").assertIsOff()
        node("buffer:multi").performClick()
        node("buffer:delete:$key").assert(buttonRole)
        node(BillEditorTags.SAVE).assertDoesNotExist()
        assertEquals(row, drive { BillAPI.get(row.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedActionsFit360dp() = checkCommittedActions(360, "来源", "AI 助手")

    @Test @Config(qualifiers = "zh-rCN-w390dp-h840dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedActionsFit390dp() = checkCommittedActions(390, "来源", "AI 助手")

    @Test @Config(qualifiers = "en-rUS-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedActionsFitEnglish360dp() = checkCommittedActions(360, "Source", "AI")

    @Test @Config(qualifiers = "en-rUS-w390dp-h840dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedActionsFitEnglish390dp() = checkCommittedActions(390, "Source", "AI")

    @Test @Config(qualifiers = "en-rUS-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeFontWrapsWholeButtonsWithoutClipping() = checkCommittedActions(360, "Source", "AI", fontScale = 1.8f)

    private fun checkCommittedActions(width: Int, sourceLabel: String, agentLabel: String, fontScale: Float = 1f) {
        val source = drive { db.dataDao().insert(AppDataModel().apply { data = "Sample"; time = now }) }
        val saved = bill(BillState.Synced, source = source)
        val key = "local:${saved.id}"
        val clicks = mutableListOf<String>()
        val actions = object : BufferActions {
            override fun data() = error("Unexpected data navigation")
            override fun edit(bill: BillInfoModel) = error("Unexpected edit")
            override fun source(entry: BufferEntry) { clicks += "source:${entry.key}" }
            override fun test(entry: BufferEntry) { clicks += "test:${entry.key}" }
            override fun create(entry: BufferEntry) { clicks += "create:${entry.key}" }
            override fun mapping() { clicks += "mapping" }
            override fun assistant() { clicks += "agent" }
        }
        val vm = BillBufferViewModel()
        compose.setContent {
            TestTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    BillBufferScreen(vm, actions, onBack = {})
                }
            }
        }
        compose.runOnIdle { vm.reload() }
        await { visible("buffer:agent:$key") }
        val card = node("buffer:$key").assertWidthIsEqualTo((width - 32).dp).getUnclippedBoundsInRoot()
        val labels = mapOf(
            "source" to sourceLabel, "test" to app.getString(R.string.btn_test_rule),
            "create" to app.getString(R.string.btn_create_rule), "mapping" to app.getString(R.string.title_mapping),
            "agent" to agentLabel,
        )
        val bounds = labels.map { (action, label) ->
            val button = node("buffer:$action:$key")
            button.assert(buttonRole).assertIsEnabled().assertIsDisplayed().assertHasClickAction().assertTextEquals(label)
            val r = button.getUnclippedBoundsInRoot()
            assertTrue("$action $r outside $card", r.left >= card.left + 12.dp && r.right <= card.right - 12.dp)
            assertTrue("$action $r", r.top >= card.top && r.bottom <= card.bottom && r.height >= 28.dp)
            if (fontScale == 1f) assertTrue("$action $r", r.height <= 30.dp)
            val layouts = mutableListOf<TextLayoutResult>()
            button.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val text = layouts.single()
            assertEquals(1, text.lineCount)
            assertFalse("$action $r text=${text.size}, paragraph=${text.multiParagraph.width}x${text.multiParagraph.height}, " +
                "maxLines=${text.multiParagraph.didExceedMaxLines}, ellipsis=${text.isLineEllipsized(0)}",
                text.hasVisualOverflow || text.isLineEllipsized(0))
            button.performTouchInput { click(center) }
            r
        }
        if (fontScale == 1f) assertEquals("$bounds", 1, bounds.map { it.top }.distinct().size)
        else assertTrue("$bounds", bounds.last().top > bounds.first().top)
        // xxhdpi 下 1 像素是 1/3 dp，间距按实际像素精确比较。
        with(compose.density) {
            bounds.zipWithNext { a, b ->
                val gap = if (b.top == a.top) b.left - a.right else b.top - a.bottom
                assertEquals("$a vs $b", 6.dp.roundToPx(), gap.roundToPx())
            }
        }
        assertEquals(listOf("source:$key", "test:$key", "create:$key", "mapping", "agent"), clicks)
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        assertTrue(server.tools.isEmpty())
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
        node("buffer:data").assertContentDescriptionEquals(app.getString(R.string.buffer_data)).performClick()
        assertEquals(R.id.dataPage, destination)
        compose.runOnIdle { showData.value = true }
        node(DataTags.BUFFER).assertContentDescriptionEquals(app.getString(R.string.buffer_title)).performClick()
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
        val remote = drive { db.externalBillDao().byId(id)!! }.toDisplayBill()
        detail(BillRowTags.row(remote.id)).assertHasNoClickAction()
        compose.onNodeWithText("Tag").assertExists()
        detail("buffer:notice:review:$id").assertTextContains("Other → Food", substring = true)
        node("buffer:apply:review:$id").assert(buttonRole)
        node("buffer:ignore:review:$id").assert(buttonRole)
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
        detail(BillRowTags.pending(row.id)).assertHasNoClickAction()
        detail("buffer:notice:local:${row.id}").assertTextEquals("Offline")
        node("bill.pending.all").assert(buttonRole)
        node("bill.edit:${row.id}").assert(buttonRole)
        node("bill.submit:${row.id}").assert(buttonRole)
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

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun narrowCompareOpensFromBillBodyAndKeepsBothSidesAndAllActionsReachable() {
        val local = bill(BillState.Edited).copy(
            accountNameFrom = "Long account name", remark = "Captured morning transaction",
            tags = (1..10).joinToString(",") { "Breakfast tag $it" }, currency = CurrencyModel("USD").toJson(),
        )
        drive { BillAPI.put(local) }
        val id = review("duplicate_suspected", """{"localBillId":${local.id},"recommended":"local"}""")
        val external = drive { db.externalBillDao().byId(id)!! }
        val remoteId = external.toDisplayBill().id
        open()
        await { visible("buffer:review:$id") }
        detail(BillRowTags.row(remoteId)).assertHasNoClickAction().performTouchInput { click(center) }
        await { visible("buffer:compare:remote") }
        val remote = hasAnyAncestor(hasTestTag("buffer:compare:remote"))
        val captured = hasAnyAncestor(hasTestTag("buffer:compare:local"))
        compose.onNode(remote and hasText("Other"), true).performScrollTo().assertIsDisplayed()
        compose.onNode(captured and hasText("Food"), true).performScrollTo().assertIsDisplayed()
        compose.onNode(captured and hasText("Breakfast tag 10"), true).performScrollTo().assertIsDisplayed()
        for (choice in DuplicateResolution.entries) {
            node("buffer:resolve:$choice").performScrollTo().assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        }
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertEquals(external, drive { db.externalBillDao().byId(id) })
        assertTrue(server.tools.isEmpty())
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
        node("buffer:resolve:KEEP_REMOTE").assertIsNotSelected()
        node("buffer:resolve:KEEP_BOTH").assertIsNotSelected()
        compose.onNode(hasText("Morning", substring = true) and hasAnyAncestor(hasTestTag("buffer:compare:remote")), true).assertExists()
        compose.onNode(hasText("Cafe", substring = true) and hasAnyAncestor(hasTestTag("buffer:compare:local")), true).assertExists()
        detail(BillRowTags.row(local.id)).assertHasNoClickAction()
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
        val category = review()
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
        node("buffer:retry").assert(buttonRole).performClick()
        await { !visible("buffer:retry") && visible("buffer:review:$category") }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("buffer:local:${row.id}"))
        node("buffer:local:${row.id}").assertIsDisplayed()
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
