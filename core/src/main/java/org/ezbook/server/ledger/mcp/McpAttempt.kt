package org.ezbook.server.ledger.mcp

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import org.ezbook.server.ledger.mcp.McpException.IoFailure
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException

/** 一次 RPC 独享一个监听器。仅跟踪阶段和状态码，不保留地址、异常文本或响应。 */
internal class McpAttempt : EventListener() {
    private enum class Phase { START, CONNECT, WRITE, READ }
    @Volatile private var phase = Phase.START
    @Volatile var httpCode: Int? = null

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        phase = Phase.CONNECT
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        phase = Phase.WRITE
    }

    override fun requestBodyEnd(call: Call, byteCount: Long) {
        phase = Phase.READ
    }

    fun failure(error: IOException): McpException {
        val failure = when (error) {
            is SocketTimeoutException -> when (phase) {
                Phase.CONNECT -> IoFailure.CONNECT_TIMEOUT
                Phase.READ -> IoFailure.READ_TIMEOUT
                else -> IoFailure.TIMEOUT
            }
            is InterruptedIOException -> IoFailure.TIMEOUT
            is ConnectException -> IoFailure.CONNECTION_REFUSED
            else -> IoFailure.IO_ERROR
        }
        val beforeWrite = phase == Phase.START || phase == Phase.CONNECT
        return McpException(McpException.Kind.CONNECTION, "一木本地 MCP 连接失败或超时",
            ioFailure = failure, safeToFallback = beforeWrite &&
                (failure == IoFailure.CONNECT_TIMEOUT || failure == IoFailure.CONNECTION_REFUSED))
    }
}
