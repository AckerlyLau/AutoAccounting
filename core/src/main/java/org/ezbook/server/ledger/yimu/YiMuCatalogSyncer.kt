package org.ezbook.server.ledger.yimu

import org.ezbook.server.log.ServerLog
import androidx.room.withTransaction
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.TagModel
import org.ezbook.server.ledger.mcp.invalidResponse

data class CatalogResult(val defaultBook: String, val books: Int, val categories: Int, val accounts: Int, val tags: Int)

class YiMuCatalogSyncer(private val client: YiMuMcpClient) {
    suspend fun sync(): CatalogResult {
        val started = System.nanoTime()
        val source = client.listBooks()
        if (source.isEmpty() || source.distinctBy { it.name }.size != source.size ||
            source.distinctBy { it.id }.size != source.size) invalidResponse()
        val books = source.map {
            BookNameModel().apply { name = it.name; remoteId = it.id; icon = it.icon }
        }
        val categories = books.flatMapIndexed { index, ledger ->
            val items = client.listCategories(ledger.name)
            val roots = items.filter { it.parentId == "-1" }.map { it.id }.toSet()
            items.mapIndexed { position, item ->
                if (item.parentId != "-1" && item.parentId !in roots) invalidResponse()
                CategoryModel().apply {
                    name = item.name
                    icon = item.icon
                    remoteBookId = ledger.remoteId
                    book = index + 1
                    remoteId = item.id
                    remoteParentId = item.parentId
                    type = if (item.type.lowercase() in listOf("income", "收入")) BillType.Income else BillType.Expend
                    sort = position
                }
            }
        }
        val accounts = client.listAccounts(includeInvestments = false).mapIndexed { index, account ->
            AssetsModel().apply {
                name = account.name
                icon = account.icon
                sort = index
                type = when (account.type.lowercase()) {
                    "credit", "credit_card", "creditcard", "信用卡" -> AssetsType.CREDIT
                    "borrower", "lent", "lend", "receivable", "借出", "应收" -> AssetsType.BORROWER
                    "creditor", "borrowed", "borrow", "payable", "借入", "应付" -> AssetsType.CREDITOR
                    else -> AssetsType.NORMAL
                }
                if (type == AssetsType.CREDIT) {
                    extras = args("credit_limit" to account.creditLimit, "bill_day" to account.billDay).toString()
                }
            }
        }
        val tags = client.listTags().map { TagModel().apply { name = it.name; group = it.group } }

        // 所有账本、账户、标签均已成功读取，才在同一事务替换本地目录。
        val db = Db.get()
        return db.withTransaction {
            val current = db.settingDao().query(Setting.DEFAULT_BOOK_NAME)?.value
            val default = source.firstOrNull { it.name == current } ?: source.firstOrNull { it.isDefault } ?: source.first()
            preserveIcons(db.categoryDao().all(), categories)
            db.bookNameDao().put(books.toTypedArray())
            db.settingDao().set(Setting.DEFAULT_BOOK_NAME, default.name)
            db.categoryDao().put(categories.toTypedArray())
            db.assetsDao().put(accounts.toTypedArray())
            db.tagDao().deleteAll()
            db.tagDao().batchInsert(tags)
            db.ledgerSyncStateDao().catalogSynced(System.currentTimeMillis())
            CatalogResult(default.name, books.size, categories.size, accounts.size, tags.size)
        }.also {
            ServerLog.i("YiMu syncCatalog books=${it.books} categories=${it.categories} accounts=${it.accounts} " +
                "tags=${it.tags} ms=${(System.nanoTime() - started) / 1_000_000}")
        }
    }

    private data class CategoryPath(val book: String, val type: BillType, val parent: String?, val name: String)

    /** 同名二级分类可能分别属于不同父类，且重拉后远端分类编号可能变化。 */
    private fun preserveIcons(previous: List<CategoryModel>, incoming: List<CategoryModel>) {
        fun CategoryModel.isRoot() = remoteParentId == "-1" || remoteParentId.isBlank()
        fun paths(rows: List<CategoryModel>): Sequence<Pair<CategoryModel, CategoryPath>> {
            val parents = rows.filter { it.isRoot() }
                .associate { Triple(it.remoteBookId, it.type, it.remoteId) to it.name }
            return rows.asSequence().mapNotNull { row ->
                val name = row.name ?: return@mapNotNull null
                val parent = if (row.isRoot()) null
                else parents[Triple(row.remoteBookId, row.type, row.remoteParentId)] ?: return@mapNotNull null
                row to CategoryPath(row.remoteBookId, row.type, parent, name)
            }
        }

        val icons = paths(previous).filterNot { (row, _) -> row.icon.isNullOrBlank() }
            .associate { (row, path) -> path to row.icon }
        if (icons.isEmpty()) return
        for ((row, path) in paths(incoming)) {
            if (row.icon.isNullOrBlank()) icons[path]?.let { row.icon = it }
        }
    }
}
