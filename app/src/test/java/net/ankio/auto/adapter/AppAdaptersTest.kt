package net.ankio.auto.adapter

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.intro.app.AppViewModel
import net.ankio.auto.utils.SystemUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.http.api.BillAPI
import org.ezbook.server.constant.Setting
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.local.AutoAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 记账 App 适配器：同步账单时构造的 Intent / URI */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AppAdaptersTest : AppServerTestBase() {

    @Before fun setUp() {
        PrefManager.allowBackgroundUriLaunch = true
        val pm = shadowOf(app.packageManager)
        listOf("yimu", "yyjz", "xxjz").forEach { s ->
            val c = ComponentName(ledgerPackages.getValue(s), "pkg.$s.Main")
            pm.addActivityIfNotPresent(c)
            pm.addIntentFilterForActivity(c, IntentFilter(Intent.ACTION_VIEW).apply { addDataScheme(s); addCategory(Intent.CATEGORY_DEFAULT) })
        }
    }

    @Test fun adapterListIsWellFormed() {
        val list = AppAdapterManager.adapterList()
        assertEquals(list.size, list.map { it.pkg }.toSet().size)
        list.forEach { assertTrue(it.javaClass.simpleName, it.pkg.isNotBlank() && it.name.isNotBlank() && it.desc.isNotBlank()) }
        assertEquals(5, list.size)
        assertEquals(net.ankio.auto.BuildConfig.APPLICATION_ID, list.first().pkg)
    }

    @Test fun legacyAndCurrentLocalSelectionsWriteTheNewIdButExternalLedgersKeepTheirs() = drive {
        val prefs = app.getSharedPreferences("it", 0)
        assertEquals("com.mutangtech.qianji", AppAdapterManager.adapter().pkg)
        assertEquals(app.packageName, AutoAdapter().pkg)
        for (pkg in listOf("net.ankio.auto", "com.wangc.bill", app.packageName, "com.mutangtech.qianji")) {
            PrefManager.bookApp = pkg
            val expected = if (pkg == "net.ankio.auto") app.packageName else pkg
            assertEquals(expected, prefs.getString(Setting.BOOK_APP_ID, null))
            assertEquals(expected, PrefManager.bookApp)
            val selected = AppAdapterManager.adapter()
            assertEquals(expected, selected.pkg)
            if (expected == app.packageName) {
                assertEquals("仅烽火识账", selected.name)
                assertEquals("仅将账单记录到烽火识账，不同步到任何记账软件。", selected.desc)
                val result = selected.syncBill(BillInfoModel(money = 5.0, state = BillState.Edited))
                assertTrue(result.success)
                assertEquals(LedgerChannel.LOCAL, result.channel)
                assertEquals(null, shadowOf(app).nextStartedActivity)
            }
        }
        assertEquals(0, license.requestCount)
    }

    @Test fun pickerOpensOnTheImportedLedgerAndCanSwitchBothWays() {
        val prefs = app.getSharedPreferences("it", 0)
        check(prefs.edit().putString(Setting.BOOK_APP_ID, "net.ankio.auto").commit())
        val picker = AppViewModel()
        assertEquals(app.packageName, picker.apps[picker.selectedIndexState.intValue].pkg)
        for (pkg in listOf("com.wangc.bill", app.packageName)) {
            picker.onCardClick(app, picker.apps.indexOfFirst { it.pkg == pkg })
            assertEquals(pkg, prefs.getString(Setting.BOOK_APP_ID, null))
            assertEquals(pkg, AppAdapterManager.adapter().pkg)
        }
        assertEquals(null, shadowOf(app).nextStartedActivity)
        assertEquals(0, license.requestCount)
    }

    @Test fun bridgeMarksOnlyAcceptedBillsAsSynced() = drive {
        val yiMu = AppAdapterManager.adapterList().single { it.pkg == "com.wangc.bill" }
        val supported = BillInfoModel(type = BillType.Expend, money = 3.5, state = BillState.Edited)
        yiMu.syncBill(supported)
        assertEquals("yimu", shadowOf(app).nextStartedActivity.data?.scheme)
        assertEquals(BillState.Synced, supported.state)
        val unsupported = supported.copy(type = BillType.ExpendLending, state = BillState.Edited)
        yiMu.syncBill(unsupported)
        assertEquals(BillState.Edited, unsupported.state)
        AppAdapterManager.adapterList().first().syncBill(unsupported)
        assertEquals(BillState.Synced, unsupported.state)
        assertEquals(null, shadowOf(app).nextStartedActivity)
    }

    @Test fun disabledFallbackKeepsRefundEditedInMemoryAndInRoom() = drive {
        val yiMu = AppAdapterManager.adapterList().single { it.pkg == "com.wangc.bill" }
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuMcpToken = ""
        PrefManager.yimuMcpFallbackUri = false
        val bill = BillInfoModel(type = BillType.IncomeRefund, money = 16.0, state = BillState.Edited)
        bill.id = BillAPI.put(bill)
        val result = yiMu.syncBill(bill)
        assertTrue(!result.success && result.reason.isNotBlank())
        assertEquals(BillState.Edited, bill.state)
        assertEquals(BillState.Edited, BillAPI.get(bill.id)!!.state)
        assertEquals(null, shadowOf(app).nextStartedActivity)
        PrefManager.yimuMcpFallbackUri = true
        assertTrue(yiMu.syncBill(bill).success)
        assertEquals("退款", shadowOf(app).nextStartedActivity.data!!.getQueryParameter("childCategory"))
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
    }

    @Test fun capabilitiesFollowConfigurationWithoutAProbeOrSilentWrite() {
        val yiMu = AppAdapterManager.adapterList().single { it.pkg == "com.wangc.bill" }
        PrefManager.yimuMcpEnabled = false
        assertTrue(!yiMu.capabilities.isBidirectionalMcp)
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuMcpSilentWrite = false
        assertTrue(yiMu.capabilities.isBidirectionalMcp)
        assertTrue(yiMu.capabilities.supportsDirectRemoteEdit)
        assertTrue(AppAdapterManager.adapterList().filter { it !== yiMu }.none { it.capabilities.isBidirectionalMcp })
        assertEquals(0, license.requestCount)
    }

    @Test fun mcpPreferencesSyncOnlyNonSecrets() = drive {
        val defaults = PrefManager.yimuConfig()
        assertEquals("http://127.0.0.1:8067/mcp", defaults.endpoint)
        assertTrue(defaults.loopbackOnly && !defaults.enabled && defaults.fallbackUri && defaults.silentWrite)
        assertEquals("", defaults.token)
        PrefManager.yimuMcpToken = "private-token"
        PrefManager.yimuMcpEnabled = true
        PrefManager.localBillCacheDays = 7
        PrefManager.syncAllToBackend()
        assertEquals(null, db.settingDao().query(Setting.LOCAL_BILL_CACHE_DAYS))
        assertEquals(7, PrefManager.localBillCacheDays)
        assertEquals(null, db.settingDao().query(Setting.YIMU_MCP_TOKEN))
        assertEquals(null, db.settingDao().query(Setting.YIMU_MCP_ENABLED))
        assertTrue(PrefManager.yimuMcpEnabled)
        assertTrue(db.settingDao().load().none { it.value.contains("private-token") })
    }

    /** 拉起目标 App 时补齐 NEW_TASK 与 NO_ANIMATION，并回调 onStarted */
    @Test fun launchAddsTaskFlagsAndCallsBack() {
        var started = false
        val ok = SystemUtils.startActivityIfResolvable(Intent(Intent.ACTION_VIEW, Uri.parse("yimu://api/addbill")), "一木") { started = true }
        val i = shadowOf(app).nextStartedActivity
        assertTrue(ok && started)
        assertTrue(i.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0 && i.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0)
    }
}
