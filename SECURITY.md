# 烽火识账（BillBeacon）安全策略

## 支持版本

当前维护 **BillBeacon 1.x** 的最新发布版。安装包名为 `com.ackerly.billbeacon`。旧定制版与上游原版有各自的包名和发布渠道，报告问题时请写明实际版本、安装来源和 Android 版本。

## 报告安全问题

1. 如果问题可能导致数据泄露、越权读取、误写账本或未授权上传，请优先在 [AckerlyLau/BillBeacon 的 Security Advisories](https://github.com/AckerlyLau/BillBeacon/security/advisories) 中使用 [Report a vulnerability](https://github.com/AckerlyLau/BillBeacon/security/advisories/new) 私下报告。
2. 如果私密报告入口不可用，请在 [BillBeacon Issues](https://github.com/AckerlyLau/BillBeacon/issues) 请求私下联系，仅说明受影响版本和问题类别。请勿公开漏洞细节或可复现攻击的材料。普通使用问题可直接在 Issues 讨论。
3. 私密报告请提供触发前提、最短复现步骤、预期与实际结果、影响范围及可用的临时缓解办法。优先使用合成账单、临时账本和本机模拟服务。修复信息会随[项目发布](https://github.com/AckerlyLau/BillBeacon/releases)更新。

**任何报告都不需要真实凭据或账务原文。** 请勿上传数据库、`.pk` 备份、支付截图、原始通知或短信、完整日志、授权头、会话记录、令牌、激活码、密钥或恢复码。若凭据已泄露，请立即在对应服务撤销或轮换，并清理公开副本。

## 使用时的数据边界

- 仅为选用的通知监听、短信、OCR、悬浮窗和语音功能授权。锁屏通知可能显示分类与金额，可在系统中隐藏内容或在交互设置中关闭记账结果通知。
- 一木本地 MCP 默认限制在本机回环地址。放宽到局域网前，请确认设备与网络可信。避免通过不可信网络传输明文 HTTP。
- OCR 可在设备处理。开启 AI 视觉、识账、分析或助手后，相关图像、文本或样本可能发往所选服务商。请核对端点与服务商的数据政策。
- 云规则下载与激活由上游作者提供。向上游报告样本默认关闭。开启后若主动上报，数据会传至上游的 `bin.ankio.net`。安全问题请使用上方私密报告渠道。
- 系统云备份和设备迁移已禁用。应用内本地或 WebDAV 备份默认不加密，仍含账单和识别数据。需要时请开启加密，将恢复码与备份分开保存。

[返回项目首页](README.md) · [贡献指南](CONTRIBUTING.md)
