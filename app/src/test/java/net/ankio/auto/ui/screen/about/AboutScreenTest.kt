/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.about

import android.app.Application
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.VectorDrawable
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.testing.TestTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AboutScreenTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val repository = "https://github.com/AckerlyLau/BillBeacon"
    private val upstream = "https://github.com/AutoAccountingOrg/AutoAccounting"

    @Test fun clickOpenSource() = verifyAbout("BillBeacon", "Unofficial fork", "without warranty")

    @Test @Config(qualifiers = "zh-rCN-w360dp-h800dp-xxhdpi")
    fun chineseAboutShowsAttributionAndLinks() = verifyAbout("烽火识账", "非原作者官方版本", "按原样提供无担保")

    private fun verifyAbout(name: String, disclaimer: String, warranty: String) {
        val fx = RecordingEffects()
        val controller = AboutController(app::getString, fx)
        compose.setContent { TestTheme { AboutScreen(controller, onBack = {}) } }
        compose.onNodeWithTag(AboutHeroTags.HERO).assertIsDisplayed()
        compose.onNodeWithTag(AboutHeroTags.ICON).assertIsDisplayed().assertWidthIsEqualTo(64.dp).assertHeightIsEqualTo(64.dp)
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNodeWithText(BuildConfig.VERSION_NAME).assertIsDisplayed()
        compose.onNodeWithText("AutoAccounting (GPL-3.0)", substring = true).assertIsDisplayed()
        compose.onNodeWithText(warranty, substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Copyright © Ankio · GPL-3.0 · $disclaimer").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.setting_upstream_components_summary)).performScrollTo().assertIsDisplayed()
        AboutController.sections.flatMap { it.entries }.forEach {
            compose.onNodeWithTag(AboutTags.entry(it.key)).performScrollTo().assertIsDisplayed().performClick()
        }
        assertEquals(listOf(repository, "$repository/releases", "$repository/blob/master/LICENSE", upstream, upstream), fx.log)
        assertEquals(name, app.getString(R.string.intro_title))
        assertEquals("$name OCR", app.getString(R.string.accessibility_service_label))
        assertEquals("$repository#readme", app.getString(R.string.success_doc_url))
        assertEquals("$repository#readme", app.getString(R.string.setting_official_website_url))
    }

    @Test @Config(qualifiers = "mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun launcherAndSmallIconsLoadAtTheirDesignedSizes() {
        val options = BitmapFactory.Options().apply { inScaled = false }
        val bitmap = BitmapFactory.decodeResource(app.resources, R.drawable.ic_launcher, options)
        assertEquals(512, bitmap.width)
        assertEquals(512, bitmap.height)
        for (id in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val icon = app.getDrawable(id) as AdaptiveIconDrawable
            for (layer in listOf(icon.background, icon.foreground, icon.monochrome)) {
                assertTrue(layer is VectorDrawable)
                assertEquals(108, layer!!.intrinsicWidth)
                assertEquals(108, layer.intrinsicHeight)
            }
            // 前景与主题单色层都保留火芯、信号弧和透底的门洞。
            for (layer in listOf(icon.foreground, icon.monochrome)) {
                val image = requireNotNull(layer).toBitmap(324, 324)
                assertEquals(Color.WHITE, image.getPixel(54 * 3, 40 * 3))
                for (x in listOf(36, 42, 66, 72)) {
                    assertTrue(Color.alpha(image.getPixel(x * 3, 40 * 3)) > 160)
                }
                assertEquals(Color.WHITE, image.getPixel(48 * 3, 66 * 3))
                assertEquals(0, Color.alpha(image.getPixel(54 * 3, 66 * 3)))
            }
        }
        for (id in listOf(R.drawable.icon_auto, R.drawable.setting_icon_auto)) {
            val icon = app.getDrawable(id) as VectorDrawable
            assertEquals(24, icon.intrinsicWidth)
            assertEquals(24, icon.intrinsicHeight)
            val image = icon.toBitmap(72, 72)
            assertTrue(Color.alpha(image.getPixel(36, 19)) > 200)
            assertEquals(0, Color.alpha(image.getPixel(36, 50)))
        }
    }
}
