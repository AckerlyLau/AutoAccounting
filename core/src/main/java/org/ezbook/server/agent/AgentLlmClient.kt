package org.ezbook.server.agent

import com.google.gson.JsonParser
import com.google.gson.JsonStreamParser
import okio.BufferedSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Dns
import java.net.InetAddress
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface AgentDelta {
    data class Thinking(val text: String) : AgentDelta
    data class Text(val text: String) : AgentDelta
    data object Finished : AgentDelta
}

internal class AgentFailure(val code: String) : IOException(code)

/** 本地测试端与一木一样显式走 IPv4。避免首个 IPv6 地址失败且 POST 禁止重试。 */
internal class AgentDns(private val system: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String) = if (hostname.equals("localhost", ignoreCase = true))
        listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) else system.lookup(hostname)
}

class AgentLlmClient(
    val profile: AgentProfile,
    internal val capabilities: AgentCapabilities = AgentCapabilities(),
) {
    private companion object {
        val http = OkHttpClient.Builder()
            .dns(AgentDns())
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).build()
    }

    /** 探测只让模型返回一个无参数工具请求；不执行工具、不发送任何真实目录。 */
    suspend fun probe(): Boolean {
        val messages = listOf(Turn("user", "Call list_catalog with empty arguments now."))
        val reply = ModelReply(profile.thinking)
        val supported = try {
            stream(messages, true, reply).collect {}
            reply.calls.any { it.name == "list_catalog" }
        } catch (e: AgentFailure) {
            if (e.code != "tools_unsupported") throw e
            stream(messages, false, ModelReply(profile.thinking)).collect {}
            false
        }
        capabilities.record(profile, supported)
        return supported
    }

    fun stream(prompt: String, native: Boolean = profile.mode != "react"): Flow<AgentDelta> =
        stream(listOf(Turn("user", prompt)), native, ModelReply(profile.thinking))

    internal fun stream(turns: List<Turn>, native: Boolean, reply: ModelReply): Flow<AgentDelta> = channelFlow {
        val request = try {
            Request.Builder().url(profile.url())
                .header("Accept", "text/event-stream, application/json")
                .apply {
                    if (profile.key.isNotBlank()) {
                        if (profile.gemini) header("x-goog-api-key", profile.key)
                        else header("Authorization", "Bearer ${profile.key}")
                    }
                }
                .post(profile.request(turns, native).toString().toRequestBody("application/json".toMediaType()))
                .build()
        } catch (_: Exception) {
            throw AgentFailure("configuration")
        }

        // 回调线程负责读取 response body，取消不必等待读超时或下一帧。
        suspendCancellableCoroutine<Unit> { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(AgentFailure("network"))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { res ->
                            fun emit(delta: AgentDelta) {
                                if (trySendBlocking(delta).isFailure) throw CancellationException()
                            }
                            if (!res.isSuccessful) {
                                val error = res.peekBody(32_768).string().lowercase()
                                val unsupported = ("tool" in error || "function" in error || "工具" in error || "函数" in error) &&
                                    listOf("unsupported", "not support", "not available", "not allowed", "unknown",
                                        "not permitted", "doesn't support", "unrecognized", "不支持", "not implemented",
                                        "not enabled", "cannot use", "does not accept", "not compatible").any { it in error }
                                if (native && res.code in setOf(400, 422) && unsupported) throw AgentFailure("tools_unsupported")
                                throw AgentFailure("http_${res.code}")
                            }
                            val source = requireNotNull(res.body).source()
                            val max = 2_097_152L
                            if (res.header("Content-Type").orEmpty().contains("text/event-stream", true) ||
                                res.peekBody(1).string() in listOf("d", ":")) {
                                readEvents(source, max, reply, ::emit)
                            } else {
                                if (source.request(max + 1)) throw AgentFailure("limit")
                                reply.frame(JsonParser.parseString(source.readUtf8()).asJsonObject, ::emit)
                            }
                            reply.finish(::emit)
                        }
                        continuation.resume(Unit)
                    } catch (e: Exception) {
                        continuation.resumeWithException(e as? AgentFailure ?: AgentFailure("response"))
                    }
                }
            })
        }
    }

    /** SSE 以空行分隔事件。同一个事件中的 data 行先拼合，不能把内层对象的右括号当成事件边界。 */
    private fun readEvents(source: BufferedSource, max: Long, reply: ModelReply, emit: (AgentDelta) -> Unit) {
        var remaining = max
        val data = StringBuilder()
        fun dispatch() {
            if (data.isBlank()) return
            // 兼容部分网关将多个完整 JSON 帧连续发送而省略空行的情况。
            val frames = JsonStreamParser(data.toString())
            data.clear()
            while (frames.hasNext()) reply.frame(frames.next().asJsonObject, emit)
        }

        while (!source.exhausted()) {
            // 只向前探测剩余字节预算。EOF 可结束最后一行，不能无界读取长行。
            val end = source.indexOf('\n'.code.toByte(), 0L, remaining + 1)
            val bytes = if (end == -1L) source.buffer.size else end + 1
            if (bytes > remaining) throw AgentFailure("limit")
            val raw = source.readUtf8Line() ?: break
            val line = if (remaining == max) raw.removePrefix("\uFEFF") else raw
            remaining -= bytes
            if (line.isBlank()) {
                dispatch()
            } else if (line.startsWith("data:")) {
                val value = line.substringAfter(':').removePrefix(" ")
                if (value.trim() == "[DONE]") break
                data.append(value).append('\n')
            }
        }
        dispatch()
    }
}
