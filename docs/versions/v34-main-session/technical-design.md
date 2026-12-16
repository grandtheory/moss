# v34 · 主会话调度升级与会话生命周期修正 · 技术设计

> 状态：第 3 关定稿（2026-12-16）。
>
> 关联：[需求](prd.md)、[界面说明](interface.md)、[ADR 0035](../../decisions/0035-main-session-dispatch-and-session-lifecycle.md)。

## 1. 架构

### 1.1 组件与边界

沿用 v27 / v33 的三层边界，不 fork DSH、不新增独立调度服务：

- **DSH Web Host（stock）**：`sessionController`（`prompt` / `cancel` / `state` / `updateQueue`）、`agents`、`subagents`、`userApproval`（`approval/request` waterfall）、`userQuestions`（`user-questions/request` waterfall）、`sessionQuery` / `sessionPersistence`。
- **Moss 插件**（Host 进程内，**全部通过 Cordis 插件/服务注入扩展，不改 DSH 核心代码**）：
  - `moss-session-tools.mjs`：`session_overview`（扩展筛选）、`session_detail`（新增）、`session_continue`（接受 DORMANT）、`session_stop`（`clearQueue`）。
  - **独立模块 `moss-main-dispatch.mjs`**（新增单文件 Host 插件）：拥有 `session_dispatch`（方案级 plan/execute）、进程内 plan 草稿与并发池；不与其他工具插件混写。
  - **独立模块 `moss-pending-interactions.mjs`**（新增单文件 Host 插件）：提供进程内服务 `mossPendingInteractions` 与工具 `attention_answer` / `attention_decide`；待处理转达/审批桥自成一模块。
  - `moss-task-tools.mjs`：保留 `task_*` / `session_spawn` / `attention_list` / `result_submit` 等既有职责；`session_spawn` 仅作单条兼容入口。
  - `moss-agent-tools.mjs`：`subagent_list` 沿用活动状态，新增 `subagent_stop`（仅直接子代理）。
  - `moss-runtime-plugin.mjs`：`session/disposed` 不再语义化为最终结束；恢复 `session/created` 清理 `disposedRoots`；`mossMainDispatch` 继续按轮登记，派发批次请求带上 `planId`/`batchId`、队列清理时按 `rpcId` 撤销登记。
  - `moss-attention-hooks.mjs` / `moss-attention-approvals.mjs`：仅做适配与 Attention 生命周期；把原生提问 / 审批当前挂起交互登记进 `mossPendingInteractions`，payload 带 `interactionId`；原生气泡仍可用，先到先得。
  - `moss-session-prompt.mjs` + `docs/versions/v24-prompt-layers/prompts.md`：MAIN/WORKER 规则同步。
  - **DSH 零改动红线**：不修改、不 fork `node_modules/@deepseek-ai/*` 任何包，不替换 stock `sessionController`；只使用 DSH 公开插件面——`inject` / `ctx.get(...)` 取 stock 服务（`sessionController`、`agents`、`subagents`、`approval`、`userQuestions`、`sessionQuery`、`workspaceRegistry`），`ctx.on(...)` / `tools.register` 注册事件与工具，`{prepend:true}` 挂 `approval/request` / `user-questions/request` waterfall，`ctx.provide(...)` 暴露 Moss 进程内服务。新插件加入 `cordis.patch.yml`（排在消费它的插件前）与 `install-profile.mjs` 拷贝列表。
- **MossWebControl**（`core/harness/.../MossWebControl.java`）：唯一事实源；新增读模型、DORMANT 生命周期、派发/待处理审计事件；不直接向 DSH 发消息。
- **独立状态投影/计数模块**：`core/domain/.../SessionState.java`（七值枚举）与 `core/application/.../SessionStateProjector.java`（纯函数状态判定 + 计数聚合）；Control 只组装事实并委托它，后续新增/调整任务状态只改这一模块。
- **工作台客户端**（`web/src/moss-workbench-client/client.js`）：新增侧栏「全部 / 活跃 N」切换与活跃平铺列表；完全复用 DSH 状态源与既有 `.mw-*` 组件，不新增后端状态。

### 1.2 数据流

```text
主会话 MAIN
 ├─ session_overview ─────────────> GET /moss/web/overview?state=&taskId=&archived=&sessions=
 ├─ session_detail ───────────────> GET /moss/web/session/{id}/detail
 │                                  └─ Host 插件合并 subagents 只读目录
 ├─ session_dispatch plan ────────> 校验形状/归属（dispatch-context、tasks）→ 进程内 plan 草稿
 │                                  └─ POST /moss/web/events DISPATCH_PROPOSED（记在 MAIN）
 ├─ session_dispatch execute ─────> 按上限并发执行
 │     ├─ create_project ─────────> POST /moss/web/tasks
 │     ├─ new_session ────────────> workspaceRegistry.create → /task/reserve → controller.create
 │     │                              → mossMainDispatch.register → controller.prompt → SPAWN_APPROVED
 │     └─ continue_session ───────> dispatch-context → mossMainDispatch.register → controller.prompt
 │                                    → SESSION_CONTINUED
 │                                  └─ POST /moss/web/events DISPATCH_EXECUTED（逐目标结果）
 ├─ session_continue ─────────────> dispatch-context（接受 DORMANT）→ controller.prompt resume
 │                                  └─ 恢复时 session/created → /session/adopted → ledger DORMANT→ACTIVE
 ├─ session_stop ─────────────────> controller.state / sessionQuery 读队列 → updateQueue remove
 │                                  → controller.cancel → POST /session/{id}/stop（clearQueue, clearedQueue）
 ├─ attention_answer ─────────────> mossPendingInteractions → user-questions/request 返回答案
 │                                  └─ POST /moss/web/events ATTENTION_ROUTED
 ├─ attention_decide ─────────────> ctx.approval.request（主会话原生确认，模型不可伪造）
 │                                  → mossPendingInteractions → approval/request 返回 outcome
 │                                  └─ POST /moss/web/events ATTENTION_ROUTED
 └─ subagent_stop ────────────────> ctx.subagents.interrupt(直接子代理, {kind:'ancestor', agent})

Host session/disposed（停机 / 空闲回收 / 重启；DSH 0.2.3-alpha.3 无用户删除会话 API）
 └─ /moss/web/session/disposed → ledger ACTIVE/IDLE→DORMANT（非 ENDED）+ SESSION_DISPOSED；
    清理在途 turn、mossMainDispatch 登记；真正 ENDED 仅 create-failed / history-unavailable 等 Control 结束路径
```

### 1.3 DSH 行为事实（0.2.3-alpha.3）

实现与测试按已安装 DSH 源码契约写：

- `sessionController.prompt` → `commands.prompt` → `resolveAgent`（不存在 live agent 时由 `sessionQuery.observeSession` + `agents.resume` 从持久化日志恢复），恢复走 `agents.resume` → `initializeAgent`，执行 `sessions.enter(session)` + `sessions.announce(session)`，会再次触发 `session/created`。这就是休眠会话可被同一 id 唤醒的依据。
- `sessionController.state({sessionId})` 对 live agent 返回 `{active:true, running, queue:[{id, placement:'queued'|'steering'|'context', rpcId?, content}]}`；冷会话返回 `queue:null`。冷队列需用 `sessionQuery.observeSession(sessionId, {projectionMode:'all'})` 读 `observation.projections.values.inbox`（`{'next-turn':[UserMessage], 'next-step':[UserMessage]}`，每条带 `id` 与 `source`）。
- `sessionController.updateQueue({sessionId, itemId, action:{kind:'remove'}})` 对冷会话会先恢复 Agent 再删除该项；缺失项抛 `session/queue-item-not-found`。`cancel` 只对 live agent 生效，缺失时抛 `session/not-found`；`agent.cancel({kind:'user'}, {keepInbox:true})` 保留 inbox。
- `subagents.listDescendants(rootSessionId)` 冷读 catalog，不加载 Agent；返回 `kind:'child'` 行含 `id/name?/label/parentId/depth/activity('running'|'inactive')/hasChildren/path?`，以及 `kind:'diagnostic'` 行。`subagents.interrupt(targetId, {kind:'ancestor', agent:caller})` 为同步 `void`，校验 live caller 属于目标祖先链后调用 `agent.cancel`；目标不在内存（不活跃）时静默 no-op；`resolveName` 按树内名字解析。
- `approval/request` 与 `user-questions/request` 是 agent-scoped waterfall；`moss-attention-approvals` 用 `prepend:true` 在 Host 侧先注册；`next()` 把请求转发给 owner 连接的客户端 answerer。`approval.request(req)` 只接收一个请求对象：`req` 含 `agent / toolName / callId? / reason? / signal?`（取消信号在 `req.signal` 字段；请求必须在打开的 turn 内发起）。`user-questions/request` 含 `questions / agent? / signal? / wait?{callId,timed?}`。
- `ask_user_question` 的原始工具参数用 snake_case：`questions[].multi_select`、`questions[].detail`；`userQuestions.ask` 归一化为 `multiSelect` 再进 waterfall。`questions[]` 支持 `intent:{kind:'approval', approve, reject, ...}`；这类问题按审批处理，要求主会话原生确认。
- DSH 0.2.3-alpha.3 没有用户删除会话的 stock API；`session/disposed` 在会话从内存注册表移除时触发，不携带删除/回收原因。Moss 把非 ENDED 的 `session/disposed` 统一记为 DORMANT。
- `Tool Guard` 只做策略、审批、审计，不承担文件隔离；新工具加 catalog 与 allowlist 必须同步部署白名单。

### 1.4 共享面

- `MossWebControl.java`（Control API / 读模型 / 生命周期）。
- `SessionService.java`、`TenancyService.java`、`SessionStatus.java`、`SessionEventType.java`、`MossServer.java`（domain / application / control）。
- `SessionState.java`、`SessionStateProjector.java`（独立状态判定与计数模块）。
- 新独立插件 `moss-main-dispatch.mjs`、`moss-pending-interactions.mjs` 及 `install-profile.mjs`、`cordis.patch.yml` 插件装配。
- `moss-runtime-plugin.mjs`、`moss-session-prompt.mjs`、`moss-attention-hooks.mjs`、`moss-attention-approvals.mjs`、`prompts.md`。
- `moss-role-tools.mjs`、`tool-catalog.json`、`application.yml`、`.github/workflows/*`（新工具目录与白名单）。
- `docs/architecture/overview.md`、`code-map.md`、`README.md`。

## 2. 数据模型

### 2.1 会话生命周期与迁移

`SessionStatus` 增加 `DORMANT`：

```java
public enum SessionStatus {
    ACTIVE, IDLE, DORMANT, ENDED
}
```

语义：

| 状态 | 含义 | 可续 `resumable()` | 进入路径 |
|---|---|---|---|
| `ACTIVE` | 已被 Host 采纳/恢复，有或刚有活动 | true | 采纳/恢复/新会话；`revive` |
| `IDLE` | 已被 Host 采纳、当前安静 | true | 既有保持 |
| `DORMANT` | Host 回收/停机/重启/暂不在内存，但历史仍在，可 `session_continue` 唤醒 | true | `session/disposed`（非 ENDED 时） |
| `ENDED` | 真正终态，不可续 | false | create-failed、`history-unavailable`（MAIN 可经 `/session/{id}/unresumable` 自结束）、discard/Control 结束路径 |

- `Session.resumable()` 仍为 `status != ENDED`；DORMANT 可续。
- `SessionService.markDormant(sessionId)`：仅 ACTIVE/IDLE → DORMANT（不改 `lastActiveAt`，不写 `ended_at`）；已 ENDED/DORMANT 幂等。
- `TenancyService.disposeAdoptedSession(identity, sessionId)`：校验 scope 后调用 `markDormant`；`endAdoptedSession` 保留给应用层显式终态（不用于 `session/disposed`；Control 的 `/unresumable` 与 discard 走 `sessions.end`）。
- `SessionService.adoptRoot` / `adoptWorker` 的复活条件由「`!resumable()`」扩展为「`ENDED` 或 `DORMANT`」→ `sessions.revive` 置 ACTIVE；这样 DSH 恢复冷会话时 `session/created → /session/adopted` 会把 ledger 拉回 ACTIVE。IDLE 保持 IDLE。
- `SessionStore` 端口不新增方法（`save` / `revive` / `end` 足够）；JDBC 查询保持 `status <> 'ENDED'`（自然包含 DORMANT），`sessions_ended_at` 约束对 DORMANT 成立（`ended_at IS NULL`）。

**迁移 V11** `core/adapters/postgres/src/main/resources/db/migration/V11__session_dormant.sql`：

```sql
ALTER TABLE sessions DROP CONSTRAINT IF EXISTS sessions_status_check;
ALTER TABLE sessions
    ADD CONSTRAINT sessions_status_check
    CHECK (status IN ('ACTIVE', 'IDLE', 'DORMANT', 'ENDED'));
```

- `sessions_one_open_main` / `sessions_one_open_entry` 的部分唯一条件 `status <> 'ENDED'` 已覆盖 DORMANT，无需修改。
- 回退注意：回退旧代码遇到 DORMANT 行会把它当作非 ENDED（可读），但 `SessionStatus.valueOf` 不识别会失败；回退前先把 DORMANT 行改回 IDLE（见开放问题 Q9）。

### 2.2 新增事件白名单

`SessionEventType` 增加：

- `SESSION_DISPOSED`：session/disposed 的 Host 释放记录；不改 ENDED。
- `DISPATCH_PROPOSED`：方案级派发草稿（记在 MAIN）。
- `DISPATCH_EXECUTED`：方案级派发逐目标结果（记在 MAIN）。
- `ATTENTION_ROUTED`：主会话转达答案 / 路由审批成功（记在 MAIN）。
- `ATTENTION_ROUTE_DENIED`：主会话尝试路由审批但未获用户明确原生确认（`outcome !== 'allowed-once'`；记在 MAIN，不调用桥、不路由）。

`session_events.type` 是 TEXT，不新增迁移；`SESSION_ENDED` 只保留给真正终态。

### 2.3 会话详情与总览读模型

`sessionView(Session)` 增加派生字段（不能变）：

- `resumable`: boolean（`session.resumable()`）
- `dormant`: boolean（`status == DORMANT`）

`routingState` 扩展（v27 五个值保留）：`ENDED` → `RUNNING` → `DORMANT`（无在途时）→ `WAITING_INPUT`（结果包 openQuestions 非空）→ `COMPLETED`（有结果包）→ `IDLE`。其中 `DORMANT` 优先于 `WAITING_INPUT/COMPLETED/IDLE`，但 `RUNNING` 优先（理论上 DORMANT 不应在跑）。

`overview` 每个 session 增加 `state`（枚举，唯一分桶）与 `resumable`。状态判定与计数由独立模块 `SessionState` + `SessionStateProjector` 负责（`MossWebControl` 只传入事实：`SessionStatus`、`running`、`hasOpenAttention`、`hasOpenQuestions`、`lastTurnCompleted`），新增状态/调整优先级只需改该模块并补其单测：

| `state` | 判定顺序 |
|---|---|
| `ENDED` | `status == ENDED` |
| `RUNNING` | `TurnLedger` 有在途 |
| `NEEDS` | 该会话存在 `OPEN` Attention（`attention.list` sessionId 过滤，含 `moss.approval/APPROVAL`、`moss.tools/TOOL_APPROVAL`、`moss.tools/ASK_QUESTION`、`moss.core.events/TURN_ERROR` 等） |
| `WAITING_INPUT` | 最新 ResultPack `openQuestions` 非空 |
| `DORMANT` | `status == DORMANT` |
| `COMPLETED_UNREAD` | 最近 `TURN_ENDED` 派生 `lastTurn.status == COMPLETED`（服务端无已读游标，见开放问题 Q3） |
| `IDLE` | 其他 |

- `GET /moss/web/overview` 新增可选参数：
  - `state`：上面七值之一（大小写不敏感），只返回匹配会话的项目/会话；
  - `taskId`：只返回该项目（与 `archived` 同时生效）。
- 响应保留 `tasks`，新增 `counts`：`{RUNNING, NEEDS, WAITING_INPUT, COMPLETED_UNREAD, IDLE, DORMANT, ENDED}`，由 `SessionStateProjector.counts(...)` 聚合；统计范围为 `archived` 与 `taskId` 过滤后的全部会话（不受 `sessions` 每项目条数限制、不受 `state` 过滤影响；传 `taskId` 时 `counts` 仅统计该项目）。`state` 不影响计数。无 `state` 时原有响应字段与含义不变（只新增字段）。
- 新增 `GET /moss/web/session/{id}/detail?actorSessionId={main}`：
  - 鉴权：`actorSessionId` 必填且必须是当前 Principal 的 MAIN（缺失/空白 → 400 `E_ACTOR_REQUIRED`；非 MAIN 或非本 Principal → 403 `E_NOT_MAIN_SESSION`，由既有 `requireMainSession` 校验）；目标必须是该 MAIN 自己，或 `taskId != null` 且 `parentSessionId == actorSessionId` 的项目会话（`E_ACCESS_DENIED` / `E_SESSION_NOT_FOUND` / `E_SESSION_UNASSIGNED` / `E_TASK_NOT_FOUND`）。归档项目仍可读。
  - 成功响应：

```json
{
  "taskId": "t_1", "taskTitle": "竞品分析", "archived": false,
  "sessionId": "s_2", "label": "定价收集", "role": "WORKER",
  "status": "DORMANT", "state": "DORMANT", "resumable": true, "dormant": true,
  "running": false, "lastActiveAt": "…",
  "lastTurn": { "status": "COMPLETED", "reason": "completed", "errorCode": null, "errorMessage": null, "turn": 3 },
  "latestResult": {
    "resultId": "rp_1", "taskId": "t_1", "sessionId": "s_2",
    "summary": "…", "artifacts": [], "evidence": [], "openQuestions": [], "nextSteps": [], "createdAt": "…"
  },
  "lastAssistantMessage": "…（≤2000 字，可空）",
  "attention": [ "AttentionItem（复用 attentionView，仅 OPEN，按创建时间倒序，最多 50 条）" ]
}
```

  - `latestResult` 返回完整 `resultView`（不截断列表）；没有 ResultPack 时为 `null`。
  - 不返回 transcript、不返回工具调用流水。
  - `subagents` 由 Host 插件补充（见 §3.5）。

### 2.4 派发方案草稿与审计

不新增数据库表：

- 进程内 `dispatchPlans`（在 `moss-main-dispatch.mjs` 的插件实例生命周期内）：`Map<planId, {planId, batchId, mainSessionId, targets, busyPolicy, concurrency, createdAt, expiresAt, status:'OPEN'|'EXECUTING'|'USED'}>`，TTL 30 分钟；执行后保留 `USED` 直到过期以拒绝重复执行；Host 重启丢失，执行旧 planId 返回 `E_DISPATCH_PLAN_EXPIRED` 让主会话重新 plan。
- 持久审计写 `session_events`（记在 MAIN 会话）：
  - `DISPATCH_PROPOSED` `eventId = evt_dispatch_prop_<planId>`：
    `{planId, batchId, targets:[{index, kind, ref?, taskId?, taskRef?, sessionId?, label?, title?, description?, instructions?, brief?, message?, reason?, basis?, busyPolicy?}], busyPolicy, concurrency, warnings, expiresAt}`；payload 序列化后上限 200 KiB（超出在 plan 阶段返回 `E_BAD_ARGS`，不写事件）。
  - `DISPATCH_EXECUTED` `eventId = evt_dispatch_exec_<planId>`：
    `{planId, batchId, targets, results:[{index, kind, status, taskId?, sessionId?, label?, requestId?, errorCode?, errorMessage?}], successCount, failureCount, skippedCount}`。
  - 每个目标仍写既有单会话事件：`SPAWN_APPROVED`、`SESSION_CONTINUED` 等 payload 额外带 `planId`/`batchId`；`create_project` 的 `TASK_CREATED` 由 Control 记在 `task-<taskId>` 会话，POST `/moss/web/tasks` 可选传入 `planId`/`batchId`/`index` 并写入该事件 payload（不重复写第二条）。

## 3. 接口

### 3.1 模型工具总表

| 工具 | 角色 | 变更 | 说明 |
|---|---|---|---|
| `session_overview` | MAIN | 扩展 | 新增 `state` / `taskId` 筛选；响应新增 `counts`、每会话 `state`/`resumable`/`dormant` |
| `session_detail` | MAIN | **新增** | 单会话详情 + 下属子代理只读列表 |
| `session_dispatch` | MAIN | **新增** | 方案级派发 `action:'plan'\|'execute'` |
| `session_continue` | MAIN | 语义修正 | 接受 DORMANT；只拒绝 ENDED；resume 失败映射真正不可续 |
| `session_stop` | MAIN | 扩展 | 新增可选 `clearQueue:boolean`；返回真实 `clearedQueue` |
| `attention_list` | MAIN | 文档更新 | 返回 `payload`（含 `interactionId`、questions/toolName/reason）供回答/审批使用 |
| `attention_answer` | MAIN | **新增** | 把用户对目标会话提问的回答转达到挂起提问 |
| `attention_decide` | MAIN | **新增** | 主会话原生确认后路由 approve/reject |
| `subagent_list` | MAIN/WORKER | 保持 | 已返回 `activity`（running/inactive）；描述强调直接子级 |
| `subagent_stop` | MAIN/WORKER | **新增** | 只停止自己的直接子代理 |
| `session_spawn` | MAIN | 兼容保留 | 仍走原生审批；MAIN 提示词不再把它作为新派发默认路径，改用 `session_dispatch` |

工具目录、角色可见性、部署白名单：

- `core/harness/src/main/resources/tool-catalog.json` 新增：`session_detail`（READ）、`session_dispatch`（INTERNAL）、`attention_answer`（INTERNAL）、`attention_decide`（INTERNAL）、`subagent_stop`（INTERNAL），`enabled:true`。
- `web/src/moss-role-tools.mjs`：`MAIN_ONLY` 加 `session_detail`、`session_dispatch`、`attention_answer`、`attention_decide`；`MOSS_AGENT_TOOLS` 加 `subagent_stop`。
- `core/portal/src/main/resources/application.yml` 的默认 `tool-guard-allow` 与 `.github/workflows/{staging,online}-deploy.yml` 的写死补全循环加入 5 个新工具名。
- `moss-session-prompt.mjs` 的 `MAIN_TOOLS` / `FACTS_TEXT` 同步工具清单（WORKER 清单加 `subagent_stop`）。

### 3.2 `session_overview`

工具参数：

```json
{
  "archived": "hide|only|all",
  "sessions": 1,
  "state": "RUNNING|NEEDS|WAITING_INPUT|COMPLETED_UNREAD|IDLE|DORMANT|ENDED",
  "taskId": "t_1"
}
```

- 实现只透传查询参数到 `GET /moss/web/overview`；不合法 `state` 在工具侧先返回 `E_BAD_ARGS`，Control 返回 `E_OVERVIEW_STATE`（400）。
- 默认值不变：`archived=hide`、`sessions=3`。`state` 不影响计数；传 `taskId` 时 `tasks` 与 `counts` 都只统计该项目（counts 范围为 `archived` + `taskId` 过滤后的全部会话）。
- 既有字段（`latestResult` 摘要、`lastAssistantMessage`、`lastTurn`、`lastActiveAt`）不回退。

### 3.3 `session_detail`

- 工具参数 `{sessionId}`；插件调用 Control `GET /moss/web/session/{id}/detail?actorSessionId={actor}`。
- 插件随后尝试 `ctx.get('subagents')?.listDescendants(sessionId, signal)`：
  - 成功：取 `kind === 'child'` 行，映射成只读列表：

```json
"subagents": [{
  "id": "s_sub_1", "name": "scout", "label": "价格页", "path": "scout",
  "parentId": "s_2", "depth": 1, "activity": "running", "hasChildren": false,
  "control": "READ_ONLY"
}]
```

  - `diagnostic` 行转为 `subagentsWarnings:[{id, reason}]`；目录不可用或抛错时 `subagents: []`、`subagentsUnavailable: true`，其余详情仍返回（不因目录失败让详情失败）。
  - 项目会话下的孙级子代理也出现在 `subagents`（`depth` > 1），但 `control` 恒为 `READ_ONLY`；主会话控制工具只接受自己的直接子级（§3.6）。

### 3.4 `session_continue` 与生命周期

`GET /moss/web/session/{id}/dispatch-context` 响应新增：

```json
{"resumable": true, "dormant": true, "lifecycle": "DORMANT"}
```

- `session_continue` 只把 `status === 'ENDED'` 判为 `E_SESSION_ENDED`；`DORMANT` 直接走 `controller.prompt`，由 stock resume 同一会话。
- 休眠历史缺失：`controller.prompt` 抛 `session/not-found` / `SESSION_QUERY_SESSION_NOT_FOUND` 时，插件调用 `POST /moss/web/session/{id}/unresumable` `{actorSessionId, taskId, reason:'history-unavailable'}`（Control：MAIN + dispatch target 校验；目标是 MAIN 时仅允许 `actorSessionId` 等于目标自身，用于 Q10 旧 MAIN 收口；`sessions.end`；记 `SESSION_ENDED` payload `{source:'MAIN', actorSessionId, reason:'history-unavailable'}`），然后返回 `E_SESSION_ENDED` 与文案（同项目新开建议由 MAIN 提示词与界面文案体现）。例外：DSH prompt admission 在 Agent 被回收竞态时也抛 `session/not-found`，但消息是 `was disposed during prompt admission`；历史仍在，插件按 `E_MESSAGE_FAILED` 返回，不调用 `/unresumable`、不结束会话（`session_dispatch` 的 `continue_session` 同样处理）。
- 单条强关联接续证据门槛保持 v27 不变（`EXPLICIT`/`STRONG`，不额外确认）。
- Control `sessionDisposed`：
  - 校验并调用 `server.disposeAdoptedSession(identity(), sessionId)`；
  - 原会话为 ENDED 时保持 ENDED、不记 `SESSION_DISPOSED`；ACTIVE/IDLE/DORMANT 转 DORMANT 并记 `SESSION_DISPOSED` `{sessionId, reason:'host-disposed'}`；
  - 清理 `turnIds`（`endTurn(sessionId, turnId, "DISPOSED")`）。
- `moss-runtime-plugin`：
  - `session/disposed` 保持清 registration / lastAssistant / turnOrigins / handledTurns / startedTurns 并 post disposed；
  - `session/created` 开头执行 `disposedRoots.delete(session.id)`（恢复的同一 id 不再被 pre-step 的 `disposedRoots.has` 拒绝），随后照常 post adopted → `SessionService.adoptRoot` 把 DORMANT/ENDED 已归属会话 revive 为 ACTIVE；
  - `session/disposed` 不再被当作“会话已结束”记录到 `SESSION_ENDED`。

### 3.5 `session_stop` 与清空队列

工具参数新增 `clearQueue:boolean`（默认 false）。实现顺序：

1. `GET dispatch-context` 校验归属/项目/归档；`archived=true` → `E_TASK_ARCHIVED`。
2. 若 `context.status !== 'ENDED'` 且 `clearQueue === true`：
   - 取队列项：
     - live：`controller.state({sessionId})`，`queue` 非空时取 `placement === 'queued' || placement === 'steering'` 的项（含 `id` 与可选 `rpcId`）；
     - 冷/DORMANT（`state.queue === null`）：`ctx.get('sessionQuery').observeSession(sessionId, {projectionMode:'all'})`，读 `observation.projections?.values?.inbox`；取 `'next-turn'` 与 `'next-step'` 中 `message.source?.kind === 'user'`（含 `retry`? 只取 user）的 `id`；读完释放 observation（`observation[Symbol.dispose]?.()`）。没有 `sessionQuery` 且无 live state 时返回 `E_QUEUE_UNAVAILABLE`，不谎报清空。
   - 逐项 `controller.updateQueue({sessionId, itemId, action:{kind:'remove'}})`；`session/queue-item-not-found` 视为已不在队列不计数，其余错误记 warn 并继续；成功计数 `clearedQueue`；对带 `rpcId` 的项 `mossMainDispatch.cancel(sessionId, rpcId)`。
   - 先清队列再取消当前轮，避免当前轮结束瞬间唤醒下一条排队消息。
3. 当前轮停止：
   - `clearQueue === true` 时先读一次 `controller.state({sessionId})`，以清队列前的 `state.running === true`（state 不可用时退回 `dispatch-context.running`）判断当前轮是否真的在跑：DSH 清冷队列会先恢复 Agent，恢复后的空闲 Agent 对 `cancel` 也返回 `accepted=true`，不能用 `cancel` 的 accepted 推断停了当前轮；未在跑时跳过 `cancel`、`stopped=false`。
   - 在跑：`controller.cancel({sessionId})`，`accepted===true` 计 `stopped=true`；`cancel` 抛 `session/not-found` 或不在跑：`stopped=false`。
   - `clearQueue === false` 保持 v27 路径（直接 `controller.cancel`，`accepted===true` 计 `stopped=true`），不读队列状态。
4. `POST /moss/web/session/{id}/stop` body 增加可选 `clearQueue`、`clearedQueue`：
   - 响应：`clearQueue === true` 时 `{stopped, clearedQueue}`；否则保持既有 `{stopped}`（回归兼容）。
   - 审计仍记 `SESSION_CONTINUE_REJECTED`（既有事件名）payload 追加 `clearQueue`、`clearedQueue`；`stopped=true` 时同步清 `turnLedger`。
- 停止不结束会话，不写 ENDED；之后可继续 `session_continue`。`session_stop` 不传 `clearQueue` 时行为与 v27 完全一致。

### 3.6 子代理控制

- `subagent_list` 保持只列直接子级（基于 `ctx.subagents.listDescendants(rootOf(agent))` 过滤 `parentId === callerId`，排除 ledger 项目会话）；返回已有 `activity`（`running`/`inactive`）与 `hasChildren`。
- 新增 `subagent_stop`（`moss-agent-tools.mjs`）：
  - 参数 `{agent: string}`（直接子代理的 id 或 name）；通过既有 `findSubagent(ctx, agent, target)` 在直接子级里解析；找不到（含孙级）→ `E_NOT_DIRECT_CHILD`。
  - 调用 `ctx.subagents.interrupt(child.id, { kind:'ancestor', agent })`（DSH 0.2.3-alpha.3 为同步 `void`；目标不活跃时 no-op，与 DSH 原生 `interrupt_agent` 语义一致）；成功返回 `{agent: child.id, accepted: true}`；同步异常按 `E_STOP_FAILED` 返回，不触发审批。
  - 主会话只能停止自己的直接子代理；项目会话下的子代理不在主会话直接子级列表，`subagent_stop` 返回 `E_NOT_DIRECT_CHILD`；只读信息通过 `session_detail` 查看。

### 3.7 `session_dispatch` 方案级派发

工具 `session_dispatch`（独立插件 `moss-main-dispatch.mjs`，MAIN only；加入 `install-profile.mjs` 与 `cordis.patch.yml`，排在 `moss-session-tools` 后）：

参数：

```json
{
  "action": "plan | execute",
  "planId": "dp_…（execute 必填）",
  "concurrency": 1,
  "busyPolicy": "skip | queue",
  "targets": [
    { "kind": "create_project", "ref": "p1", "title": "…", "description": "…", "instructions": "…" },
    { "kind": "new_session", "taskRef": "p1 | taskId": "t_1", "label": "…", "brief": "…" },
    { "kind": "continue_session", "taskId": "t_1", "sessionId": "s_2", "reason": "…",
      "basis": "EXPLICIT|STRONG", "message": "…", "busyPolicy": "skip|queue" }
  ]
}
```

限制（常量在插件内并回传 `limits`）：`targets` 1–8；`concurrency` 1–3 默认 3；`busyPolicy` 默认 `skip`；`taskRef` 只能引用本方案 `create_project` 的 `ref`，`ref` 唯一且 1–20 字符；文本长度沿用既有约束（title/description/instructions ≤8000 码点，label ≤200，brief/message ≤4000，reason ≤200）；`DISPATCH_PROPOSED` 审计 payload 序列化上限 200 KiB（叠加多个大项目目标超出时 `plan` 返回 `E_BAD_ARGS`，提示缩短或拆分）。

**action = `plan`（不创建、不发送）**：

1. 校验参数与 ref 引用。
2. 逐目标 preflight：
   - `new_session` 已有 `taskId`：`GET /moss/web/tasks/{taskId}?actorSessionId=…`；归档 → `E_TASK_ARCHIVED`；不存在 → `E_TASK_NOT_FOUND`。
   - `continue_session`：`GET /moss/web/session/{id}/dispatch-context?actorSessionId=…&taskId=…`；归档/ENDED/不存在/归属错按既有错误码返回，整个 plan 失败并指出目标序号；运行中不失败，记入 `warnings:[{index, code:'E_SESSION_BUSY', will:'skip'|'queue'}]`。
   - `create_project`：只做形状校验。
3. 生成 `planId = 'dp_' + randomUUID()`；存入进程内 `dispatchPlans`（TTL 30 分钟，绑定 `mainSessionId = actor`）；写 `DISPATCH_PROPOSED`（记在 MAIN 会话；`eventId evt_dispatch_prop_<planId>`）；任何创建/发送都不发生。
4. 返回：

```json
{
  "planId": "dp_…", "expiresAt": "…",
  "targets": ["规范化后的目标，保持原顺序"],
  "warnings": [{ "index": 2, "code": "E_SESSION_BUSY", "message": "正在运行，已跳过" }],
  "limits": { "maxTargets": 8, "maxConcurrency": 3, "planTtlSeconds": 1800 },
  "busyPolicy": "skip", "concurrency": 3
}
```

**action = `execute`（用户确认后整批执行）**：

1. 取 `planId`；本插件 `dp_` 前缀但进程内无记录（过期或 Host 重启丢失）→ `E_DISPATCH_PLAN_EXPIRED`；非 `dp_` 前缀不存在 → `E_DISPATCH_PLAN_NOT_FOUND`；非本 `mainSessionId` → `E_DISPATCH_PLAN_NOT_FOUND`；已执行/正在执行 → `E_DISPATCH_PLAN_USED`；标记 `EXECUTING` 防止并发重复执行。
2. 阶段 A：`create_project` 目标按并发池（上限 `concurrency`）执行：
   - `POST /moss/web/tasks` `{title, description?, instructions?, actorSessionId, planId, batchId, index}`（Control 把 `planId/batchId/index` 写入既有 `TASK_CREATED` 审计 payload）；
   - 结果 `{index, kind:'create_project', status:'CREATED', taskId, title}`；失败记 `{status:'FAILED', errorCode, errorMessage}`；成功的 `ref → taskId` 写入 `refMap`。
3. 阶段 B：`new_session` 与 `continue_session` 按并发池执行（依赖 project 的先解析 `taskRef`；依赖项目失败的目标直接 `FAILED E_DEPENDENCY_FAILED`，不再调用 Control）：
   - `new_session`：复用 `session_spawn` 的创建链路，但**不调用** `ctx.approval.request`（方案级确认已覆盖）：`task` 读取/归档校验 → `resolveTaskCwd` → `workspaceRegistry.create` → `POST /moss/web/task/reserve` → `controller.create({workspaceId, sessionId})` → `mossMainDispatch.register({tool:'session_dispatch', taskId, taskTitle, label, requestId, planId})` → `controller.prompt({sessionId, requestId, mode:'queue', content:[text brief]})` → `POST /task/spawned` + `SPAWN_APPROVED`（payload 带 `outcome:'plan'`, `planId`, `batchId`)；结果 `{index, kind:'new_session', status:'CREATED', taskId, sessionId, label, requestId}`；只有已发起 reserve 之后的失败才调用 `/task/spawn-failed`（依赖项目失败、归档、工作区失败等未触达 Control 的错误不调用），失败结果不中断其它目标。
   - `continue_session`：`dispatch-context` → 若 `running && busyPolicy==='skip'` → `{status:'SKIPPED_BUSY'}`；否则生 `requestId` → `mossMainDispatch.register({tool:'session_dispatch', ...planId})` → `controller.prompt({sessionId, requestId, mode:'queue', content:[已有【来自主会话｜关联：reason】前缀]})` → `SESSION_CONTINUED`（payload 带 `planId`）→ `{status: queued?'QUEUED':'SENT', requestId, ...}`；失败 `{status:'FAILED', errorCode, errorMessage}`；`E_TASK_ARCHIVED/E_SESSION_ENDED` 不重试（plan 阶段已拦，执行时并发状态变化按失败返回）。
4. 汇总：`successCount`（CREATED/SENT/QUEUED）、`failureCount`、`skippedCount`；写 `DISPATCH_EXECUTED` 到 MAIN；把 plan 标记为 `USED`（保留到 TTL 过期，拒绝重复执行）；返回 `{planId, results, summary:{successCount,failureCount,skippedCount}}`。
5. 审计与归属：所有目标仍通过 Control 的归属/归档校验；批次请求 `mossMainDispatch` 登记带 `planId`，后续 v33 回传仍按 requestId 工作；执行不自动重试，失败目标由主会话按用户意愿重新方案。

### 3.8 待处理转达与审批

**桥服务 `mossPendingInteractions`**（独立插件 `moss-pending-interactions.mjs` 里 `ctx.provide`，进程内 Map，Host 重启清空；`cordis.patch.yml` 中排在 hooks/approvals 之前）：

- 条目 `{interactionId, sessionId, kind:'question'|'approval', callId?, questions?, toolName?, reason?, status, resolve, done}`。
- 方法：
  - `openQuestion({interactionId, sessionId, callId, questions})` → 返回句柄（`decide` Promise + `complete`）；`questions` 含审批意图时允许外部 `decision`；
  - `claimQuestion(sessionId)` → 在 `user-questions/request` 到达时认领该会话最早未认领的 question 句柄（含 questions），未认领时 `undefined`；
  - `openApproval({interactionId, sessionId, toolName, callId, reason})` → 返回句柄，外部决定 Promise；
  - `resolve(interactionId, {kind:'answer', answer} | {kind:'decision', outcome})` → 只有存在且未结束时接受（普通 question 只接 answer；审批意图 question 只接 decision，answer 返回 `E_APPROVAL_REQUIRES_CONFIRMATION`），触发句柄 promise，等待完成最多 5s，返回 `{accepted, completed}`；若原生交互先完成（完成结果 `outcome !== 'external'`），返回 `{accepted:false, code:'E_INTERACTION_CLOSED'}`；否则 `{accepted:false, code}`（`E_INTERACTION_NOT_FOUND` / `E_INTERACTION_CLOSED` / `E_BAD_ARGS`）；`seen` 仅保留最近 2048 个已关闭 id；
  - `complete` / `close` → 收口并删除；`closeAll` 在插件释放时清空。映射只在同 Host 进程有效。

**接入点**：

- `moss-attention-hooks.mjs`（ask_user_question；通过 `ctx.get('mossPendingInteractions')` 调用独立桥，缺失时降级为原流程）：
  - 为每次调用生成 `interactionId = 'int_q_' + randomUUID()`；`exec.arguments` 提取 `questions`（原始参数 snake_case：`multi_select`/`detail`，归一化为 `{id, question, header?, detail?, options?, multiSelect?, intent?}`）。
  - 通过 `bridge.openQuestion({interactionId, sessionId, callId: exec.callId ?? null, questions})` 注册；attention envelope 增加 `payload: {interactionId, tool:'ask_user_question', callId: exec.callId ?? null, questions}`（payload 超过 16 KiB 时保留 interactionId 与精简 questions；见 Q5）。
  - 注册 `ctx.on('user-questions/request', handler, {prepend:true})`：按 `request.agent.session.id` 调 `bridge.claimQuestion(sessionId)` 取最早未认领句柄；调用 `next()` 拿到原生 UI 答案 promise；`race(native, bridgeAnswer)`；外部 answer 先到返回 `{answers:[…]}`，外部 decision（审批意图）按 `intent.approve/reject` 选项映射成 `{answers:[{id,selected:[…]}]}`，原生先到则 `complete` 关闭桥条目；清理监听；tool wrapper 在结束时 `close` 兜底；`withAttention` 按既有规则把 Attention 置 RESOLVED/CANCELLED/EXPIRED。
- `moss-attention-approvals.mjs`（approval/request）：
  - `session_spawn` 与 `attention_decide` 的审批继续跳过本插件（避免嵌套）；
  - 生成 `interactionId = 'int_a_' + randomUUID()`；在调用 `next()` 前 `bridge.openApproval(interactionId, {sessionId, toolName, callId: request.callId ?? null, reason})`；attention envelope 增加 `payload: {interactionId, tool:'approval', toolName, callId: request.callId ?? null, reason}`（`reason` 截断到 1000 字符，避免超过 Attention payload 上限）；
  - `outcome = await Promise.race([next(), bridgeOutcome])`；外部决定 `allowed-once`/`rejected` 时返回对应 outcome；原生先返回时 `complete` 关闭桥条目；`request.signal` 取消时以 cancelled 收口（若外部决定已被取消覆盖，桥完成结果标记非 `external`，`bridge.resolve` 返回 `E_INTERACTION_CLOSED`）；先 `complete` 关闭桥条目并立即返回 outcome，Attention transition 由 `itemPromise.then(...)` 异步收口（与 v33 一致，不把 Control `emit` 延迟挂到审批返回路径）。
  - 已知限制：主会话先决定时，转发给浏览器客户端的 pending waterfall 仍可能挂到目标客户端（或直到重新打开会话）；见 Q4，实现时记录客户端取消可得的后续改进。
- `moss-attention-hooks` / `moss-attention-approvals` 的 payload 让 `attention_list` 返回足够信息：主会话可以读出 `interactionId`、问题/选项、工具与原因。
- 非 Moss 桥创建的挂起交互（payload 没有 `interactionId`，如 `session_spawn` 自身或没有 bridge 的交互）：提问走 `attention_answer`、审批走 `attention_decide` 均返回 `E_INTERACTION_CLOSED`，提示用户在对应会话的原生界面处理；审批类误走 `attention_answer` 固定返回 `E_APPROVAL_REQUIRES_CONFIRMATION`。

**主会话工具**（独立插件 `moss-pending-interactions.mjs`，MAIN only；通过 `ctx.approval` 做原生确认、通过 Control HTTP 读 Attention 与写审计）：

- `attention_answer({attentionId, answers:[{id, selected?:string[], custom?:string}]})`：
  1. 校验 answers 形状（每项有 `id`，selected 为字符串数组）；`GET /moss/web/attention/{id}?actorSessionId=…`：保持 v16 单条读语义（`actorSessionId` 可选，传入时必须是本 Principal 的 MAIN → `E_NOT_MAIN_SESSION`；不存在/非本 Principal → `E_ATTENTION_NOT_FOUND`）；工具在调用侧校验 `item.state === 'OPEN'`（非 OPEN → `E_ATTENTION_NOT_OPEN`）；
  2. 审批类（`kind` 为 `APPROVAL`/`TOOL_APPROVAL`，或 `ASK_QUESTION` 的 `questions` 含 `intent.kind === 'approval'`）必须走 `attention_decide`，否则 `E_APPROVAL_REQUIRES_CONFIRMATION`；非 `ASK_QUESTION` → `E_ATTENTION_NOT_QUESTION`；
  3. 取 `payload.interactionId`；调用 `bridge.resolve(interactionId, {kind:'answer', answer:{answers}})`，等待目标 hook 完成（5s 超时）；`accepted=false` 按返回码失败；`completed=false` 返回 `E_ROUTE_FAILED`；
  4. 写 `ATTENTION_ROUTED` 到 MAIN 会话 `eventId evt_attention_route_<attentionId>_<uuid>` payload `{source:'MAIN', actorSessionId, attentionId, interactionId, targetSessionId, route:'answer', questionCount}`；审计写入在路由成功后执行，失败只记 warn（不回收已送达的答案）；返回 `{attentionId, routed:true, interactionId}`。
- `attention_decide({attentionId, decision:'approve'|'reject'})`：
  1. 同读取/校验；允许 `kind === 'APPROVAL'`、`kind === 'TOOL_APPROVAL'`，或 `ASK_QUESTION` 中含 `intent.kind==='approval'`；
  2. **主会话原生确认**：`ctx.approval.request({agent: exec.agent, toolName:'attention_decide', callId: exec.callId, reason, signal: exec.signal})`（`signal` 必须放在请求对象内，取消主会话当前轮可中止确认）；`reason` 为 `确认批准/确认拒绝待处理：{标题}；工具：{toolName}；原因：{reason≤200}；会话：{sessionId}` 的可选片段拼接（界面要求展示工具/动作、原因、目标）；`exec.signal` 已取消时先失败 `E_CANCELLED`（不写拒绝审计）；否则 `outcome !== 'allowed-once'` → 写 `ATTENTION_ROUTE_DENIED`（MAIN，`eventId evt_attention_deny_<attentionId>_<uuid>`，payload `{source:'MAIN', actorSessionId, attentionId, interactionId, targetSessionId, route:'approval', requestedDecision, outcome, reason:'not-confirmed'}`，请求不随已取消 signal 中止）后失败 `E_NOT_CONFIRMED`（不路由；模型无法伪造，因为 `allowed-once` 只来自真实用户确认）。`moss-attention-approvals` 跳过 `toolName === 'attention_decide'`，不会产生嵌套待处理。
  3. 调用 `bridge.resolve(interactionId, {kind:'decision', outcome: decision==='approve'?'allowed-once':'rejected'})`；对 `ASK_QUESTION` 审批意图，bridge hook 将 outcome 映射成选项 `intent.approve` / `intent.reject` 的 `AskUserQuestionAnswer`；对 `TOOL_APPROVAL`/`APPROVAL` 返回 DSH `ApprovalOutcome`；等待完成；`accepted=false` 按返回码失败，`completed=false` 返回 `E_ROUTE_FAILED`；
  4. 写 `ATTENTION_ROUTED`（MAIN，`eventId evt_attention_route_<attentionId>_<uuid>`）payload `{source:'MAIN', actorSessionId, attentionId, interactionId, targetSessionId, route:'approval', decision, confirmedBy:'user-native-approval'}`；审计写入为路由成功后的 best-effort（失败只记 warn）；返回 `{attentionId, decision, routed:true}`。
- Attention 状态变化由目标 hook/approval 的既有 `attention.transition` 完成（RESOLVED/CANCELLED），面板轮询自然刷新；不新增字段或操作。

### 3.9 提示词（与 `prompts.md` 逐字同步）

`moss-session-prompt.mjs`：

- `MAIN_TEXT` 补充：
  - **看见**：`session_overview` 可用 `state`/`taskId` 看跨项目状态与计数；单会话进度/产物/子代理用 `session_detail`；全树只读，控制只作用于直接子级；不要读完整 transcript。
  - **生命周期**：休眠可唤醒的会话直接 `session_continue`，成功回复 `已继续《{项目}》的《{会话}》。`；真正不可续才回复 `《{会话}》已经结束，不能接续。要在这个项目新开一条吗？`；归档项目回复 `《{项目}》已归档，先恢复再发。`；单条接续沿用 `已发到《{项目}》的《{会话}》。关联：{理由}。不对就说“不是这个”。`。
  - **派发**：单条强关联接续仍自动 `session_continue`；新建项目、新建项目会话、批量或并行派发先用 `session_dispatch({action:'plan', targets, busyPolicy?, concurrency?})`，按返回在对话中输出「调度方案」模板：`调度方案` / `将执行 {N} 项：` / `新建项目《{项目名称}》—— {描述摘要}` / `《{项目}》/《{会话}》—— {这一轮做什么}；交付：{交付物}` / `《{项目}》/《{会话}》—— 关联：{理由}；这一轮：{做什么}` / 上限与边界 / `确认按这个方案执行吗？` / `回复“确认”执行，或告诉我哪一项要改/不执行。`；用户确认后才 `action:'execute'`；拒绝回复 `已取消，没有创建或发送任何内容。`；执行后逐项汇报，忙碌跳过标注 `正在运行，已跳过`，部分失败用 `已执行 {成功数} 项，失败 {失败数} 项：` 与 `《{项目}》/《{会话}》失败：{原因}`；单条 `session_spawn` 不再作为默认新建路径。
  - **停止**：用户说停掉并清队列时传 `clearQueue:true`；按返回如实回复（`已停止《{会话}》的当前轮；排队里的消息可能仍会继续开始。` / `已停止《{会话}》的当前轮，并清空了 {N} 条排队消息。` / `《{会话}》当前没有运行中的轮次，也没有排队消息。` / 只清空排队：`已清空《{会话}》的 {N} 条排队消息；当前没有运行中的轮次。`）；只停当前轮，不结束会话。
  - **待处理**：`attention_list` 查 OPEN；先复述 `《{项目}》的《{会话}》在等你回答：{问题}`，用户回答后 `attention_answer` 转达并回复 `已把你的回答发到《{项目}》的《{会话}》。`；审批先展示详情（工具/动作、原因、目标）并问 `要批准还是拒绝？`，用户明确同意/拒绝后用 `attention_decide`（会弹主会话原生确认，确认后才路由），成功后回复 `已批准，会继续执行。` / `已拒绝，不会执行。`；失败 `没有发出去，请重试。`；不得自行批准，不得伪造用户确认；无对应挂起交互时请用户到目标会话处理。
  - **子代理**：`subagent_list` / `subagent_stop` 只操作直接子级；项目会话下的孙级只读。
- `WORKER_TEXT` 补充：如需停止自己的直接子代理用 `subagent_stop`；被唤醒/接续语义不变。
- `MAIN_TOOLS` / `FACTS_TEXT` 列表更新；`prompts.md` 同步并加 v34 更新说明。

## 4. 工作台客户端

`web/src/moss-workbench-client/client.js`：

- 新增组件本地状态 `view: 'all' | 'active'`（默认 `'all'`，不落库；不新增后端字段）。
- `activeEntries` 派生（复用既有 `tasks` / `shownTasks` / `sessionVisible` / `statuses` / `needsSessions` / `seenDone`）：
  - 条目 `{task, session, state: 'needs'|'running'|'done'}`：
    - `needs`：`needsSessions.has(sessionId)`（现有 Attention 或 DSH `pendingInteraction`）
    - `running`：`statuses.get(sessionId)?.running === true || sessions.byId?.[sessionId]?.running === true`
    - `done`：`statuses.get(sessionId)?.completionUnread === true && !seenDone.has(sessionId)`
    - 其余不入列；同一会话只取最高优先级 needs > running > done。
  - 排除规则与项目树一致（归档项目/归档会话按当前侧栏过滤与 `sessionVisible`）；不包含主会话（主会话为独立入口，界面规定无全局汇总）。
  - 排序：state 顺序 needs=0 → running=1 → done=2；同组按 `lastActiveAt` 倒序；同时间按 sessionId 稳定排序。
- 可见性：`activeEntries.length > 0 && !snapshot.loading && !snapshot.error && !snapshot.errors?.tasks` 时在 `.mw-sidebar` 顶部、`.mw-group-head` 之后渲染切换条 `.mw-view-toggle`（`.mw-segmented` 同款 CSS，`role="tablist"` `aria-label="会话视图"`；活跃按钮 `aria-label="活跃会话 {N}"`）；`活跃 N` 的 N 为 `activeEntries.length`，有 needs 时 count 加类 `has-warn`（黄）；否则整个切换不渲染。`prefers-reduced-motion` 下 `.mw-status-dot.is-ongoing` 关闭呼吸动画，保留静态蓝点与 `aria-label`。
- 视图：`effectiveView = view === 'active' && activeEntries.length > 0 ? 'active' : 'all'`；`view==='active'` 且列表归零时 `useEffect` 把 view 重置为 `'all'`，自动回到 `全部` 并隐藏切换。
- 选择 `活跃` 时：跳过项目树与 `groupBy === 'flat'` 原路径，渲染与 `.mw-flat-session` 同布局的按钮行：
  - `.mw-row.mw-session-row.mw-flat-session`（选中加 `.selected`）
  - `.mw-title` 会话标题；`.mw-flat-task` 项目名（`title` 完整文本）；`.mw-dot` 状态灯始终渲染（不复用 `statusDot` 的 `focused` 隐藏逻辑，改用独立 `activeStatusDot(state)` 设置 `role/title/aria-label`）。
  - 点击 `openSessionRow(session)`；右键/键盘菜单沿用 `openSessionMenu` / `menuKeyHandler`；归档会话点击提示同项目树。
  - 活跃列表随 `.mw-sidebar` 整体滚动，无内层滚动。
- 原项目树（全部）不变：保留现有排序、呼吸灯、右键菜单；**删除**状态变化时 `actions.expandTask(task.taskId)` 的强制展开副作用（保留首次加载 fallback），避免状态变化抖动。
- `openSession` / `seenDone` 逻辑不变：点活跃行清除绿点并刷新列表；不改任何后端状态。

## 5. 分期

第 5 关按顺序实现，每步带测试（验收编号见 [prd.md](prd.md)）：

1. **生命周期与迁移**（A1–A3）：V11；SessionStatus DORMANT；SessionService.markDormant / adopt 复活；TenancyService.disposeAdoptedSession；Control sessionDisposed / unresumable / dispatch-context；插件 disposedRoots 修复；`session_continue` 接受 DORMANT + history-unavailable 映射；`MossWebControlTest`、`PostgresMigrationTest`、`moss-runtime-plugin.test.mjs`、`moss-session-tools.test.mjs`。
2. **总览与详情**（A5、A6）：独立 `SessionState` + `SessionStateProjector`（状态判定与 counts）；overview state/counts/taskId；`session_detail` Control + 插件 subagents 合并；`subagent_list` 保持、`subagent_stop`；测试 `SessionStateProjectorTest`、`MossWebControlTest`、`moss-session-tools.test.mjs`、`moss-agent-tools.test.mjs`。
3. **派发独立模块**（A7、A8）：新建 `web/src/moss-main-dispatch.mjs`；`session_dispatch` plan/execute、refs、并发池、上限、部分失败、审计事件、MAIN 提示词/工具目录/白名单；接入 `install-profile.mjs` 与 `cordis.patch.yml`；测试 `moss-main-dispatch.test.mjs`。
4. **停止与待处理独立模块**（A9–A11）：`session_stop clearQueue` 队列读取/清理/cancel；新建 `web/src/moss-pending-interactions.mjs`（`mossPendingInteractions` 桥、`attention_answer`/`attention_decide` 原生确认）；hooks/approvals 只改 payload 与桥调用；测试 `moss-pending-interactions.test.mjs`、`moss-attention-hooks.test.mjs`、`moss-attention-approvals.test.mjs`。
5. **侧栏界面**（A4）：client.js 切换/活跃列表/去掉强展开；`moss-workbench-client.test.mjs` 单测 + 本地 UI 走查。
6. **文档与收口**（A12）：PRD/interface/technical/test-plan、ADR 0035、`prompts.md`、架构文档指针；`check_docs.py`、`mvn verify`、web tests、真实 Host 走查、code-audit、PR。

## 6. 开放问题

1. **Q1（方案确认的技术边界）**：对话内确认由 MAIN 提示词与模型行为保证（用户确认前不调用 `execute`），Control 不持有“用户本轮确认”的密码学凭证；`plan` 阶段先校验目标与记录 `DISPATCH_PROPOSED`，拒绝/取消表现为没有 `DISPATCH_EXECUTED`。替代方案是整批一次 DSH 原生审批，但这会与界面约定的对话确认重复。当前倾向：接受；方案工具不授予额外权限（仍在同一 Principal 归属内），后续若需硬门可把 `execute` 再包一层原生审批。
2. **Q2（planId 进程内）**：Host 重启后未执行的 plan 失效，`execute` 返回 `E_DISPATCH_PLAN_EXPIRED` 由主会话重新 plan；不新增表。当前倾向：接受。
3. **Q3（服务端“已完成未读”）**：Control 无用户已读游标，`session_overview.state=COMPLETED_UNREAD` 以前端不可知的 `lastTurn=COMPLETED` 近似；界面侧栏活跃视图使用前端精确的 `completionUnread` + `seenDone`。当前倾向：接受并注明；若需要精确服务端已读，再在后续版本加读回执。
4. **Q4（主会话先决定审批/提问时的客户端残留）**：主会话 `/attention` 桥先返回时，已转发给浏览器目标客户端的 pending waterfall 无法从 Host 主动取消；目标轮次继续，但目标会话里可能残留一次性待确认卡片直到点击或刷新。当前倾向：先实现桥并记录；若真实走查显示明显干扰，在后续版本为 Moss 客户端加入取消监听或仅在主会话未打开时转发原生 UI。
5. **Q5（提问 payload 大小）**：Attention payload 限制 16 KiB；`ask_user_question` 的问题/选项很长时，`attention_list` 看到的 questions 可能被精简，此时 `attention_answer` 需要按 id 传自定义文本（`custom`）；不截断目标会话原生提问。当前倾向：接受并记录。
6. **Q6（`session_spawn` 兼容）**：保留旧原生审批入口与 v27/v33 测试回归，不被 MAIN 提示词推荐；不在本版删除，避免破坏既有调用与外部脚本。
7. **Q7（清冷队列的恢复副作用）**：对 DORMANT 会话执行 `clearQueue` 时，`updateQueue` 可能先在 Host 恢复 Agent 并把 ledger 拉回 ACTIVE（仍空闲，不启动轮次）；这是 DSH 行为，接受并在返回 `clearedQueue` 中如实体现。
8. **Q8（`subagent_stop` 只直接子级）**：DSH 的 `interrupt_agent` 允许祖先停更深后代；本版实现按 PRD 只查直接子级，孙级返回 `E_NOT_DIRECT_CHILD`；主会话需停止项目会话下的子代理时，停止其父项目会话或让父会话自己处理。
9. **Q9（DORMANT 迁移回退）**：旧代码的 `SessionStatus.valueOf` 不识别 `DORMANT`；回退 v34 前需先 `UPDATE sessions SET status = 'IDLE' WHERE status = 'DORMANT'`，再回滚应用与 V11；不自动回填，由回退操作人确认。
10. **Q10（DORMANT MAIN 与新 root 采纳）**：一个 Principal 只有一个未结束 MAIN（V7 部分唯一索引把 DORMANT 计入未结束）。已有 DORMANT MAIN 时，DSH 新建的 root 会话调用 `/moss/web/session/adopted` 会返回 `409 E_SESSION_UNASSIGNED`（未归属）；工作台首次加载会归档空白 root 并 `openMain()` 打开/恢复同一 DORMANT MAIN（`session/created` → `revive` 为 ACTIVE），原生 `session.new` 快捷键也被拦截为打开主会话。因此正常运行不会出现第二 MAIN；当前接受「不让空白新 root 顶替仍可续的旧 MAIN」，若旧 MAIN 历史确实丢失，可由主会话/运维调用 Control `POST /moss/web/session/{mainId}/unresumable`（`actorSessionId` 为该 MAIN 自身，MAIN 自结束；`sessions.end` + `SESSION_ENDED(history-unavailable)`）收口旧 MAIN，释放唯一打开 MAIN 后新 root 可被采纳为 MAIN（见 §3.4）。
