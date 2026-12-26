package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.db.model.ExternalBillModel
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 仅保存回滚需要的结构字段。不持久化商户、备注、账户、自由文本或服务端原始对象。 */
internal object AuditSnapshot {
    private val fields = setOf("type", "category", "sub_category", "amount", "time",
        "book", "is_excluded", "is_reimburse")
    private const val LEGACY = "***:v1:"

    fun seal(raw: String, logId: String, billId: String, before: Boolean, edited: Set<String> = emptySet()): String =
        seal(raw, logId, billId, before, edited, null)

    fun seal(
        raw: String, logId: String, billId: String, before: Boolean, edited: Set<String>, refund: ExternalBillModel?,
    ): String {
        val source = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        val data = JsonObject()
        if (source != null) {
            // 敏感字段不保留原文。仅在该步确实改过时清掉不可恢复的值，待后续权威拉取补全。
            if ("remark" in edited) data.addProperty("clearRemark", true)
            if ("account" in edited) data.addProperty("clearAccount", true)
            if (before) for (key in fields) {
                source[key]?.takeIf { it.isJsonPrimitive && it.asString != "***" }?.let { data.add(key, it) }
            }
            source["tags"]?.takeIf { it.isJsonArray && it.asJsonArray.all { tag ->
                tag.isJsonPrimitive && tag.asJsonPrimitive.isString && tag.asString != "***"
            } }?.let { data.add("tags", it) }
        }
        // 退款前的本地口径仅保留两个数。不能用服务端 before 的净额覆盖原额，或丢失此前已退的余额。
        if (before && refund != null) {
            data.addProperty("amount", refund.money)
            data.addProperty("refunded_amount", refund.refundedAmount)
        }
        return args("version" to 2, "ref" to fingerprint(logId, billId, before), "data" to data).toString()
    }

    /** v1 仅在原设备上读取已有密钥。密钥缺失或快照损坏均表示未知，绝不推断为空标签。 */
    private fun legacy(raw: String, logId: String, billId: String, before: Boolean): String? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey("yimu_mcp_mirror_rollback", null) as? SecretKey ?: return null
        val encoded = Base64.getDecoder().decode(raw.removePrefix(LEGACY))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encoded, 0, 12))
        cipher.updateAAD("$logId\u0000$billId\u0000$before".toByteArray())
        return cipher.doFinal(encoded, 12, encoded.size - 12).decodeToString()
    }

    fun open(raw: String, logId: String, billId: String, before: Boolean): JsonObject? = runCatching {
        if (raw.isBlank() || raw == "***") return null
        val text = if (raw.startsWith(LEGACY)) legacy(raw, logId, billId, before) ?: return null else raw
        val obj = JsonParser.parseString(text).asJsonObject
        when {
            !obj.has("version") -> obj
            obj.str("version") == "2" && obj.str("ref") == fingerprint(logId, billId, before) ->
                obj.getAsJsonObject("data")
            else -> null
        }?.takeIf { it.size() > 0 }
    }.getOrNull()
}
