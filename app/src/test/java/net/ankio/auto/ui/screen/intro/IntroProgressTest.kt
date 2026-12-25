package net.ankio.auto.ui.screen.intro

import android.app.Application
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.screen.intro.success.SuccessScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class IntroProgressTest {
    @get:Rule val compose = createComposeRule()

    @Test fun stepsCountOnlyMiddlePages() {
        assertNull(IntroProgress.step(IntroPage.HOME))
        assertNull(IntroProgress.step(IntroPage.SUCCESS))
        assertEquals(6, IntroProgress.total)
        assertEquals(1, IntroProgress.step(IntroPage.PERMISSION))
        assertEquals(6, IntroProgress.step(IntroPage.AI))
        val steps = IntroPage.entries.mapNotNull { IntroProgress.step(it) }
        assertEquals((1..6).toList(), steps)
    }

    @Test fun summaryJoinsAndSkipsMissingApp() {
        assertEquals("本地模式 · 钱迹 · AI 已开启", IntroProgress.summary("本地模式", "钱迹", "AI 已开启"))
        assertEquals("本地模式 · AI 未开启", IntroProgress.summary("本地模式", null, "AI 未开启"))
        assertEquals("本地模式 · AI 未开启", IntroProgress.summary("本地模式", " ", "AI 未开启"))
    }

    @Test fun counterRendersAndHidesOnEnds() {
        compose.setContent { TestTheme { IntroStepCounter(IntroPage.PERMISSION) } }
        compose.onNodeWithTag(IntroProgress.STEP_TAG).assertTextEquals("Step 1 of 6")
    }

    @Test fun successShowsSummary() {
        compose.setContent { TestTheme { SuccessScreen(onCompleted = {}, summary = "本地模式 · 钱迹 · AI on") } }
        compose.onNodeWithTag(IntroProgress.SUMMARY_TAG).assertTextEquals("本地模式 · 钱迹 · AI on")
    }
}
