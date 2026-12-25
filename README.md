![AutoAccounting](https://socialify.git.ci/AutoAccountingOrg/AutoAccounting/image?description=1&font=Bitter&forks=1&issues=1&logo=https%3A%2F%2Fcdn.jsdelivr.net%2Fgh%2FAutoAccountingOrg%2FAutoAccounting%404.0.1-Stable.20260216_0950%2Flogo%2Fapple-touch-icon.png&name=1&owner=1&pattern=Circuit%20Board&pulls=1&stargazers=1&theme=Auto)

<p align="center">
  <b>AutoAccounting · Android 15+ 定制版</b><br />
  <code>custom</code> 分支通过通知、短信和无障碍截图识别账单。支持本地规则和可选的 AI 辅助，无需 Root 或修改其他应用。
</p>

<p align="center">
  <a href="https://ez-book.org/">📖 文档</a> • <a href="https://github.com/AutoAccountingOrg/AutoAccounting/issues">🐛 反馈</a> • <a href="https://github.com/orgs/AutoAccountingOrg/projects/1/views/2">📋 路线图</a>
</p>

---

|                                                       |                                                       |                                                       |
|-------------------------------------------------------|-------------------------------------------------------|-------------------------------------------------------|
| ![image.png](assets/image_1771222149070_ecb274a1.png) | ![image.png](assets/image_1771222288476_f37f0b31.png) | ![image.png](assets/image_1771222334329_4fcf9dc0.png) |
| ![image.png](assets/image_1771222373945_faff7214.png) | ![image.png](assets/image_1771222402843_9a3e6a53.png) | ![image.png](assets/image_1771222428672_94d364bd.png) |
| ![image.png](assets/image_1771222480028_375268c1.png) | ![image.png](assets/image_1771222526926_c1ac91fa.png) | ![image.png](assets/image_1771222597800_30025ab3.png) |
| ![image.png](assets/image_1771222779211_4868be41.png) | ![image.png](assets/image_1771222817301_36da5586.png) | ![image.png](assets/image_1771222865814_511ec9f6.png) |

## ✨ 核心功能

| 功能                | 说明                                                                                       |
|-------------------|------------------------------------------------------------------------------------------|
| 🖥️ **屏幕识别（OCR）** | 通过无障碍服务截图，支持手动识别、双击背部和已记住页面自动识别 |
| 📥 **通知与短信** | 按授权读取支付提醒，结合白名单、关键词和规则筛选账单 |
| 🧠 **规则驱动记账**     | 通过自定义规则自动识别消费与收入信息，支持关键词匹配、正则表达式、金额提取等多种配置方式                                             |
| 🤖 **AI 智能辅助**    | 集成 AI 识别技术，智能解析短信、推送、截图等内容，支持自动补全、智能纠错与分类建议                                              |
| 🔐 **数据与备份** | 账单库保存在应用私有目录。系统云备份和设备迁移已关闭，换机前请在应用内导出并妥善保存 .pk 备份 |

启用远程 AI 服务后，识别所需的内容会发送给你配置的服务商。同步到记账软件时，应用会将账单字段交给所选软件。

## 💸 支持的记账软件

自动记账是一个**账单信息采集插件**，需要配合专业记账软件使用才能实现完整的记账流程。目前支持：

|                             软件名称                             |  兼容版本   |              备注              |
|:------------------------------------------------------------:|:-------:|:----------------------------:|
|               [钱迹记账](https://www.qianji.app/)                | 4.1.0+  | 使用公开记账接口 |
| [一羽记账](https://www.coolapk.com/apk/com.github.nicekid1.yiyu) | v6.3.2+ |              —               |
|               [一木记账](https://www.yimuapp.com/)               |    —    | 转账和还款支持账本与标签 |
|    [小星记账](https://www.coolapk.com/apk/com.xstar.chenzhuo)    | v3.5.0+ |              —               |

> 受限于各个软件的接口实现方式，功能支持情况有所不同，详见
> 👉 [记账软件选择](https://www.ez-book.org/%E7%94%A8%E6%88%B7%E6%89%8B%E5%86%8C/%E5%87%86%E5%A4%87%E5%B7%A5%E4%BD%9C/%E8%AE%B0%E8%B4%A6%E8%BD%AF%E4%BB%B6%E9%80%89%E6%8B%A9.md)

## 🚀 快速开始

1. 在 Android 15 或更高版本的 arm64 设备上安装定制版，按引导完成悬浮窗等权限设置。
2. 按需授予通知使用权和短信权限。使用 OCR 时，在系统无障碍设置中开启对应服务。
3. 选择目标记账软件，配置识别规则和同步选项。可从快捷设置磁贴或桌面快捷方式触发 OCR。
4. 根据设备选择保活方式。无前台服务模式保留同进程账单浮窗，双击背部常驻监听需要前台服务。

## ⬇️ 上游版本下载

以下链接指向上游版本。定制版请使用本分支的构建产物。

|                                                                           版本                                                                            |                说明                 |
|:-------------------------------------------------------------------------------------------------------------------------------------------------------:|:---------------------------------:|
| [Canary](https://cloud.ankio.net/%E8%87%AA%E5%8A%A8%E8%AE%B0%E8%B4%A6/%E8%87%AA%E5%8A%A8%E8%AE%B0%E8%B4%A6/%E7%89%88%E6%9C%AC%E6%9B%B4%E6%96%B0/Canary) | 每隔 3 小时自动构建，可能有新功能或 bug 修复，不保证可用性 |
|   [Beta](https://cloud.ankio.net/%E8%87%AA%E5%8A%A8%E8%AE%B0%E8%B4%A6/%E8%87%AA%E5%8A%A8%E8%AE%B0%E8%B4%A6/%E7%89%88%E6%9C%AC%E6%9B%B4%E6%96%B0/Beta)   |  测试版本，已通过小规模测试，具备高可用性，但仍可能存在 BUG  |
| [Stable](https://cloud.ankio.net/%E8%87%AA%E5%8A%A8%E8%AE%B0%E8%B4%A6/%E8%87%AA%E5%8A%A8%E8%AE%B0%E8%B4%A6/%E7%89%88%E6%9C%AC%E6%9B%B4%E6%96%B0/Stable) |           稳定版本，只修复 bug            |

## 🔍 常见问题自查

> [!TIP]
> 遇到问题时，请按以下步骤排查：
> 1. 检查数据中是否有相关的支付数据（没有可能是 bug）
> 2. 支付数据未被规则匹配？检查规则页面是否有对应规则（没有规则可长按首页更新按钮强制更新）
> 3. 有对应规则还没匹配上？检查日志是否报错（有报错请反馈 GitHub Issue）
> 4. 一切正常仍无法识别？点击数据页面的上传按钮上传数据到云端等待适配

## 🛠️ 编译步骤

在当前仓库的 `custom` 分支使用 JDK 21、Android SDK 37.1 和 Build-Tools 37.0.0。

```bash
git submodule update --init --recursive
./gradlew :app:assembleRelease
```

使用 [Android Studio](https://developer.android.com/studio) 打开项目，等待自动配置完成后，点击菜单
`Build` → `Build Bundle(s) / APK(s)` → `Build APK(s)`。

## 🎉 参与贡献

我们诚挚邀请开发者与用户参与到自动记账项目中来！

- 🐛 **提交 Issue**：反馈使用问题或建议新功能
- 🔧 **发起 Pull Request**：改进代码逻辑或完善文档
- 📁 **分享规则配置**：帮助更多用户优化使用体验

> [!IMPORTANT]
> 提交代码/PR 前请**务必**先阅读 [贡献指南](CONTRIBUTING.md)。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=AutoAccountingOrg/AutoAccounting&type=Date&theme=dark" />
  <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=AutoAccountingOrg/AutoAccounting&type=Date" />
  <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=AutoAccountingOrg/AutoAccounting&type=Date" />
</picture>

## 📝 License

Copyright © 2026 [Ankio](https://www.ankio.net).<br />
This project is [GPL3.0](https://github.com/AutoAccountingOrg/AutoAccounting/blob/master/LICENSE) licensed.
