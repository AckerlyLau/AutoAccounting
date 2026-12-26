package net.ankio.auto.service

import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.service.overlay.*
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.page.settings.AgentSettings
import net.ankio.auto.ui.screen.billeditor.BillEditorFeatures
import net.ankio.auto.ui.screen.billeditor.BillEditorState
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.BillCacheCleaner
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.intent.BillInfoIntent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class IntakeBoundariesTest : AppServerTestBase() {
    @Test fun paymentFingerprintIncludesNumbersAndLateFailureCannotFreeNewerCapture() {
        val service = SelectToSpeakService()
        val first = service.generateFingerprint("支付成功 1,230.55 元 订单号1234 时间 08:01")
        val second = service.generateFingerprint("支付成功 8.00 元 订单号4567 时间 17:59")
        assertNotEquals(first, second)
        assertNotEquals(first, service.generateFingerprint("支付成功 1,230.55 元 订单号1235 时间 08:01"))
        with(SelectToSpeakService) {
            val old = requireNotNull(reserve(first, 0))
            assertNull(reserve(first, 1))
            val fresh = requireNotNull(reserve(second, 2))
            releaseFailed(old)
            assertNull(reserve(second, 3))
            releaseFailed(fresh)
            assertNotNull(reserve(second, 4))
            assertNotNull(reserve(second, 5004))
        }
    }

    @Test fun orphanMergesDoNotOccupyTheWindowQueue() {
        val host = object : BillOverlayHost {
            override val hostContext = OverlayHostContext(app).apply { markActive() }
            override fun launch(block: suspend CoroutineScope.() -> Unit) = InProcessBillOverlayHost.launch(block)
        }
        PrefManager.showDuplicatedPopup = false
        val manager = BillWindowManager(host)
        try {
            repeat(400) {
                val parent = BillInfoModel(id = it + 1L, money = 12.0, state = BillState.Synced)
                val child = parent.copy(id = it + 501L, groupId = parent.id)
                manager.handleBillIntent(BillInfoIntent(child, "JsAPI", parent))
            }
            for (field in listOf("waiting", "parentBills")) {
                assertTrue(ReflectionHelpers.getField<Map<*, *>>(manager, field).isEmpty())
            }
        } finally {
            manager.destroy()
            host.hostContext.markDestroyed()
        }
    }

    @Test fun ungroupedChildNeedsItsOwnConfirmation() = drive {
        val parent = BillInfoModel(id = 501, money = 15.0, state = BillState.Edited)
        db.billInfoDao().insert(parent)
        db.billInfoDao().insert(parent.copy(id = 502, groupId = parent.id))
        assertTrue(BillAPI.confirmSync(parent))
        BillAPI.unGroup(502)
        assertEquals(BillState.Synced, BillAPI.get(501)!!.state)
        assertEquals(BillState.Wait2Edit, BillAPI.get(502)!!.state)
        assertEquals(-1L, BillAPI.get(502)!!.groupId)
    }

    @Test fun roundedZeroAndStaleEditsFinishExactlyOnceWithoutChangingTheOriginal() {
        ToastUtils.init(app)
        val original = BillInfoModel(money = 33.0, state = BillState.Wait2Edit)
        val state = BillEditorState(original, BillEditorFeatures(), false, false)
        state.onAmount("0.004")
        assertEquals(33.0, original.money, 0.0)
        assertEquals(0.0, BillAPI.snapshot(state.bill).money, 0.0)
        fun checkResult(bill: BillInfoModel, expected: BillTool.SaveResult) {
            val done = CompletableDeferred<Unit>()
            val events = mutableListOf<Any>()
            BillTool.saveBill(bill, onResult = { events.add(it) }) {
                events.add("done")
                done.complete(Unit)
            }
            drive { done.await() }
            assertEquals(listOf(expected, "done"), events)
            assertEquals(BillState.Wait2Edit, bill.state)
        }
        checkResult(state.bill, BillTool.SaveResult.Failed)
        checkResult(original.copy(id = -20), BillTool.SaveResult.Changed)
        checkResult(original.copy(id = 22), BillTool.SaveResult.Changed)
        assertTrue(drive { BillAPI.range() }.isEmpty())
    }

    @Test fun switchingToMcpCannotPruneASoleLocalRecord() = drive {
        PrefManager.bookApp = net.ankio.auto.BuildConfig.APPLICATION_ID
        val now = System.currentTimeMillis()
        val row = BillInfoModel(time = now - 31L * 86_400_000, money = 30.0, state = BillState.Edited)
        row.id = BillAPI.put(row)
        assertTrue(AppAdapterManager.adapter().syncBill(row) { it }.success)
        PrefManager.bookApp = "com.wangc.bill"
        PrefManager.yimuMcpEnabled = true
        assertEquals(0, BillCacheCleaner.pruneIfNeeded(PrefManager.usesYiMuLedger(), 30, now).synced)
        assertEquals(BillState.Synced, BillAPI.get(row.id)!!.state)
    }

    @Test fun changingOriginOrProviderInvalidatesOnlyTheRelevantDeviceSlot() = drive {
        with(PrefManager) {
            apiProvider = "provider-a"
            apiUri = "https://FIRST.invalid/v1"
            apiKey = "billing-origin-marker"
            billExportUrl = "https://first.invalid:443/upload"
            billExportToken = "export-origin-marker"
            apiUri = "https://first.invalid:443/v2"
            assertEquals("billing-origin-marker", boundApiKey(apiProvider, "https://first.invalid/v1"))
            assertEquals("", boundApiKey("provider-b", apiUri))
            assertEquals("", boundApiKey(apiProvider, "https://first.invalid:444/v2"))
            syncAllToBackend()
            assertNull(db.settingDao().query(Setting.API_KEY))
            apiProvider = "provider-b"
            assertEquals("", apiKey)
            assertEquals("export-origin-marker", billExportToken)
            billExportUrl = "http://first.invalid/upload"
            assertEquals("", billExportToken)
            agentUseCustomModel = true
            agentApiModel = "synthetic"
            agentApiUri = "https://first.invalid/v1"
            agentApiKey = "agent-origin-marker"
            agentApiUri = license.url("/v1").toString()
            assertEquals("", agentApiKey)
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
            AgentSettings.client().probe()
            val request = requireNotNull(license.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("agent-origin-marker" in request.headers.toString())
            assertFalse("agent-origin-marker" in request.body.readUtf8())
        }
    }
}
