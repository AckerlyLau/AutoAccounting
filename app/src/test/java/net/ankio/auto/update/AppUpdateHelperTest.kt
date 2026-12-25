package net.ankio.auto.update

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AppUpdateHelperTest : AppServerTestBase() {
    @Test fun restoredPreferenceCannotEnableAppRequestsButRuleChecksStillWork() = drive {
        PrefManager.autoCheckAppUpdate = true
        PrefManager.autoCheckRuleUpdate = true
        PrefManager.ruleVersion = "v0.9.0"
        license.enqueue(MockResponse().setBody("""{"version":"v1.0.0","log":"rules","date":"2026-10-16"}"""))
        assertFalse(AppUpdateHelper.isAutoCheckEnabled())
        assertNull(AppUpdateHelper.check())
        AppUpdateHelper.checkAndShow(app, false)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, license.requestCount)
        assertTrue(RuleUpdateHelper.isAutoCheckEnabled())
        assertEquals("v1.0.0", RuleUpdateHelper.check()?.version)
        assertEquals(1, license.requestCount)
        assertTrue(license.takeRequest().path!!.startsWith("/rule/latest"))
        assertTrue(PrefManager.autoCheckAppUpdate)
    }

    @Test fun manualCheckOpensOnlyForkReleasesAndHandlesMissingBrowser() = drive {
        ToastUtils.init(app)
        AppUpdateHelper.checkAndShow(app, true)
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://github.com/AckerlyLau/AutoAccounting/releases", intent.dataString)
        assertEquals(app.getString(R.string.custom_releases), ShadowToast.getTextOfLatestToast())
        val missing = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent, options: Bundle?) { throw ActivityNotFoundException() }
        }
        AppUpdateHelper.checkAndShow(missing, true)
        assertEquals(app.getString(R.string.custom_releases_unavailable), ShadowToast.getTextOfLatestToast())
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, license.requestCount)
    }
}
