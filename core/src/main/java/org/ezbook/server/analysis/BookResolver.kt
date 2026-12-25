package org.ezbook.server.analysis

import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.settings.SettingUtils

suspend fun resolveBookByNameOrDefault(name: String): BookNameModel {
    val books = Db.get().bookNameDao().load()
    val defaultName = SettingUtils.bookName()

    if (books.isEmpty()) {
        return BookNameModel().apply { this.name = defaultName }
    }

    if (name.isNotEmpty()) {
        books.firstOrNull { it.name == name }?.let { return it }
    }

    books.firstOrNull { it.name == defaultName }?.let { return it }

    return books.first()
}
