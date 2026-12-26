# 参与烽火识账（BillBeacon）

感谢你协助维护这个基于 [AutoAccounting](https://github.com/AutoAccountingOrg/AutoAccounting) 的非官方衍生项目。请把烽火识账相关的反馈与改动提交到 [AckerlyLau/BillBeacon](https://github.com/AckerlyLau/BillBeacon)，开发主线是 `master`。

## 报告问题

- 在 [Issues](https://github.com/AckerlyLau/BillBeacon/issues) 搜索相同问题。新建反馈时请注明版本、Android 版本、设备、目标记账应用、连接模式和最短复现步骤。涉及布局请补充语言、屏宽和字号。
- 识别问题请用虚构的商户、金额和账户构造样本，写明期望的方向与分类。同步问题请说明主账本、缓冲区和目标应用分别显示什么，避免重复提交真实账单。
- 请勿附上真实账单、日志原文、短信或支付截图、备份、密钥、令牌和授权头。安全问题按[安全策略](SECURITY.md)私下报告。
- 设置中的上游规则上报用于向原项目贡献规则样本，默认关闭。烽火识账的缺陷与功能建议请使用本仓库的 Issues。

## 开发与测试

准备 JDK 21、Android SDK 37.1、Build Tools 37.0.0，以及包含 `theme` 和 `ai` 子模块的源码。先看[系统架构](ARCHITECTURE.md)与[工作原理](docs/developer-guide/principles.md)，再根据变更范围选择测试。

```bash
./gradlew :app:testDebugUnitTest --tests '*BillBufferPageTest*'
./gradlew :core:testDebugUnitTest :ocr:testDebugUnitTest :tap:testDebugUnitTest :app:testDebugUnitTest :test:test
./gradlew :app:assembleRelease
```

- 页面沿用 `AnkioTheme`，不在 `:app` 直接依赖或导入 Material3。同步提供中英文文案和可访问说明，检查窄屏、明暗模式、字号及滚动。截图只用合成数据。
- 核心逻辑保持进程内调用。新增记账适配器要声明读写能力，覆盖成功、拒绝、离线和取消。通过 Room 测试库和回环模拟服务复现，避免调用真实模型、激活、上报或写账。
- 数据兼容涉及 Room v24、`.pk` 恢复和旧本地账本标识。不得改写历史 schema。涉及迁移时保留旧样本，验证失败可回滚。日志与异常只输出必要的脱敏诊断。
- 保留原作者版权头。新文件注明贡献者与 GPL-3.0 许可，第三方资源说明来源和授权。不要夹带密钥、真实样本、构建产物或无关格式改动。

## 提交评审

一份变更聚焦一个问题，说明用户可见的变化、原行为、复现步骤、执行过的测试和未验证范围。涉及权限、外部访问或数据清理时，明确写出触发条件和失败处理。贡献遵循仓库的 [GNU GPL-3.0](LICENSE)。
