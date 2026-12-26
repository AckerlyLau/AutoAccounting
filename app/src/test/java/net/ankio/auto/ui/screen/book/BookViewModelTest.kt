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

package net.ankio.auto.ui.screen.book

import net.ankio.auto.R
import net.ankio.auto.testing.MainDispatcherRule
import org.ezbook.server.db.model.BookNameModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

fun book(id: Long, name: String) = BookNameModel().apply { this.id = id; this.name = name }

class FakeBookRepository(vararg b: BookNameModel, override var defaultBook: String = "") : BookRepository {
    val data = b.toMutableList()
    override suspend fun list() = data.toList()
    override suspend fun delete(id: Long) { data.removeAll { it.id == id } }
}

class BookViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun defaultFirstThenIdDesc() {
        val vm = BookViewModel(FakeBookRepository(book(1, "a"), book(2, "b"), book(3, "c"), defaultBook = "a"))
        assertEquals(listOf("a", "c", "b"), vm.books.map { it.name })
    }

    @Test fun setDefaultPersistsAndResorts() {
        val repo = FakeBookRepository(book(1, "a"), book(2, "b"))
        val msgs = mutableListOf<Int>()
        val vm = BookViewModel(repo) { msgs += it }
        vm.setDefault(vm.books.last())
        assertEquals("a", repo.defaultBook)
        assertEquals("a", vm.books.first().name)
        assertEquals(listOf(R.string.set_default_book_success), msgs)
    }

    @Test fun deleteFlow() {
        val repo = FakeBookRepository(book(1, "a"), book(2, "b"))
        val vm = BookViewModel(repo)
        vm.requestDelete(vm.books.first()); vm.confirmDelete()
        assertEquals(listOf("a"), vm.books.map { it.name })
    }

    @Test fun refreshFollowsExternalDefaultAndDeletionAdvancesOrClearsIt() {
        val repo = FakeBookRepository(book(1, "a"), book(2, "b"), defaultBook = "a")
        val vm = BookViewModel(repo)
        repo.defaultBook = "b"
        vm.refresh()
        assertEquals("b", vm.defaultBook)
        vm.requestDelete(vm.books.first()); vm.confirmDelete()
        assertEquals("a", repo.defaultBook)
        vm.requestDelete(vm.books.single()); vm.confirmDelete()
        assertEquals("", repo.defaultBook)
        assertEquals("", vm.defaultBook)
    }

    @Test fun deletedDefaultCannotReappearWhenAnOlderReadFinishes() {
        val barrier = kotlinx.coroutines.CompletableDeferred<Unit>()
        val rows = mutableListOf(book(1, "a"), book(2, "b"))
        var delayNext = false
        val repo = object : BookRepository {
            override var defaultBook = "a"
            override suspend fun list(): List<BookNameModel> {
                val snapshot = rows.toList()
                if (delayNext) {
                    delayNext = false
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { barrier.await() }
                }
                return snapshot
            }
            override suspend fun delete(id: Long) { rows.removeAll { it.id == id } }
        }
        val vm = BookViewModel(repo)
        delayNext = true
        vm.refresh()
        vm.requestDelete(vm.books.first())
        vm.confirmDelete()
        assertEquals("b", vm.defaultBook)
        barrier.complete(Unit)
        assertEquals(listOf("b"), vm.books.map { it.name })
        assertEquals("b", repo.defaultBook)
    }
}
