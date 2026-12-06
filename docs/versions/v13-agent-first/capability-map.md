# v14 能力盘点与嫁接方案

> 状态：**v14 输入，不是 v13 契约**。基于当前 `feat/v13-agent-first` 工作区（v12 生产基线 + v13 文档）的代码盘点；不写代码，只回答「现在有什么、怎么接到目标架构上」。
>
> 目标架构见 [`product-architecture.html`](product-architecture.html)：**主会话 + 工作项 + 会话**；Task 只做归类，Session 是执行单元，焦点只归用户。

## 0. 结论

**骨架大约有 70%，不需要重写内核，但需要把 DSH 原生的 subagent 树接成产品层。**

- **最大的加速器**：DSH 0.2.3 已经自带 subagent 树、子会话 UI、继续、等待、中断和 `@` 引用。主会话派子会话这件事，DSH 已经能做，Moss 不需要自己造执行内核。
- **最大的缺口**：Task / Attention 的数据模型、子会话纳入 Moss ledger、spawn 审批、事件持久化、产品级 UI。
- **最重要的改造**：把「一个 scope 一个当前会话」改成「一个 MainSession + 多个 child Session」；把「子会话不记账」改成「子会话记账，但工具授权仍归到 root」。
- **不建议**：另起一套会话运行时、把 Task 做成工作流引擎、让 Agent 控制焦点、让子会话直接向 UI 发指令。

---

## 1. 现有能力清单

### 1.1 可直接复用

| 能力 | 现有落点 | 现状 | 对目标架构的作用 |
|---|---|---|---|
| **身份与归属链** | `TenantService` / `TenancyService` / `Principal` / `Workspace` / `Agent` / `SessionScope` | GT OIDC → Principal；一个 Human 一个 Workspace、一个 main Agent；PG 持久化 | MainSession 和所有 child Session 都挂同一个 HumanPrincipal |
| **文件隔离** | `PosixWorkspaceFiles`、`RuntimeLocation` | 每 Principal 一个 UID；`workspace/sessions/tmp/home/.dsh-home`；700；profile overlay；`.env` 600 | Task 文件夹 / 子会话工作区可以直接加在 Principal 根下，不需要新隔离机制 |
| **DSH Web Host** | `DshWebHost`、`MossWebControl`、`DshHostLauncher` | 一个 Principal 一个 stock DSH Web Host；一个 Host 内可有多个 DSH Session | MainSession 就是 Host 里的 root Session |
| **DSH 原生 subagent** | `@deepseek-ai/dsh-subagent`、`dsh-tool-subagent`、`dsh-tool-subagent-control`、`dsh-client-ui-subagent` | `subagent` / `subagent_fork` 创建子会话；`send_message` 继续/引导；`list_agents` 发现；`wait_agent` 等待；DSH Web UI 有「子智能体」分栏、面包屑、续接输入 | **这就是 child Session 的运行时**，不用另造 |
| **Session ledger** | `Session`、`SessionStore`、`JdbcSessionStore`、`TenancyService.adoptSession` | PG `sessions` 表；DSH root session 可采纳；`source=MOSS/DSH`；`resumable` | 加 `task_id` / `role` / `parent_session_id` 后就是产品会话表 |
| **Runtime 生命周期** | `SessionKernelRegistry`、`DshRuntime`、`IdleRuntimeReaper` | 一轮、stop、resume、idle 回收、模型切换；CLI/Feishu 路径 | Web 路径主要用 DSH Host；CLI/Feishu 后续可复用 |
| **Tool Guard** | `ToolGuardService`、`ToolGuardHttpServer`、`moss-tool-guard.mjs`、`tool-catalog.json` | 工具授权/审计、路径策略、grant/risk；子会话工具调用归到 root；fail-closed | spawn 审批、外部动作审批、审计都可以长在这上面 |
| **审批存储** | `ToolApproval`、`ToolGuardStore`、`ApprovalPort` | 有 pending/approved/denied/expired 与单次消费；`ApprovalPort` 当前是 `NOOP` | 可复用为 AttentionItem 的审批底座；需要产品通知/UI |
| **Portal** | `core/portal`：OIDC、HostManager、ProxyService、WebSocket | 登录、Host 启动、HTTP/WS 反代、Cookie 交换；一个 Principal 一个 Host | 产品 UI 继续走 portal；不用重建登录/反代 |
| **审计** | `portal_events`、`web_turns`、`tool_authorizations` | 登录/Host 生命周期、turn、工具授权事实 | 加 `session_events` / `attention_items` 后形成产品事件账本 |
| **测试与 CI** | `ArchitectureTest`、PG 契约测试、隔离探针、DSH 契约测试 | 依赖方向、PG、UID、DSH fail-closed 都有测试 | 新能力沿用同一套 contract test 风格 |

### 1.2 DSH 已经提供、但 Moss 还没接的能力

| DSH 能力 | 现状 | 对目标架构的含义 |
|---|---|---|
| `subagent` / `subagent_fork` | dsh-base 默认提供；Moss 没有产品级封装 | MainSession 可以用它创建 child Session |
| `send_message` | 可向同一 subagent 树中的成员发消息；已完成 child 可继续 | 对应「Resume / 继续会话」，不需要审批 |
| `list_agents` | 列出 root 与可达 child，带 name/status/description | 对应「主会话看得见所有会话」 |
| `wait_agent` | 等当前 agent 的下一步收件箱 | 对应「主会话等子会话结果」 |
| `interrupt_agent` | **dsh-base 默认关闭**（`interrupt: false`） | 要做 cancel，需要在 profile patch 打开 |
| subagent 并发 | `maxActiveSubagents` 默认 8，`maxDepth` 默认 1 | 3 个 Task × 2 个 child = 6，默认够用；child 不能再派 child |
| subagent UI | DSH Web 有「子智能体」分栏、面包屑、续接输入、Stop | MVP 可以先复用，不必先写完整三栏 UI |
| subagent 持久化 | child Session 有自己的 JSONL，在 Principal 的 `sessions/` 下 | 不需要另存会话正文 |

---

## 2. 目标对象 → 现有能力 → 嫁接动作

| 目标对象 | 现有能力 | 嫁接动作 | 改动级别 |
|---|---|---|---|
| **MainSession** | DSH root Session + `sessions` ledger + DSH Web UI | 加 `role=MAIN`；一个 Principal 一个未结束 MAIN；固定 root，不再用 `/session/new` 切任务 | 🟡 改模型 |
| **Task（工作项）** | 无 | 新 `tasks` 表 + `workspace/tasks/<id>/`；标题/目标/验收/状态/默认会话 | 🔴 新建 |
| **Child Session** | DSH `subagent` 子会话 | 采纳 `origin=subagent` 的 child；加 `task_id` / `parent_session_id` / `role=WORKER` | 🟡 改模型 + 插件 |
| **Brief** | DSH subagent 的 task/description；主会话提示词 | 结构化 Brief JSON；写入 child 元数据，并作为 `subagent` 的任务描述 | 🟡 新契约 |
| **ResultPack** | DSH subagent 最终回答 / assistant output | 从 `subagent/end` 或 child assistant output 提取；持久化摘要/产物/证据/待决 | 🟡 新契约 |
| **Create 审批** | Tool Guard `ASK` + approval store；DSH action card | 对 `subagent` / `subagent_fork` 增加 spawn consent；生成 AttentionItem；用户批准后才执行 | 🟡 改插件 + 新表 |
| **Resume** | DSH `send_message` 继续已完成 child；Session resume | 产品 API `resumeSession`；同 `session_id`；不审批 | 🟢 复用 |
| **Send / Cancel** | `send_message`；`interrupt_agent`（默认关） | 产品 API；cancel 前在 profile 打开 interrupt；不审批 | 🟡 改配置 |
| **Attention** | Tool approval + portal events | 新 `attention_items`；四类 approval/clarification/review/blocked；不做焦点切换 | 🔴 新建 |
| **事件** | `TurnObserver` + DSH session events + `web_turns` | 新 `session_events` outbox；订阅 `subagent/start|end`、`turn/end`、`session/created|disposed` | 🔴 新建 |
| **Workspace 布局** | `RuntimeLocation` / `PosixWorkspaceFiles` | 加 `tasks/<id>/{inputs,outputs}`；child 私有工作区；产物发布到 task outputs | 🟡 改 provision |
| **产品 UI** | stock DSH Web UI + subagent 分栏 | MVP 复用；Task 列表 / 「需要你」用产品壳或 DSH UI 插件补 | 🔴 新建 |
| **渠道** | Web 已有；飞书 0.23 独立 | v14 先 Web；飞书 adapter 后置 | 🟢 后置 |

---

## 3. 需要改造的现有能力（冲突点）

### 3.1 Session 唯一性与解析：当前是「一个 scope 一个当前会话」

现状：

- `sessions_one_open_moss` 唯一索引：同一 `(tenant, principal, workspace, agent)` 只能有一个未结束的 MOSS Session。
- `SessionService.resolve()` 总是取最近未结束的会话；没有 `task_id`、`role`、`parent_session_id`。
- `findLatestMossResumable()` 排除 `source=DSH`；Web 的 DSH root 与 Feishu/CLI 的 MOSS Session 是两条线。

目标：

- 一个 HumanPrincipal 一个 **MAIN**；
- 一个 Task 多个 **WORKER**；
- 所有 Session 都挂在同一个 Principal/Workspace 下；
- Web / 飞书 / PWA 最终共享同一个 MainSession。

嫁接动作：

1. `sessions` 加 `role`（MAIN/WORKER）、`task_id`、`parent_session_id`、`origin`（ROOT/SUBAGENT）、`source` 已有。
2. 删除 `sessions_one_open_moss`，改为：
   - `(tenant_id, principal_id) WHERE role='MAIN' AND status<>'ENDED'` 唯一；
   - `(task_id, last_active_at)` 普通索引；
   - `session_id` 主键不变。
3. `SessionService` 增加 `resolveMain(principal)`、`createWorker(taskId, brief)`、`resumeWorker(sessionId)`；不再用「最近会话」隐式决定任务。
4. `TenancyService` 的 Web/Feishu/CLI 入口都解析同一个 MAIN；v14 可以先 Web-only，但接口不要按渠道分叉。

### 3.2 Web Control 是单会话

现状：

- `MossWebControl` 只有一个 `context`、一个当前 session；`/moss/web/session/new` 会 `endSession` 旧会话再建新会话。
- `moss-session-controller.ts` 的 `list` 只返回一条；`create` 是「新 root」；`fork` 明确不支持。
- DSH Web UI 的会话列表因此只有一个主会话。

目标：

- MainSession 固定；Task 不是「新 root」，而是 MainSession 下的 child Session。
- 用户点「新任务」不应该结束 MainSession。

嫁接动作：

1. **不要用 `/session/new` 表达新任务**。保留它只用于「重置 MainSession」或调试。
2. MainSession 创建 child 走 DSH `subagent`，不走 `session/new`。
3. `moss-session-controller` 的 `list` 仍可只投影 MainSession；child 由 DSH 的 subagent 分栏展示。MVP 可以不改 controller。
4. 如果产品 UI 要自己列 child，则新增产品 API，不依赖 DSH Web 的 session list。

### 3.3 插件明确忽略 subagent

现状：

- `moss-runtime-plugin.mjs` 的 `isSubagentSession()` 为真时直接 return；`session/created`、`session/disposed` 都不上报。
- 注释的理由是：子会话不进 Moss ledger，工具调用由 tool guard 归到 root。
- `moss-tool-guard.mjs` 确实沿 `parentSession` 归到 root；child 的 toolCallId 加 child 前缀。

目标：

- 工具授权仍归 root（安全边界不变）；
- 但 child Session 要进产品 ledger，带 `task_id` / `parent_session_id`；
- child 完成/失败/需要输入要产生产品事件。

嫁接动作：

1. 插件增加 `subagent/start` / `subagent/end` 监听，向 Control 上报 `{childSessionId, parentSessionId, label, status}`。
2. `session/created` 对 subagent 不再直接 return，而是 `adoptChild`；但 `agent/pre-step` 的**授权**仍只对 root 做，child 继承 root。
3. 增加 `session_events` 写入：`child_started`、`child_completed`、`child_failed`、`child_needs_input`（如果 DSH 有对应事件）。
4. 保留 `isSubagentSession` 在 tool guard 中的 root 归因，不要改。

### 3.4 一个 Principal 一个 DSH patch

现状：

- `DshSessionPatch` 注释明确：同一 scope 的 open session 共用 patch；多 Agent/多会话并发前要改成 per-session。
- patch 里包含 sessions root、Provider、默认模型、persona、tool guard 插件。

目标：

- v14 的 child 可以共用同一个 persona/model；不要求每个 child 不同配置。
- 如果未来要「营销 Agent / 客服 Agent 不同 persona」，需要 per-session patch 或 per-agent Host。

嫁接动作：

- v14 先接受「一个 Host 一个配置」；Task/child 只带 brief，不带独立 persona。
- 在 ADR 里写明：per-session 配置是 v15+，不阻塞 v14。

### 3.5 审批通道存在，但生产没打开

现状：

- `ToolGuardService` 有 `ASK`、approval store、`/moss/tools/*` 端点、单次消费。
- `ApprovalPort` 当前装配为 `NOOP`；没有产品通知/UI。
- `subagent` / `subagent_fork` 在 `tool-catalog.json` 是 `SELF / INTERNAL / enabled`，不会触发 ASK。
- `ToolGuardSettings.approvalsEnabled` 默认关闭；SELF 工具在 Moss 永不 ask。

目标：

- 创建 child 需要用户批准；
- 子会话需要审批/提问时进入「需要你」；
- 外部动作审批绑定具体动作。

嫁接动作：

1. 在 `moss-tool-guard.mjs` 对 `subagent` / `subagent_fork` 增加 spawn consent 检查：调用 Control 的 `/moss/web/session/spawn/authorize`，Control 生成 AttentionItem 并等待用户决定。
2. 审批可以先用 DSH action card：MainSession 在回答里提议「创建 2 个会话」，用户点批准；下一轮 MainSession 再真正调用 `subagent`。这样不用阻塞工具调用，也符合「创建要审批、Resume 不要」。
3. 产品级「需要你」队列后续接管；action card 只做 MVP。
4. `ApprovalPort` 接一个真实通知实现（Web 先，飞书后）。

### 3.6 没有产品事件账本

现状：

- `portal_events` 只有登录/Host 生命周期。
- `web_turns` 是 turn 审计。
- `TurnObserver` 的事件只流向当前调用方，不落库。
- 没有 `session_events`、`attention_items`、`tasks`。

目标：

- 事件永远记录，MainSession 不活跃也不丢；
- 用户回来时对账；
- AttentionItem 可排队、可解决。

嫁接动作：

1. 新 `session_events`（append-only，带 event_id/type/task_id/session_id/payload/created_at）。
2. 新 `attention_items`（type/status/blocking/task_id/session_id/action_ref）。
3. Control 监听 DSH 事件并写入；MainSession 唤醒时读 pending，不依赖内存。
4. 这样「总台不 Active 就不响应」不会丢事件。

### 3.7 产品 UI 是 stock DSH Web

现状：

- 根路径反代到 DSH Web；DSH UI 是聊天为主，有「子智能体」分栏。
- 没有 Task 列表、没有「需要你」队列、没有任务文件夹视图。
- `moss-session-controller` 只投影一个当前会话。

目标：

- 首页是「今天」；左边主会话 + 工作项；中间会话；右边产物 + 需要你。
- 用户能在每个 Task 的 Session 里说话和操作；焦点只由用户点击改变。

嫁接动作：

1. **MVP**：复用 DSH Web UI 的主会话 + subagent 分栏；先不追求三栏。Task 归类可以先在产品层用标签/描述表达。
2. **v14 目标**：在 portal 下加一个薄的 Moss 产品壳（Thymeleaf 或 React），只做三件事：Task 列表、Attention 队列、进入 child Session。对话仍可复用 DSH 的 subagent 视图。
3. **不要**在 DSH UI 里加「Agent 切焦点」；所有跳转都是用户点击链接。

### 3.8 渠道与跨端

现状：

- Web 已是完整入口；飞书 0.23 是独立 bot，不在本仓；PWA 没有。
- Web 用 DSH root session；Feishu/CLI 用 MOSS session；两者目前不共享 MAIN。

目标：

- Web → 飞书 → PWA；同一 MainSession。

嫁接动作：

- v14 先 Web；把 `role=MAIN` 的解析做成渠道无关，避免以后 Feishu 接进来时再造一套。
- 飞书 adapter 只做 Channel Adapter（身份、去重、入站、出站），不改 Task/Session 模型。

---

## 4. 推荐嫁接路径

### Phase 0 · Spike（1–2 天，不改 schema）

在现有 Web Host 里验证 DSH subagent 是否满足产品链路：

- MainSession 调 `subagent` 创建 child；
- child 出现在 DSH「子智能体」分栏；
- child 完成后 `send_message` 能继续；
- child 结果能回到 MainSession；
- `list_agents` / `wait_agent` 可用；
- tool guard 是否把 child 工具归到 root；
- child JSONL 是否在 Principal `sessions/` 下；
- `interrupt_agent` 是否确实不可用（dsh-base `interrupt:false`）；
- `maxActiveSubagents=8` / `maxDepth=1` 是否符合预期；
- 当前 Moss 插件是否确实忽略 child（预期是）。

**产出**：spike 记录 + 是否需要开 `interrupt` 的结论。没有这个 spike，不要先写 `tasks` 表。

### Phase 1 · 契约与 schema

- ADR 0016：MainSession / Task / Session / Attention 的对象与不变量；
- `tasks` 表；
- `sessions` 加 `role` / `task_id` / `parent_session_id` / `origin`；
- `session_events`、`attention_items`；
- `workspace/tasks/<id>/{inputs,outputs}`；child 私有 `workspace/sessions/<id>`；
- 产品 API 签名（create/resume/send/cancel/list/attention）。

### Phase 2 · 插件与控制面

- 采纳 child session；
- 上报 `subagent/start|end`；
- spawn consent（action card 或 AttentionItem）；
- ResultPack 落库；
- resume/send/cancel；
- 事件 outbox；
- 无焦点工具。

### Phase 3 · 产品 UI

- MVP：MainSession + DSH subagent 分栏 + 产品 Task 列表 / 需要你；
- 再迭代三栏工作台；
- 所有跳转由用户点击。

### Phase 4 · 审批与渠道

- 打开 Tool Guard approvals；
- 外部动作审批；
- 飞书 adapter；
- PWA。

---

## 5. 关键判断

1. **不要新写子会话运行时**。DSH subagent 已经是 child Session，支持创建、继续、等待、中断、持久化、UI；Moss 只做产品层。
2. **Task 不要映射到 DSH `team_task`**。DSH team task 是运行时任务板；Moss Task 是产品文件夹。两者同名不同层，映射会制造第二套任务系统。
3. **MainSession 就是 DSH root Session**。不要再造一个「主会话进程」；它的特殊性在产品和上下文策略，不在运行时。
4. **child 的工具授权仍归 root**。这是现有安全边界；产品账本可以单独记 child，但 Tool Guard 的 actor/session 仍是 root。
5. **spawn 审批不要做成阻塞式工具调用**（除非能接受长时间挂起）。MVP 用 action card：主会话提议、用户批准、下一轮 spawn；后续用 AttentionItem 做队列。
6. **焦点不变量先写死**。任何 Agent 工具都不出现 `focus/navigate/open`；所有跳转是用户点击。

---

## 6. 风险与未决

- **Task 与 child 的关联**：DSH `subagent` 的 task 描述是自由文本，没有结构化 `task_id`。需要 spike 确定：用 description 前缀、spawn ticket、还是插件在 `subagent/start` 时按 parent + 待处理 spawn 记录匹配。
- **ResultPack 的结构化**：DSH subagent 返回最终回答；要变成「摘要/产物/证据/待决」需要产品层解析或要求主会话按格式收口。MVP 可以先存原始结果 + 主会话摘要。
- **审批等待**：action card 是非阻塞的；如果产品要求「批准后自动 spawn」，需要 Control → Host 的命令通道，工作量更大。v14 先接受「批准后下一轮 spawn」。
- **`interrupt_agent`**：dsh-base 默认关闭；cancel 要么打开 patch，要么 v14 先只做 stop current turn。
- **跨渠道 MAIN**：Web 的 DSH root 与 Feishu/CLI 的 MOSS session 目前不共享；v14 先 Web，但 schema 要按 `role=MAIN` 设计，不要按 source 分叉。
- **UI 成本**：stock DSH UI 能跑 child，但不是 Task-first。三栏产品壳是 v14 最大工作量，建议 MVP 先复用 subagent 分栏。

---

## 7. 第一个垂直切片（建议）

> 用户在 MainSession 说：「竞品分析拆成定价和功能两路，先出对比表。」
>
> 1. MainSession 生成一个 action card：创建 2 个 child Session（A1 定价、A2 功能），附 brief；
> 2. 用户点「批准」；
> 3. 下一轮 MainSession 调 `subagent` 两次，创建 A1/A2；
> 4. DSH「子智能体」分栏出现 A1/A2；用户点进 A1 继续说话；
> 5. A1/A2 完成，MainSession 收到结果，生成 Task 摘要；
> 6. 用户回到 MainSession，看到「2 个会话完成，1 个待验收」。

这个切片同时验证：MainSession 派活、创建审批、child 会话、用户进入会话、结果回收、Task 归类。先不接飞书、不做 Attention 队列、不做三栏 UI。
