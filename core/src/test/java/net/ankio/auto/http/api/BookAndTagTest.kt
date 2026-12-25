package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.constant.*
import org.ezbook.server.db.model.*
import org.junit.Assert.*
import org.junit.Test

class BookAndTagTest : CoreTestBase() {
    @Test fun generatedIdFallbackAndDeletion() = runBlocking<Unit> {
        BookNameAPI.add(BookNameModel().apply { name = "旅行"; remoteId = "travel"; id = 99 })
        val book = BookNameAPI.list().single()
        assertTrue(book.id > 0 && book.id != 99L)
        assertEquals("旅行", book.name)
        BookNameAPI.update(book.apply { name = "出差"; icon = "x" })
        assertEquals("出差", BookNameAPI.getBook("出差").name)
        assertEquals("出差", BookNameAPI.getBook("nope").name)
        assertEquals("出差", BookNameAPI.getDefaultBook().name)
        BookNameAPI.delete(book.id)
        assertEquals("默认账本", BookNameAPI.list().single().name)
    }

    @Test fun replaceAllAndStoreHash() = runBlocking<Unit> {
        fun book(n: String) = BookNameModel().apply { name = n; remoteId = n.lowercase() }
        BookNameAPI.put(arrayListOf(book("A"), book("B")), "abc")
        assertEquals(listOf("A", "B"), BookNameAPI.list().map { it.name }.sorted())
        assertEquals("abc", SettingAPI.get(Setting.HASH_BOOK, ""))
        BookNameAPI.put(arrayListOf(book("C")), "def")
        assertEquals("C", BookNameAPI.list().single().name)
    }

    @Test fun tagNameUniqueness() = runBlocking<Unit> {
        val tag = TagModel().apply { name = "出差"; group = "g" }
        val id = TagAPI.put(tag)["data"].asLong
        assertEquals(400, TagAPI.put(tag)["code"].asInt)
        assertFalse(TagAPI.checkNameAvailable("出差"))
        assertTrue(TagAPI.checkNameAvailable("出差", id))
        TagAPI.put(TagModel().apply { this.id = id; name = "报销" })
        assertEquals("报销", TagAPI.getById(id)!!.name)
        assertEquals(1, TagAPI.count())
        TagAPI.remove(id)
        assertEquals(0, TagAPI.count())
    }

    @Test fun batchPagingAndSearch() = runBlocking<Unit> {
        assertEquals(400, TagAPI.batchInsert(emptyList())["code"].asInt)
        val tags = (1..15).map { TagModel().apply { id = it.toLong(); name = "标签$it" } }
        val result = TagAPI.batchInsert(tags, "x")
        assertEquals(15, result["count"].asInt)
        assertEquals(15, result["insertedIds"].asJsonArray.size())
        assertEquals("x", SettingAPI.get(Setting.HASH_TAG, ""))
        assertEquals(15, TagAPI.list(1, 0).size)
        assertEquals(10, TagAPI.list(1, 10).size)
        assertEquals(5, TagAPI.list(2, 10).size)
        assertEquals(7, TagAPI.list(1, 20, "1").size)
    }
}
