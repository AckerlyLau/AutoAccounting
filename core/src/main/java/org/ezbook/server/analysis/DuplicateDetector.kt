/*
 * Copyright (C) 2023 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package org.ezbook.server.analysis

import org.ezbook.server.constant.BillType
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.*

import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.log.ServerLog

/**
 * 重复账单检测器
 *
 * 职责：识别并合并重复账单（同一笔交易的不同通知源）
 *
 * 重复账单的定义：同一笔交易通过不同渠道产生的多条记录
 */
object DuplicateDetector {
    private val cardTail = Regex("""(?:[(（](\d{3,4})[)）]|尾号\s*(\d{3,4})(?!\d)|([0-9]{3,4})\s*$)""")


    /**
     * 检测重复账单
     *
     * @param billInfoModel 当前账单
     * @return 匹配到的重复账单（父账单），如果没有匹配则返回null
     */
    suspend fun detect(billInfoModel: BillInfoModel): BillInfoModel? {
        ServerLog.d("去重：开始，id=${billInfoModel.id}")

        // 检查是否启用自动去重
        if (!SettingUtils.autoGroup()) {
            ServerLog.d("去重：未启用，跳过")
            return null
        }

        // 查找可能重复的账单
        val potentialDuplicates = findPotentialDuplicates(billInfoModel)
        ServerLog.d("去重：候选数量=${potentialDuplicates.size}")

        // 查找并处理重复账单
        return potentialDuplicates
            .find { bill ->
                bill.id != billInfoModel.id &&
                    (bill.type != BillType.Transfer || !BillMerger.isUserLocked(bill)) &&
                    isDuplicate(billInfoModel, bill)
            }
            ?.also { parentBill ->
                ServerLog.d("去重：命中父账单 parentId=${parentBill.id}, currentId=${billInfoModel.id}")
                process(parentBill, billInfoModel)
            }
    }

    /**
     * 查找指定时间范围和金额的潜在重复账单
     */
    private suspend fun findPotentialDuplicates(bill: BillInfoModel): List<BillInfoModel> {
        // 从设置中读取时间阈值（秒），转换为毫秒
        val timeThresholdSeconds = SettingUtils.autoGroupTimeThreshold()
        val timeWindowMillis = timeThresholdSeconds * 1000L

        val startTime = bill.time - timeWindowMillis
        val endTime = bill.time + timeWindowMillis

        ServerLog.d("去重：候选查询 id=${bill.id}, 时间窗口=${timeThresholdSeconds}秒")
        return Db.get().billInfoDao().query(bill.money, startTime, endTime, bill.type)
    }

    /**
     * 判断两个账单是否重复
     *
     * 先排除账本、币种及卡号互斥的记录，再按时间和渠道匹配。
     * 跨渠道允许商户异名，如银行和微信对同一支付的不同描述。
     *
     * @param bill1 账单1
     * @param bill2 账单2
     * @return true 表示是重复账单，false 表示不是重复账单
     */
    internal fun isDuplicate(bill1: BillInfoModel, bill2: BillInfoModel): Boolean {
        ServerLog.d("重复判断开始：id1=${bill1.id}, id2=${bill2.id}")

        if (!sameLedger(bill1, bill2) ||
            !compatibleAccount(bill1.accountNameFrom, bill2.accountNameFrom) ||
            !compatibleAccount(bill1.accountNameTo, bill2.accountNameTo) ||
            !compatibleAccount(bill1.rawAccountNameFrom, bill2.rawAccountNameFrom) ||
            !compatibleAccount(bill1.rawAccountNameTo, bill2.rawAccountNameTo)) return false

        // 同一笔转账必须有不同渠道的佐证。
        if (bill1.type == BillType.Transfer && bill2.type == BillType.Transfer) {
            if (bill1.channel.isBlank() || bill2.channel.isBlank() || sharesChannel(bill1.channel, bill2.channel)) return false
        }

        // 同一时间按渠道和附加信号判断
        if (bill1.time == bill2.time && sharesChannel(bill1.channel, bill2.channel)) {
            // 同渠道同时间：短信/通知时间常仅精确到分钟，入口已按事件身份去掉真实重复投递，
            // 这里仅在商户与账户等附加信号都一致时才合并；信号不足视为「不确定」，不合并。
            val sure = hasMerchant(bill1) && hasMerchant(bill2) && sameMerchant(bill1, bill2) &&
                    compatibleAccount(bill1.accountNameFrom, bill2.accountNameFrom)
            ServerLog.d("重复判断：同渠道同时间 -> ${if (sure) "重复" else "信号不足/不一致，非重复"}")
            return sure
        }
        if (bill1.time == bill2.time) {
            ServerLog.d("重复判断：时间完全相同 -> 重复")
            return true
        }

        // 规则2：如果两个都是AI生成，不做去重（AI识别不稳定，易误判）
        if (bill1.generateByAi() && bill2.generateByAi()) {
            ServerLog.d("重复判断：双方都是AI生成 -> 非重复")
            return false
        }

        // 同一渠道重复消费可能是两笔交易。
        if (sharesChannel(bill1.channel, bill2.channel)) {
            ServerLog.d("重复判断：渠道相同，非重复")
            return false
        }

        // 不同通知源可能来自同一交易。
        // 例如：微信支付通知 + 银行卡扣款通知
        ServerLog.d("重复判断：渠道不同，可能重复")
        return true
    }

    internal fun sameLedger(a: BillInfoModel, b: BillInfoModel): Boolean {
        if (a.currency.isNotBlank() && b.currency.isNotBlank() &&
            !a.currencyCode().equals(b.currencyCode(), ignoreCase = true)) return false
        fun String.specific() = isNotBlank() && trim() != "默认账本"
        return !a.bookName.specific() || !b.bookName.specific() || a.bookName.trim() == b.bookName.trim()
    }

    /**
     * 商户信息是否兼容：任一方没有商户信息时视为兼容；
     * 否则一方的商户/商品片段需全部出现在另一方中（父账单合并后会拼接多个来源）。
     * 用于区分「同渠道、同一分钟、同金额」的两笔不同交易（短信时间仅精确到分钟）。
     */
    internal fun sameMerchant(a: BillInfoModel, b: BillInfoModel): Boolean {
        fun parts(x: BillInfoModel) = listOf(x.shopName, x.shopItem)
            .flatMap { it.split(Regex("\\s+")) }.filter { it.isNotEmpty() }
        val pa = parts(a)
        val pb = parts(b)
        if (pa.isEmpty() || pb.isEmpty()) return true
        val ta = pa.joinToString(" ")
        val tb = pb.joinToString(" ")
        return pa.all { tb.contains(it) } || pb.all { ta.contains(it) }
    }

    private fun hasMerchant(b: BillInfoModel) = b.shopName.isNotBlank() || b.shopItem.isNotBlank()

    /** 账户兼容：任一为空视为兼容；卡尾号（括号内数字）不同则不兼容 */
    internal fun compatibleAccount(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return true
        fun tail(value: String) = cardTail.find(value)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
        val ta = tail(a)
        val tb = tail(b)
        return ta == null || tb == null || ta.endsWith(tb) || tb.endsWith(ta)
    }

    /**
     * 渠道是否相同：父账单合并后渠道会拼接为「A B」，需按空白拆分逐个比较，
     * 否则同渠道的第二笔真实交易会因字符串不相等被误判为重复。
     */
    internal fun sharesChannel(a: String, b: String): Boolean {
        val ta = a.split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        val tb = b.split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        return ta.isNotEmpty() && ta.any { it in tb }
    }

    /**
     * 处理重复账单
     *
     * 职责：标记去重关系、合并基础数据、持久化
     * 不负责：分类决策（返回后由 BillService 统一处理）
     */
    private suspend fun process(
        parentBill: BillInfoModel,
        currentBill: BillInfoModel
    ) {
        ServerLog.d("去重：合并 parentId=${parentBill.id}, currentId=${currentBill.id}")

        // 设置去重关系
        currentBill.groupId = parentBill.id

        // 合并账单基础数据（不含分类）
        BillMerger.mergeBillData(currentBill, parentBill)

        // 更新数据库
        BillMerger.saveBillGroup(currentBill, parentBill)

        ServerLog.d("去重：合并完成，parentId=${parentBill.id} childId=${currentBill.id}")
    }
}

