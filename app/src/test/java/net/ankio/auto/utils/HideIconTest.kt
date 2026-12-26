package net.ankio.auto.utils

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.export.BillExportAlarmReceiver
import net.ankio.auto.export.BillExportScheduler
import net.ankio.auto.service.CoreService
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.activity.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class HideIconTest {
    @org.junit.After fun resetPrefs() = PrefManager.useForTest(null)
    private val app: TestApp = ApplicationProvider.getApplicationContext()

    @Test fun mergedProviderAndPrivateActionsBelongToTheInstalledPackage() {
        val pkg = app.packageName
        val pm = app.packageManager
        assertEquals(pkg, pm.resolveContentProvider("$pkg.provider", 0)?.packageName)
        assertEquals("$pkg.action.REFRESH_SETTINGS", CoreService.ACTION_REFRESH_SETTINGS)
        assertEquals("$pkg.BILL_EXPORT_ALARM", BillExportScheduler.ACTION_ALARM)
        val alarm = Intent(BillExportScheduler.ACTION_ALARM).setPackage(pkg)
        val receiver = pm.queryBroadcastReceivers(alarm, 0).single().activityInfo
        assertEquals(pkg, receiver.packageName)
        assertEquals(BillExportAlarmReceiver::class.java.name, receiver.name)
        assertTrue(pm.queryBroadcastReceivers(Intent("net.ankio.auto.BILL_EXPORT_ALARM").setPackage(pkg), 0).isEmpty())
    }

    @Test fun aliasIsTheLauncherEntryAndToggles() {
        PrefManager.useForTest(app.getSharedPreferences("h", Context.MODE_PRIVATE))
        assertEquals("com.ackerly.billbeacon", BuildConfig.APPLICATION_ID)
        assertEquals(BuildConfig.APPLICATION_ID, app.packageName)
        val pm = app.packageManager
        val alias = ComponentName(app.packageName, "net.ankio.auto.LauncherAlias")
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        // debug 变体还会合入 LeakCanary 自己的启动入口。
        val entry = pm.queryIntentActivities(launch, 0).single {
            it.activityInfo.targetActivity == MainActivity::class.java.name
        }.activityInfo
        assertEquals(alias, ComponentName(entry.packageName, entry.name))
        assertEquals(R.xml.shortcuts, pm.getActivityInfo(alias, PackageManager.GET_META_DATA)
            .metaData.getInt("android.app.shortcuts"))

        PrefManager.hideIcon = true
        assertTrue(PrefManager.hideIcon)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(alias))
        PrefManager.hideIcon = false
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(alias))
    }
}
