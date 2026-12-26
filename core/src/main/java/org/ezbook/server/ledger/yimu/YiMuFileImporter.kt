package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpJsonRpc
import java.io.InputStream
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

data class ImportStats(val inserted: Int, val updated: Int, val skipped: Int)

object YiMuFileImporter {
    private val moneyHeaders = listOf("金额", "交易金额", "收支金额", "金额(元)", "金额（元）", "金额(人民币)", "amount")
    private val dateFormat = DateTimeFormatter.ofPattern("uuuu-M-d", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val timeFormat = DateTimeFormatter.ofPattern("H:mm[:ss]", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val tagsSeparator = Regex("[,，、;；|#]")
    private val moneyPattern = Regex("[,，￥¥元\\s]")

    suspend fun importFile(input: InputStream): ImportStats = withContext(Dispatchers.IO) {
        val sheet = YiMuSpreadsheet.read(input)
        val rows = sheet.rows.iterator()
        val header = rows.asSequence().take(30).map { row -> row.map { it.trim().lowercase() } }
            .firstOrNull { fields -> fields.any { it in moneyHeaders } } ?: error("未找到金额列")
        var inserted = 0
        var updated = 0
        var skipped = 0
        val db = Db.get()
        val dao = db.externalBillDao()
        db.withTransaction {
            for (row in rows) {
                ensureActive()
                if (row.all(String::isBlank)) continue
                val item = parse(header, row, sheet.date1904)
                if (item == null) {
                    skipped++
                    continue
                }
                val old = dao.find(item.source, item.remoteId)
                if (old == null) {
                    dao.insert(item)
                    inserted++
                } else {
                    val fresh = item.copy(id = old.id, reviewState = old.reviewState,
                        suggestedPatchJson = old.suggestedPatchJson, origin = old.origin)
                    if (fresh.copy(syncedAt = old.syncedAt) == old) skipped++
                    else {
                        dao.update(fresh)
                        updated++
                    }
                }
            }
        }
        ImportStats(inserted, updated, skipped)
    }

    private fun parse(header: List<String>, row: List<String>, date1904: Boolean): ExternalBillModel? {
        fun value(vararg names: String) = names.firstNotNullOfOrNull { name ->
            row.getOrNull(header.indexOf(name))?.trim()?.ifEmpty { null }
        }.orEmpty()
        fun amount(text: String) = text.replace(moneyPattern, "").toDoubleOrNull()?.takeIf { it.isFinite() }
        fun flag(vararg names: String) = value(*names).lowercase() in listOf("1", "是", "true", "已报销", "不计入")
        val amount = amount(value(*moneyHeaders.toTypedArray())) ?: return null
        val time = timestamp(value("交易时间", "记账时间", "账单时间", "日期时间", "日期/时间", "日期", "date"),
            value("时间", "time"), date1904) ?: return null
        val type = when (val kind = value("收支类型", "收支", "类型", "交易类型", "账单类型", "type").lowercase()) {
            "支出", "消费", "expense", "expend" -> "expense"
            "收入", "income", "退款" -> "income"
            "转账", "transfer" -> "transfer"
            "还款", "信用卡还款", "repayment" -> "repayment"
            "" -> "expense"
            else -> kind
        }
        val category = value("一级分类", "分类", "大类", "category").split('-', '/', limit = 2)
        val tags = value("标签", "tags").split(tagsSeparator).map { it.trim() }.filter(String::isNotBlank).distinct()
        val item = ExternalBillModel(
            source = "yimu_file", bookName = value("账本", "账本名称", "book"), type = type, money = abs(amount),
            refundedAmount = amount(value("已退款金额", "退款金额")) ?: 0.0, category = category.first().trim(),
            subCategory = value("二级分类", "子分类", "小类", "sub_category").ifBlank { category.getOrNull(1)?.trim().orEmpty() },
            account = value("转出账户", "账户", "账号", "付款账户", "资产", "account"),
            toAccount = value("转入账户", "收款账户", "对方账户", "to_account"),
            fee = amount(value("手续费", "手续费(元)", "fee")) ?: 0.0, remark = value("备注", "说明", "remark"),
            tagsJson = McpJsonRpc.gson.toJson(tags), time = time,
            isExcluded = flag("不计入收支", "不计入统计", "是否不计入收支", "is_excluded"),
            isReimburse = flag("是否报销", "报销", "报销状态", "is_reimburse"),
        ).withFingerprint()
        val id = value("账单id", "账单编号", "流水号", "id", "bill_id").ifBlank {
            fingerprint(item.fingerprint, time, item.category, item.subCategory, item.fee, item.tagsJson)
        }
        return item.copy(remoteId = id, syncedAt = System.currentTimeMillis())
    }

    private fun timestamp(date: String, time: String, date1904: Boolean): Long? {
        val raw = date.ifBlank { time }.trim()
        val clock = if (date.isBlank()) "" else time
        val serial = raw.toDoubleOrNull()
        if (serial != null && serial in 0.0..2_958_465.0) {
            // Excel 将 1900 年误作闰年，1904 日期系统则从 1904-01-01 的零点开始计数。
            val epoch = when {
                date1904 -> LocalDate.of(1904, 1, 1)
                serial < 60 -> LocalDate.of(1899, 12, 31)
                else -> LocalDate.of(1899, 12, 30)
            }
            val day = epoch.plusDays(serial.toLong())
            return combine(day, clock.ifBlank { (serial % 1).toString() })
        }
        val normalized = raw.replace('/', '-').replace('年', '-').replace('月', '-').replace('日', ' ').replace('T', ' ').trim()
        if (clock.isBlank() && raw.length != 8) parseTime(normalized)?.let { return it }
        return runCatching {
            val part = normalized.substringBefore(' ')
            val day = LocalDate.parse(part, if ('-' in part) dateFormat else DateTimeFormatter.BASIC_ISO_DATE)
            combine(day, clock.ifBlank { normalized.substringAfter(' ', "0:00").trim() })
        }.getOrNull()
    }

    private fun combine(day: LocalDate, clock: String): Long? = runCatching {
        val fraction = clock.toDoubleOrNull()
        val dateTime = if (fraction != null) {
            if (fraction !in 0.0..1.0) return null
            val millis = (fraction * 86_400_000).roundToLong()
            day.atStartOfDay().plusNanos(millis * 1_000_000)
        } else day.atTime(java.time.LocalTime.parse(clock, timeFormat))
        dateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()
}
