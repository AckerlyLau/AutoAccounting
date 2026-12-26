package net.ankio.auto.ui.screen.billeditor

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.ui.screen.billselect.BillSelectorTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.BillTool.SaveResult
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookBillModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.McpAuditService
import org.ezbook.server.refund.RefundMatchTool
import org.ezbook.server.settings.SettingUtils
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class RefundSelectionTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val now = System.currentTimeMillis()
    private val writes = CopyOnWriteArrayList<String>()
    private val reads = AtomicInteger()
    private val verifiedTargets = CopyOnWriteArrayList<String>()
    private val updates = CopyOnWriteArrayList<Double>()
    @Volatile private var remoteAmount = 50.0
    @Volatile private var exactAliasFields: String? = null
    @Volatile private var revision = 0
    @Volatile private var online = true
    @Volatile private var deleteError: String? = null

    @Before fun setup() {
        ToastUtils.init(app)
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val json = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val path = request.path
                val result = when (json["method"].asString) {
                    "initialize" -> """{"protocolVersion":"2025-06-18"}"""
                    "ping" -> "{}"
                    "notifications/initialized" -> return MockResponse().setResponseCode(202)
                    "tools/list" -> """{"tools":[{"name":"query_bills"},{"name":"delete_bill"},{"name":"update_bill"},{"name":"add_bill"},{"name":"set_bill_tags"}]}"""
                    "tools/call" -> {
                        val params = json.getAsJsonObject("params")
                        when (val tool = params["name"].asString) {
                            "query_bills" -> {
                                reads.incrementAndGet()
                                val query = params.getAsJsonObject("arguments")
                                if (query["include_excluded"]?.asBoolean == true) {
                                    query.getAsJsonArray("ids")?.singleOrNull()?.let { verifiedTargets += it.asString }
                                }
                                if (!online) return MockResponse().setResponseCode(503)
                                val fields = exactAliasFields?.let { exact ->
                                    if (query.has("ids")) exact else """"remote_id":"330","money":50,"refundedAmount":0"""
                                } ?: """"bill_id":"330","amount":$remoteAmount"""
                                """{"structuredContent":{"bills":[{$fields,"type":"expense","time":${now - 60000},"category":"服饰","remark":"$path-$revision","account":"card-$revision","book":"primary"}]}}"""
                            }
                            else -> {
                                val args = params.getAsJsonObject("arguments")
                                val target = when (tool) {
                                    "set_bill_tags" -> args.getAsJsonArray("ids")?.singleOrNull()?.asString
                                    "add_bill" -> "${args["type"].asString} ${args["amount"].asDouble}"
                                    else -> args["id"]?.asString
                                }
                                writes += "$path $tool $target"
                                if (tool == "update_bill") updates += args["amount"].asDouble
                                val error = deleteError
                                if (tool == "delete_bill" && error != null) {
                                    """{"isError":true,"content":[{"type":"text","text":"$error"}]}"""
                                } else {
                                    val id = if (tool == "add_bill") "331" else "330"
                                    """{"structuredContent":{"write_log_id":"W${writes.size}","bill_id":"$id","success":true}}"""
                                }
                            }
                        }
                    }
                    else -> return MockResponse().setResponseCode(400)
                }
                return MockResponse().setHeader("Content-Type", "application/json").setHeader("Mcp-Session-Id", "test")
                    .setBody("""{"jsonrpc":"2.0","id":${json["id"]},"result":$result}""")
            }
        }
        PrefManager.apply {
            bookApp = "com.wangc.bill"
            manualSync = true
            yimuMcpEnabled = true
            yimuMcpSilentWrite = true
            yimuRefundStrategy = "strategy_a"
            yimuMcpFallbackUri = false
            yimuRefundAiEnabled = false
        }
        bind("A")
    }

    private fun bind(path: String) = drive { activate(path) }
    private suspend fun activate(path: String) {
        PrefManager.yimuMcpUrl = license.url("/$path").toString()
        PrefManager.yimuMcpToken = "SyntheticOnlyQQAA"
        YiMuMcpAPI.confirmBinding(PrefManager.yimuConfig())
    }

    private fun bill() = BillInfoModel(type = BillType.IncomeRefund, money = 50.0, time = now, remark = "退款")
    private fun editor(source: BillInfoModel = bill()) = BillEditorState(source, BillEditorFeatures(yiMu = true), false, false)
    private fun row() = drive { YiMuMcpAPI.refundCandidates(bill(), PrefManager.yimuConfig()).single() }
    private fun BillEditorState.pick(pick: ExternalBillModel = row()) {
        val expense = BookBillModel().apply { remoteId = pick.remoteId; money = pick.money; remark = pick.remark }
        chooseRefund(pick.remoteId, expense, PrefManager.refundBinding(), YiMuMcpAPI.refundFingerprint(pick))
    }

    private fun BillEditorState.save(): SaveResult {
        prepareSave()
        val result = CompletableDeferred<SaveResult>()
        BillTool.saveBill(bill.copy(), refundMatchId = refundMatchId, selectionBinding = selectionBinding,
            selectionFingerprint = selectionFingerprint, onResult = { result.complete(it) }, onComplete = ::finishSave)
        return drive { withTimeout(4000) { result.await() } }
    }

    private fun queued() = drive { BillAPI.syncResult().getOrThrow() }
    private fun sync() = drive { BillTool.syncBill(BillAPI.syncResult().getOrThrow().single()).success }

    @Test fun manualChoiceSurvivesRemarkReloadAndSyncsOnlyOnOriginalLedger() {
        val state = editor()
        state.pick()
        state.reload(state.bill.copy(remark = "退款补充"))
        assertEquals(SaveResult.Saved, state.save())
        val saved = queued().single()
        assertEquals("330", saved.extendData)
        assertEquals("退款补充", saved.remark)
        assertTrue(writes.isEmpty())
        assertTrue(sync())
        assertEquals(listOf("/A delete_bill 330"), writes)
        assertEquals(BillState.Synced, drive { BillAPI.get(saved.id) }?.state)
    }

    @Test fun savedThenSwitchedRequiresExplicitReselectionEvenForSameRemoteId() {
        assertEquals(SaveResult.Saved, editor().apply { pick() }.save())
        val saved = queued().single()
        bind("B")
        val replacement = row()
        assertEquals("/B-0", replacement.remark)
        assertFalse(sync())
        val reopened = editor(saved)
        reopened.edit { remark = "仅改备注" }
        assertNull(reopened.selectionBinding)
        assertEquals(SaveResult.Saved, reopened.save())
        assertEquals("isolated", drive { db.refundMatchDao().byLocalBill(saved.id).single().status })
        assertFalse(sync())
        assertTrue(writes.isEmpty())

        reopened.pick(replacement)
        assertEquals(SaveResult.Saved, reopened.save())
        assertTrue(sync())
        assertEquals(listOf("/B delete_bill 330"), writes)
    }

    @Test fun oldApiCannotAuthorizeDraftOrNewTargetByEditingStoredId() {
        fun saveBare(source: BillInfoModel): SaveResult {
            val result = CompletableDeferred<SaveResult>()
            BillTool.saveBill(source, onResult = { result.complete(it) })
            return drive { withTimeout(4000) { result.await() } }
        }
        val source = bill().apply { extendData = row().remoteId }
        assertEquals(SaveResult.Changed, saveBare(source))
        assertTrue(queued().isEmpty())
        assertEquals(SaveResult.Saved, editor().apply { pick() }.save())
        val saved = queued().single()
        assertEquals(SaveResult.Changed, saveBare(saved.copy(extendData = "331")))
        assertEquals(SaveResult.Changed, saveBare(saved.copy(money = 12.0)))
        assertEquals(saved, queued().single())
        assertTrue(writes.isEmpty())
    }

    @Test fun changedMirrorBeforeSaveCannotBeUsedToReconstructSelection() {
        val state = editor()
        state.pick()
        revision++
        assertEquals("/A-1", row().remark)
        assertEquals(SaveResult.Changed, state.save())
        assertTrue(queued().isEmpty())
        assertTrue(drive { db.refundMatchDao().list().isEmpty() })
        assertTrue(writes.isEmpty())
    }

    @Test fun queuedPartialRefundCannotUpdateOrTagAChangedExpenseOrTheOtherLedger() {
        val state = editor(bill().copy(money = 9.0))
        state.pick()
        assertEquals(SaveResult.Saved, state.save())
        revision++
        assertEquals("/A-1", row().remark)
        assertFalse(sync())
        bind("B")
        assertEquals("/B-1", row().remark)
        assertFalse(sync())
        val saved = queued().single()
        assertEquals(BillState.Edited, saved.state)
        assertTrue(drive { db.mcpWriteAuditDao().activeForBill(saved.id).isEmpty() })
        assertTrue(writes.isEmpty())
    }

    @Test fun highRecommendationCarriesItsProofAndAnotherTargetCannotReuseMatchId() {
        val state = editor()
        val pick = row()
        val config = PrefManager.yimuConfig().copy(refundAiEnabled = true)
        val decision = drive {
            SettingUtils.setFeatureAiAvailable(true)
            RefundMatchTool { _, _ -> """{"candidateIndex":1,"matchType":"full","confidence":0.99}""" }
                .match(state.bill, listOf(pick), config)
        }
        assertTrue(decision.matchId > 0)
        val binding = config.bindingLabel()
        state.recommend(state.bill.copy(), decision, binding)
        assertSame(decision, state.recommendationFor(binding))
        assertNull(state.recommendationFor("different"))
        assertEquals(decision.matchId, state.refundMatchId)
        assertEquals(YiMuMcpAPI.refundFingerprint(pick), state.selectionFingerprint)
        assertEquals(SaveResult.Saved, state.save())
        val saved = queued().single()
        assertEquals(saved.id, drive { db.refundMatchDao().byId(decision.matchId) }?.localBillId)
        state.chooseRefund("331", selectionBinding = binding, selectionFingerprint = "other")
        assertEquals(0L, state.refundMatchId)
        assertEquals(SaveResult.Changed, state.save())
        assertEquals(saved, queued().single())
        assertTrue(writes.isEmpty())
    }

    @Test fun switchingWhileRecommendationIsInFlightCannotAttachTheLateSuggestion() {
        val choice = row()
        val config = PrefManager.yimuConfig().copy(refundAiEnabled = true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        drive {
            SettingUtils.setFeatureAiAvailable(true)
            withTimeout(6000) {
                val delayed = async {
                    try {
                        RefundMatchTool { _, _ ->
                            entered.complete(Unit)
                            release.await()
                            """{"candidateIndex":1,"matchType":"full","confidence":0.99}"""
                        }.match(bill(), listOf(choice), config)
                        fail("Old response accepted")
                    } catch (_: org.ezbook.server.ledger.mcp.McpException) {
                        // Binding was changed after the request left the editor.
                    }
                }
                entered.await()
                activate("B")
                release.complete(Unit)
                delayed.await()
            }
            assertTrue(db.refundMatchDao().list().isEmpty())
        }
        assertTrue(queued().isEmpty())
        assertTrue(writes.isEmpty())
    }

    @Test fun inputChangeOrUnlinkDiscardsSelectionProof() {
        val state = editor()
        state.pick()
        state.onAmount("19")
        state.beginMatch()
        assertNull(state.selectionBinding)
        assertEquals("", state.selectionFingerprint)
        assertEquals("", state.bill.extendData)
        state.pick()
        assertEquals(SaveResult.Saved, state.save())
        val reopened = editor(queued().single())
        reopened.pick()
        reopened.chooseRefund("")
        assertNull(reopened.selectionBinding)
        assertEquals("", reopened.selectionFingerprint)
        assertEquals(SaveResult.Saved, reopened.save())
        assertEquals("", queued().single().extendData)
        assertTrue(writes.isEmpty())
    }

    private fun await(check: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        check()
    }
    private fun visible(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun click(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    private fun openPicker() {
        click(BillEditorTags.BILLS)
        await { visible(BillSelectorTags.row("330")) }
        click(BillSelectorTags.row("330"))
    }

    private fun selectInDialog(source: BillInfoModel, saved: (BillInfoModel) -> Unit) {
        compose.runOnIdle { BillEditorDialog.showLedgerBill(compose.activity, source, null, saved) }
        await { visible(BillEditorTags.BILLS) }
        openPicker()
        click(BillSelectorTags.OK)
        await { !visible(BillSelectorTags.OK) && visible("refund:unlink") }
    }

    private fun queueInDialog(source: BillInfoModel): BillInfoModel {
        var saved: BillInfoModel? = null
        selectInDialog(source) { saved = it }
        click(BillEditorTags.SAVE)
        // 弹窗是宿主中唯一的 Compose 根，关闭后整棵语义树都会消失。
        await {
            saved != null && compose.onAllNodesWithTag(BillEditorTags.BILLS).fetchSemanticsNodes(false).isEmpty()
        }
        val row = queued().single()
        assertEquals(saved!!.id, row.id)
        if (source.id != 0L) assertEquals(source.id, row.id)
        assertEquals(source.money, row.money, 0.0)
        assertEquals("330", row.extendData)
        assertEquals(BillState.Edited, row.state)
        assertTrue(writes.isEmpty())
        return row
    }

    private fun selection(bill: BillInfoModel) = drive { db.refundMatchDao().byLocalBill(bill.id).single() }

    private fun assertPreserved(saved: BillInfoModel) {
        assertTrue(writes.isEmpty())
        assertEquals(saved, queued().single())
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        val match = selection(saved)
        assertEquals("suggested", match.status)
        assertEquals("330", match.targetRemoteId)
        assertEquals(saved.money, match.refundAmount, 0.0)
        assertTrue(drive { db.mcpWriteAuditDao().list().isEmpty() })
        assertNull(shadowOf(app).nextStartedActivity)
    }

    private fun refreshIneligible(source: BillInfoModel) {
        val before = reads.get()
        remoteAmount = 8.0
        assertTrue(drive { YiMuMcpAPI.refundCandidates(source, PrefManager.yimuConfig()).isEmpty() })
        assertTrue("both candidate windows must have been read", reads.get() >= before + 2)
    }

    private fun staleAfterRefresh(amount: Double) {
        val saved = queueInDialog(bill().copy(money = amount))
        val chosen = selection(saved)
        refreshIneligible(saved)
        assertFalse(sync())
        assertPreserved(saved)
        assertTrue("selection must survive a filtered search", selection(saved) == chosen)
    }

    @Test fun fullRefundCannotDeleteAnExpenseExcludedByTheLatestSearch() = staleAfterRefresh(50.0)
    @Test fun partialRefundCannotIncreaseAnExpenseExcludedByTheLatestSearch() = staleAfterRefresh(15.0)

    @Test fun insufficientBalanceDiscoveredWhileTheEditorIsOpenCannotAuthorizeAWrite() {
        val source = bill()
        var saved: BillInfoModel? = null
        selectInDialog(source) { saved = it }
        refreshIneligible(source)
        click(BillEditorTags.SAVE)
        await { saved != null || ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_refund_reselect) }
        if (saved == null) {
            assertTrue(queued().isEmpty() && writes.isEmpty())
            assertTrue(visible("refund:unlink"))
            click(BillEditorTags.CANCEL)
        } else {
            val pending = queued().single()
            assertEquals(saved.id, pending.id)
            assertFalse(sync())
            assertPreserved(pending)
        }
    }

    private fun staleAtSource(amount: Double, mutateServer: () -> Unit) {
        val saved = queueInDialog(bill().copy(money = amount))
        val chosen = selection(saved)
        val before = reads.get()
        mutateServer()
        assertFalse(sync())
        assertTrue("a local mirror cannot prove the expense still matches", reads.get() > before)
        assertEquals(listOf("330"), verifiedTargets)
        assertPreserved(saved)
        assertTrue("verification must preserve the saved selection", selection(saved) == chosen)
    }

    @Test fun fullRefundRechecksTheRemoteAmountWithoutAnotherSearch() = staleAtSource(50.0) { remoteAmount = 8.0 }
    @Test fun partialRefundRechecksTheRemoteAmountWithoutAnotherSearch() = staleAtSource(15.0) { remoteAmount = 8.0 }
    @Test fun fullRefundRechecksAnUnchangedAmountWithANewAccount() = staleAtSource(50.0) { revision++ }
    @Test fun partialRefundRechecksAnUnchangedAmountWithANewAccount() = staleAtSource(15.0) { revision++ }

    // 选择器只收到 remote_id / money / refundedAmount，写前按 ID 精确读取时才出现其他同义字段。
    private fun verifyPickerAliases(exact: String, refund: Double = 50.0, accepted: Boolean = false) {
        PrefManager.yimuMcpFallbackUri = true
        exactAliasFields = exact
        val saved = queueInDialog(bill().copy(money = refund))
        val chosen = selection(saved)
        val mirror = drive { checkNotNull(db.externalBillDao().find("yimu_mcp", "330")) }
        assertTrue(reads.get() > 0 && verifiedTargets.isEmpty())

        val synced = sync()
        assertEquals(listOf("330"), verifiedTargets)
        assertEquals(accepted, synced)
        if (accepted) {
            assertEquals(listOf("/A delete_bill 330"), writes)
            assertEquals(BillState.Synced, drive { BillAPI.get(saved.id) }?.state)
            assertTrue(queued().isEmpty())
        } else {
            assertPreserved(saved)
            assertTrue(selection(saved) == chosen)
            assertTrue(drive { db.externalBillDao().find("yimu_mcp", "330") } == mirror)
        }
    }

    @Test fun conflictingAmountAliasesPreventFullRefund() = verifyPickerAliases(
        """"remote_id":"330","money":8,"amount":50,"refundedAmount":0""",
    )

    @Test fun conflictingAmountAliasesPreventPartialRefund() = verifyPickerAliases(
        """"remote_id":"330","money":8,"amount":50,"refundedAmount":0""", refund = 15.0,
    )

    @Test fun conflictingRefundedAliasesPreventDeletion() = verifyPickerAliases(
        """"remote_id":"330","money":50,"refundedAmount":20,"refunded_amount":0""",
    )

    @Test fun conflictingTargetAliasesPreventDeletion() = verifyPickerAliases(
        """"remote_id":"331","bill_id":"330","money":50,"refundedAmount":0""",
    )

    @Test fun equivalentAliasesAllowOneDeletion() = verifyPickerAliases(
        """"remote_id":"330","bill_id":"330","money":50,"amount":"50.00","refunded_amount":"0.00","refundedAmount":0""",
        accepted = true,
    )

    @Test fun unrelatedIdentifiersDoNotInvalidateTheSelectedExpense() = verifyPickerAliases(
        """"remote_id":"330","money":50,"refundedAmount":0,"trace_id":"other","merchant_id":551""",
        accepted = true,
    )

    @Test fun unavailableExpenseCheckKeepsTheSelectionAndCannotOpenUri() {
        PrefManager.yimuMcpFallbackUri = true
        staleAtSource(50.0) { online = false }
    }

    private fun syncBatch() {
        val done = CompletableDeferred<Unit>()
        BillTool.syncBills { done.complete(Unit) }
        drive { withTimeout(6000) { done.await() } }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun unchangedExpenseIsReadAgainAndDeletedOnce() {
        val saved = queueInDialog(bill())
        val before = reads.get()
        syncBatch()
        assertTrue(reads.get() > before)
        assertEquals(listOf("/A delete_bill 330"), writes)
        assertEquals(BillState.Synced, drive { BillAPI.get(saved.id) }?.state)
        assertTrue(queued().isEmpty())
        assertEquals(app.resources.getQuantityString(R.plurals.sync_completed, 1, 1), ShadowToast.getTextOfLatestToast())
    }

    @Test fun batchFailurePreservesCountsAndTheUserCanReselectTheNewAmountOnTheSameId() {
        val saved = queueInDialog(bill().copy(money = 15.0))
        val chosen = selection(saved)
        remoteAmount = 80.0
        syncBatch()
        assertPreserved(saved)
        assertTrue("batch sync must not replace the chosen version", selection(saved) == chosen)
        val notice = ShadowToast.getTextOfLatestToast().orEmpty()
        assertTrue(app.getString(R.string.sync_partial, 0, 1) in notice)
        assertTrue(app.getString(R.string.yimu_refund_pending_check) in notice)

        // 重新打开后明确选取同号原单，更新金额应使用 80 - 15，而非旧镜像的 50 - 15。
        val selected = queueInDialog(saved)
        assertTrue("only reselection may change the proof", selection(selected).reason != chosen.reason)
        val before = reads.get()
        assertTrue(sync())
        assertTrue(reads.get() > before)
        assertEquals(listOf("/A update_bill 330", "/A set_bill_tags 330"), writes)
        assertEquals(listOf(65.0), updates)
        assertEquals(BillState.Synced, drive { BillAPI.get(selected.id) }?.state)
        assertTrue(queued().isEmpty())
    }

    @Test fun explicitDeletionRefusalAllowsOnlyOneFallbackRefundIncome() {
        val saved = queueInDialog(bill())
        deleteError = "不允许删除该账单"
        syncBatch()
        assertEquals(BillState.Synced, drive { BillAPI.get(saved.id) }?.state)
        assertTrue(queued().isEmpty())
        syncBatch()
        assertEquals(listOf("/A delete_bill 330", "/A set_bill_tags 330", "/A add_bill income 50.0"), writes)
        val receipts = drive { db.mcpWriteAuditDao().activeForBill(saved.id) }
        assertEquals(2, receipts.size)
        assertEquals(mapOf("set_bill_tags" to "330", "add_bill" to "331"),
            receipts.associate { it.action to it.remoteBillId })
    }

    @Test fun uncertainDeletionShowsReceiptReviewAndCannotBeRetriedAsAnUnsentRefund() {
        val saved = queueInDialog(bill())
        deleteError = "Server timeout waiting for write confirmation"
        repeat(2) {
            syncBatch()
            assertEquals(app.getString(R.string.sync_review_receipt), ShadowToast.getTextOfLatestToast())
            assertEquals(listOf("/A delete_bill 330"), writes)
            assertEquals(saved, queued().single())
            val intent = drive { db.mcpWriteAuditDao().activeForBill(saved.id).single() }
            assertEquals("delete_bill", intent.action)
            assertTrue(McpAuditService.requiresManualReview(intent.writeLogId))
        }
    }

    private fun immediateRefund(beforeSave: () -> Unit): BillInfoModel {
        PrefManager.manualSync = false
        PrefManager.delayedSyncThreshold = 0
        PrefManager.showSuccessPopup = false
        var saved: BillInfoModel? = null
        selectInDialog(bill()) { saved = it }
        beforeSave()
        click(BillEditorTags.SAVE)
        await { saved != null }
        val pending = queued().single()
        assertEquals(saved!!.id, pending.id)
        assertEquals(BillState.Edited, pending.state)
        return pending
    }

    @Test fun immediateSyncShowsTheReceiptWarningEvenWhenSuccessPopupsAreOff() {
        val pending = immediateRefund { deleteError = "Server timeout waiting for write confirmation" }
        assertEquals("330", pending.extendData)
        assertEquals(listOf("/A delete_bill 330"), writes)
        assertEquals(app.getString(R.string.sync_review_receipt), ShadowToast.getTextOfLatestToast())
    }

    @Test fun immediateSyncRejectsChangedExpenseEvenWhenSuccessPopupsAreOff() {
        val pending = immediateRefund { revision++ }
        assertPreserved(pending)
        assertEquals(app.getString(R.string.yimu_refund_pending_check), ShadowToast.getTextOfLatestToast())
    }

    @Test fun realPickerRejectsLateConfirmationAfterSwitch() {
        compose.runOnIdle { BillEditorDialog.showLedgerBill(compose.activity, bill(), null) { fail() } }
        await { visible(BillEditorTags.BILLS) }
        openPicker()
        bind("B")
        click(BillSelectorTags.OK)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_refund_reselect) }
        assertFalse(visible("refund:unlink"))
        assertTrue(queued().isEmpty())
        assertTrue(writes.isEmpty())
        click(BillEditorTags.CANCEL)
    }

    @Test fun realEditorRejectsStaleSelectionThenAllowsFreshSelectionOnB() = reselectAfterChange(true)

    @Test fun realEditorCanReselectTheNewVersionOfAnExpenseOnTheSameConnection() = reselectAfterChange(false)

    private fun reselectAfterChange(switch: Boolean) {
        var confirmed: BillInfoModel? = null
        compose.runOnIdle { BillEditorDialog.showLedgerBill(compose.activity, bill(), null) { confirmed = it } }
        await { visible(BillEditorTags.BILLS) }
        openPicker()
        click(BillSelectorTags.OK)
        await { visible("refund:unlink") }
        if (switch) bind("B") else {
            revision++
            assertEquals("/A-1", row().remark)
        }
        click(BillEditorTags.SAVE)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_refund_reselect) }
        assertNull(confirmed)
        assertTrue(queued().isEmpty())
        assertTrue(writes.isEmpty())
        openPicker()
        click(BillSelectorTags.OK)
        await { !visible(BillSelectorTags.OK) }
        click(BillEditorTags.SAVE)
        await { confirmed != null }
        assertEquals("330", queued().single().extendData)
        assertTrue(sync())
        val path = if (switch) "/B" else "/A"
        assertEquals(listOf("$path delete_bill 330"), writes)
    }
}
