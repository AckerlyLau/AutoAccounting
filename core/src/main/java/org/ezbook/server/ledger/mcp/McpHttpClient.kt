package org.ezbook.server.ledger.mcp

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import org.ezbook.server.log.ServerLog
import org.ezbook.server.log.containsSensitiveText
import java.io.IOException
import javax.net.SocketFactory
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class McpHttpClient private constructor(
    endpoint: String,
    private val token: String,
    loopbackOnly: Boolean,
    private val calls: Call.Factory,
) {
    constructor(endpoint: String = DEFAULT_ENDPOINT, token: String, loopbackOnly: Boolean = true) :
        this(endpoint, token, loopbackOnly, transport)

    @androidx.annotation.VisibleForTesting
    internal constructor(endpoint: String, token: String, sockets: SocketFactory) :
        this(endpoint, token, true, transport.newBuilder().socketFactory(sockets).build())

    companion object {
        private val credential = Regex(
            """(?i)\b(?:bearer\s+|(?:authorization|access_token|api_key|token)\s*["']?\s*[:=])"""
        )

        internal fun redactCredential(value: String, token: String): String =
            redactCredential(value, org.ezbook.server.log.credentialForms(token))

        private fun redactCredential(value: String, forms: Set<String>): String {
            val sensitive = containsSensitiveText(value) { text ->
                credential.containsMatchIn(text) || forms.any { it in text }
            }
            return if (sensitive) "***" else value
        }

        const val DEFAULT_ENDPOINT = "http://127.0.0.1:8067/mcp"

        fun isPrivateIpv4(host: String): Boolean {
            val parts = host.split('.').map { it.toIntOrNull() ?: return false }
            if (parts.size != 4 || parts.any { it !in 0..255 } || parts.joinToString(".") != host) return false
            return parts[0] == 10 || (parts[0] == 192 && parts[1] == 168) ||
                (parts[0] == 172 && parts[1] in 16..31)
        }

        private fun reject(): Nothing = throw SecurityException("MCP 地址不符合本机或局域网访问限制")

        fun validateEndpoint(endpoint: String, loopbackOnly: Boolean = true): HttpUrl {
            val uri = try { URI(endpoint) } catch (_: Exception) { reject() }
            if (uri.scheme?.lowercase() !in listOf("http", "https") || uri.rawUserInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null || uri.rawAuthority?.contains('@') == true
            ) reject()
            val host = uri.host?.lowercase()?.removeSurrounding("[", "]") ?: reject()
            if (host !in setOf("127.0.0.1", "localhost", "::1") &&
                (loopbackOnly || !isPrivateIpv4(host))) reject()
            val parsed = endpoint.toHttpUrlOrNull() ?: reject()
            if (parsed.host != host) reject()
            return parsed
        }

        // 工具名也可能来自未受信任的配置。日志仅允许本客户端已知的固定名称。
        private val WRITES = setOf("add_bill", "add_bills", "add_transfer", "update_bill",
            "set_bill_tags", "delete_bill", "undo_write")
        private val loggableTools = setOf(
            "list_books", "list_categories", "list_accounts", "list_tags",
            "query_bills", "query_account_flow", "list_debts", "list_reimbursements", "list_investments",
            "query_investment_records", "get_overview", "get_category_stats", "get_time_stats", "get_tag_stats",
            "get_budget", "compare_periods", "get_upcoming", "add_bill", "add_bills", "add_transfer", "update_bill",
            "set_bill_tags", "delete_bill", "list_write_log", "undo_write",
        )

        private val transport = OkHttpClient.Builder()
            .eventListenerFactory { it.request().tag(McpAttempt::class.java) ?: EventListener.NONE }
            .proxy(Proxy.NO_PROXY)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .dns(object : Dns {
                override fun lookup(hostname: String) =
                    if (hostname == "localhost") listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                    else Dns.SYSTEM.lookup(hostname)
            })
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(19, TimeUnit.SECONDS)
            .build()
    }

    private val url = validateEndpoint(endpoint, loopbackOnly)
    // 持久化能力仅与相同连接身份共用，不保存地址或令牌。
    internal val connectionId = java.security.MessageDigest.getInstance("SHA-256")
        .digest("$url\u0000$token\u0000$loopbackOnly".toByteArray()).joinToString("") { "%02x".format(it) }
    private val ids = AtomicLong()
    private val handshake = Mutex()
    @Volatile private var session: String? = null
    @Volatile private var version: String? = null
    @Volatile private var initialization: JsonObject? = null

    private val credentials = org.ezbook.server.log.credentialForms(token)
    internal fun redact(value: String): String = redactCredential(value, credentials)

    // 先脱敏后序列化，避免 JSON 转义让含引号或反斜线的凭证漏过替换。
    internal fun auditJson(value: JsonElement?): String {
        fun mask(node: JsonElement): JsonElement = when {
            node.isJsonObject -> JsonObject().apply {
                for ((key, field) in node.asJsonObject.entrySet()) {
                    if (key.lowercase() in setOf("authorization", "token", "access_token", "api_key")) {
                        addProperty(key, "***")
                    } else add(redact(key), mask(field))
                }
            }
            node.isJsonArray -> JsonArray().apply { node.asJsonArray.forEach { add(mask(it)) } }
            node.isJsonPrimitive && node.asJsonPrimitive.isString -> JsonPrimitive(redact(node.asString))
            else -> node
        }
        return value?.let { mask(it).toString() }.orEmpty()
    }

    suspend fun initialize(): JsonObject = handshake.withLock {
        initialization?.let { return@withLock it }
        val params = JsonObject().apply {
            addProperty("protocolVersion", McpJsonRpc.VERSION)
            add("capabilities", JsonObject())
            add("clientInfo", JsonObject().apply {
                addProperty("name", "AutoAccounting")
                addProperty("version", "1.0")
            })
        }
        session = null
        version = null
        val result = rpc("initialize", params) { it }
        version = result.get("protocolVersion")?.takeIf { it.isJsonPrimitive }?.asString
            ?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) } ?: McpJsonRpc.VERSION
        rpc("notifications/initialized", notification = true) { Unit }
        initialization = result
        result
    }

    // 只有确定只读的 RPC 才能在服务重启后重放。旧请求的迟到 404 不得清掉新握手。
    private suspend fun <T> sessionCall(replay: Boolean, block: suspend () -> T): T {
        var mayRetry = replay
        while (true) {
            val ready = initialize()
            try {
                return block()
            } catch (e: McpException) {
                if (e.httpCode != 404 || session == null) throw e
                handshake.withLock {
                    if (initialization === ready) {
                        initialization = null
                        version = null
                        session = null
                    }
                }
                if (!mayRetry) throw e
                mayRetry = false
            }
        }
    }

    suspend fun ping() = sessionCall(true) {
        rpc("ping") { Unit }
    }

    suspend fun listTools(): List<McpToolInfo> = sessionCall(true) {
        val tools = mutableListOf<McpToolInfo>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val params = JsonObject().apply { cursor?.let { addProperty("cursor", it) } }
            cursor = rpc("tools/list", params) { result ->
                val entries = result["tools"]?.takeIf { it.isJsonArray }?.asJsonArray ?: invalidResponse()
                for (element in entries) {
                    val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: invalidResponse()
                    val name = obj["name"]?.takeIf { it.isJsonPrimitive }?.asString ?: invalidResponse()
                    tools.add(McpToolInfo(name, obj["description"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                        obj["inputSchema"]?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()))
                }
                val next = result["nextCursor"]?.takeIf { it.isJsonPrimitive }?.asString?.ifBlank { null }
                if (next != null && (!seen.add(next) || seen.size > 100)) invalidResponse()
                next
            }
        } while (cursor != null)
        tools
    }

    suspend fun callTool(name: String, arguments: JsonObject = JsonObject()): JsonElement =
        callChecked(name, arguments)

    internal suspend fun callChecked(
        name: String,
        arguments: JsonObject,
        beforeSend: (suspend () -> Unit)? = null,
        inspectEnvelope: ((JsonObject) -> Unit)? = null,
        verifyTarget: ((JsonObject) -> Unit)? = null,
    ): JsonElement {
        val params = JsonObject().apply {
            addProperty("name", name)
            add("arguments", arguments)
        }
        if (name in WRITES && (beforeSend == null || verifyTarget == null)) {
            throw McpException(McpException.Kind.AUDIT, "一木写入必须通过审计服务")
        }
        val readOnly = name in loggableTools && name !in WRITES
        return sessionCall(readOnly) {
            beforeSend?.invoke()
            rpc("tools/call", params, tool = name, verifyTarget = verifyTarget) {
                McpJsonRpc.toolData(it, inspectEnvelope)
            }
        }
    }

    /** 先校验 RPC 和工具业务回执，避免把 HTTP 200 的拒绝响应误记为成功。 */
    private suspend fun <T> rpc(
        method: String, params: JsonObject? = null, notification: Boolean = false,
        tool: String? = null, verifyTarget: ((JsonObject) -> Unit)? = null, decode: (JsonObject) -> T,
    ): T {
        val attempt = McpAttempt()
        val started = System.nanoTime()
        fun summary(): String = buildString {
            append("MCP method=$method")
            if (tool != null) append(" tool=").append(if (tool in loggableTools) tool else "unknown")
            append(" ms=").append(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            attempt.httpCode?.let { append(" httpCode=$it") }
        }
        val value = try {
            val id = if (notification) null else ids.incrementAndGet()
            val envelope = exchange(method, params, id, attempt)
            decode(if (id == null) envelope else McpJsonRpc.result(envelope, id, verifyTarget))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = e as? McpException ?: McpException(McpException.Kind.PROTOCOL, "MCP 响应格式无效")
            ServerLog.w(redact("${summary()} reason=${failure.reason}"))
            // 初始化、会话和工具目录的错误不能作为账单已删除的凭据。
            if (method != "tools/call" && failure.kind == McpException.Kind.TOOL) {
                throw McpException(McpException.Kind.PROTOCOL, "一木 MCP 协议请求失败", failure.code)
            }
            // 即使握手自身已发包，这时还没有发出任何业务工具请求。
            if ((method == "initialize" || method == "notifications/initialized") && failure.unavailable) {
                throw McpException(failure.kind, "一木 MCP 握手失败", failure.code,
                    failure.httpCode, failure.ioFailure, safeToFallback = true)
            }
            throw failure
        }
        if (!notification) ServerLog.i(redact("${summary()} ok"))
        return value
    }

    private suspend fun exchange(
        method: String, params: JsonObject?, id: Long?, attempt: McpAttempt,
    ): JsonObject {
        if (token.isEmpty() || token.any { it.code !in 33..126 }) {
            throw McpException(McpException.Kind.AUTH, "请检查 MCP 令牌")
        }
        val bytes = McpJsonRpc.request(method, id, params).toString().toByteArray()
        // 禁止 OkHttp 跟随 503 + Retry-After: 0 重发非幂等 POST。
        val body = object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
        }
        val request = Request.Builder().url(url).post(body).tag(McpAttempt::class.java, attempt)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json, text/event-stream")
            .apply {
                session?.let { header("Mcp-Session-Id", it) }
                version?.let { header("MCP-Protocol-Version", it) }
            }.build()
        return suspendCancellableCoroutine { continuation ->
            val call = calls.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(attempt.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    attempt.httpCode = response.code
                    val result = try {
                        response.use { readResult(it, id) }
                    } catch (e: Exception) {
                        continuation.resumeWithException(when (e) {
                            is CancellationException, is McpException -> e
                            is IOException -> attempt.failure(e)
                            else -> McpException(McpException.Kind.PROTOCOL, "MCP 响应格式无效")
                        })
                        return
                    }
                    continuation.resume(result)
                }
            })
        }
    }

    private fun readResult(response: Response, id: Long?): JsonObject {
        if (!response.isSuccessful) {
            val kind = when (response.code) {
                401, 403 -> McpException.Kind.AUTH
                in 500..599, 408 -> McpException.Kind.CONNECTION
                else -> McpException.Kind.PROTOCOL
            }
            throw McpException(kind, "MCP HTTP ${response.code}", response.code, httpCode = response.code)
        }
        response.header("Mcp-Session-Id")?.takeIf { it.isNotEmpty() && it.all { c -> c.code in 33..126 } }
            ?.let { session = it }
        if (id == null) return JsonObject()
        val body = response.body ?: invalidResponse()
        val source = body.source()
        if (body.contentType()?.subtype == "event-stream" || source.rangeEquals(0, SSE_PREFIX)) {
            while (!source.exhausted()) {
                val limit = 8L * 1024 * 1024
                if (source.indexOf('\n'.code.toByte(), 0L, limit) < 0 && source.buffer.size >= limit) invalidResponse()
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val message = McpJsonRpc.parse(data)
                if (message["id"]?.asString == id.toString()) return message
            }
            invalidResponse()
        }
        if (source.request(8L * 1024 * 1024 + 1)) invalidResponse()
        return McpJsonRpc.parse(body.string())
    }
}

private val SSE_PREFIX = okio.ByteString.of(100, 97, 116, 97, 58)
