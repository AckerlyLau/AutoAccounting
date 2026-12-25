package org.ezbook.server.ledger.yimu

import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.mcp.McpException

/** 仅复用同一地址和凭证的握手状态。切换配置后重新协商，禁止向新端点发送旧会话。 */
internal object YiMuConnection {
    private var current: Pair<YiMuMcpConfig, YiMuMcpClient>? = null

    @Synchronized
    fun client(config: YiMuMcpConfig, reconnect: Boolean = false): YiMuMcpClient {
        if (!config.enabled) throw McpException(McpException.Kind.CONNECTION, "一木 MCP 未启用")
        if (!reconnect) current?.takeIf { it.first == config }?.let { return it.second }
        return YiMuMcpClient(config).also { current = config to it }
    }

    @Synchronized
    fun capabilities(config: YiMuMcpConfig): LedgerCapabilities {
        val caps = if (config.enabled) current?.takeIf { it.first == config }?.second?.capabilities else null
        return (caps ?: LedgerCapabilities()).copy(
            supportsSilentWrite = config.silentWrite && caps?.supportsSilentWrite == true,
            supportsUriFallback = config.fallbackUri || !config.silentWrite,
        )
    }
}
