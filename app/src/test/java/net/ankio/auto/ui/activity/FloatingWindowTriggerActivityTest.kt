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
package net.ankio.auto.ui.activity

import android.app.Application
import android.content.Context
import android.content.Intent
import net.ankio.auto.R
import net.ankio.auto.service.CoreService
import org.xmlpull.v1.XmlPullParser
import net.ankio.auto.utils.PrefManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FloatingWindowTriggerActivityTest {
    @Test fun ocrShortcutForwardsManualRequestAndFinishes() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        PrefManager.useForTest(app.getSharedPreferences("trigger", Context.MODE_PRIVATE))
        try {
            val intent = app.resources.getXml(R.xml.shortcuts).use { xml ->
                while (xml.next() != XmlPullParser.END_DOCUMENT && xml.name != "intent") Unit
                assertEquals(XmlPullParser.START_TAG, xml.eventType)
                Intent.parseIntent(app.resources, xml, xml)
            }
            assertEquals("${app.packageName}.action.OCR_SHORTCUT", intent.action)
            assertEquals(FloatingWindowTriggerActivity.ACTION_OCR, intent.action)
            assertEquals(app.packageName, intent.component?.packageName)
            assertEquals(FloatingWindowTriggerActivity::class.java.name, intent.component?.className)
            assertEquals("OCR", intent.getStringExtra("intentType"))
            assertTrue(intent.getBooleanExtra("manual", false))
            val activity = Robolectric.buildActivity(FloatingWindowTriggerActivity::class.java, intent).setup().get()
            assertTrue(activity.isFinishing)
            val launch = shadowOf(app).nextStartedService
            assertEquals(app.packageName, launch.component?.packageName)
            assertEquals(CoreService::class.java.name, launch.component?.className)
            assertEquals("OCR", launch.getStringExtra("intentType"))
            assertTrue(launch.getBooleanExtra("manual", false))
        } finally {
            PrefManager.useForTest(null)
        }
    }
}
