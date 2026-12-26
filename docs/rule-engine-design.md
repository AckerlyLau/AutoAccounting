---
title: 烽火识账的识别与分类规则
description: 从采集、QuickJS 提取和分类到账单缓冲区，了解规则如何执行、验证和撤销。
tags: [开发者, 规则引擎, OCR]
---

# 烽火识账（BillBeacon）的规则引擎

以一条合成通知「交通卡 · 地铁通勤，消费 4.00 元」为例。**识别规则**从文本提取金额 4.00、方向支出和账户交通卡。**分类规则**根据商户或商品中的「地铁」选择账本和交通分类。两步独立，可以分别测试。即使识别出了金额，也需要检查分类与目标账本是否匹配。

## 1. 从输入到识别

通知、短信和屏幕识别走不同的采集入口。宿主将应用、来源类型和内容整理成 `AnalysisParams`，通过 `JsAPI.analysis` 在进程内调用 [BillService](../core/src/main/java/org/ezbook/server/analysis/BillService.kt)。

| 输入 | 触发与处理 |
|---|---|
| 应用通知 | 按应用和数据过滤设置筛选。相同文本来自不同应用时，可命中不同的规则。 |
| 短信 | 由短信接收入口处理。配置过滤条件时同时测试一条有效消费与一条无关通知。 |
| OCR | [OcrService](../app/src/main/java/net/ankio/auto/service/OcrService.kt) 处理手动或自动触发的截图。默认使用设备上的 OCR。手动识别成功后可记住页面，让以后进入相似页面时触发识别。 |
| 可选模型 | 开启 AI 视觉后，截图可能发往所选模型。启用 AI 时，手动识别可主动请求模型，即使自动识账的 AI 开关未开启。 |

[页面签名](../app/src/main/java/net/ankio/auto/service/ocr/PageSignatureManager.kt) 记录应用、Activity 和页面特征，用于判断何时触发 OCR。每次仍需识别本次内容。页面改版后，可移除旧签名并重新记忆。

## 2. 提取一笔交易

[RuleGenerator](../core/src/main/java/org/ezbook/server/engine/RuleGenerator.kt) 按应用、数据类型、创建者和启用状态取规则，构造交给 QuickJS 的脚本。每条规则有一个可调用 `get(data)` 的对象。公共脚本与规则代码先加载，随后逐条匹配。

1. 先用启用的用户规则匹配原始内容。若无结果，再尝试 `DataConvert` 转换后的内容。之后才尝试启用的系统规则。
2. 单条规则执行出错时跳过该条。首个包含正金额的结果附带命中规则名称，交给核心解析和校验。
3. 开启「禁用规则参与匹配」时，启用规则均未命中后再检查禁用的识别规则。若此时命中，丢弃该条输入，避免模型重新把它识别成账单。此选项不改变分类规则的启用状态。
4. 若仍无结果且设置允许，才进入 AI 识账。识别与后续分类、资产映射有各自的开关。

在「数据」页选一条合成记录，使用「规则」进入编辑器。[RuleJsBuilder](../app/src/main/java/net/ankio/auto/ui/screen/ruleedit/RuleJsBuilder.kt) 负责表单与脚本转换。保存前用「测试」核对捕获组、方向、金额和账户，再测试相似但不应记账的文案。反馈和适配按钮与本地测试分开，只有打开「启用上游规则上报」后才显示。

## 3. 分类与映射

- [CategoryRuleDao](../core/src/main/java/org/ezbook/server/db/dao/CategoryRuleDao.kt) 只加载启用的分类规则，按 `sort` 升序、同序按 `id` 降序执行。自定义条件优先使用清洗过的商户和商品字段，另可判断金额、类型、时间和规则名。未命中再运行系统分类脚本。
- [BillService](../core/src/main/java/org/ezbook/server/analysis/BillService.kt) 合并规则结果与已有分类。「其他」「其它」或空结果不会覆盖有效的识别分类。例如已有「交通」时，即使规则仅给出「其他」，分类映射仍从「交通」开始查找。
- 账本优先按名称解析，找不到再查当前默认账本和目录首本。分类需要符合实际账本和收支方向。使用完整路径如「交通 - 地铁」可避免同名子类歧义。资产映射则把原始账户名称转换成目标应用中的资产名。
- [DuplicateDetector](../core/src/main/java/org/ezbook/server/analysis/DuplicateDetector.kt) 提供重复候选判断。通知和 OCR 可能描述同一笔支付，排查时应核对时间、金额、账户和来源。遇到一木疑似重复时，先在缓冲区对照两笔记录，再决定如何保留。

## 4. 规则助手的变更边界

手动分类编辑器和 AI 助手共用 [CategoryRuleSpec](../core/src/main/java/org/ezbook/server/rule/CategoryRuleSpec.kt) 与 [CategoryRuleCompiler](../core/src/main/java/org/ezbook/server/rule/CategoryRuleCompiler.kt)。模型只能提议结构化操作。编译器处理字符串转义与正则安全检查。助手进一步校验目标账本、分类方向和资产目录，并试跑分类脚本。

[DryRunEvaluator](../core/src/main/java/org/ezbook/server/agent/DryRunEvaluator.kt) 在内存里对近期样本比较修改前后的命中和变化。样本有限，零命中不代表规则永远不会生效。确认时 [RuleChangeExecutor](../core/src/main/java/org/ezbook/server/agent/RuleChangeExecutor.kt) 重新校验勾选的组合，在同一事务写入变更和快照。撤销前检查数据是否已被再次修改。修正近期一木账单需要另行确认，撤销本地规则不能代替核对远端账单。

## 5. 数据边界

云规则下载和激活由上游 AutoAccounting 作者提供。上报样本默认关闭。请使用合成数据调试，不要在日志、异常、截图、问题单或上游反馈中放入真实通知、短信、支付信息、密钥或认证头。具体数据去向见[安全策略](../SECURITY.md)。

[工作原理](developer-guide/principles.md) · [记账应用选择](user-guide/accounting-app-selection.md) · [系统架构](../ARCHITECTURE.md) · [返回项目首页](../README.md)
