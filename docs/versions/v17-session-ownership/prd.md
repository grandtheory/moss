# v17 会话归属与工作台收口 · 需求

> 状态：需求已确认（C1，2026-12-11；同日修订：未归属 root 不再存在，分支按源会话的项目门禁）。
>
> 前置：v16 待处理 inbox 已上线（生产 `58d6dfe`）。
>
> 关联：[ADR 0021](../../decisions/0021-attention-inbox.md)（待处理 inbox）、[ADR 0022](../../decisions/0022-session-ownership.md)（会话归属）、[v16 需求](../v16-attention-framework/prd.md)。

## 用户与场景

**用户**：用项目组织日常工作的公司员工。主会话是总台，项目是工作容器；一个项目下可以有一个或多个执行会话。

**场景**：用户打开新标签页 / 新浏览器，永远看到主会话；在主会话里处理跨项目的事；在项目会话里开一个分支继续问。分支应该留在同一个项目里，未归属的空白会话不应该出现。

**现在用什么替代**：v16 把 DSH root 会话采纳成 `WORKER + taskId=null + parentSessionId=null`，侧栏显示「收件箱」；分支创建后，插件与 Control 都没有把源会话的项目带给子会话。用户看到一堆不属于任何项目的会话，只能手工判断该放哪。

## 范围

### 做

1. **会话归属只有两种结果**
   - 主会话：每个 Principal 至多一条未结束的 MAIN。
   - 项目会话：属于一个项目，`taskId` 必填；可以由项目行 `+`、`task_spawn`、或项目会话的分支创建。
   - **不存在「未归属 Session」**：DSH 产生的空白 root 不写入 Moss Session ledger；新标签页 / 根入口直接展示主会话，空白 root 自动归档并跳主会话。
   - 不存在「主会话分支」：主会话不产生分支。
2. **分支的归属以源会话为唯一事实**
   - 分支前，工作台通过服务查询**源会话**在 Session 表里的 `taskId`；源会话是项目会话才允许创建，源会话是主会话 / 没有项目则直接拒绝，不创建。
   - 分支创建后，工作台把 `源会话 ID + 子会话 ID` 交给 Control；Control 读取源会话的 `taskId`，把子会话登记成同一项目下的 `WORKER + parentSessionId=主会话`。
   - 分支不靠 `cwd` 猜测，也不靠 DSH 子会话的 `parentSession`；`cwd` 不参与归属也不写入采纳事件，DSH 的 `parentSession` 只随 `session/created` 上报作审计，不写 ledger。
   - 分支就是项目里一条普通会话：不缩进、不加分支标记、不建树。
3. **新标签页 / 根入口**
   - 打开 `moss.grandtheory.cn` 根地址或新标签页，永远展示主会话，不创建可展示的空白会话。
   - DSH 启动时若仍产生一条空白 root，工作台自动把它归档并打开主会话；它不进入 Session ledger、不进入侧栏。
   - 没有主会话时，第一个 root 成为主会话（首启）。
   - 不提供“选择项目 / 回主会话”的空白会话面板。
4. **分支入口**
   - 项目会话聊天尾部：回答下方动作行里的分支图标，28 × 28，和复制同排，位于复制之后；没有文字标签，tooltip「在新对话中分支」。
   - 最后一条完成回答的动作行常驻；早先轮次 hover / focus 才出现，分支图标 40% 透明、不可点，tooltip「仅可从已完成轮次的最后一条消息分支」。
   - 项目会话行右键接 DSH 原生会话菜单；菜单项与原生一致：置顶 / 取消置顶、重命名、标记已读 / 未读、分叉会话、复制会话 ID、归档 / 取消归档。
   - 快捷键 `session.fork`：macOS Web `⌘⇧F`，Windows Web `Ctrl+Shift+F`；与按钮、右键走同一个 `sessions.fork`。
   - 主会话：聊天尾部用 CSS 隐藏原生分支图标（DOM 仍在）；主会话是自绘入口按钮，不挂会话右键菜单；`sessions.fork` 前置拒绝主会话，正常 UI 不产生主会话分支。
5. **原生右键的连带状态**
   - 置顶：项目内置顶会话排在前面。
   - 归档：归档会话默认从项目树 / 单列表 / 搜索中隐藏；视图选项提供「显示已归档会话」，显示后可右键「取消归档」。
   - 重命名、标记已读 / 未读、复制会话 ID 复用 DSH 原生能力，不另做一套。
6. **界面收口**
   - 删除「收件箱」分组、标题、错误态、单列表占位、搜索副标题。
   - 侧栏只显示主会话、待处理、项目与项目会话。
   - 项目树只在项目下显示项目会话（含分支），不显示主会话 fork。
7. **Agent 侧边界**
   - `task_spawn` 只允许主会话调用；Worker 调用在审批前直接失败，不创建项目会话。
   - 原生 `subagent` / `subagent_fork` 继续不进入 Moss session；`origin=subagent` 继续过滤。
8. **回归与兼容**
   - 现有主会话、项目会话、task_spawn 的创建、恢复、结束、结果包链路不变。
   - 分支会话可恢复、可继续对话；父会话结束后分支仍可打开。
   - 不新增数据库列；复用已有 `task_id` / `parent_session_id`。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 临时 side chat | 与 fork 是不同交互，牵涉独立临时上下文与生命周期，本期不混在一起 | 单独交付单元 |
| 主会话分支 | 主会话是总台，分支会让「唯一主会话」语义分裂；客户端前置拒绝 | DSH 上游提供 per-session fork 权限后再评估 |
| 未归属空白会话 / 选择面板 | 新标签页应永远主会话；空白 root 不入库、自动归档 | 不做 |
| 用 cwd 猜测分支归属 | 分支归属应以源会话在 Session 表里的项目为唯一事实 | 不做 |
| 会话右键自定义菜单 | 项目会话用 DSH 原生 `contextMenus.open`；主会话不挂菜单 | — |
| 自动把新 root 归到「最近项目」 | 猜错会把内容放错项目 | 有稳定的项目上下文推断时 |
| 在选择器里直接新建项目 | 新标签页已不产生空白 root；项目从主会话创建 | 产品确认需要一步完成时 |
| 正式产品化原生 SubAgent / SubAgent Fork | 本期只做归属过滤，不改变 DSH 原生能力边界 | 有独立交付单元时 |
| 分支的合并 / 删除 / 转项目 | 本期只解决归属展示与继承 | 有明确分支管理需求时 |
| 分支树 / 缩进 / 分支标记 | 分支就是项目里一条普通会话 | 有明确分支管理需求时 |
| 项目会话之间移动 | 移动会改变历史归属和审计 | 有明确迁移需求时 |
| 生产存量未归类会话迁移 | 当前生产没有这类会话 | 出现存量时再补 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain`：只读确认 `Session` 现有约束，本版不改 | 是（领域共享面） | 所有 SessionStore、SessionService、运行时 |
| `core/application`：`SessionService.adoptRoot` 不再创建 entry；新增“源会话项目查询”；项目分支按 source task 采纳 | 是（应用层） | MossWebControl、portal、未来渠道 |
| `core/application/port`：`SessionStore` 删除 `listEntry` | 是（端口共享面） | 内存 / PG 实现、工作台 |
| `core/harness/.../MossWebControl.java`：`POST /moss/web/session/adopted`（DSH `session/created` 上报）、`GET session/{id}/project`、`POST session/branch`、移除 entry | 是（Control API） | DSH 插件、Web |
| `web/src/moss-runtime-plugin.mjs`：`session/created` / 重试带 parent/origin；不再依赖 cwd 归属 | 是（Host 契约） | 工作台 UI、Control |
| `web/src/moss-workbench-client/client.js`：新标签页回主会话；fork 前项目门禁 + 子会话 link；原生右键；置顶 / 归档消费；主会话守卫 | 是（用户界面契约） | Web 用户 |
| `core/adapters/postgres/.../JdbcSessionStore` / `core/harness/.../memory/InMemorySessionStore`：删除 `listEntry` 实现 | 否（实现） | 所有持久化实现 |
| `docs/versions/v17-session-ownership`、ADR 0022 | 是（文档权威） | 所有人 |
| 测试：`MossWebControlTest`、`SessionServiceWorkbenchTest`、`StoreContractTest`、`web/test/*` | 否 | CI |

## 多面对应

| 操作 | 界面 | API / 工具 / 其他面 |
|---|---|---|
| 新标签页 / 根地址 | 主会话 | 启动后检测空白 root：归档并 `openMain`；不写 ledger |
| 项目会话「在新对话中分支」 | 项目下一条普通新会话 | `GET session/{source}/project` 门禁 → `sessions.fork` → `POST session/branch` 链接 |
| 主会话「在新对话中分支」 | 不提供入口 | 门禁返回无 task；客户端拒绝；Control 兜底 |
| 项目会话右键 | 原生会话菜单 | `ctx.contextMenus.open({kind:'session', ...})` |
| 置顶 / 归档 | 左栏排序 / 过滤 / 显示已归档 | `useWorkspaces` 的 `pinnedSessionIds` / `archivedSessionIds` |
| 主会话创建项目会话 | 项目行 `+` / 主会话审批 | `task_spawn` 仅 MAIN；Worker 调用返回越权 |
| 原生 `subagent` / `subagent_fork` | 不出现 | 继续由 `origin=subagent` / Tool Guard 过滤 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 项目会话 fork：源会话的项目被用作门禁与归属；新会话作为项目下普通会话出现，不出现在「收件箱」 | 契约测试 + 本地 UI 走查 |
| A2 | 主会话 fork 在客户端调用前被拒绝，不创建会话；门禁 / `sessions.fork` 守卫 / Control 兜底至少两层生效 | 契约测试 + 插件测试 |
| A3 | 新标签页 / 根地址永远打开主会话；DSH 若产生空白 root，自动归档且不写 ledger | 本地 UI 走查（T12）+ 插件测试（无 MAIN / 采纳路径） |
| A4 | 没有主会话时，第一个 root 成为主会话；后续根入口仍打开主会话 | 契约测试 |
| A5 | 项目行 `+`、`task_spawn` 的项目会话创建 / 恢复 / 结束不变 | 契约测试 + 本地走查 |
| A6 | 「收件箱」分组从侧栏、单列表、搜索、错误态消失 | UI 单测 + 本地走查 |
| A7 | `task_spawn` 从 Worker 调用在审批前失败，不创建项目会话；主会话路径不变 | 插件测试 + 契约测试 |
| A8 | 原生 `subagent` / `subagent_fork` 不落 Moss session；`origin=subagent` 由插件与 Control 双重过滤 | 插件测试 + 契约测试 |
| A9 | 分支 / 归属在重启、resume、父会话结束后仍正确；不产生重复会话 | 契约测试 + 预发 |
| A10 | 现有主会话、项目会话、task_spawn、结果包链路回归通过 | `mvn verify` + 相关 web tests |
| A11 | 项目会话右键打开 DSH 原生会话菜单；分叉 / 置顶 / 归档 / 取消归档正确；主会话不挂菜单 | 本地 UI 走查（T12） |

每条验收在测试方案里至少对应一个用例；A1–A5 必须有自动化或可复现的本地 / 预发步骤。

## 依赖与前置

- v16 已上线；待处理 inbox、项目归档、ResultPack 链路沿用。
- DSH 的 `session/created` 提供 `parentSessionId` / `origin`；普通 fork 可能没有 `parentSession`，本版不依赖它。
- DSH 的 fork 是原生操作；owner 的 `session/fork` 恒允许。主会话由工作台客户端门禁 + `sessions.fork` 前置拒绝，Control 兜底。
- 不新增数据库列；Session 表继续是归属唯一事实。
- 原生 `subagent` / `subagent_fork` 继续由 Tool Guard 拒绝。

## C1 已确认（2026-12-11）

1. **会话归属**：只有主会话和项目会话；未归属空白 root 不存在；新标签页永远主会话。**确认。**
2. **分支归属**：以源会话在 Session 表里的项目为唯一事实；服务提供“源会话属于哪个项目”的接口，并作为创建分支前的门禁。**确认。**
3. **分支入口**：项目会话聊天图标 / 原生右键 / 快捷键；主会话用 CSS 隐藏原生分支图标、不挂菜单、前置拒绝。**确认。**
4. **`task_spawn` 权限**：只允许主会话；Worker 一律在审批前失败。**确认。**
