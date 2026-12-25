package net.ankio.auto.http.api

import kotlinx.coroutines.CancellationException
import org.ezbook.server.db.Db
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.McpAuditService
import org.ezbook.server.ledger.yimu.YiMuCatalogSyncer
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuFileImporter
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuMcpConfigParser
import java.io.InputStream

object YiMuMcpAPI {
    fun parseConfig(text: String) = YiMuMcpConfigParser.parse(text)

    suspend fun probe(config: YiMuMcpConfig): LedgerCapabilities = call(config, reconnect = true) {
        it.ping()
        it.probeCapabilities()
    }

    suspend fun syncCatalog(config: YiMuMcpConfig) = call(config) { YiMuCatalogSyncer(it).sync() }
    suspend fun queryBills(config: YiMuMcpConfig, query: BillQuery) = call(config) { it.queryAllBills(query) }
    suspend fun importFile(input: InputStream) = YiMuFileImporter.importFile(input)
    suspend fun audits(page: Int = 1, pageSize: Int = 50) = McpAuditService.list(page, pageSize)
    suspend fun undo(config: YiMuMcpConfig, id: String) = undo(config, listOf(id))
    suspend fun undo(config: YiMuMcpConfig, ids: List<String>) = call(config) { McpAuditService(it).undo(ids) }

    private suspend fun <T> call(
        config: YiMuMcpConfig, reconnect: Boolean = false, action: suspend (YiMuMcpClient) -> T,
    ): T = try {
        action(YiMuConnection.client(config, reconnect))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val safe = when (e) {
            is McpException -> e
            is SecurityException -> McpException(McpException.Kind.AUTH, "请检查一木 MCP 地址及回环限制")
            else -> McpException(McpException.Kind.PROTOCOL, "一木 MCP 操作失败，请检查配置和数据")
        }
        Db.get().ledgerSyncStateDao().recordFailure(safe.message.orEmpty(), System.currentTimeMillis())
        throw safe
    }
}
