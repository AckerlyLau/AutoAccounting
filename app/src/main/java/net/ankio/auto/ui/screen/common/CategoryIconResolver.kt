package net.ankio.auto.ui.screen.common

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import net.ankio.auto.R
import org.ezbook.server.constant.BillType

/** 图标键长期保存在分类表中，不能使用构建时生成的资源编号。 */
object CategoryIconResolver {
    const val BUILTIN_PREFIX = "builtin:"

    class Icon(
        val key: String,
        @DrawableRes val drawable: Int,
        @StringRes val label: Int,
        keywords: String,
    ) {
        val value = "${BUILTIN_PREFIX}cate_icon_$key"
        internal val terms = (keywords.lowercase().split(' ') + key)
            .flatMap { listOf(it, it.replace('-', ' ')) }.distinct()
        fun matches(query: String) = terms.any { it.contains(query, ignoreCase = true) }
    }

    val icons = listOf(
        Icon("dining", R.drawable.cate_icon_dining, R.string.cate_label_dining,
            "餐饮 饮食 吃饭 餐费 美食 食物 餐厅 food restaurant"),
        Icon("meal", R.drawable.cate_icon_meal, R.string.cate_label_meal,
            "正餐 早餐 早饭 早点 早午餐 午餐 午饭 中餐 晚饭 晚餐 夜宵 工作餐 快餐 meals breakfast brunch lunch dinner supper"),
        Icon("takeout", R.drawable.cate_icon_takeout, R.string.cate_label_takeout,
            "外卖 快递餐 美团 饿了么 外送 delivery takeaway take-away"),
        Icon("coffee", R.drawable.cate_icon_coffee, R.string.cate_label_coffee,
            "饮品 咖啡 奶茶 饮料 茶饮 瑞幸 瑞幸咖啡 星巴克 喜茶 蜜雪 茶颜悦色 drinks latte milk-tea bubble-tea tea starbucks luckin cafe café"),
        Icon("snack", R.drawable.cate_icon_snack, R.string.cate_label_snack,
            "零食 甜点 甜品 蛋糕 面包 冰淇淋 小吃 点心 snacks dessert bakery candy"),
        Icon("fruit", R.drawable.cate_icon_fruit, R.string.cate_label_fruit,
            "水果 生鲜 鲜果 果蔬 fresh produce berries"),
        Icon("grocery", R.drawable.cate_icon_grocery, R.string.cate_label_grocery,
            "买菜 菜场 蔬菜 超市 盒马 叮咚 叮咚买菜 永辉 groceries supermarket vegetables"),
        Icon("feast", R.drawable.cate_icon_feast, R.string.cate_label_feast,
            "聚餐 酒水 宴请 饭局 烧烤 火锅 聚会 啤酒 酒吧 dining-out banquet drinks-out alcohol beer wine party"),
        Icon("transport", R.drawable.cate_icon_transport, R.string.cate_label_transport,
            "交通 出行 通勤 车费 交通费 transportation commute transit-pass"),
        Icon("subway", R.drawable.cate_icon_subway, R.string.cate_label_subway,
            "公交地铁 公交 地铁 公交车 巴士 轻轨 公共交通 公共交通卡 metro bus transit"),
        Icon("taxi", R.drawable.cate_icon_taxi, R.string.cate_label_taxi,
            "打车 网约车 出租车 出租 滴滴 高德打车 快车 顺风车 叫车 cab uber didi ride-hailing"),
        Icon("fuel", R.drawable.cate_icon_fuel, R.string.cate_label_fuel,
            "加油 充电 汽油 油费 加气 充电桩 car-fuel gas gasoline petrol charging"),
        Icon("parking", R.drawable.cate_icon_parking, R.string.cate_label_parking,
            "停车 高速 过路费 过桥费 路桥费 高速费 toll highway"),
        Icon("train", R.drawable.cate_icon_train, R.string.cate_label_train,
            "火车 高铁 动车 车票 铁路 rail railway"),
        Icon("flight", R.drawable.cate_icon_flight, R.string.cate_label_flight,
            "飞机 机票 航空 航班 机场 flights airfare plane"),
        Icon("shopping", R.drawable.cate_icon_shopping, R.string.cate_label_shopping,
            "购物 网购 购物中心 淘宝 京东 拼多多 购物车 shop mall purchases"),
        Icon("daily", R.drawable.cate_icon_daily, R.string.cate_label_daily,
            "日用 日用品 日常 百货 日用百货 生活用品 便利店 纸巾 essentials household sundries"),
        Icon("clothing", R.drawable.cate_icon_clothing, R.string.cate_label_clothing,
            "服饰 衣服 服装 鞋包 衣物 穿搭 鞋子 包包 clothes shoes fashion bags"),
        Icon("beauty", R.drawable.cate_icon_beauty, R.string.cate_label_beauty,
            "美妆 护肤 化妆 美容 美发 理发 彩妆 cosmetics skincare makeup salon"),
        Icon("digital", R.drawable.cate_icon_digital, R.string.cate_label_digital,
            "数码 电子 手机 电脑 耳机 平板 电子产品 electronics gadgets phone computer laptop"),
        Icon("appliance", R.drawable.cate_icon_appliance, R.string.cate_label_appliance,
            "家电 家居 家具 电器 家用电器 appliances furniture"),
        Icon("housing", R.drawable.cate_icon_housing, R.string.cate_label_housing,
            "住房 房租 租房 房贷 租金 购房 居住 居家 rent mortgage housing"),
        Icon("utilities", R.drawable.cate_icon_utilities, R.string.cate_label_utilities,
            "水电 水电费 水费 电费 燃气 煤气 暖气 取暖 water electricity heating utility"),
        Icon("telecom", R.drawable.cate_icon_telecom, R.string.cate_label_telecom,
            "通讯 话费 宽带 通信 流量 网费 手机费 mobile broadband internet"),
        Icon("repair", R.drawable.cate_icon_repair, R.string.cate_label_repair,
            "维修 物业 物业费 维护 家政 装修 维保 repairs maintenance renovation"),
        Icon("entertainment", R.drawable.cate_icon_entertainment, R.string.cate_label_entertainment,
            "娱乐 休闲 影音 消遣 KTV leisure fun"),
        Icon("game", R.drawable.cate_icon_game, R.string.cate_label_game,
            "游戏 手游 网游 氪金 电玩 games gaming steam"),
        Icon("movie", R.drawable.cate_icon_movie, R.string.cate_label_movie,
            "电影 演出 影院 音乐会 演唱会 话剧 movies cinema concert theater"),
        Icon("sports", R.drawable.cate_icon_sports, R.string.cate_label_sports,
            "运动 健身 球类 跑步 瑜伽 羽毛球 游泳 gym fitness sport yoga"),
        Icon("travel", R.drawable.cate_icon_travel, R.string.cate_label_travel,
            "旅行 旅游 酒店 住宿 民宿 出差 景点 hotel trip vacation hostel tourism"),
        Icon("subscription", R.drawable.cate_icon_subscription, R.string.cate_label_subscription,
            "订阅 会员 VIP iCloud 续费 包月 网盘 subscriptions membership netflix premium"),
        Icon("medical", R.drawable.cate_icon_medical, R.string.cate_label_medical,
            "医疗 看病 医院 就诊 治疗 挂号 牙科 health hospital clinic doctor"),
        Icon("medicine", R.drawable.cate_icon_medicine, R.string.cate_label_medicine,
            "药品 买药 药店 药费 体检 药房 pharmacy checkup medication"),
        Icon("insurance", R.drawable.cate_icon_insurance, R.string.cate_label_insurance,
            "保险 社保 医保 保费"),
        Icon("study", R.drawable.cate_icon_study, R.string.cate_label_study,
            "学习 书籍 图书 书本 教育 课程 培训 学费 学校 文具 education books school tuition course"),
        Icon("office", R.drawable.cate_icon_office, R.string.cate_label_office,
            "办公 工具 工作用品 办公用品 tools supplies"),
        Icon("gift", R.drawable.cate_icon_gift, R.string.cate_label_gift,
            "人情 红包 礼物 礼金 人际 随礼 请客 社交 gifts present red-packet"),
        Icon("pet", R.drawable.cate_icon_pet, R.string.cate_label_pet,
            "宠物 猫粮 狗粮 宠物用品 养猫 养狗 猫砂 pets cat dog kitten puppy"),
        Icon("baby", R.drawable.cate_icon_baby, R.string.cate_label_baby,
            "母婴 亲子 育儿 宝宝 奶粉 尿布 小孩 儿童 kids child infant"),
        Icon("family", R.drawable.cate_icon_family, R.string.cate_label_family,
            "家庭 孝敬 父母 孝顺 家人 赡养 parents"),
        Icon("salary", R.drawable.cate_icon_salary, R.string.cate_label_salary,
            "工资 薪资 薪水 月薪 工薪 发薪 薪酬 wages paycheck payroll"),
        Icon("bonus", R.drawable.cate_icon_bonus, R.string.cate_label_bonus,
            "奖金 绩效 年终奖 提成 津贴 补贴 奖励 commission performance"),
        Icon("invest", R.drawable.cate_icon_invest, R.string.cate_label_invest,
            "理财 投资 股票 基金 收益 利息 分红 理财收益 investing investment stocks dividend interest"),
        Icon("sidejob", R.drawable.cate_icon_sidejob, R.string.cate_label_sidejob,
            "兼职 副业 外快 零工 副职 side-job side-jobs freelance part-time"),
        Icon("refund", R.drawable.cate_icon_refund, R.string.cate_label_refund,
            "退款 退货 退费 退钱 返款 返现 refunds return cashback"),
        Icon("reimburse", R.drawable.cate_icon_reimburse, R.string.cate_label_reimburse,
            "报销 垫付 报销款 reimbursements reimbursement expense-claim"),
        Icon("debt", R.drawable.cate_icon_debt, R.string.cate_label_debt,
            "借贷 借款 借入 借出 还款 还贷 收款 债务 信用卡 loans loan repayment lending borrowing"),
        Icon("transfer", R.drawable.cate_icon_transfer, R.string.cate_label_transfer,
            "转账 转帐 转入 转出 划转 互转 transfers"),
        Icon("other", R.drawable.cate_icon_other, R.string.cate_label_other,
            "其他 其它 未分类 默认 杂项 others default uncategorized miscellaneous"),
    )

    private val byValue = icons.associateBy { it.value }
    private val names = buildMap {
        // other 只用于兜底，不作为映射来源或冲突裁决的具体命中。
        for (icon in icons) if (icon.drawable != R.drawable.cate_icon_other) {
            for (term in icon.terms) put(term, icon.drawable)
        }
    }
    // 同长度下具体用途优先于大类，如“通勤滴滴”选打车。“手机费”则优先于“手机”。
    private val general = setOf(R.drawable.cate_icon_transport, R.drawable.cate_icon_shopping,
        R.drawable.cate_icon_dining, R.drawable.cate_icon_entertainment)
    private val keywords = names.entries.sortedBy { it.value in general }.sortedByDescending { it.key.length }

    private val wordBreak = Regex("[^a-z]+")

    private fun keyword(text: String): Int? {
        // 短英文词仅匹配独立单词，避免 category 被 cat 误分为宠物。
        val words = text.split(wordBreak)
        return keywords.firstOrNull { (term, _) ->
            if (term.length <= 3 && term.first() in 'a'..'z') term in words else term in text
        }?.value
    }

    fun builtin(value: String?): Icon? = byValue[value?.trim()]

    /** 映射源按 API 次序传入。相同图标只算一次，冲突先看目标自身，再取首个有效来源。 */
    @DrawableRes
    fun resolveWithMappings(categoryName: String, mappedSources: Iterable<String>, billType: BillType? = null): Int {
        val target = categoryName.trim()
        if (target.isEmpty()) return resolveByName(target, billType)
        var first: Int? = null
        for (raw in mappedSources) {
            val source = raw.trim()
            if (source.isEmpty() || source == target) continue
            val icon = concrete(source) ?: continue
            if (first == null) first = icon
            else if (first != icon) return concrete(target) ?: first
        }
        return first ?: resolveByName(target, billType)
    }

    @DrawableRes
    private fun concrete(name: String): Int? {
        val full = name.trim().lowercase()
        if (full.isEmpty()) return null
        names[full]?.let { return it }
        val (parent, child) = path(full)
        names[child]?.let { return it }
        names[parent]?.let { return it }
        if (child.isNotEmpty()) keyword(child)?.let { return it }
        return keyword(full)
    }

    @DrawableRes
    fun resolveByName(name: String, billType: BillType? = null): Int =
        concrete(name) ?: when (billType) {
            BillType.Transfer -> R.drawable.cate_icon_transfer
            BillType.IncomeRefund -> R.drawable.cate_icon_refund
            BillType.IncomeReimbursement, BillType.ExpendReimbursement -> R.drawable.cate_icon_reimburse
            BillType.IncomeLending, BillType.IncomeRepayment,
            BillType.ExpendLending, BillType.ExpendRepayment -> R.drawable.cate_icon_debt
            else -> R.drawable.cate_icon_other
        }

    internal fun path(name: String): Pair<String, String> {
        val separator = if (" - " in name) " - " else "-"
        return name.substringBefore(separator).trim() to name.substringAfter(separator, "").trim()
    }
}
