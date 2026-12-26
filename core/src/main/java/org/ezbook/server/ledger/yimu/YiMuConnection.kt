package org.ezbook.server.ledger.yimu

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

    private fun YiMuMcpConfig.sameConnection(other: YiMuMcpConfig) =
        endpoint == other.endpoint && token == other.token && loopbackOnly == other.loopbackOnly

    @Synchronized
    fun client(config: YiMuMcpConfig): YiMuMcpClient {
        if (!config.enabled) throw McpException(McpException.Kind.CONNECTION, "一木 MCP 未启用")
        current?.takeIf { it.first.sameConnection(config) }?.let { return it.second }
        return YiMuMcpClient(config).also { current = config to it }
    }

    /** 双向模式取决于配置，不能随连接状态、探测缓存或静默提交选项改变主存储。 */
    fun capabilities(config: YiMuMcpConfig) = LedgerCapabilities(
        supportsCatalogSync = config.enabled,
        supportsBillQuery = config.enabled,
        supportsSilentWrite = config.enabled,
        supportsRefundUpdate = config.enabled,
        supportsUriFallback = config.fallbackUri || !config.silentWrite,
    )
}
