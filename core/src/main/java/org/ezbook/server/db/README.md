# Room 数据层

数据库位于应用私有目录，运行时通过 `context.getDatabasePath("autoAccount.db")` 定位。备份内部名为 `auto.db`。

## 调用边界

- 应用启动时由 `CoreRuntime.init` 初始化进程内数据库。核心在挂起函数里使用 `Db.get()` 取得当前实例，宿主通过 `net.ankio.auto.http.api` 门面访问。恢复会替换数据库实例，避免长期保存 DAO。
- 需要一起提交的数据在短事务中修改。网络请求、鉴权、解压和规则包解析在事务外完成。
- `BillInfoModel` 保存本地账单及识别上下文。`external_bill` 保存外部账单镜像。旧表 `mcp_write_audit` 仅维护本地与远端账单 ID 的轻量关联，`rule_change_audit` 保存规则和映射变更快照。双向模式只清理整组已过期、已提交且无失败、待复核或退款关联的识别记录。原始数据清理须保留账单及复核引用的 `AppDataModel`。
- `SettingModel` 仅同步核心需要的设置。设备凭据由宿主提供，禁止把 API Key 或授权头写入设置、诊断日志或备份。

## 迁移和恢复

当前为 Room v24。修改实体结构时请添加并注册迁移，导出 `core/schemas/org.ezbook.server.db.AppDatabase/` 中的新版本，使用旧版数据库验证迁移。请保留历史快照。

`Db.export` 在独立快照上移除日志和设备凭据。`Db.import` 先在暂存文件上校验及迁移，再替换当前库。偏好安装回调执行时原库仍保留，若安装失败，调用方回滚偏好，核心恢复原库。回归用例应包含 v21、v22、v23 迁移至 v24、v203 备份恢复和文件库回滚。
