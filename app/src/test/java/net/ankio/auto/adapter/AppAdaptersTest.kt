package net.ankio.auto.adapter

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.SystemUtils
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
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
        val pm = shadowOf(app.packageManager)
        listOf("yimu", "yyjz", "xxjz").forEach { s ->
            val c = ComponentName("pkg.$s", "pkg.$s.Main")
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

    @Test fun bridgeMarksOnlyAcceptedBillsAsSynced() {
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

    /** 拉起目标 App 时补齐 NEW_TASK 与 NO_ANIMATION，并回调 onStarted */
    @Test fun launchAddsTaskFlagsAndCallsBack() {
        var started = false
        val ok = SystemUtils.startActivityIfResolvable(Intent(Intent.ACTION_VIEW, Uri.parse("yimu://api/addbill")), "一木") { started = true }
        val i = shadowOf(app).nextStartedActivity
        assertTrue(ok && started)
        assertTrue(i.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0 && i.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0)
    }
}
