# AutoAccounting 架构

`custom` 面向 Android 15 及以上版本，发布包包含 arm64-v8a。采集、识别、持久化和浮窗都在同一应用进程内运行。UI 通过 Kotlin 挂起函数和 Flow 访问核心，应用无需监听本地端口。

## 模块与依赖

```mermaid
flowchart LR
    app[":app"] --> core[":core"]
    app --> theme[":theme"]
    app --> ocr[":ocr"]
    app --> tap[":tap"]
    core --> ai[":ai"]
    core -. 单元测试样本 .-> fixtures[":test"]
```

| 模块 | 职责 |
| --- | --- |
| `:app` | Compose 页面、系统权限、通知和短信入口、OCR 调度、前台服务、浮窗、偏好设置、备份封装与 Android Intent |
| `:core` | Kotlin API 门面、账单分析、记账软件适配、Room、QuickJS、AI 调用及外网请求工具 |
| `:ocr` | 通过 PaddleOCR 识别截图中的文字 |
| `:tap` | 通过 Columbus、LiteRT 和设备手势支持双击背部触发 |
| `:theme`、`:ai` | 外部子模块，分别提供 UI 组件和模型提供商。宿主在 `gradle/submodules/` 维护构建脚本 |
| `:test` | JVM 场景样本与并发回放。调用方注入分析函数，正式 APK 不包含样本 |

## 进程启动与保活

`App.onCreate()` 初始化日志桥和 `CoreRuntime`，并注册 `BillExportSignal` 与 `BillService.inProcessIntentHandler`。同一个 Application 可重复调用 `CoreRuntime.init`。已注入的内存 Room 实例会保留。

`CoreRuntime.isReady()` 表示核心入口和数据库实例已准备好。原生库在 IO 调度器上异步加载，JS 执行器在第一次构建 QuickJS 前挂起等待共享加载任务。普通数据库查询无需等待原生库。进程级后台任务共享 `SupervisorJob`，一个失败的任务不会取消其他任务。

识别完成后，`BillService` 在主线程队列中直接向宿主分发账单。前台服务活跃时使用 `OverlayService`，服务尚未就绪、已销毁或用户关闭前台服务时使用 `InProcessBillOverlayHost`。两者共用入队和合并逻辑。宿主销毁时，仍在排队的账单按序交给可用宿主，已经开始保存的账单继续由应用进程处理。

常规模式由 `CoreService` 管理前台通知、OCR、双击背部和浮窗。首页状态卡在冷启动时会短暂轮询前台服务状态，重复刷新会取消上一次轮询。开启 `noForegroundService` 后，状态卡只看核心就绪状态，通知和短信仍可触发识别，浮窗由 `InProcessBillOverlayHost` 展示。`keepAliveOverlay` 和 `hideFromRecents` 分别控制透明窗和最近任务可见性。

## 核心内部边界

- `net.ankio.auto.http.api` 提供 18 个面向宿主的进程内门面，包括一木的 YiMuMcpAPI。普通调用直接访问服务或 DAO。门面统一处理 IO 调度和失败默认值，协程取消向上传递。
- `runtime` 负责启动编排。下层从 `platform.CoreProcess` 读取进程元信息、后台作用域与原生库加载任务，无需反向调用宿主。
- `analysis` 负责 `BillService`、分类、资产映射、去重、合并、转账识别、统计和分析任务。它调用 `engine` 中的 QuickJS 引擎和 `ai` 中的模型工具。
- `ledger` 通过 `ExternalLedger` 接收账单和同步选项，声明支持的能力。它不读取宿主偏好，也不启动 Activity。
- `settings` 读取和写入类型化配置。`db` 提供 Room 实体、DAO、迁移与文件操作。底层模型和通用工具不依赖分析、门面或 UI。
- `net.ankio.auto.http` 下的 `RequestsUtils`、`ClientConfig`、`ClientLogger` 供 WebDAV、云规则更新和 Pastebin 等外部请求使用。

## 账单管道与规则兼容

```mermaid
flowchart TD
    input[通知、短信、OCR] --> filter[宿主筛选与去重]
    filter --> entry[JsAPI.analysis]
    entry --> bill[BillService]
    bill --> rules[QuickJS 云规则与用户规则]
    rules -->|未命中且允许| ai[AI 识账]
    rules -->|命中| normalize[资产映射与分类]
    ai --> normalize
    normalize --> merge[入库、去重、合并与转账识别]
    merge --> panel[宿主展示浮窗]
    panel --> adapter[AppAdapterManager]
    adapter --> ledger[ExternalLedger]
```

`AnalysisParams` 传递来源包、类型、原文或图片、历史数据重放标记和手动触发标记。规则使用原来的 `data` 字符串、`window.rules` 和 `rule.obj.get(data)`，命中后附加 `ruleName` 并输出账单 JSON。分类脚本沿用原有字段和参数次序。规则拉取格式和规则执行格式均与上游保持兼容。

`AiAPI.requestStreamFlow` 收集时调用提供商，按原样传递文本片段和错误。旧回调由同一 Flow 驱动。分析任务按起止时间防重，启动时恢复待处理任务，超过 30 分钟未更新的未完成任务标为失败。报告无法提取 JSON 对象时重试一次。

## 规则调优和财务助手

- 首页、映射分段页和 AI 设置进入同一聊天页。会话只存在于页面的 ViewModel，系统语音识别结果先填入输入框。独立助手配置和记账服务商配置分别解析。密钥保存在 noBackupFilesDir 下的独立 MMKV。核心按服务商及本次请求的地址向宿主取密钥，Room 只保存分析所用的非敏感配置。端点与模型的能力缓存只存摘要和布尔值。
- `AgentLoop` 每轮最多八步，支持 OpenAI 兼容接口、Gemini、原生工具调用及 JSON ReAct。模型只能查询或提案，无法应用、回滚或调用一木写入工具。
- `AgentLedger` 通过 `YiMuConnection` 只读查询统计、分页明细及完整时段的对账数据。统计、明细与巡检分别限制在 366、180 和 90 个自然日。离线以镜像优先，按活跃凭证去重并补充本地父单，独有指标返回不可用。只有完整在线查询才报告范围内缺单和差异。误分类巡检复用已启用规则的隔离试跑。返回前按字段脱敏，按 UTF-8 字节限制到 16 KiB，合计数覆盖完整窗口。
- 编辑器和助手共用 `CategoryRuleCompiler`。`RuleChangeValidator` 拒绝脚本字段并校验目录、方向和正则。`DryRunEvaluator` 在 QuickJS 中试跑，按优先级比较近 30 天识别记录与一木镜像。用户勾选后，`RuleChangeExecutor` 在事务内重验选中操作、写入记录和前后快照。后续修改过的记录不能被旧快照覆盖。
- 近七天的一木修正另行确认，回读远端后只更新分类。撤销账单写入使用 MCP 审计页，规则回滚仅恢复规则及映射。

## 记账出口

`AppAdapterManager` 桥接偏好、信用账户判断、账本数量查询和 URI 调起。适配器返回成功后，宿主更新同步状态。内置账本直接确认本地记录，钱迹、一羽和小星使用各自的 URI 协议。一木默认也使用 URI，转账和还款会保留非空账本名与标签。

实时保存和批量同步共用写锁。取锁后和发出外部请求前都按未裁剪的原始账单核对当前版本，已删除、已合并或被改写的旧副本不会再提交。回执只在 Room 事务中确认与出站版本一致的账单。等待回执期间若用户改了账单，新版本保留待同步状态。一木的旧写入保留审计和撤销凭证，核对并撤销后可再次提交。

记账 URI 绑定目标应用的包名。每次实际调起 URI 前，宿主检查是否有已启动且尚未停止的 Activity。默认在后台保留 Edited 状态，发送一条不含账单详情的静默通知。点击后首页在前台重试，也可从首页手动同步。仅在用户明确开启后台拉起时跳过前台检查。URI 成功只代表已请求启动外部应用。一木 MCP 静默写入按回执确认，降级至 URI 时执行同样的前台检查。

一木 MCP 需要用户在记账设置中显式启用。单独试连只验证配置。切换连接或升级后遇到未标记的旧凭证时，用户需保存并确认绑定，旧关联须先核对再解除。应用作为客户端连接一木的 Streamable HTTP 服务，只允许回环地址，用户关闭回环限制后还可访问私有 IPv4 地址。请求禁用代理、重定向和自动重试。凭证保存在独立的 MMKV 命名空间，位于 noBackupFilesDir，不进入设置表和偏好备份。

- 目录同步先读取全部账本、分类、账户和标签，再以 Room 事务替换本地目录。CSV 和 XLSX 导入只更新本地历史记录。
- 静默写入在进程内串行执行。写入成功后保存写入日志和自写账单。撤销按写入的相反顺序逐个确认，已成功的步骤可以跳过。
- 连接失败时按用户偏好调起一木或保留待同步状态。业务拒绝不会再次调起一木。未关联原单的退款按带标签的收入处理。

新增适配器时在 `ledger/` 下实现 `ExternalLedger`，逐项声明 `LedgerCapabilities`，使用注入的 `LedgerSyncOptions` 和 `UriLauncher`。在宿主列表注册并为成功、调起失败和不支持的账单类型添加测试。

## 一木查账和识别缓存

选中一木并开启 MCP 后，账单页与首页最近记录通过 `YiMuLedgerReader` 查询一木。月度概览读取 `get_overview`。按月查询覆盖整月，全部时间限制为近 90 天，待处理队列不受此限制。筛选待编辑或待同步时只访问 Room。离线时回退到本地数据，账单页提供重试。

活跃写入审计将远端编号映射到本地识别上下文。已同步行的金额、分类等业务字段取自一木，待同步编辑在合并列表里优先显示。纯一木行的负数编号只用于展示。编辑和删除使用远端编号，复用写锁、目标校验与审计。打开关联行时另存本地快照，提交前校验版本和写入凭证。

启动后和保留期变更时异步执行 `BillCacheCleaner`。一木 MCP 模式只对具有已确认写入凭证的识别缓存执行 7 天或默认 30 天清理。切换记账目标不会自动清理仅在本机保存的账单。未同步、待核对或关联活跃退款的组受保护。一木模式下，外部镜像至少保留 90 天，待复核、疑似重复及活跃退款引用继续保留。清理不请求远端删除。

## 一木增量复核与退款

- 宿主按需唤醒。收到一木通知后去抖 2 秒，支付通知通过白名单及关键词过滤后在第 5 秒拉取，未命中时第 15 秒补拉。首页恢复间隔至少 2 分钟。可选的 WorkManager 任务以 6、12 或 24 小时为周期。
- `YiMuBillPuller` 在进程内串行拉取。首次和手动拉取回看 7 天，增量回看 5 分钟。按本地日历分页查询后再按毫秒过滤，全部处理完成才推进游标。
- `YiMuReviewPipeline` 用镜像、写入审计和 3 分钟 URI 指纹排除自写。疑似与本地账单重复时必须由用户决定。分类脚本、分类映射和资产映射只提交差异。默认仅建议，可选择低打扰通知或高置信自动写回。无置信度的 AI 推断保留人工确认。
- `refund` 依赖记账出口、AI 配置和数据层。候选来自最近 30 天的支出，无候选扩至 90 天，连接失败回退镜像。模型只接收脱敏摘要和至多 12 个临时序号。编辑器在高置信时预选，中置信只推荐，保存前仍可更换或取消。
- 默认策略 B 标记原单并新增退款收入。策略 A 部分冲减或全额删除，删除被业务拒绝时改用 B。如果原单已通过 B 记录部分退款收入，退清余额时继续使用 B，避免删掉整张支出后多算收入。每一步记录凭证。整组逆序撤销全部成功后才回滚余额。镜像按原始总额和累计退款分别记账，回读一木时补回策略 A 已冲减的金额。跨过写入或撤销的旧响应、仍有未决冲减的快照都不能覆盖原始金额。

## 存储、安全与备份

- Room 使用 `org.ezbook.server.db.AppDatabase` v23，保留 v22 的 18 张表并新增规则变更审计表，兼容原有实体、迁移和 `core/schemas/` 中的快照。宿主偏好通过 `SettingAPI.setBatch` 完整校验后一次写入。
- `BackupFileManager` 保持 `.pk` v203，直接调用 `DatabaseAPI.export/import` 处理 `auto.db`。文件操作由互斥锁串行化。导出使用 `VACUUM INTO` 创建快照，在副本中清除日志和凭据再压缩。导入先在暂存副本上检查数据库身份、执行迁移，并让 Room 按真实的表、列和索引校验结构。偏好目录与清单也须通过暂存校验。数据库替换时保留原库，直到偏好目录安装成功。安装失败回滚目录和数据库。关闭 MMKV 后无论成功或失败均重启应用。临时文件使用保留路径，用户自定义名称的备份不会被前缀清理误删。
- 禁止系统自动备份及设备迁移。本地和 WebDAV 备份默认不加密，含账单和识别数据。可开启 AES 加密，请在换机或卸载前另存恢复码。恢复支持旧明文 v203 包和旧加密包。恢复后需重新填写设备凭据。
- 自动轮转只处理形如 `backup_4.0-custom(203)_1700000000000.pk` 的应用文件，按时间戳决定保留顺序。WebDAV 只为回环和私有地址开放 HTTP，禁用重定向。
- 记账 AI、助手、导出和 WebDAV 的凭据与当前服务地址绑定，协议、主机或有效端口变化时清除。每日账单导出以北京时间的绝对业务日期调度，在单一查询中读取三种账单状态，按字段白名单构建请求。
- 云规则包先整体校验再进入数据库事务。系统规则按清单替换，旧托管分类映射仅在云端移除且本地未修改时淘汰。

## 验证

使用 JDK 21 和 Android SDK 37.1。单测使用 JUnit、Robolectric、内存 Room 和模拟外部提供商。数据库替换与回滚另用磁盘库验证。宿主 JVM 规则测试默认用 Node.js 执行合成 JS 脚本。安装 Python quickjs 包后可设置 AGENT_TEST_QUICKJS=1 交叉验证，Android 端只使用原有 QuickJS。

```bash
./gradlew :core:testDebugUnitTest :ocr:testDebugUnitTest :tap:testDebugUnitTest :app:testDebugUnitTest :test:test :app:assembleRelease
./gradlew :test:test
./gradlew jacocoAggregateReport
```

JaCoCo 聚合覆盖 `:app`、`:core`、`:ocr`、`:tap` 和 `:theme`。发布包保留 QuickJS、PaddleOCR 和 MMKV 所需的 JNI 入口。
