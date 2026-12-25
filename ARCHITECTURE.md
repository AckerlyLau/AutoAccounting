# AutoAccounting 架构设计文档

> 4.0.2-custom · Android 15+

## 1. 系统概述

AutoAccounting 从通知、短信和无障碍截图中识别账单。应用进程内的服务负责处理规则、按需调用 AI、保存账单和触发浮窗。记账软件适配器负责将账单同步到用户选择的应用。

## 2. 模块架构

```mermaid
flowchart LR
    app[":app"] --> client[":client"]
    app --> server[":server"]
    app --> theme[":theme"]
    app --> ocr[":ocr"]
    app --> tap[":tap"]
    client --> server
    server --> ai[":ai"]
```

### 2.1 模块列表

| 模块 | Namespace | 类型 | 最小 SDK | 职责 |
|------|-----------|------|----------|------|
| `:app` | net.ankio.auto | Application | 35 | UI + 业务编排 + 服务管理 |
| `:server` | org.ezbook.server | Library | 35 | 核心数据层 + 规则引擎 + 本地 HTTP Server |
| `:client` | net.ankio.auto.client | Library | 35 | HTTP Client + 共享数据模型 |
| `:ocr` | net.ankio.ocr | Library | 35 | PaddleOCR 封装 |
| `:tap` | net.ankio.tap | Library | 35 | 双击背部手势识别 |
| `:test` | (java-library) | JVM Library | - | 纯 JVM 测试共享库 |
| `:theme` | (Git 子模块) | Library | - | UI 主题封装 |
| `:ai` | (Git 子模块) | Library | - | AI 服务接入 |

---

## 3. 数据流

### 3.1 账单采集管道

1. `NotificationService`、`SmsReceiver` 或 `OcrService` 采集支付信息。
2. 应用通过 `:client` 提交分析请求。`BillService` 协调规则匹配、分类、资产映射和账单处理。卡尾号唯一匹配时直接采用本地结果，跳过 AI 资产映射。
3. 账单存入 Room。应用按设置显示浮窗、等待确认或调用记账软件适配器。

### 3.2 本地通信

`LocalServerManager` 在后台线程启动 Netty，仅绑定 `127.0.0.1:52045`。`App.onCreate()` 生成进程内随机令牌，赋给 `Server.authToken` 和 `LocalNetwork.authToken`。调试和发布构建均校验回环地址及 `Authorize` 请求头，鉴权失败返回 HTTP 401。

`PrefManager.syncAllToBackend()` 将可同步的设置组成字符串映射，通过 `POST /setting/setBatch` 一次提交。服务端校验完整请求后调用 `SettingDao.insertAll()` 批量写入。单项更新仍使用 `/setting/set`。

### 3.3 数据与备份

账单库位于应用私有目录，Room 数据库版本为 21。应用内 `.pk` 备份兼容 v203，数据库导入和导出使用与普通请求相同的令牌。旧备份中的工作模式字段会被忽略。

---

## 4. 核心子系统

### 4.1 规则引擎 (`:server/engine`)

- **技术栈：** QuickJS (quickjs.android)
- **能力：** 用户自定义 JS 规则匹配账单，支持关键词/正则/金额提取
- **管理 API：** `:server/server/RuleRoutes.kt`

### 4.2 本地 HTTP Server (`:server/server`)

- **技术栈：** Ktor (Netty)
- **路由模块：**

| 路由文件 | 功能 |
|----------|------|
| `BaseRoutes.kt` | 健康检查 |
| `JsRoutes.kt` | **核心**：JS 执行 + 智能账单分析 |
| `BillRoutes.kt` | 账单 CRUD + 生命周期 |
| `DataRoutes.kt` | 原始数据管理 |
| `SettingRoutes.kt` | 系统设置 |
| `DatabaseRoutes.kt` | DB 备份/恢复 |
| `LogRoutes.kt` | 系统日志 |
| `CategoryRoutes.kt` | 收支分类管理 |
| `CategoryRuleRoutes.kt` | 自动分类规则 |
| `CategoryMapRoutes.kt` | 分类名称映射 |
| `AssetsRoutes.kt` | 资产账户管理 |
| `AssetsMapRoutes.kt` | 资产名称映射 |
| `BookRoutes.kt` | 记账账本管理 |
| `AiApiRoutes.kt` | AI 服务集成 |

### 4.3 AI 集成 (`:server/ai`)

- **路由：** `AiApiRoutes.kt`
- **能力：** 智能账单补全、自动分类建议、智能纠错
- **配置：** `USE_AI` 设置项控制开关

### 4.4 数据库 (`:server/db`)

- **技术栈：** Room + KSP
- **模型：**

| 模型 | 职责 |
|------|------|
| `AppDataModel` | 原始 App 数据 / 通知 |
| `BillInfoModel` | 识别到的账单 |
| `AssetsModel` | 资产信息 |
| `LogModel` | 系统日志 |
| `SettingModel` | 系统设置 |
| `RuleModel` | 规则（用户规则 + 云规则） |

### 4.5 后台运行与浮窗

常规模式由 `CoreService` 管理前台通知、OCR、双击背部监听及浮窗。`noForegroundService` 开启后，通知和短信仍可触发本地分析，账单浮窗由 `InProcessBillOverlayHost` 展示。`keepAliveOverlay` 控制常驻透明窗，`hideFromRecents` 控制最近任务可见性。

### 4.6 OCR 模块 (`:ocr`)

- **技术栈：** paddleocr4android
- **ABI 限制：** arm64-v8a（仅 Android 设备）
- **用途：** 屏幕截图 + OCR 文本提取 + AI 解析

### 4.7 Tap 模块 (`:tap`)

- **技术栈：** Google Columbus + LiteRT (ML Runtime) + Samsung 手势
- **用途：** 识别双击背部手势并触发 OCR

---

## 5. 依赖关系

### 5.1 编译依赖

```
:app
├── implementation(:server, :client, :theme, :ocr, :tap)
├── Jetpack Compose + :theme
├── OkHttp, Gson, MMKV, Zip4j, Coil
└── LeakCanary (debug 内存泄漏检测)

:server
├── implementation(:ai)
├── Room (KSP) + KTX
├── Ktor Server (Netty + Gson)
├── QuickJS
├── OkHttp, Gson
└── Kotlin Reflect

:client
├── api(:server) ← 共享模型，暴露 Server 全部实现 ⚠️
├── OkHttp, Gson
└── Coroutines

:ocr
├── paddleocr4android
└── Core KTX

:tap
├── LiteRT (ML Runtime)
└── AppCompat, Core KTX
```

### 5.2 外部依赖 (Git 子模块)

| 子模块 | 仓库 | 职责 |
|--------|------|------|
| `:theme` | android-kotlin-ui/theme | UI 主题封装 + 组件库 |
| `:ai` | android-kotlin-ui/ai | AI 服务接入 |

---

## 6. 构建配置

### 6.1 版本信息

| 配置 | 值 |
|------|-----|
| 版本号 | 4.0.2-custom |
| 版本码 | 动态生成 `YYYYMMDD` |
| ApplicationId | net.ankio.auto |
| Compile SDK | 37.1 |
| Target SDK | 36 |
| Min SDK | 35 (Android 15) |
| Java 版本 | 21 |
| Kotlin JVM Target | 21 |

### 6.2 ABI 过滤

| 模块 | Debug | Release |
|------|-------|---------|
| :app | arm64-v8a + x86_64 | arm64-v8a |
| :ocr | arm64-v8a | arm64-v8a |

### 6.3 测试覆盖率

- **工具：** JaCoCo
- **覆盖模块：** `:app`, `:client`, `:server`, `:theme`, `:ocr`, `:tap`
- **聚合命令：** `./gradlew jacocoAggregateReport`
- **测试框架：** JUnit + Robolectric + Mockito
- **UI 测试：** Compose UI Test (debug 变体)

---

## 7. 已知架构问题

### 7.1 ⚠️ `:client` 的 `api(:server)` 暴露过宽

**问题：** `client/build.gradle.kts` 使用 `api()` 而非 `implementation()` 引用 `:server`，导致整个 Server 实现（Room DAO、Ktor Server、QuickJS 引擎、AI Provider）都暴露给调用方。

**影响：** 依赖 `:client` 的模块可以直接访问数据库 DAO 和 Server 内部逻辑。

**建议：** 将共享模型提取到独立模块（如 `:shared-models`），`:client` 仅 `implementation(:server)`。

### 7.2 ⚠️ `:app` 测试依赖膨胀

**问题：** `app/build.gradle.kts:196-205` 的 `testImplementation` 包含 Ktor Server、Room、WorkManager 测试库等与 App UI 无关的依赖。

**影响：** 增加编译时间、APK 体积风险、依赖冲突概率。

### 7.3 子模块的构建配置

宿主通过 `settings.gradle.kts` 将 `:ai` 与 `:theme` 的构建脚本指向 `gradle/submodules/`。库的源文件由 Git 子模块提供。

---

## 8. UI 结构 (`:app`)

- **技术栈：** Jetpack Compose + `:theme` 组件库
- **Screen 数量：** 40+
- **主要页面分类：**

| 页面 | 说明 |
|------|------|
| Home | 首页（账单卡片） |
| Bill | 账单列表/详情 |
| Book | 账本管理 |
| Category | 分类管理 |
| Analysis | 统计分析 |
| Setting | 设置页 |
| ... | 其他业务页面 |

---

## 9. 扩展性

### 9.1 添加识别规则

根据通知、短信或 OCR 采集的数据编写规则，在脱敏样本上验证金额、分类和账户映射。

### 9.2 新增 Rule 路由

1. 创建 `NewFeatureRoutes.kt`
2. 定义路由扩展函数
3. 在 `ServerApplication.kt` 注册
4. 使用统一 `ResultModel` 响应格式
5. 添加完整文档注释

### 9.3 新增记账软件适配

1. 在 `:app/adapter/` 下创建适配类
2. 参考 `QianJiAdapter` 或 `YiMuAdapter` 实现公开接口调用
3. 在 `AppAdapterManager` 注册并添加 URI 测试

---

## 10. 安全与隐私

- 系统云备份和设备迁移均排除应用数据。用户可在应用内手动备份。
- 远程 AI 和第三方记账软件会接收完成相应任务所需的数据。
- 本地 HTTP 客户端直连回环地址，禁止重定向。流式请求复用同一个 OkHttp 客户端。
- Release 使用 V2 和 V3 签名。缺少正式签名配置时，开发构建回退到调试证书。
- **Lint 检查：** 开启 `MissingPermission`、`WrongConstant` 等严格检查
- **ProGuard：** Release 开启 R8 优化（禁用混淆 `-dontobfuscate`）
