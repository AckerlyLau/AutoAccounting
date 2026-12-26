package net.ankio.auto.export

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.utils.PrefManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.tools.runCatchingExceptCancel
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

data class BillExportResult(val stateCounts: Map<String, Int>, val posted: Int) {
    val pulled: Int get() = stateCounts.values.sum()
}

class BillExportFailure(
    val kind: String,
    val stateCounts: Map<String, Int>,
    val posted: Int,
) : Exception(kind)

object BillExporter {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
    private val states = listOf(BillState.Synced, BillState.Edited, BillState.Wait2Edit)

    suspend fun exportDay(day: LocalDate): Result<BillExportResult> = withContext(Dispatchers.IO) {
        val counts = linkedMapOf<String, Int>()
        var posted = 0
        runCatchingExceptCancel {
            val (endpoint, token) = synchronized(PrefManager) {
                check(PrefManager.billExportEnabled) { "disabled" }
                PrefManager.billExportUrl.trim() to PrefManager.billExportToken.trim()
            }
            val url = endpoint.toHttpUrlOrNull()
            check(url?.isHttps == true && url.username.isEmpty() && url.password.isEmpty() &&
                url.fragment == null) { "endpoint_must_be_https" }
            check(token.isNotEmpty()) { "token_missing" }

            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

            // Pull all three states before posting anything. An empty successful list is valid;
            // any failed local call aborts the entire run and leaves NAS files untouched.
            val bills = BillAPI.exportDaySnapshot(start, end).getOrThrow()
            states.forEach { state -> counts[state.name] = bills.count { it.state == state } }
            for (bill in bills) {
                val json = payload(bill)
                val request = Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Idempotency-Key", idempotencyKey(day, bill.id, json))
                    .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "nas_http_${response.code}" }
                }
                posted++
            }
            BillExportResult(counts.toMap(), posted)
        }.recoverCatching { error ->
            throw BillExportFailure(shortError(error), counts.toMap(), posted)
        }
    }

    internal fun idempotencyKey(day: LocalDate, id: Long, payload: String): String {
        val version = java.security.MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
        return "auto-$day-$id-" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(version)
    }

    /** Explicit NAS contract. Keep recognition metadata, raw accounts and refund links private. */
    internal fun payload(row: BillInfoModel): String = with(row) {
        gson.toJson(mapOf(
            "id" to id, "time" to time, "state" to state.name, "type" to type.name,
            "money" to money, "currency" to currency, "fee" to fee, "flag" to flag,
            "bookName" to bookName, "cateName" to cateName, "tags" to tags,
            "shopName" to shopName, "shopItem" to shopItem, "remark" to remark,
            "accountNameFrom" to accountNameFrom, "accountNameTo" to accountNameTo,
        ))
    }

    private fun shortError(error: Throwable): String = when {
        error.message in setOf("disabled", "endpoint_must_be_https", "token_missing") -> error.message!!
        error.message?.startsWith("nas_http_") == true -> error.message!!
        error is android.database.sqlite.SQLiteException -> "database_error"
        error is java.io.IOException -> "network_io"
        else -> error.javaClass.simpleName.take(40)
    }
}
