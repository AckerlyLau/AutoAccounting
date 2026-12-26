package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.service.overlay.InProcessBillOverlayHost
import net.ankio.auto.service.overlay.BillOverlayHost
import net.ankio.auto.service.overlay.BillWindowManager
import net.ankio.auto.service.overlay.OverlayHostContext
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.analysis.BillService
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.intent.BillInfoIntent
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillDispatchTest : AppServerTestBase() {
    private val overlay = OverlayService()

    @Before fun setup() {
        PrefManager.manualSync = true
        PrefManager.showSuccessPopup = false
        app.registerBillDispatcher()
    }

    @After fun cleanup() {
        BillService.inProcessIntentHandler = null
        overlay.onDestroy()
        InProcessBillOverlayHost.destroy()
    }

    private fun startOverlay() {
        overlay.onCreate(Robolectric.buildService(CoreService::class.java).get())
    }

    private fun autoBill(): BillInfoIntent {
        val bill = BillInfoModel(auto = true, money = 9.5, state = BillState.Wait2Edit)
        bill.id = runBlocking { BillAPI.put(bill) }
        return BillInfoIntent(bill, "JsAPI")
    }

    private fun assertSaved(intent: BillInfoIntent, viaService: Boolean) {
        drive {
            withTimeout(5000) {
                while (BillAPI.get(intent.billInfoModel.id)?.state != BillState.Edited) delay(10)
            }
        }
        val manager = ReflectionHelpers.getField<Lazy<*>>(overlay, "billWindowManagerLazy")
        assertEquals(viaService, manager.isInitialized())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    private fun dispatch(viaService: Boolean) {
        val intent = autoBill()
        assertTrue(BillService.inProcessIntentHandler!!.invoke(intent))
        assertSaved(intent, viaService)
    }

    @Test fun backgroundAutoBillPostsResultAfterMcpReceiptWithPopupsOff() {
        PrefManager.manualSync = false
        PrefManager.yimuMcpSilentWrite = true
        drive { db.settingDao().set(Setting.AUTO_GROUP, "false") }
        val server = LedgerTestServer(license)
        server.reply = """{"success":true,"bill_id":"R80"}"""
        val manager = app.getSystemService(NotificationManager::class.java)
        BillNotification.showReview(app, duplicate = false)
        val intent = autoBill()
        assertTrue(BillService.inProcessIntentHandler!!.invoke(intent))
        drive {
            withTimeout(5000) {
                while (manager.activeNotifications.none { it.id == 7201 }) delay(10)
            }
            assertEquals(BillState.Synced, BillAPI.get(intent.billInfoModel.id)?.state)
        }
        assertEquals(listOf("add_bill"), server.tools)
        assertEquals(setOf(7201, 7203), manager.activeNotifications.map { it.id }.toSet())
        val result = manager.activeNotifications.single { it.id == 7201 }.notification
        assertEquals(app.getString(R.string.bill_result_title), result.extras.getString(Notification.EXTRA_TITLE))
        assertNull(ShadowToast.getTextOfLatestToast())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun foregroundServiceReceivesBillDirectly() {
        startOverlay()
        dispatch(viaService = true)
    }

    @Test fun coldOrDestroyedServiceFallsBackToProcessHost() {
        dispatch(viaService = false)
        startOverlay()
        overlay.onDestroy()
        dispatch(viaService = false)
    }

    @Test fun foregroundServiceDisabledBypassesEvenALiveService() {
        startOverlay()
        PrefManager.noForegroundService = true
        dispatch(viaService = false)
    }

    @Test fun queuedOffMainDispatchSurvivesServiceDestruction() {
        startOverlay()
        val intent = autoBill()
        val accepted = java.util.concurrent.FutureTask { OverlayService.dispatchInProcess(intent) }
        Thread(accepted).start()
        assertTrue(accepted.get())
        overlay.onDestroy()
        assertFalse(OverlayService.dispatchInProcess(intent))
        assertSaved(intent, viaService = false)
    }

    @Test fun destroyingServiceTransfersQueuedBillsAndMergedValues() {
        startOverlay()
        val first = autoBill()
        val second = autoBill()
        val send = BillService.inProcessIntentHandler!!
        assertTrue(send(first))
        assertTrue(send(second))
        assertTrue(send(BillInfoIntent(second.billInfoModel, "JsAPI", second.billInfoModel.copy(remark = "merged"))))
        PrefManager.noForegroundService = true
        overlay.onDestroy()
        drive {
            withTimeout(5000) {
                while (BillAPI.sync().size != 2) delay(10)
            }
            assertEquals("merged", BillAPI.get(second.billInfoModel.id)?.remark)
        }
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun serviceCommandUsesTheSameBillQueue() {
        startOverlay()
        val intent = autoBill()
        overlay.onStartCommand(intent.toIntent(), 0, 1)
        assertSaved(intent, viaService = true)
    }

    @Test fun failedEditorAndDeleteSheetsReleaseTheQueueForAutomaticBills() {
        PrefManager.floatTimeoutOff = 0
        PrefManager.confirmDeleteBill = true
        for (action in listOf("POP_EDIT_WINDOW", "NO_ACCOUNT")) {
            val host = object : BillOverlayHost {
                override val hostContext = OverlayHostContext(app).apply { markActive() }
                override fun launch(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
                    InProcessBillOverlayHost.launch(block)
            }
            val manager = BillWindowManager(host)
            host.hostContext.markDestroyed()
            PrefManager.floatTimeoutAction = action
            val first = autoBill().also { it.billInfoModel.auto = false }
            val second = autoBill()
            manager.handleBillIntent(first)
            manager.handleBillIntent(second)
            drive {
                withTimeout(5000) {
                    while (BillAPI.get(second.billInfoModel.id)?.state != BillState.Edited ||
                        ReflectionHelpers.getField<Boolean>(manager, "processing")) delay(10)
                }
                assertEquals(BillState.Wait2Edit, BillAPI.get(first.billInfoModel.id)?.state)
            }
            assertFalse(ReflectionHelpers.getField<Boolean>(manager, "processing"))
            manager.destroy()
        }
    }
}
