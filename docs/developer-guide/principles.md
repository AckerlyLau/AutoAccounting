---
publish_time: '2026-08-01 16:26'
title: 工作原理
description: 了解应用如何在进程内识别、保存和同步账单。
tags: [原理, 开发者]
---

## 从采集到账单

`custom` 分支在同一个 Android 进程中完成采集、分析、入库和浮窗展示。

```mermaid
flowchart LR
    A[通知 / 短信 / OCR] --> B[应用层筛选]
    B -->|JsAPI.analysis| C[QuickJS 规则与可选 AI]
    C --> D[资产映射与分类]
    D --> E[去重合并与 Room 入库]
    E --> F[宿主浮窗与记账适配器]
```

## 进程内调用

`App.onCreate()` 调用 `CoreRuntime.init` 初始化 Room，在后台加载 QuickJS 并恢复待处理的分析任务。只有执行脚本时才需要等待原生库就绪。前台服务用于保活和管理系统能力，关闭它后仍可从通知和短信入口识账。

页面继续调用 `net.ankio.auto.http.api` 中的 Kotlin 门面。门面直接调用 `:core` 的服务与 DAO。AI 文本片段通过 `AiAPI.requestStreamFlow` 返回，调用方取消收集即可停止接收。核心不开放本机网络接口。云规则下载、在线模型、WebDAV 等功能仍按需访问外部服务。

## 规则与记账软件

QuickJS 继续使用上游云规则的输入、输出和加载格式。账单保存后，宿主通过 `AppAdapterManager` 选择记账软件，向 `ExternalLedger` 提供偏好、账户查询和 URI 启动回调。各适配器通过 `LedgerCapabilities` 声明支持的操作。

一木目录、查询、写入和撤销经 YiMuMcpAPI 或 YiMuAdapter 调用。只允许 McpHttpClient 连接本机或用户明确启用的局域网地址。访问令牌留在设备的独立存储中，禁止写入设置表、日志、异常和审计记录。修改账单时只传变动字段，增删标签使用 set_bill_tags。

## 数据兼容

Room 数据库版本是 22，v21 的 14 张表保持原样，应用内备份格式为 `.pk` v203。数据库通过本地文件导出和恢复。导出只清除快照中的日志，导入在独立副本上执行完整性检查，替换失败时回滚。
