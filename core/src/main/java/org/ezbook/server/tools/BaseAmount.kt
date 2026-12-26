package org.ezbook.server.tools

import com.google.gson.JsonParser

/** 原币金额乘记账时汇率，指定本位币时拒绝指向旧本位币的快照。 */
internal fun projectAmount(money: Double, currency: String, base: String? = null): Double? {
    if (!money.isFinite()) return null
    val raw = currency.trim()
    if (raw.isEmpty() || raw.equals(base ?: "CNY", ignoreCase = true)) return money.roundAmount()
    if (!raw.startsWith('{')) return null
    return try {
        val info = JsonParser.parseString(raw).asJsonObject
        val code = info["code"]?.asString?.trim().orEmpty()
        val target = info["baseCurrency"]?.asString?.trim() ?: (base ?: "CNY")
        if (code.isBlank() || target.isBlank() || base != null && !target.equals(base, true)) return null
        if (code.equals(target, true)) return money.roundAmount()
        val rate = info["rate"]?.asDouble ?: return null
        if (!rate.isFinite() || rate <= 0) return null
        (money * rate).takeIf { it.isFinite() }?.roundAmount()
    } catch (_: RuntimeException) {
        null
    }
}
