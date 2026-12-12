# 0022 · 会话只有主会话和项目会话，分支按源会话的项目归属

- 状态：已接受
- 日期：2026-12-11

## 背景

v16 把 DSH root 会话采纳成 `WORKER + taskId=null + parentSessionId=null`，侧栏用「收件箱」展示。这个「未归类 entry」不是产品分类，却长期存在：

- 用户新开标签页 / 浏览器上下文会产生一条不属于任何项目的会话，必须手工判断放哪。
- DSH 的 fork 子会话沿用源会话的 cwd，但 `MossWebControl.sessionCreated` 没有用它归属项目；分支掉进收件箱。
- 主会话是唯一的总台。如果允许主会话 fork，会分裂「唯一主会话」的语义。

同时，DSH 普通 fork 的子会话 header 不保证带 `parentSession`（源码明确 ordinary forks omit this field），不能把 `parentSessionId` 当作分支归属的唯一依据；靠 cwd 猜测也会把“项目文件夹”当成归属事实，和 Session 表里的项目记录可能漂移。

候选方案：

- **A**：保留 entry WORKER 和收件箱，只把 fork 子会话按 `parentSessionId` 归到父项目。
- **B**：保留 entry，但收件箱改成「待选择」分组。
- **C**：删除 entry；新标签页永远主会话；分支以**源会话在 Session 表里的 `taskId`** 为唯一事实，服务提供项目查询并作为创建前门禁；创建后把子会话显式 link 回同一项目。
- **D**：删除 entry，同时把 fork 做成独立的「分支树」UI。

## 决定

采用 **C**。

- Moss Session 只有两种归属：MAIN（每个 Principal 至多一条未结束的）和项目会话（`taskId` 必填）。
- 新标签页 / 根地址永远展示主会话。DSH 若产生空白 root，工作台自动归档并打开主会话；空白 root 不写入 Session ledger。
- 分支归属只认源会话在 Session 表里的 `taskId`：
  - 分支前，工作台调用 Control 的“源会话项目”接口；源会话是项目会话才允许创建，主会话 / 无项目直接拒绝。
  - 分支创建后，工作台把 `源会话 ID + 子会话 ID` 交给 Control；Control 读源会话的 `taskId`，把子会话登记成同一项目下的普通会话。
- 分支就是项目里一条普通会话：不缩进、不加分支图标、不建树。
- 主会话不产生分支：工作台客户端隐藏分支按钮、在 `sessions.fork` 调用前拒绝主会话；绕过客户端时，`POST /moss/web/session/branch` 以源会话是 MAIN 返回 `E_SESSION_IS_MAIN` 兜底。
- 项目会话行的右键接 DSH 原生 `contextMenus.open`，菜单项与原生一致；左栏消费 DSH 的置顶 / 归档状态，归档会话默认隐藏、可从视图选项找回并取消归档。
- 删除 `SessionStore.listEntry` 与 `/moss/web/session/entry`，侧栏不再有「收件箱」。
- 不新增数据库列；复用 `task_id` / `parent_session_id`。

## 理由

- **归属唯一事实在 Session 表**：源会话的项目已经在表里，不需要从 cwd 或 DSH header 二次推断；服务查询 + 创建前门禁 + 创建后 link 把“分支属于哪个项目”变成一次明确的事实读取。
- **空白 root 不应该存在**：新标签页应永远主会话；把空白 root 挡在 ledger 外，产品上只剩「已归属」。
- **cwd / parentSession 不可靠**：DSH 普通 fork 可能省略 `parentSession`；cwd 是目录事实，不是归属事实。cwd 不参与归属，也不写入采纳事件；DSH 的 `parentSession` 只随 `session/created` 上报作审计。ledger 的 `parent_session_id` 是结构字段，项目会话固定写 MAIN；它不来自 DSH 的 `parentSession`。
- **分支不需要 UI 层级**：分支只是带历史的新会话。缩进 / 树会制造「分支是子对象」的错觉，也增加多级折叠、移动、合并的假需求。方案 D 的成本高于收益。
- **主会话不可分支是产品边界**：主会话是唯一总台；主会话 fork 会和「唯一主会话」冲突。
- **原生右键不是新菜单**：项目会话行调用 DSH 原生 `contextMenus.open`，复用同一套注册、权限与动作；不另写仿制菜单。
- **不新增数据库列**：现有 `task_id` / `parent_session_id` 足够表达两种归属。

## 后果

- `SessionService.adoptRoot` 在已有 MAIN 时不再创建 entry，而是返回 pending（Control 409 `E_SESSION_UNASSIGNED`）；`adoptNewRoot` 的并发兜底从「退回 entry」改为「pending」。
- 新增 Control 接口：`GET /moss/web/session/{id}/project`（源会话项目查询）与 `POST /moss/web/session/branch`（源会话 + 子会话 link）。
- `moss-workbench-client` 的 `sessions.fork` 前置门禁：先查源会话项目，主会话 / 无项目直接拒绝；项目会话创建后调用 branch link。
- 新标签页启动检测：空白 root 自动归档并 `openMain`；不再有未归属选择面板。
- 项目会话分支登记为 `WORKER + taskId=源会话项目 + parentSessionId=主会话`；主会话 fork 无法表示为合法 Session。
- `SessionStore.listEntry` / `/moss/web/session/entry` / 工作台 `inbox` 字段删除；工作台搜索、单列表、错误态不再有收件箱。
- 原生右键带来置顶 / 归档状态消费：置顶排序、归档过滤、`显示已归档会话`；否则会出现「点了没变化」或归档后找不回。
- 主会话按钮隐藏是工作台客户端行为；DSH 权限层仍对 owner 恒允许 fork，因此 Control 分支 link 的 `E_SESSION_IS_MAIN` 拒绝必须保留。
- 生产当前没有未归类会话，不做存量迁移。
