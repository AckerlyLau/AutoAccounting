/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.screen.data

import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.http.Pastebin
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.ui.page.DataPage
import net.ankio.auto.ui.screen.dataeditor.DataEditorTags
import net.ankio.auto.ui.screen.prefs.SystemPrefs
import net.ankio.auto.ui.screen.sheet.SheetTags
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** 仅发往回环服务。浏览器跳转由 Robolectric 截获。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class DataReportTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    private fun open(rule: String = ""): DataPage {
        val page = DataPage(license.url("/paste").toString())
        drive { db.dataDao().insert(data(1, rule = rule).apply { data = "synthetic-initial" }) }
        compose.setContent { page.Render(null) }
        compose.waitUntil(5000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithTag(DataTags.row(1)).fetchSemanticsNodes().isNotEmpty()
        }
        return page
    }

    private fun checkBlocked() {
        compose.waitForIdle()
        compose.onNodeWithTag(DataEditorTags.OK).assertDoesNotExist()
        assertEquals(app.getString(R.string.upstream_rule_report_disabled), ShadowToast.getTextOfLatestToast())
        assertEquals(0, license.requestCount)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun offHidesEntryAndDirectUploadCannotOpenAnEditorOrSend() {
        val page = open()
        assertFalse(PrefManager.enableUpstreamRuleReport)
        compose.onNodeWithTag(DataTags.upload(1)).assertDoesNotExist()
        compose.runOnIdle { page.upload(data(1)) }
        checkBlocked()
    }

    @Test fun disablingWhileEditorIsOpenPreventsSubmission() {
        PrefManager.enableUpstreamRuleReport = true
        open()
        compose.onNodeWithTag(DataTags.upload(1)).performScrollTo().performClick()
        compose.runOnIdle { PrefManager.enableUpstreamRuleReport = false }
        compose.onNodeWithTag(DataEditorTags.OK).performClick()
        checkBlocked()
    }

    @Test fun optInSubmitsEditedSampleAndOpensAdaptationRequest() = report(matched = false)

    @Test fun optInAsksForDescriptionBeforeOpeningRuleFeedback() = report(matched = true)

    private fun report(matched: Boolean) {
        assertEquals("https://bin.ankio.net/", Pastebin.URL)
        SystemPrefs.store().setBool("enableUpstreamRuleReport", true)
        val link = license.url("/shared").toString()
        license.enqueue(MockResponse().setBody("""{"data":"$link"}"""))
        open(if (matched) "[sample]test" else "")
        compose.onNodeWithTag(DataTags.upload(1)).performScrollTo().performClick()
        compose.field(DataEditorTags.CONTENT).performTextReplacement("synthetic-edited")
        assertEquals(0, license.requestCount)
        compose.onNodeWithTag(DataEditorTags.OK).performClick()
        if (matched) {
            compose.field("editor_input").performTextReplacement("test description")
            assertEquals(0, license.requestCount)
            compose.onNodeWithTag(SheetTags.POSITIVE).performClick()
        }
        val browser = shadowOf(app)
        compose.waitUntil(5000) {
            shadowOf(Looper.getMainLooper()).idle()
            browser.peekNextStartedActivity() != null
        }
        assertEquals(1, license.requestCount)
        val request = license.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/paste", request.path)
        assertEquals(setOf("data=synthetic-edited", "ttl=129600"), request.body.readUtf8().split('&').toSet())
        val launch = browser.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, launch.action)
        val uri = requireNotNull(launch.data)
        assertEquals("https://github.com/AutoAccountingOrg/AutoRuleSubmit/issues/new", uri.buildUpon().clearQuery().build().toString())
        val kind = if (matched) "Bug Report" else "Adaptation Request"
        assertEquals("[$kind][NOTICE]com.a", uri.getQueryParameter("title"))
        val body = requireNotNull(uri.getQueryParameter("body"))
        assertTrue(link in body && BuildConfig.VERSION_NAME in body)
        assertFalse("synthetic-" in body)
        if (matched) assertTrue("test description" in body)
        assertNull(browser.nextStartedActivity)
    }
}
