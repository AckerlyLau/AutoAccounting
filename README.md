# AutoAccounting · 独立自用定制版（Android 15+ / 一木记账优化）

> [!NOTE]
> 本仓库是从开源项目 [AutoAccountingOrg/AutoAccounting](https://github.com/AutoAccountingOrg/AutoAccounting) Fork 而来的**独立自用版本（默认主分支 `master`，由原 `custom` 定制分支晋升）**，现已脱离上游主线代码同步，**仅保留对上游云规则库（QuickJS 规则引擎）的兼容**。<br />
> 项目重点针对 **Android 15+ 高版本非 Root 机型** 与 **一木记账** 使用场景进行长期精简、隐私加固与深度功能定制。

<p align="center">
  <a href="https://github.com/AckerlyLau/AutoAccounting/releases">📦 下载 Release</a> •
  <a href="ARCHITECTURE.md">🏗️ 架构文档</a> •
  <a href="https://github.com/AutoAccountingOrg/AutoAccounting">🔗 原开源项目</a>
</p>

---

|                                                       |                                                       |                                                       |
|-------------------------------------------------------|-------------------------------------------------------|-------------------------------------------------------|
| ![image.png](assets/image_1771222149070_ecb274a1.png) | ![image.png](assets/image_1771222288476_f37f0b31.png) | ![image.png](assets/image_1771222334329_4fcf9dc0.png) |
| ![image.png](assets/image_1771222373945_faff7214.png) | ![image.png](assets/image_1771222402843_9a3e6a53.png) | ![image.png](assets/image_1771222428672_94d364bd.png) |
| ![image.png](assets/image_1771222480028_375268c1.png) | ![image.png](assets/image_1771222526926_c1ac91fa.png) | ![image.png](assets/image_1771222597800_30025ab3.png) |
| ![image.png](assets/image_1771222779211_4868be41.png) | ![image.png](assets/image_1771222817301_36da5586.png) | ![image.png](assets/image_1771222865814_511ec9f6.png) |

## ✨ 相对原版的核心定制

| 维度 | 定制内容 |
|---|---|
| 📱 **面向高版本安卓机（Android 15+）** | 全模块 `minSdk = 35`、仅保留 `arm64-v8a`；彻底移除 Xposed / LSPatch / Root / Shell 与旧系统兼容代码；禁用 V1 签名 |
| 🔋 **低打扰后台与保活** | 默认关闭常驻 1px 透明悬浮窗（消除系统「正在其他应用上方显示」提醒）；新增「隐藏后台（最近任务）」与「无前台服务保活模式」（同进程浮窗宿主，可随时切回前台服务） |
| 📒 **账本与账单缓冲区** | 启用一木 MCP 时，账单页直接读写一木，离线时只读缓存。未提交、失败和待复核记录集中在账单缓冲区，可查看来源、比较重复账单或批量处理。单向适配器和本地记账继续使用本地账单。 |
| 🤖 **内置 AI 账务与规则助手** | 统一会话页集成自然语言/语音规则调优（4 道确定性护栏 + QuickJS 隔离 Dry-Run + 勾选确认落库 + 整批幂等回滚）与只读财务查账、跨期对比、五维对账巡检；支持复用记账 AI 或独立配置跨服务商强模型 |
| 🔐 **隐私与安全加固** | 彻底移除 Bugly 上报与自动应用更新打扰；关闭系统云备份与设备迁移（`allowBackup=false`），保留应用内 `.pk` 手动备份与本地异常日志；核心在应用进程内直连，无需开放本地端口 |
| ⚡ **识账与性能提速** | 兼容上游 QuickJS 云规则库；AI 默认关思考模式加速识账并清洗 Markdown 围栏；卡尾号本地映射前置于 AI；配置同步合并为单次原子批处理 |

## 📥 账单采集与支持软件

- **采集方式（免 Root）**：通知监听、银行/支付短信、无障碍截图 OCR（支持手动、磁贴、记忆页面自动触发与双击背部触发）。
- **记账软件适配**：重点优化 **[一木记账](https://www.yimuapp.com/)**，同时保留本地账本、钱迹、一羽记账、小星记账的公开接口适配。

> 启用远程 AI 识账/分析时，仅会将必要的待识别内容发送给你自行配置的 AI 服务商。

## 账单缓冲区

从账单页或「待识别」顶栏打开。账单页顶部也会列出待确认或提交失败的账单。先查看失败原因，再编辑或重试。若连接中断时无法确定一木是否已记账，请先核对一木中的记录。

- **待复核** 支持比较两张账单，按信息完整度推荐一侧。可以保留已有账单、用新信息更新原单，或明确保留两笔。分类建议也在此处理。
- **已提交** 可以查看来源、测试和调整规则、打开映射设置或 AI 助手。需要修改一木中的金额时，在联网状态下从账单页编辑。
- **保留时间** 可选 7 天或 30 天。未提交、失败和待复核记录不因超期被自动清理。删除远端账单会保留本地处理历史。切换到一木 MCP 后，只存在于本地账本的原单也会保留。

## 记账通知与气泡

在「设置 › 交互设置 › 通知设置」选择提醒方式。两类系统通知默认开启，可分别关闭。只想在需要处理时收到提醒，可以关掉记账结果通知和自动记账气泡，保留待处理与复核通知。

| 系统通知 | 收到提醒时 | 点击后 |
|---|---|---|
| 记账结果 | 自动记账成功，显示分类和金额，如「餐饮 · -¥25.00」 | 查看缓冲区「已提交」 |
| 待处理与复核 | 有分类建议或疑似重复账单 | 打开「待复核」对照处理 |
| 待处理与复核 | 后台无法打开记账应用 | 回到前台同步待提交账单 |
| 待处理与复核 | 一木 MCP 或退款同步失败 | 打开「未提交」查看原因、编辑或重试 |

记账成功不会覆盖待处理提醒。系统通知需要允许应用发送通知。即使没收到提醒，也可以从账单页打开缓冲区查看处理状态。

提示气泡默认使用系统 Toast，无需悬浮窗权限。选择「彩色悬浮气泡」后，可将气泡放在屏幕顶部、中间或底部。没有悬浮窗权限时会自动改用系统 Toast。

## 🗺️ 自用演进路线

- **Phase 1（已完成）**：移除 Xposed/Root/旧版兼容、`minSdk = 35`、本地通信与隐私加固、卡尾号前置映射、一木参数补齐。
- **Phase 2A（已完成）**：彻底移除本地 52045 HTTP 层（下线 Ktor/Netty 与 `:client`），演进为进程内直连 `:core` 架构与 `Flow` 流式输出，APK 瘦身至单 DEX。
- **Phase 2B（已完成）** 一木本地 MCP 支持目录同步、静默记账、通知哨兵和新单复核。退款通过本地筛选与 AI 二次判断匹配原消费，支持冲减原支出或新增退款收入。
- **Phase 2C（已完成）**：以一木 MCP 为唯一权威读源驱动账单/首页/月度汇总卡片，支持一木原单直接原地编辑与删除，以及可配置 7/30 天已同步本地上下文缓存自动裁剪。
- **Phase 3A（已完成）**：内置 AI 规则调优助手（独立强模型双配置、原生 `tools` / ReAct 双协议、4 道校验护栏、QuickJS 近 30~90 天 Dry-Run 预演、Room v23 整批审计与一键回滚、原生语音输入）。
- **Phase 3B（已完成）**：在同一对话窗口接入 10 项财务统计、跨期对比、多条件分页查账与五维自动对账巡检（严格只读、字段脱敏与 16 KiB 裁剪、离线诚实降级、巡检误分类直连规则调优闭环）。

## ⬇️ 下载与安装

- 前往本仓库 [Releases](https://github.com/AckerlyLau/AutoAccounting/releases) 下载 `arm64-v8a` 正式签名 APK（要求 Android 15+）。
- 后续同一分支发布的正式 Release 均使用同一签名证书，可直接覆盖安装保留本地数据与权限。
- 应用内 `.pk` v203 备份默认不加密。需要加密时，在「数据管理」开启并另存恢复码。支持恢复旧明文包和历史加密包，Room v24 可从 v21、v22 或 v23 迁移。一木令牌、AI 密钥等凭据仅保存在本机。

## 🛠️ 本地编译

环境要求：JDK 21、Android SDK 37.1、Build-Tools 37.0.0。

```bash
git submodule update --init --recursive
./gradlew :core:testDebugUnitTest :ocr:testDebugUnitTest :tap:testDebugUnitTest :app:testDebugUnitTest :test:test
./gradlew :app:assembleRelease
```

## 🙏 致谢与许可

本项目 Fork 自 [AutoAccountingOrg/AutoAccounting](https://github.com/AutoAccountingOrg/AutoAccounting)，感谢原作者 [Ankio](https://www.ankio.net) 及开源社区的卓越贡献。

Copyright © 2026 [Ankio](https://www.ankio.net) & AutoAccounting Custom Contributors.<br />
This project is licensed under the [GPL-3.0 License](LICENSE).
