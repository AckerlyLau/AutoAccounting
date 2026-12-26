package org.ezbook.server.ledger.yimu

import org.ezbook.server.db.Db
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.mcp.McpException

/** 仅复用同一地址和凭证的握手状态。切换配置后重新协商，禁止向新端点发送旧会话。 */
internal object YiMuConnection {
    private var current: Pair<YiMuMcpConfig, YiMuMcpClient>? = null

    @Synchronized fun resetForTest() {
        current = null
        YiMuSelfWrites.reset()
        YiMuReviewPipeline.onPending = null
    }

    @Synchronized fun install(config: YiMuMcpConfig, client: YiMuMcpClient) {
        current = config to client
    }

    private fun YiMuMcpConfig.sameConnection(other: YiMuMcpConfig) =
        endpoint == other.endpoint && token == other.token && loopbackOnly == other.loopbackOnly

    @Synchronized
    fun client(config: YiMuMcpConfig, reconnect: Boolean = false): YiMuMcpClient {
        if (!config.enabled) throw McpException(McpException.Kind.CONNECTION, "一木 MCP 未启用")
        if (!reconnect) current?.takeIf { it.first.sameConnection(config) }?.let { return it.second }
        return YiMuMcpClient(config).also { current = config to it }
    }

    /** UI 在 IO 线程读取。不能拿着连接锁等待 Room，避免与同步事务反向等待。 */
    fun capabilities(config: YiMuMcpConfig): LedgerCapabilities {
        val caps = if (!config.enabled) null else runCatching {
            val client = client(config)
            client.capabilities ?: Db.currentOrNull()?.ledgerSyncStateDao()?.cachedCapabilities()
                ?.let(client::restoreCapabilities)
        }.getOrNull()
        return (caps ?: LedgerCapabilities()).copy(
            supportsSilentWrite = config.silentWrite && caps?.supportsSilentWrite == true,
            supportsUriFallback = config.fallbackUri || !config.silentWrite,
        )
    }
}
