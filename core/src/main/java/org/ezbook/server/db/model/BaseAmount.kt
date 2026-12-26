package org.ezbook.server.db.model

import org.ezbook.server.tools.projectAmount

/** 原币金额乘记账时的汇率。旧版空币种按本币，不能把缺率外币当作等值本币。 */
fun BillInfoModel.baseAmountOrNull(): Double? = projectAmount(money, currency)

/** 汇总和发往当前账本时还必须校验本位币，不能跨本位币使用旧汇率快照。 */
fun BillInfoModel.baseAmountOrNull(base: String): Double? = projectAmount(money, currency, base)
