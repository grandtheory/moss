# v30 · 会话与子代理工具命名统一（技术设计）

## 架构

本单元**只改模型工具名与工具面可见性，不新增能力、不改 Control 端点、不改数据模型**。能力拆分已在 v27 完成：`session_continue` 负责主会话→项目会话，`message_agent` 只负责子代理（[ADR 0029](../../decisions/0029-light-projects-and-session-continuation.md)）。

涉及组件：

| 层 | 位置 | 作用 |
|---|---|---|
| 子代理工具注册 | `web/src/moss-agent-tools.mjs` `apply(ctx)`（`:390`）经 `ctx.tools.register` 注册 `subagentSpawnTool`（`:301`）、`subagentListTool`（`:228`）、`subagentMessageTool`（`:249`） | 本次改名与 `list` 收窄 |
| 项目会话创建 | `web/src/moss-task-tools.mjs` `sessionSpawnTool`（`:344`） | `task_spawn` → `session_spawn` |
| session 族 | `web/src/moss-session-tools.mjs`：`session_overview`（`:154`）、`session_continue`（`:192`）、`session_stop`（`:311`） | 不改名、不改行为 |
| 角色可见性 | `web/src/moss-role-tools.mjs`：`MAIN_ONLY`（`:41`）、`MOSS_AGENT_TOOLS`（`:52`）、`WORKER_DENY`（`:91`）、`PENDING_DENY`/`SUBAGENT_DENY`；经 `agent.ctx.tools.restrict({ deny })`（`:319`）生效 | session 族仅 MAIN；subagent 族 MAIN+WORKER |
| 角色提示词 | `web/src/moss-session-prompt.mjs`：`MAIN_TOOLS`（`:123`）、WORKER 固定事实（`:142`）、路由文案（`:64`–`:78`） | 同步新工具名 |
| 审批去重 | `web/src/moss-attention-approvals.mjs`（`:67`） | `task_spawn` → `session_spawn` |
| 工具目录基线 | `core/harness/src/main/resources/tool-catalog.json`（`:49`、`:57`–`:59`）；`ToolCatalogBaselineTest` 的 `MOSS_TOOLS`/`MODEL_VISIBLE` 与 `hasSize(55)` | 同名替换，数量不变 |
| 部署白名单 | `core/portal/src/main/resources/application.yml`（`:63` `tool-guard-allow`）；`.github/workflows/online-deploy.yml`（`:254`）、`staging-deploy.yml`（`:300`） | 同步新名，否则生产被 Tool Guard 拦 |

数据流不变：

- 项目会话：工具 → Control HTTP（ledger/项目）或 `sessionController.prompt`（`session_continue`）。
- 子代理：工具 → `ctx.subagents`（`sendMessage` / `listDescendants` / `rootOf`）。
- 工具可见性：`moss-role-tools` 在 `agent/created` 完成 `restrict`，早于 pre-step。

## 数据模型

**无变化**。不改 Moss Session ledger、DSH subagent catalog、PostgreSQL 表或端口。

仅 `subagent_list` 的**返回投影**变窄：只取子代理行（`subagentChildren`，`moss-agent-tools.mjs:167`），项目会话行仍由 `session_overview`（Control `/moss/web/overview`）与 `task_get`（`/moss/web/tasks/{id}` 的 `sessions[]`）提供。

## 接口

### 改名映射

| 旧名 | 新名 | 参数 | 行为变化 | 持有 |
|---|---|---|---|---|
| `task_spawn` | `session_spawn` | `taskId` / `label` / `brief` | 无；审批 `toolName` 改新名 | MAIN |
| `agent_spawn` | `subagent_spawn` | `brief` / `name?` / `label?` | 无 | MAIN / WORKER |
| `list_my_agents` | `subagent_list` | 无 | **只返回子代理**，不返回项目会话 | MAIN / WORKER |
| `message_agent` | `subagent_message` | `agent`（id 或子代理 name）/ `message` | 无；项目会话目标仍回 `E_USE_SESSION_CONTINUE` | MAIN / WORKER |
| `session_overview` / `session_continue` / `session_stop` | 不变 | 不变 | 不变 | MAIN |
| `wait_agent` | 不变 | 不变 | 不变（原生，等子代理收件箱） | MAIN / WORKER |

### `subagent_list`

- 入参：无。
- 出参：
  ```json
  { "agents": [ { "id": "...", "name": "reader", "label": "...", "depth": 1, "activity": "running", "hasChildren": false } ] }
  ```
  - 去掉 `kind` / `taskId` / `live` / `lastActiveAt`（这些是项目会话字段）。
  - `id`、`label` 必填；其余可选。
- 错误（非穷尽）：子代理调用 → `E_SUBAGENT_LEAF`；catalog 读不到 → `E_CATALOG_UNAVAILABLE`；ledger（Control）不可达 → `E_UNAVAILABLE`，Control 配置缺失 → `E_CONFIG`；request 层通用错误 `E_CONTROL` / `E_BAD_RESPONSE` / `E_CANCELLED`。
- 实现：取 `subagentChildren(ctx, agent, signal)`（`moss-agent-tools.mjs:167`），再用 `ledgerChildren`（`:150`）里的项目会话 id 做**排除**（v19 旧 worker 同时存在于 ledger 与 catalog，不能当子代理列出）。不再返回项目会话行，也不再有 `collectChildren` 合并逻辑。

### `subagent_message`

- 入参：`agent`（子代理 id 或 name）、`message`。
- 解析顺序（先 ledger 后 catalog，保留 v19 旧 worker 去重）：
  1. 查 `ledgerChildren`（`:150`）：目标 id 是项目会话 → `E_USE_SESSION_CONTINUE`（提示改用 `session_continue`），不依赖 catalog；
  2. 在 `subagentChildren` 中按 `name` 再按 `id` 匹配；命中的 id 若同时是项目会话（v19 旧 worker）也按项目处理 → `E_USE_SESSION_CONTINUE`；
  3. 都不是 → `E_NOT_DIRECT_CHILD`。
- 投递：`ctx.subagents.sendMessage(agent, child.id, [{type:'text',text}], {signal})`；返回 `{ messageId }`。
- 错误（非穷尽）：`E_SUBAGENT_LEAF`、`E_NOT_DIRECT_CHILD`、`E_USE_SESSION_CONTINUE`、`E_MESSAGE_FAILED`、`E_CATALOG_UNAVAILABLE`（按 name 或 id 解析都读 catalog）、`E_UNAVAILABLE` / `E_CONFIG`（ledger 读取失败时）、request 层通用 `E_CONTROL` / `E_BAD_RESPONSE` / `E_CANCELLED` / `E_BAD_ARGS`。
- 不再支持项目会话分支的 `sessionController.prompt`（该路径由 `session_continue` 独占）。

### `session_spawn`

- 与现 `task_spawn` 完全一致；唯一改动是注册名与审批 `toolName`（`moss-task-tools.mjs:389`）。
- 错误码不变：`E_TASK_ARCHIVED`、`E_SPAWN_DENIED`、`E_APPROVAL_UNAVAILABLE`、`E_WORKSPACE_UNAVAILABLE`、`E_NO_SESSION_CONTROLLER` 等。

### 角色可见性

- `MAIN_ONLY`：`task_create`、`task_update`、`session_spawn`（原 `task_spawn`）、`task_list`、`task_get`、`session_overview`、`session_continue`、`session_stop`、`attention_list`、Goal 三件、`present`。
- `MOSS_AGENT_TOOLS`（MAIN+WORKER）：`subagent_spawn`、`subagent_list`、`subagent_message`。
- `WORKER_DENY = MAIN_ONLY + REMOVED`：自动 deny `session_spawn` 等 session 族。
- `PENDING_DENY` / `SUBAGENT_DENY`：deny `MOSS_AGENT_TOOLS` + `wait_agent`；子代理额外 deny `visualize`。
- `OPTIONAL_REMOVED` 继续用 `...MOSS_AGENT_TOOLS` 展开，自动覆盖新名。

## 分期

单期、单 PR。建议提交顺序：

1. 插件改名 + `subagent_list` 收窄 + 对应测试（`web/src/moss-agent-tools.mjs`、`moss-task-tools.mjs`；`web/test/moss-agent-tools.test.mjs`、`moss-task-tools.test.mjs`）。
2. 角色可见性与提示词（`moss-role-tools.mjs`、`moss-session-prompt.mjs`、`moss-attention-approvals.mjs`、`moss-tool-guard.mjs`、`moss-runtime-plugin.mjs`、`cordis.patch.yml` 注释）。
3. 目录与白名单（`tool-catalog.json`、`ToolCatalogBaselineTest.java`、`application.yml`、两个 deploy workflow）。
4. 文档与 ADR（`docs/versions/v30-…`、`docs/decisions/0032-…`、`docs/architecture/*`、`docs/versions/v24-prompt-layers/prompts.md`、`README.md`；`MossWebControl.java` 的注释同步随第 1 步）。

## 开放问题

1. **Q1**：`subagent_list` 是否保留 `kind` 字段以便模型统一处理？**已定**：去掉——它只可能是子代理；项目会话用 `session_overview`/`task_get`。
2. **Q2**：`subagent_message` 遇项目会话目标是返回 `E_USE_SESSION_CONTINUE` 还是 `E_NOT_DIRECT_CHILD`？**已定**：保留 `E_USE_SESSION_CONTINUE`，错误信息给出可操作指向。
3. **Q3**：是否需要旧名过渡期（同时注册新旧两套）？**已定**：不需要——内部模型工具面一次性切换，双名会造成第二套真相。
