package net.ankio.auto.ui.screen.bill

import com.google.gson.JsonParser
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList

/** 同一页面会在操作后回读列表，按请求 ID 应答，避免依赖初始化和加载的固定时序。 */
internal class LedgerTestServer(server: MockWebServer) : Dispatcher() {
    val tools = CopyOnWriteArrayList<String>()
    @Volatile var unavailable = false
    @Volatile var refuseWrite = false
    @Volatile var reply = """{"success":true,"write_log_id":"w2"}"""
    @Volatile var overview = """{"income":35,"expense":14}"""
    @Volatile var rows = "[]"
    @Volatile var updated: String = ""

    init {
        PrefManager.bookApp = "com.wangc.bill"
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuMcpUrl = server.url("/mcp").toString()
        PrefManager.yimuMcpToken = "synthetic"
        server.dispatcher = this
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        if (unavailable) return MockResponse().setResponseCode(401)
        val rpc = JsonParser.parseString(request.body.readUtf8()).asJsonObject
        val result = when (rpc["method"].asString) {
            "initialize" -> "{}"
            "notifications/initialized" -> return MockResponse().setResponseCode(202)
            else -> {
                val params = rpc.getAsJsonObject("params")
                val tool = params["name"].asString
                tools.add(tool)
                val data = when (tool) {
                    "query_bills" -> """{"bills":$rows}"""
                    "get_overview" -> overview
                    else -> {
                        if (refuseWrite) return MockResponse().setResponseCode(401)
                        updated = params.getAsJsonObject("arguments").toString()
                        if (tool == "delete_bill" && (""""success":true""" in reply || "bill not found" in reply)) rows = "[]"
                        reply
                    }
                }
                """{"structuredContent":$data}"""
            }
        }
        return MockResponse().setBody("""{"jsonrpc":"2.0","id":${rpc["id"]},"result":$result}""")
    }
}
