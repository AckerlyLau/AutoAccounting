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

package net.ankio.auto.ui.screen.asset

import net.ankio.auto.R
import net.ankio.auto.testing.MainDispatcherRule
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.db.model.AssetsModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

fun asset(id: Long, name: String, type: AssetsType = AssetsType.NORMAL, sort: Int = 0) =
    AssetsModel().apply { this.id = id; this.name = name; this.type = type; this.sort = sort }

class FakeAssetRepository(vararg a: AssetsModel) : AssetRepository {
    val data = a.toMutableList()
    val saved = mutableListOf<Pair<Long, Int>>()
    override suspend fun list() = data.toList()
    override suspend fun save(asset: AssetsModel) { saved += asset.id to asset.sort }
    override suspend fun delete(id: Long) { data.removeAll { it.id == id } }
}

class AssetViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun arrangeAndFilter() {
        val all = listOf(asset(1, "c", AssetsType.CREDIT, 0), asset(2, "b", sort = 1), asset(3, "a", sort = 0))
        assertEquals(listOf(3L, 2L, 1L), arrangeAssets(all, null).map { it.id })
        assertEquals(listOf(1L), arrangeAssets(all, AssetsType.CREDIT).map { it.id })
        assertFalse(canMove(arrangeAssets(all, null), 1, 2))
        assertTrue(canMove(arrangeAssets(all, null), 0, 1))
    }

    @Test fun moveRewritesSortOfSameType() {
        val repo = FakeAssetRepository(asset(1, "a", sort = 0), asset(2, "b", sort = 1), asset(3, "c", AssetsType.CREDIT))
        val vm = AssetViewModel(repo).apply { reload() }
        vm.move(1, 1) // 跨类型，忽略
        assertTrue(repo.saved.isEmpty())
        vm.move(1, -1)
        assertEquals(listOf(2L, 1L, 3L), vm.items.map { it.id })
        assertEquals(listOf(2L to 0, 1L to 1), repo.saved)
    }

    @Test fun cancellingOldReloadAndRejectingDeletePreserveTheActiveGroup() {
        val initial = kotlinx.coroutines.CompletableDeferred<Unit>()
        val notices = mutableListOf<Int>()
        var calls = 0
        val repo = object : AssetRepository {
            override suspend fun list(): List<AssetsModel> {
                if (calls++ == 0) initial.await()
                return listOf(asset(2, "debit"), asset(1, "credit", AssetsType.CREDIT))
            }
            override suspend fun save(asset: AssetsModel) = Unit
            override suspend fun delete(id: Long) = error("delete rejected")
        }
        val vm = AssetViewModel(repo, notices::add)
        vm.reload()
        vm.filter(AssetsType.CREDIT)
        assertEquals(2, calls)
        vm.requestDelete(vm.items.single())
        vm.confirmDelete()
        assertEquals(listOf(R.string.update_error), notices)
        assertEquals(listOf(1L), vm.items.map { it.id })
        assertEquals(null, vm.pendingDelete)
        initial.complete(Unit)
    }

    @Test fun deleteNotifies() {
        val msgs = mutableListOf<Int>()
        val vm = AssetViewModel(FakeAssetRepository(asset(1, "a")), msgs::add).apply { reload() }
        vm.requestDelete(vm.items[0]); vm.confirmDelete()
        assertTrue(vm.items.isEmpty())
        assertEquals(listOf(R.string.delete_asset_success), msgs)
        vm.filter(AssetsType.CREDITOR)
        assertEquals(AssetsType.CREDITOR, vm.type)
    }

    @Test fun serializedMovesSnapshotSparsePriorities() {
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        val order = mutableListOf<Pair<Long, Int>>()
        val repo = object : AssetRepository {
            override suspend fun list() = listOf(
                asset(1, "a", sort = 20), asset(2, "b", sort = 30), asset(3, "c", sort = 70)
            )
            override suspend fun delete(id: Long) = Unit
            override suspend fun save(asset: AssetsModel) {
                if (asset.id == 2L) first.await()
                order += asset.id to asset.sort
            }
        }
        val vm = AssetViewModel(repo)
        vm.reload()
        vm.move(0, 1); vm.move(1, 1)
        assertTrue(order.isEmpty())
        first.complete(Unit)
        assertEquals(listOf(2L to 20, 1L to 30, 3L to 30, 1L to 70), order)
    }
}
