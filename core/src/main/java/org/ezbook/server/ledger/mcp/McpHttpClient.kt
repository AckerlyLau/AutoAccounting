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
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class McpHttpClient(
    endpoint: String = DEFAULT_ENDPOINT,
    private val token: String,
    loopbackOnly: Boolean = true,
) {
    companion object {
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

        private val transport = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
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
    private val ids = AtomicLong()
    private val handshake = Mutex()
    @Volatile private var session: String? = null
    @Volatile private var version: String? = null
    @Volatile private var initialization: JsonObject? = null

    internal fun redact(value: String): String {
        val masked = value.replace(Regex("(?i)Bearer\\s+[^\\s\"',}]+"), "Bearer ***")
        return if (token.isNotBlank()) masked.replace(token, "***") else masked
    }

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
        val result = rpc("initialize", params)
        version = result.get("protocolVersion")?.takeIf { it.isJsonPrimitive }?.asString
            ?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) } ?: McpJsonRpc.VERSION
        rpc("notifications/initialized", notification = true)
        initialization = result
        result
    }

    suspend fun ping() {
        initialize()
        rpc("ping")
    }

    suspend fun listTools(): List<McpToolInfo> {
        initialize()
        val tools = mutableListOf<McpToolInfo>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val result = rpc("tools/list", JsonObject().apply { cursor?.let { addProperty("cursor", it) } })
            val entries = result["tools"]?.takeIf { it.isJsonArray }?.asJsonArray ?: invalidResponse()
            for (element in entries) {
                val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: invalidResponse()
                val name = obj["name"]?.takeIf { it.isJsonPrimitive }?.asString ?: invalidResponse()
                tools.add(McpToolInfo(name, obj["description"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    obj["inputSchema"]?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()))
            }
            cursor = result["nextCursor"]?.takeIf { it.isJsonPrimitive }?.asString?.ifBlank { null }
            if (cursor != null && (!seen.add(cursor) || seen.size > 100)) invalidResponse()
        } while (cursor != null)
        return tools
    }

    suspend fun callTool(name: String, arguments: JsonObject = JsonObject()): JsonElement =
        callChecked(name, arguments)

    internal suspend fun callChecked(
        name: String,
        arguments: JsonObject,
        beforeSend: (suspend () -> Unit)? = null,
        validate: (JsonObject) -> Unit = {},
    ): JsonElement {
        initialize()
        beforeSend?.invoke()
        val result = rpc("tools/call", JsonObject().apply {
            addProperty("name", name)
            add("arguments", arguments)
        })
        return try { McpJsonRpc.toolData(result, validate) }
        catch (e: McpException) { throw e }
        catch (_: Exception) { invalidResponse() }
    }

    private suspend fun rpc(method: String, params: JsonObject? = null, notification: Boolean = false): JsonObject {
        if (token.isEmpty() || token.any { it.code !in 33..126 }) {
            throw McpException(McpException.Kind.AUTH, "请检查 MCP 令牌")
        }
        val id = if (notification) null else ids.incrementAndGet()
        val body = McpJsonRpc.request(method, id, params).toString().toByteArray().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(url).post(body)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json, text/event-stream")
            .apply {
                session?.let { header("Mcp-Session-Id", it) }
                version?.let { header("MCP-Protocol-Version", it) }
            }.build()
        return suspendCancellableCoroutine { continuation ->
            val call = transport.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(unreachable())
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { readResult(it, id) }
                    } catch (e: Exception) {
                        continuation.resumeWithException(when (e) {
                            is CancellationException, is McpException -> e
                            is IOException -> unreachable()
                            else -> McpException(McpException.Kind.PROTOCOL, "MCP 响应格式无效")
                        })
                        return
                    }
                    continuation.resume(result)
                }
            })
        }
    }

    private fun unreachable() = McpException(McpException.Kind.CONNECTION, "一木本地 MCP 连接失败或超时")

    private fun readResult(response: Response, id: Long?): JsonObject {
        if (!response.isSuccessful) {
            // 一木重启后会话失效。只让下次操作重新握手，避免重放本次写入。
            if (response.code == 404 && session != null) {
                session = null
                version = null
                initialization = null
            }
            val kind = when (response.code) {
                401, 403 -> McpException.Kind.AUTH
                in 500..599, 408 -> McpException.Kind.CONNECTION
                else -> McpException.Kind.PROTOCOL
            }
            throw McpException(kind, "MCP HTTP ${response.code}", response.code)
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
                if (message["id"]?.asString == id.toString()) return McpJsonRpc.result(message, id)
            }
            invalidResponse()
        }
        if (source.request(8L * 1024 * 1024 + 1)) invalidResponse()
        return McpJsonRpc.result(McpJsonRpc.parse(body.string()), id)
    }
}

private val SSE_PREFIX = okio.ByteString.of(100, 97, 116, 97, 58)
