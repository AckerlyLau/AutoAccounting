# 烽火识账（BillBeacon）进程内核心

`org.ezbook.server` 是保留的源码包名。核心在应用进程中运行，不监听网络端口。宿主通过 Kotlin 门面调用核心，负责权限、通知、浮窗、导航和外部 Activity 跳转。运行时应用 ID 是 `com.ackerly.billbeacon`。

| 入口 | 职责 |
|---|---|
| [CoreRuntime](runtime/CoreRuntime.kt) | 初始化数据库、脚本环境和后台任务。 |
| [BillService](analysis/BillService.kt) 与 [RuleGenerator](engine/RuleGenerator.kt) | 从识别规则和可选模型提取交易，再完成分类、账户映射和去重。 |
| [Room 数据库](db/AppDatabase.kt) | v24 保存账单、原始输入关联、同步失败原因、外部镜像与规则变更记录。 |
| [记账适配器](ledger/) 与 [退款处理](refund/) | 按能力区分本地、URI 和一木 MCP。双向模式在线读取一木，离线读镜像，待处理记录单独进入缓冲区。 |
| [AgentLoop](agent/AgentLoop.kt) 与 [AgentContextManager](agent/AgentContextManager.kt) | 管理助手工具调用、上下文计量和摘要。查账与巡检只读，规则草案需用户确认。 |

测试使用临时 Room 和本机回环模拟服务。保留取消语义，不把凭据、授权头、账单正文或原始响应放进日志、异常或审计。

[系统架构](../../../../../../../ARCHITECTURE.md) · [识别规则](../../../../../../../docs/rule-engine-design.md) · [返回项目首页](../../../../../../../README.md)
