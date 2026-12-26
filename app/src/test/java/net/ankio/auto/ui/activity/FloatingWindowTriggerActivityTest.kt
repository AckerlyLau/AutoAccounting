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
import net.ankio.auto.service.CoreService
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
            val intent = Intent(app, FloatingWindowTriggerActivity::class.java)
                .setAction(FloatingWindowTriggerActivity.ACTION_OCR)
                .putExtra("intentType", "OCR").putExtra("manual", true)
            val activity = Robolectric.buildActivity(FloatingWindowTriggerActivity::class.java, intent).setup().get()
            assertTrue(activity.isFinishing)
            val launch = shadowOf(app).nextStartedService
            assertEquals(CoreService::class.java.name, launch.component?.className)
            assertEquals("OCR", launch.getStringExtra("intentType"))
            assertTrue(launch.getBooleanExtra("manual", false))
        } finally {
            PrefManager.useForTest(null)
        }
    }
}
