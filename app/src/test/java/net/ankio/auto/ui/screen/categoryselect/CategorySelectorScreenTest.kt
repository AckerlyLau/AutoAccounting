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
package net.ankio.auto.ui.screen.categoryselect

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.ankio.auto.testing.TestTheme
import org.ezbook.server.db.model.CategoryModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun cat(id: Long, remote: String, parent: String = "-1") =
    CategoryModel().apply { this.id = id; name = "c$id"; remoteId = remote; remoteParentId = parent }

private val data = mapOf(
    "-1" to listOf(cat(1, "p1"), cat(2, "p2"), cat(99, "-9998")),
    "p1" to listOf(cat(11, "s11", "p1"), cat(12, "s12", "p1")),
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CategorySelectorScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun state() = CategorySelectorState { data[it].orEmpty() }.also { runBlocking { it.refresh() } }

    @Test fun addButtonFilteredAndChildrenLoaded() = runBlocking {
        val s = state()
        assertEquals(listOf(1L, 2L), s.parents.map { it.id })
        s.selectParent(s.parents[0])
        assertEquals(listOf(11L, 12L), s.children.map { it.id })
        s.toggleChild(s.children[1]); assertEquals(12L, s.child?.id)
        s.toggleChild(s.children[1]); assertNull(s.child)
        s.selectParent(s.parents[1])
        assertEquals(emptyList<CategoryModel>(), s.children)
    }

    @Test fun lateChildrenDoNotReplaceNewlySelectedParentIcons() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        val state = CategorySelectorState {
            if (it == "p1") pending.await()
            data[it].orEmpty()
        }
        state.refresh()
        val previous = launch(start = CoroutineStart.UNDISPATCHED) { state.selectParent(state.parents[0]) }
        state.selectParent(state.parents[1])
        pending.complete(Unit)
        previous.join()
        assertEquals(2L, state.parent?.id)
        assertEquals(emptyList<CategoryModel>(), state.children)
    }

    @Test fun pickParentChildAndConfirm() {
        val s = state()
        var got: Pair<Long?, Long?>? = null
        compose.setContent { TestTheme { CategorySelector(s) { p, c -> got = p?.id to c?.id } } }
        compose.onNodeWithTag(CategorySelectorTags.parent(1)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        compose.onNodeWithTag(CategorySelectorTags.child(11)).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag(CategorySelectorTags.OK).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1L to 11L, got)
    }

    @Test fun narrowSheetKeepsConfirmVisibleWhileScrollingPaintedChildren() {
        val parent = cat(1L, "p").apply { icon = "builtin:cate_icon_dining" }
        val children = (10L..30L).map { cat(it, "s$it", "p").apply { icon = "builtin:cate_icon_meal" } }
        val state = CategorySelectorState { if (it == "-1") listOf(parent) else children }
        runBlocking { state.refresh() }
        var selected: Long? = null
        compose.setContent {
            TestTheme {
                Box(Modifier.size(280.dp, 380.dp)) {
                    CategorySelector(state) { _, c -> selected = c?.id }
                }
            }
        }
        compose.onNodeWithTag(CategorySelectorTags.parent(1)).performClick()
        compose.onNodeWithTag(CategorySelectorTags.child(30)).performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag(CategorySelectorTags.OK).assertIsDisplayed().performClick()
        assertEquals(30L, selected)
    }

    @Test fun titleAndTypeToggle() {
        val s = state()
        var picked: org.ezbook.server.constant.BillType? = null
        compose.setContent {
            TestTheme {
                CategorySelector(s, title = "T", type = org.ezbook.server.constant.BillType.Expend, onTypeChange = { picked = it }) { _, _ -> }
            }
        }
        compose.onNodeWithTag(CategorySelectorTags.TITLE).assertExists()
        compose.onNodeWithTag(CategorySelectorTags.type("Income")).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(org.ezbook.server.constant.BillType.Income, picked)
    }

    @Test fun noToggleWithoutType() {
        compose.setContent { TestTheme { CategorySelector(state()) { _, _ -> } } }
        compose.onNodeWithTag(CategorySelectorTags.type("Income")).assertDoesNotExist()
    }
}

class CategoryChangedTypeTest {
    @Test fun changedTypeOnlyWhenSwitched() {
        assertEquals(org.ezbook.server.constant.BillType.Income,
            changedType(org.ezbook.server.constant.BillType.Expend, org.ezbook.server.constant.BillType.Income))
        assertNull(changedType(org.ezbook.server.constant.BillType.Expend, org.ezbook.server.constant.BillType.Expend))
    }
}
