---
publish_time: '2026-08-01 16:26'
title: 工作原理
description: 了解 AutoAccounting 的整体架构、服务层与应用层职责划分，以及 API 通信机制。
tags: [原理, 开发者]
---

`custom` 分支的应用层与服务层运行在同一个 Android 应用进程中。

```mermaid
flowchart LR
    A[通知 / 短信 / OCR] --> B[应用层筛选]
    B -->|本地 HTTP| C[规则引擎与可选 AI]
    C --> D[账单入库与浮窗]
    D --> E[记账软件适配器]
```

## 本地通信

`LocalServerManager` 负责启动服务并等待端口绑定成功。服务只监听 `127.0.0.1:52045`。调试和发布构建均校验回环来源及 `Authorize` 请求头。

`App.onCreate()` 每次启动进程时生成随机令牌，并将它交给 `LocalNetwork` 和 `Server`。普通请求、流式请求和数据库文件传输均使用该令牌。缺失或错误的令牌会收到 HTTP 401。

完整接口见 [API 接口列表](/developer-guide/api/_index)。

## 下一步

若要开发记账应用并接入 AutoAccounting，请阅读 [开发者接入指南](/developer-guide/architecture/implementation-guide)。
