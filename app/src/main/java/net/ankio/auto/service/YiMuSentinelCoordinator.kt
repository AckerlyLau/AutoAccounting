package net.ankio.auto.service

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ledger.yimu.PullResult
import org.ezbook.server.tools.runCatchingExceptCancel
import kotlin.math.abs

/** 只响应事件。支付通知不保存原文，只用时间、方向和可识别的金额判断是否需要第二次补拉。 */
class YiMuSentinelCoordinator(
    private val scope: CoroutineScope,
    private val pull: suspend () -> PullResult = { YiMuMcpAPI.pullAndReview(PrefManager.yimuConfig()) },
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val PACKAGE = "com.wangc.bill"
        val shared by lazy { YiMuSentinelCoordinator(CoroutineScope(SupervisorJob() + Dispatchers.IO)) }
        private val number = Regex("""(?<![\d.])(?:\d{1,3}(?:[,，]\d{3})+|\d+)(?:\.\d{1,2})?(?!\d|[.，,]\d)""")
        private val role = Regex("微信支付|支付宝|(?:收款|付款|支付|转入|转出)(?:方|人(?!民币)|商户|账号|账户|银行|方式|渠道|码)")
        private val incoming = setOf("收入", "入账", "到账", "收款", "转入", "退款", "退回", "冲正", "存入")
        private val outgoing = setOf("支出", "付款", "消费", "转出", "扣款", "扣费", "支付", "实付")
        private val other = setOf("余额", "可用额度", "可用金额", "限额", "手续费", "优惠", "积分")
        private val label = Regex((incoming + outgoing + other).joinToString("|"))
        private val currency = Regex("""(?:[￥¥]|人民币|金额|转账|CNY)\s*[:：]?\s*[+-]?\s*$""")
        private val trailingUnit = Regex("""^\s*元""")
        private val afterVerb = Regex("""^(?:成功|完成|人民币|金额|为|[:：￥¥+\s-])*$""")

        /** 金额和方向取自同一交易描述。分隔符后的余额、收付款方都不是交易本身。 */
        private fun payment(content: String): Payment? {
            val text = content.replace(role, "")
            for (match in number.findAll(text)) {
                val pos = match.range.first
                val prefix = text.substring(maxOf(0, pos - 48), pos)
                val clause = prefix.substring(prefix.indexOfLast { it in "，,。；;\n" } + 1)
                val verb = label.findAll(clause).lastOrNull()
                if (verb?.value in other) continue
                val after = match.range.last + 1
                val unit = text.substring(after, minOf(text.length, after + 5))
                val direct = verb != null && afterVerb.matches(clause.substring(verb.range.last + 1))
                if (!direct && !currency.containsMatchIn(clause) && !trailingUnit.containsMatchIn(unit)) continue
                val amount = match.value.replace(",", "").replace("，", "").toDoubleOrNull() ?: continue
                val type = when (verb?.value) {
                    in incoming -> "income"
                    in outgoing -> "expense"
                    else -> null
                }
                return Payment(amount, type)
            }
            return null
        }
    }

    private data class Payment(val amount: Double, val type: String?)

    private var notice: Job? = null
    private var lastResume: Long? = null

    private suspend fun sync(source: String, attempt: Int = 1): PullResult? {
        val started = elapsed()
        val event = "YiMu sentinel source=$source attempt=$attempt"
        return runCatchingExceptCancel { pull() }
            .onSuccess {
                Logger.i("$event processed=${it.processed} new=${it.newBills.size} pending=${it.pending} ms=${elapsed() - started}")
            }
            .onFailure { Logger.w("$event failed ms=${elapsed() - started}") }
            .getOrNull()
    }

    @Synchronized
    fun onYiMuNotification() {
        if (!PrefManager.yimuMcpEnabled || !PrefManager.yimuSentinelNotify) return
        notice?.cancel()
        notice = scope.launch {
            delay(2_000)
            if (PrefManager.yimuMcpEnabled && PrefManager.yimuSentinelNotify) sync("yimu_notice")
        }
    }

    /** 仅由 NotificationService 在应用白名单、关键词和黑名单检查通过后调用。 */
    @Synchronized
    fun onPaymentNotification(pkg: String, content: String) {
        if (pkg == PACKAGE || !payEnabled()) return
        val hint = payment(content)
        val event = now()
        val started = elapsed()
        scope.launch {
            delay(5_000)
            if (!payEnabled()) return@launch
            val found = sync("pay_notice")?.newBills?.any {
                hint != null && abs(event - it.time) <= 180_000 && abs(it.money - hint.amount) <= 0.005 &&
                    (hint.type == null || it.type == hint.type)
            }
            if (found != true) {
                delay((15_000 - (elapsed() - started)).coerceAtLeast(0))
                if (payEnabled()) sync("pay_notice", attempt = 2)
            }
        }
    }

    private fun payEnabled() = PrefManager.yimuMcpEnabled && PrefManager.yimuSentinelPayNotify

    @Synchronized
    fun onResume() {
        if (!PrefManager.yimuMcpEnabled || !PrefManager.yimuSyncOnAppOpen) return
        val time = elapsed()
        if (lastResume?.let { time - it < 120_000 } == true) return
        lastResume = time
        scope.launch { sync("app_resume") }
    }
}
