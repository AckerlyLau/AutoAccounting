package org.ezbook.server.analysis

import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.settings.SettingUtils

/** 识账与试跑共用同一解析顺序。账本目录按 DAO 顺序传入，真实同名账本优先于默认设置。 */
internal fun resolveBookName(name: String, books: Set<String>, defaultName: String): String = when {
    name.isNotEmpty() && name in books -> name
    defaultName in books -> defaultName
    else -> books.firstOrNull() ?: defaultName
}

suspend fun resolveBookByNameOrDefault(name: String): BookNameModel {
    val books = Db.get().bookNameDao().load().associateBy { it.name }
    val resolved = resolveBookName(name, books.keys, SettingUtils.bookName())
    return books[resolved] ?: BookNameModel().apply { this.name = resolved }
}
