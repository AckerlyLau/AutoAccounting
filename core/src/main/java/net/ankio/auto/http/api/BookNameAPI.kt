/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package net.ankio.auto.http.api

import androidx.room.withTransaction
import org.ezbook.server.analysis.resolveBookByNameOrDefault
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BookNameModel

object BookNameAPI {
    suspend fun list(ensureDefault: Boolean = true): List<BookNameModel> = coreCall(emptyList()) {
        val db = Db.get()
        db.withTransaction {
            val dao = db.bookNameDao()
            // 管理页需要看到删除末本后的实际空目录。
            if (!ensureDefault) return@withTransaction dao.load()
            dao.load().ifEmpty {
                val defaultName = SettingUtils.bookName()
                dao.insertOrReplace(BookNameModel().apply { name = defaultName })
                dao.load()
            }
        }
    }

    suspend fun getBook(bookName: String): BookNameModel =
        coreCall(BookNameModel().apply { name = bookName.ifEmpty { DefaultData.DEFAULT_BOOK_NAME } }) {
            resolveBookByNameOrDefault(bookName)
        }

    suspend fun getDefaultBook(): BookNameModel = getBook("")

    suspend fun put(bookList: ArrayList<BookNameModel>, md5: String) = coreCall(Unit) {
        Db.get().bookNameDao().put(bookList.toTypedArray())
        SettingAPI.set(Setting.HASH_BOOK, md5)
    }

    suspend fun add(book: BookNameModel) = coreCall(Unit) {
        Db.get().bookNameDao().insertOrReplace(BookNameModel().apply {
            remoteId = book.remoteId
            name = book.name
            icon = book.icon
        })
        Unit
    }

    suspend fun update(book: BookNameModel) = coreCall(Unit) {
        Db.get().bookNameDao().insertOrReplace(book)
        Unit
    }

    suspend fun delete(bookId: Long) = coreCall(Unit) { Db.get().bookNameDao().delete(bookId) }
}
