# v14 个人工作台 · 技术设计

> 状态：第 3 关技术设计；待实现。
>
> 前置：[v14 需求](prd.md)、[v14 界面](interface.md)、[ADR 0016](../../decisions/0016-personal-workbench-runtime.md)、[ADR 0017](../../decisions/0017-dsh-web-product-surface.md)。
>
> 可读版：[technical-design.html](technical-design.html)。
>
> 原则：DSH 是执行内核，Moss 是产品层；不另造子会话运行时，不另做三栏壳。

## 1. 目标与非目标

### 目标

- 一个 HumanPrincipal 一个 MainSession；MainSession 能立项、派活、收结果。
- Task 是文件夹/归类单位；Worker Session 是执行单位；一个 Task 可并行多个 Worker。
- 创建 Worker 必须经用户同意；Resume 不需要。
- Worker 完成产生 ResultPack；需要用户决定的事进入 Attention。
- UI 直接扩展 DSH Web：左栏「工作区」改为任务树（主会话置顶），「待处理」是独立页；聊天/会话/子智能体/审批全部复用。
- MainSession 不活跃时事件不丢；重启后 Task/Worker/Attention/ResultPack 仍在。

### 非目标

- 不做独立三栏工作台。
- 不做 TaskStep / TaskRun / 工作流引擎。
- 不做 AgentPrincipal、共享 Agent、A2A。
- 不做 Agent 自动切焦点、自动打开会话。
- 不做每 child 独立模型/persona。
- 不做飞书/移动端原生 App；v14 只在 Web。
- 不做完整 cancel/interrupt；只做 Stop 当前轮。

## 2. 现状与冲突

| 现状 | 冲突 | v14 处理 |
|---|---|---|
| `sessions` 只有 scope/status | 没有 role/task/parent | 加 `role/task_id/parent_session_id/subagent_label` |
| `sessions_one_open_moss` 一个 scope 一个 open | Task 要并行多个 Worker | 拆成 MAIN / entry 两条部分唯一索引；Worker 不受限 |
| `MossWebControl` 单当前会话 + `/session/new` 结束旧会话 | MainSession 不能因新 Task 结束 | 保留 Control 兼容入口；MainSession 由 DSH root Session 采纳，不经过 `/session/new` |
| `moss-runtime-plugin` 忽略 subagent Session | Worker 不进 ledger | 新增 `task_spawn` 写入 Worker；runtime 只上报事件 |
| `moss-tool-guard.mjs` 对 `ask` 直接失败 | 无法弹原生审批 | v14 的创建同意由 `task_spawn` 调 DSH `ctx.approval`；Tool Guard 仍负责授权/审计 |
| `subagent` 工具没有 task_id/cwd | 无法可靠归类、无法给 child 私有目录 | 禁用原始 `subagent`/`subagent_fork`；新增 `task_spawn` |
| `MossWebControl` 不暴露产品 API | 浏览器无法读 Task/Attention | DSH Remote `mossWorkbench` → Host plugin → Control |
| 旧 `moss-session-controller.ts` 替换 DSH controller | 与「保留 DSH 界面」冲突 | v14 profile 不加载它；stock controller 保留 |

## 3. 目标架构

```text
┌────────────────────────────────────────────────────────────────────┐
│ 浏览器：DSH Web + Moss client plugin                               │
│  聊天 / 会话列表 / 子智能体 / 会话面板 / 原生审批（DSH 原样）        │
│  左栏：主会话置顶 + 任务树 + 待处理（Moss 扩展）                  │
└───────────────────────────────┬────────────────────────────────────┘
                                │ DSH connection / Remote `mossWorkbench`
┌───────────────────────────────▼────────────────────────────────────┐
│ DSH Web Host（每 Principal 一个）                                   │
│  stock session/workspace controller                                │
│  moss-runtime-plugin：Remote 适配、事件上报、Session 采纳            │
│  moss-task-tools：task_create / task_update / task_spawn            │
│  moss-tool-guard：工具授权/审计（root 归因）                        │
│  DSH subagent：Worker 运行时、JSONL、结果回传                       │
└───────────────────────────────┬────────────────────────────────────┘
                                │ loopback HTTP + service token
┌───────────────────────────────▼────────────────────────────────────┐
│ Moss Web Control（Java，127.0.0.1）                                 │
│  TaskService / AttentionService / ResultPackService                │
│  SessionService（MAIN/WORKER 采纳）                                │
│  WorkbenchEventService（session_events append-only）               │
│  ToolGuardService（授权/审计）                                      │
└───────────────────────────────┬────────────────────────────────────┘
                                │
                        PostgreSQL（事实）
                        NAS（Workspace + JSONL 字节）
```

边界：

- 浏览器只走 DSH Remote；不接触 Control token。
- Control 只绑回环；Portal 仍负责 OIDC 与 `/app/**`。
- DSH JSONL 是执行正文；PG 是产品事实（Task/Attention/ResultPack/事件）。
- 文件硬隔离仍由每 Principal UID + POSIX 负责；Tool Guard 不是文件隔离。

## 4. 领域模型

### 4.1 枚举

```java
enum SessionRole { MAIN, WORKER }
enum TaskStatus { INBOX, ACTIVE, WAITING, DONE, ARCHIVED }
enum AttentionKind { APPROVAL, CLARIFICATION, REVIEW, BLOCKED }
enum AttentionState { OPEN, RESOLVED, EXPIRED, CANCELLED }
enum SessionEventType {
    SESSION_ADOPTED, SESSION_ENDED,
    TURN_STARTED, TURN_ENDED,
    SPAWN_PROPOSED, SPAWN_APPROVED, SPAWN_REJECTED,
    TASK_CREATED, TASK_UPDATED,
    ATTENTION_CREATED, ATTENTION_RESOLVED,
    RESULT_READY
}
```

### 4.2 `Session`

在现有 `Session(sessionId, scope, status, lastActiveAt)` 上增加：

```java
record Session(
    String sessionId,
    SessionScope scope,
    SessionStatus status,
    Instant lastActiveAt,
    SessionRole role,
    String taskId,              // MAIN/entry 为 null
    String parentSessionId,     // Worker 指向 MainSession
    String subagentLabel        // DSH descriptor.label，可为 null
) {}
```

不变量：

- `role=MAIN`：`taskId=null`、`parentSessionId=null`；每个 Principal 最多一条未结束。
- `role=WORKER`：entry Session 的 `taskId=null`、`parentSessionId=null`；Task Worker 的 `taskId!=null` 且 `parentSessionId!=null`。
- `role` 不由模型选择；由 Control 采纳 root/worker 时决定。

### 4.3 `Task`

```java
record Task(
    String taskId,
    String tenantId,
    String principalId,
    String workspaceId,
    String title,
    String goal,
    String acceptance,
    TaskStatus status,
    String relativePath,        // tasks/<task-id>
    Instant createdAt,
    Instant updatedAt,
    Instant archivedAt
) {}
```

- `relativePath` 相对 Principal Workspace；目录由 `TaskService` 创建。
- Task 不持有 model/tool/policy。

### 4.4 `AttentionItem`

```java
record AttentionItem(
    String attentionId,
    String tenantId,
    String principalId,
    String taskId,              // 可为 null（未归类）
    String sessionId,           // 可为 null（Task 级）
    AttentionKind kind,
    AttentionState state,
    String title,
    String body,
    String evidence,            // JSON text；domain 不依赖 Jackson
    String actions,             // JSON text
    String dedupeKey,
    Instant createdAt,
    Instant updatedAt,
    Instant resolvedAt,
    String resolvedBy
) {}
```

### 4.5 `ResultPack`

```java
record ResultPack(
    String resultId,
    String tenantId,
    String principalId,
    String taskId,
    String sessionId,
    String summary,
    String artifacts,           // JSON text
    String evidence,            // JSON text
    String openQuestions,       // JSON text
    String nextSteps,           // JSON text
    Instant createdAt
) {}
```

### 4.6 `SessionEvent`

```java
record SessionEvent(
    long seq,
    String eventId,
    String tenantId,
    String principalId,
    String taskId,
    String sessionId,
    SessionEventType type,
    String payload,             // JSON text
    Instant occurredAt
) {}
```

## 5. PG schema（V7）

```sql
-- V7__personal_workbench.sql

CREATE TABLE tasks (
    task_id       TEXT PRIMARY KEY,
    tenant_id     TEXT NOT NULL,
    principal_id  TEXT NOT NULL,
    workspace_id  TEXT NOT NULL,
    title         TEXT NOT NULL CHECK (title <> ''),
    goal          TEXT,
    acceptance    TEXT,
    status        TEXT NOT NULL
        CHECK (status IN ('INBOX', 'ACTIVE', 'WAITING', 'DONE', 'ARCHIVED')),
    relative_path TEXT NOT NULL CHECK (relative_path <> ''),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    archived_at   TIMESTAMPTZ,
    UNIQUE (tenant_id, principal_id, task_id),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id)
);

CREATE INDEX tasks_principal_status_idx
    ON tasks (tenant_id, principal_id, status, updated_at DESC);

ALTER TABLE sessions
    ADD COLUMN role TEXT NOT NULL DEFAULT 'WORKER'
        CHECK (role IN ('MAIN', 'WORKER')),
    ADD COLUMN task_id TEXT,
    ADD COLUMN parent_session_id TEXT REFERENCES sessions (session_id),
    ADD COLUMN subagent_label TEXT;

ALTER TABLE sessions
    ADD CONSTRAINT sessions_task_fk
        FOREIGN KEY (task_id) REFERENCES tasks (task_id);

-- 旧：一个 scope 只允许一个 MOSS open session。
DROP INDEX sessions_one_open_moss;

-- MAIN：每个 Principal 最多一个未结束。
CREATE UNIQUE INDEX sessions_one_open_main
    ON sessions (tenant_id, principal_id)
    WHERE role = 'MAIN' AND status <> 'ENDED';

-- entry：没有 Task 的 MOSS Worker 仍保持“一个 scope 一个当前入口”。
CREATE UNIQUE INDEX sessions_one_open_entry
    ON sessions (tenant_id, principal_id, workspace_id, agent_id)
    WHERE status <> 'ENDED' AND source = 'MOSS'
      AND role = 'WORKER' AND task_id IS NULL;

CREATE INDEX sessions_task_idx
    ON sessions (tenant_id, principal_id, task_id, last_active_at DESC);
CREATE INDEX sessions_parent_idx
    ON sessions (parent_session_id);

-- 现有 root Session 里，每个 Principal 最早的一条回填为 MAIN。
WITH first_root AS (
    SELECT DISTINCT ON (tenant_id, principal_id) session_id
    FROM sessions
    WHERE status <> 'ENDED' AND parent_session_id IS NULL
    ORDER BY tenant_id, principal_id, created_at
)
UPDATE sessions s
SET role = 'MAIN'
FROM first_root f
WHERE s.session_id = f.session_id;

CREATE TABLE attention_items (
    attention_id TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    task_id      TEXT,
    session_id   TEXT,
    kind         TEXT NOT NULL
        CHECK (kind IN ('APPROVAL', 'CLARIFICATION', 'REVIEW', 'BLOCKED')),
    state        TEXT NOT NULL
        CHECK (state IN ('OPEN', 'RESOLVED', 'EXPIRED', 'CANCELLED')),
    title        TEXT NOT NULL CHECK (title <> ''),
    body         TEXT,
    evidence     JSONB NOT NULL DEFAULT 'null'::jsonb,
    actions      JSONB NOT NULL DEFAULT '[]'::jsonb,
    dedupe_key   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at  TIMESTAMPTZ,
    resolved_by  TEXT,
    UNIQUE (tenant_id, principal_id, dedupe_key),
    FOREIGN KEY (task_id) REFERENCES tasks (task_id),
    FOREIGN KEY (session_id) REFERENCES sessions (session_id)
);

CREATE INDEX attention_open_idx
    ON attention_items (tenant_id, principal_id, state, created_at DESC);
CREATE INDEX attention_task_idx
    ON attention_items (task_id, state, created_at DESC);

CREATE TABLE result_packs (
    result_id     TEXT PRIMARY KEY,
    tenant_id     TEXT NOT NULL,
    principal_id  TEXT NOT NULL,
    task_id       TEXT NOT NULL REFERENCES tasks (task_id),
    session_id    TEXT NOT NULL REFERENCES sessions (session_id),
    summary       TEXT NOT NULL CHECK (summary <> ''),
    artifacts     JSONB NOT NULL DEFAULT '[]'::jsonb,
    evidence      JSONB NOT NULL DEFAULT '[]'::jsonb,
    open_questions JSONB NOT NULL DEFAULT '[]'::jsonb,
    next_steps    JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (session_id)
);

CREATE INDEX result_packs_task_idx
    ON result_packs (task_id, created_at DESC);

CREATE TABLE session_events (
    seq          BIGSERIAL PRIMARY KEY,
    event_id     TEXT NOT NULL UNIQUE,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    task_id      TEXT,
    session_id   TEXT NOT NULL,
    type         TEXT NOT NULL CHECK (type <> ''),
    payload      JSONB NOT NULL DEFAULT '{}'::jsonb,
    occurred_at  TIMESTAMPTZ NOT NULL,
    recorded_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX session_events_principal_idx
    ON session_events (tenant_id, principal_id, seq DESC);
CREATE INDEX session_events_session_idx
    ON session_events (session_id, seq);
```

迁移注意：

- `sessions_one_open_entry` 复用旧索引已经保证的单入口事实；如果历史数据有重复，迁移应失败，不自动删会话。
- 回填 MAIN 只选最早一条未结束 root；没有 root 的 Principal 等第一次采纳。
- 现有 `source='DSH'` 的 root 也会参与 MAIN 回填；Task Worker 不走旧索引。

## 6. 应用层

### 6.1 端口

```java
interface TaskStore {
    Task create(Task task);
    Optional<Task> find(String taskId);
    List<Task> list(String tenantId, String principalId, Set<TaskStatus> statuses);
    void update(Task task);
}

interface AttentionStore {
    AttentionItem create(AttentionItem item);
    Optional<AttentionItem> find(String attentionId);
    List<AttentionItem> listOpen(String tenantId, String principalId);
    void resolve(String attentionId, AttentionState state, String resolvedBy, Instant at);
}

interface ResultPackStore {
    ResultPack save(ResultPack pack);
    Optional<ResultPack> findBySession(String sessionId);
    List<ResultPack> listByTask(String taskId);
}

interface SessionEventStore {
    void append(SessionEvent event);           // event_id 幂等
    List<SessionEvent> listAfter(String sessionId, long seq, int limit);
}
```

`SessionStore` 增加：

```java
Optional<Session> findMain(String tenantId, String principalId);
List<Session> listByTask(String tenantId, String principalId, String taskId);
void adoptRoot(Session session);               // role=MAIN 或 entry WORKER
void adoptWorker(Session session);             // role=WORKER + task_id
```

`TaskFiles` 端口（现有 `WorkspaceFiles` 只 provision Principal 根，不建任务目录）：

```java
interface TaskFiles {
    void createTaskDirectories(TaskLocation location);
    record TaskLocation(
        String tenantId,
        String principalId,
        String workspaceRelativePath,
        String taskRelativePath,
        int osUid) {}
}
```

### 6.2 服务

**`TaskService`**

- `create(principal, workspace, title, goal, acceptance)`：写 PG，创建 `workspace/tasks/<id>/{files,sessions}`；状态 `INBOX`。
- `update(taskId, ...)`：只允许合法状态迁移；归档写 `archived_at`。
- 状态迁移白名单：`INBOX → ACTIVE|ARCHIVED`；`ACTIVE → WAITING|DONE|ARCHIVED`；`WAITING → ACTIVE|DONE|ARCHIVED`；`DONE → ARCHIVED`；`ARCHIVED` 不再迁移。
- `markActive(taskId)`：第一次 spawn 时。
- `markWaiting(taskId)`：有 OPEN attention 时。
- `markDone(taskId)`：所有 Worker 完成且无 OPEN attention；用户验收由 Attention 决定。
- 状态迁移由 `TaskService` 校验；非法迁移拒绝，不静默改正。
- `list`：按状态分组。

**`AttentionService`**

- `open(kind, taskId, sessionId, title, body, evidence, actions, dedupeKey)`：幂等创建；`dedupe_key` 冲突时返回已有项。
- `resolve(id, decision, user)`：状态迁移；写 `ATTENTION_RESOLVED` 事件。
- `derive`：Worker `turn/end` 有最终文本就写 ResultPack；正常完成写 REVIEW Attention（「等待验收」，按 session + turn 去重）；`error` / `blocked` 写 BLOCKED Attention。派生不改 Task 状态。

**`ResultPackService`**

- `onWorkerTurnEnd(session, event)`：
  - 只在 `turn/end.reason.kind == completed` 时读最后一条 assistant message；
  - summary = 文本截断（例如 2KB）；
  - artifacts = 扫描 `workspace/tasks/<task-id>/files/` 下本次新增文件（以 mtime/清单为准）；
  - evidence/openQuestions/nextSteps v14 先留空数组；
  - upsert `result_packs`（session_id 唯一）。
- MainSession 不读 child JSONL；它通过 DSH 自动结果 + ResultPack 摘要工作。

**`WorkbenchEventService`**

- `append(event)`：幂等写 `session_events`；事件由 Host 插件上报。
- `listAfter`：给 UI/调试使用；v14 UI 主要查 Task/Attention/ResultPack。

### 6.3 `SessionService` 扩展

- `adoptRoot(scope, sessionId, at)`：
  - 已存在：校验 scope；revive if ended；返回。
  - 不存在：如果 `findMain` 为空 → `role=MAIN`；否则 `role=WORKER, taskId=null`。
- `adoptWorker(scope, sessionId, taskId, parentSessionId, label, at)`：
  - 只允许由 `task_spawn` 调用；校验 parent 是该 Principal 的 MAIN；
  - 已存在则校验 task/parent，幂等返回。
- `requireMain(principal)`：没有 MAIN 时返回空；v14 不预创建。
- `end(sessionId)`：MAIN 可由 Host 停机/用户操作结束；下次 DSH 采纳会 revive。

## 7. DSH Host 插件

### 7.1 `moss-runtime-plugin`

职责：

- Remote `mossWorkbench` 适配（见 §10）。
- root Session 采纳：`session/created` → Control `/moss/web/session/adopted`，带 `role` 决策由 Control 做。
- Worker 事件：监听 `session/event`，对 `turn/start`、`turn/end` 上报 Control `/moss/web/events`；Worker 的 `turn/end` 触发 ResultPack/Attention 派生。
- 在内存里按 `sessionId` 保留最后一条 `assistant/message` 的文本，`turn/end` 时一起上报；Control 用它生成 ResultPack 摘要，不读 JSONL。
- 不再忽略 subagent Session；但 Worker 的 ledger 行由 `task_spawn` 预留/确认，runtime 只补充事件。
- Host shutdown 的 `session/disposed` 仍上报；MainSession 重新出现时 revive。

关键改动：

```js
ctx.on('session/created', (session) => {
  if (isSubagentSession(session)) return   // Worker 由 task_spawn 记录
  post('/moss/web/session/adopted', {
    sessionId: session.id,
    parentSessionId: session.header.parentSession ?? null,
    origin: session.header.origin ?? null,
  })
})
ctx.on('session/event', (session, event) => {
  if (!isTrackedTurnEvent(event)) return
  post('/moss/web/events', {
    sessionId: session.id,
    type: event.type,
    payload: event.data,
    eventId: event.id ?? `${session.id}:${event.seq}`,
    occurredAt: event.time ?? Date.now(),
  })
})
```

### 7.2 `moss-task-tools`

新 Host 插件，注册三个工具；`inject: ['tools','subagents','approval','sessions']`。

**`task_create`**

```json
{
  "title": "string",
  "goal": "string?",
  "acceptance": "string?"
}
```

- 通过 Control `/moss/web/tasks` 创建；返回 `{ "taskId": "..." }`。
- 工具是 SELF/INTERNAL；Tool Guard 默认允许。

**`task_update`**

```json
{
  "taskId": "string",
  "status": "INBOX|ACTIVE|WAITING|DONE|ARCHIVED?",
  "title": "string?",
  "goal": "string?",
  "acceptance": "string?"
}
```

**`task_spawn`**

```json
{
  "taskId": "string",
  "label": "string",
  "brief": "string",
  "name": "string?"
}
```

执行顺序：

1. `GET /moss/web/tasks/{taskId}` 校验归属/状态；任务必须 `ACTIVE` 或 `INBOX`。
2. 生成 child 名（`name` 或 `agent-N`）与 `childId`；目录 `workspace/tasks/<taskId>/sessions/<name>/`；创建目录。
3. `ctx.approval.request({ agent: exec.agent, tool: 'task_spawn', callId: exec.callId,
   reason: "创建会话：<label>\n\n<brief>" })`。
4. 结果不是 `allowed-once` → `throw`（`E_SPAWN_DENIED` / `E_APPROVAL_UNAVAILABLE`）；不创建。
5. **先预留 ledger**：`POST /moss/web/task/reserve` `{ taskId, sessionId: childId,
   parentSessionId, label, cwd }`。预留成功才启动，避免 child 先发工具调用时 ledger 还没有它。
6. `ctx.subagents.startActivation({ provider:'spawn', childId, label, name,
   prompt:[{type:'text',text:brief}], parent: exec.agent, cwd, maxDepth: 1,
   signal: exec.signal, delivery:'parent' })`。
7. `POST /moss/web/task/spawned`：`{ taskId, sessionId: started.childId }`；确认预留。
8. 启动失败 → `POST /moss/web/task/spawn-failed` 标记预留为 ENDED；抛错，不留下假 Worker。
9. 返回 `{ kind:'activation', name: started.name }`。

工具目录：

- `tool-catalog.json` 增加 `task_create`、`task_update`、`task_spawn`（SELF/INTERNAL/enabled）；
- `subagent`、`subagent_fork` 改为 `enabled:false`；
- 如果 DSH 仍把原始工具暴露给模型，Tool Guard 返回 `E_USE_TASK_SPAWN`；模型看到错误后改用 `task_spawn`。
- `send_message`、`list_agents`、`wait_agent` 保留；Resume 不需要审批。

### 7.3 `moss-tool-guard`

- 继续沿 `parentSession` 归因到 root（MainSession）。
- `task_spawn` 是 SELF/INTERNAL，授权通过后进入工具；审批由工具内的 DSH `ctx.approval` 完成。
- `ask` 仍然失败关闭（v14 不把跨 Principal/外部审批接到 Web）；v14 只处理创建同意。
- `subagent`/`subagent_fork` 若被调用，deny `E_USE_TASK_SPAWN`。

## 8. 创建 Worker 的时序

```text
用户：把竞品分析拆成定价和功能两路
  │
  ▼
MainSession（DSH root Session）
  │ task_create("Q4 竞品分析", goal, acceptance)
  ▼
Moss Control：tasks 行 + workspace/tasks/<id>/{files,sessions}
  │
  │ task_spawn(taskId, "定价收集", brief)
  ▼
moss-task-tools
  │ 校验 Task、创建 cwd
  │ ctx.approval.request(...)
  ▼
DSH 原生审批卡：允许 / 拒绝
  │ 允许
  ▼
ctx.subagents.startActivation(provider=spawn, cwd=..., delivery=parent)
  │
  ├─ DSH 创建 child Session / JSONL / descriptor
  └─ POST /moss/web/task/spawned → sessions(role=WORKER, task_id, parent)
  │
  ▼
child 运行；工具调用由 moss-tool-guard 归因到 MainSession root
  │
  ▼
child turn/end completed
  ├─ DSH 自动把结果回传 MainSession
  ├─ moss-runtime-plugin 上报 TURN_ENDED
  └─ Control 生成 ResultPack；正常完成只亮绿点，异常才写 Attention
```

拒绝：

```text
审批卡「拒绝」→ task_spawn 抛 E_SPAWN_DENIED → 不创建 → MainSession 收到拒绝结果
```

## 9. MainSession 采纳

- Host 启动后，DSH 的空「新会话」是第一个 root Session；用户第一次发消息时创建。
- `moss-runtime-plugin` 在 `session/created` 调 Control：
  - 如果没有 MAIN → `role=MAIN`；
  - 如果已有 MAIN → `role=WORKER, task_id=null`（entry）。
- `sessions_one_open_main` 保证并发下只有一个 MAIN。
- 重启后 DSH 恢复同一 root Session；Control 已存在则返回同一 `session_id`，不新建。
- 用户手动创建额外 root Session：作为 entry Worker（未归类），不是第二个 MainSession。
- v14 不预创建 DSH Session；如果后续要求“打开工作台就有主会话”，再在 Host 插件里用 `ctx.sessions.create()` 预创建。

## 10. Remote 与 Control API

### 10.1 DSH Remote `mossWorkbench`

Host plugin 注册（具体 Typert 绑定在第 5 关按 DSH API 实现）：

```text
getWorkbench() -> { mainSessionId, tasks: TaskDetail[], attention: AttentionView[] }
getTask({ taskId }) -> TaskDetail { task, sessions[], results[] }
createTask({ title, goal?, acceptance? }) -> TaskView
updateTask({ taskId, status?, title?, goal?, acceptance? }) -> TaskView
resolveAttention({ attentionId, state? }) -> AttentionView
getResultPack({ sessionId }) -> ResultPackView | null
```

`getWorkbench` 是左栏的一次轮询快照：`tasks` 已内嵌各自的 `sessions` 与
`results`，`attention` 是全部 OPEN 项；`mainSessionId` 来自
`GET /moss/web/session/main`，没有 MAIN 时为 `null`。

- 只返回当前 Principal 的数据；tenant/principal 来自 Host 绑定，不接受浏览器传。
- `resolveAttention` 的 `decision` 只用于非审批类（如 REVIEW 的接受/退回）；审批仍在 DSH 原生卡上完成。
- Remote 失败返回 DSH 标准错误；client 页面显示重试。

### 10.2 Control 内部端点

在现有 `/moss/web/*` 上增加：

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/moss/web/session/adopted` | root 采纳（role 由 Control 决定） |
| POST | `/moss/web/task/reserve` | `task_spawn` 启动前预留 Worker 行 |
| POST | `/moss/web/task/spawned` | 确认 Worker 已启动 |
| POST | `/moss/web/task/spawn-failed` | 启动失败，标记预留 ENDED |
| POST | `/moss/web/attention` | 创建 APPROVAL/REVIEW 等事项（幂等） |
| POST | `/moss/web/events` | Host 上报白名单事件 |
| GET | `/moss/web/tasks` | Remote 适配：列表 |
| GET | `/moss/web/tasks/{id}` | 详情 |
| GET | `/moss/web/session/main` | 固定首行：当前 Principal 的 MainSession |
| POST | `/moss/web/tasks` | 创建 |
| PATCH | `/moss/web/tasks/{id}` | 更新 |
| GET | `/moss/web/attention` | 列表 |
| POST | `/moss/web/attention/{id}/resolve` | 非审批类处理 |
| GET | `/moss/web/results/{sessionId}` | ResultPack |

- 全部要求 `Authorization: Bearer <MOSS_WEB_CONTROL_TOKEN>`；只绑 127.0.0.1。
- 现有 `/moss/web/session/created` 保留兼容；新代码走 `/session/adopted`，旧路径映射到同一用例。

## 11. DSH client plugin

### 11.1 挂载

- 包：`@moss/workbench-client`（本地包）。
- `package.json`：
  - `main: lib/index.js`（Host half，可为空）；
  - `exports["./client"]: lib/client.js`；
  - `dsh.client: { platform: "web", inject: [...] }`。
- 浏览器 half 注册：
  - `sidebar.brand.mark` / `sidebar.brand.name`：顶部只做品牌，M 标 + Moss；
  - `sidebar.session.action`：原生「新会话」行改为「主会话」按钮，右侧只留运行/新结果灯；
  - `sidebar.workspaces`：接管渲染任务树；
  - `sidebar.panellist`：`workbench-attention` 页面；
  - `sidebar.panellist.trailing`：`workbench-attention` 计数；
  - root `main` keyed slot：待处理页面、任务详情页面。
- 任务树：
  - 主会话入口在品牌下面的「主会话」按钮，不在任务树里重复；
  - 默认只展开当前任务，点任务行展开/收起，不加箭头；状态更新时展开父任务，可同时展开多个。
  - 任务行只有任务 Icon + 标题；新建会话 / 文件 / 更多收在标题行 hover；
  - 任务组下面**只放会话行**；
  - 点任务标题 → 选中并展开/收起，主区显示任务详情；点会话 → `ctx.uiWorkspace.openSession`。
  - 状态点只在会话行：蓝=进行中、绿=完成未读、橙=待审批；其他会话不加点；聚焦中的会话不显示。
  - 橙色待处理置顶（父任务置顶 + 会话在任务内置顶）；蓝/绿原位，不重排。
- 使用 DSH `ui-primitives`；不引入第二套设计系统。

### 11.2 页面

**任务树（侧栏）**

- 主会话：顶部品牌下面的「主会话」按钮，点开 `openSession(mainSessionId)`；不提供无归属的新会话。
- 任务组：任务 Icon + 标题；hover 显示 `+`（新建会话）、文件夹（文件）、`…`（更多）。
- 「任务」分组标题右边的 `+` / 顶部「新任务」→ 直接创建任务（`task_create`）。
- 子行：会话标题 + 右侧状态点；不显示状态文字、时间、产物数。
- 点 `+` → 在任务下创建会话并挂到任务（`ctx.sessions.create` + `linkTaskSession`）；不打开 MainSession。
- 点文件夹 → 打开 `workspace/tasks/<task-id>/`。
- 点任务标题 → 选中任务，展开/收起会话，并打开任务详情主面板。
- 会话行右侧只用 6px 状态点；任务行不挂状态；不显示状态文字；默认只展开当前任务；不做搜索/拖拽。
- 客户端维护 `activeSessionId` 与 `seenDone`：`activeSessionId` 命中的会话不显示点；`done` 打开即标记已读；`needs` 只有处理后才消失；`running` 离开后恢复。
- 状态更新只改任务树展开/顺序，不调用 `openSession`；焦点仍由用户点击决定。

**任务详情**

- 标题、目标、验收、会话列表、ResultPack、产物；不做右栏元数据卡。
- 点 Session → `openSession`；点产物 → DSH 文件预览/下载。
- 操作：回到主会话、归档。

**待处理**

- 列表：标题、上下文、一个动作；不显示 kind/tab/彩色标签。
- 动作：
  - APPROVAL → 打开对应 MainSession（原生审批卡在那里）；
  - REVIEW → 打开对应 Worker；
  - CLARIFICATION → 打开对应 Session；
  - BLOCKED → 打开 Session/查看原因。
- 不自动切焦点；用户点击才导航。

### 11.3 构建与安装

- `web/src/moss-workbench-client/client.js` 直接按 DSH 编译产物的
  `window.__ModuleLoader__.load({ id, factory, meta })` 形状编写，React 与
  `@deepseek-ai/dsh-client-ui-primitives/client` 走 `require` external；不引入
  esbuild，也不需要 profile 安装 npm 依赖。
- `install-profile.mjs`：
  - 把整个 `moss-workbench-client/` 目录复制到 `profile/plugins/moss-workbench-client`；
  - 在 `cordis.patch.yml` 加一条 path entry，DSH 的 client-modules 扫描会读取
    该目录的 `package.json#dsh.client` 与 `exports["./client"]`；
  - 目录原子替换，失败保留旧包。
- **Phase 0 spike 结论**：path entry + `package.json#dsh.client` 能被扫描，
  boot manifest 已包含 `@moss/workbench-client/client.js`；`sidebar.workspaces`
  以 `priority: -1` 遮蔽 stock 组件，保留 stock 的声明与其他 slot。

## 12. 文件布局

```text
<principal>/workspace/
  tasks/
    <task-id>/
      files/                  # 任务存储：输入 / 产物
      sessions/
        <child-name>/         # task_spawn 的 cwd；child 私有可写
  sessions/                   # DSH JSONL 根（现有）
```

- MainSession cwd = Principal workspace 根。
- `task_spawn` 创建 `tasks/<id>/sessions/<name>/` 并作为 child cwd。
- child 的输入通过 brief 指向 `tasks/<id>/files/`；产物发布到 `tasks/<id>/files/`。
- 文件硬隔离仍是 Principal UID；Task 目录不是安全边界，v14 不做 per-task POSIX ACL。

## 13. 安全

- `task_spawn` 只能由 MainSession 调用；child `maxDepth=1`，不能继续 spawn。
- child `approval/policy=never`；需要审批的动作回到 MainSession/root。
- Tool Guard 仍沿 `parentSession` 把 child 工具调用归到 root；审计 actor 是 Principal。
- Tool Guard 的默认 Web allowlist 增加 `task_create`、`task_update`、`task_spawn`；
  部署若显式设置 `MOSS_PORTAL_TOOL_GUARD_ALLOW`，必须同样包含这三个工具。
- `task_spawn` 的 DSH 审批是用户同意，不是跨 Principal 审批；不写 `tool_approvals`，写 `session_events`。
- Control 只绑 127.0.0.1；Remote 只暴露当前 Principal 数据。
- 不在浏览器放 Control token；不新增公网 API。
- 不引入 AgentPrincipal；文件隔离仍靠 UID/POSIX。

## 14. 兼容与灰度

- Feature flag：`MOSS_WORKBENCH=on`；关闭时保留现有单会话 Web 行为。
- 迁移 V7 可回滚：新增表/列；旧索引 `sessions_one_open_moss` 被替换，回滚需重建。
- 现有 DSH root Session 回填 MAIN；不影响已有聊天记录。
- 旧 `moss-session-controller.ts` 不进入 v14 profile；保留文件但标记 deprecated，后续删除需所有者确认。
- 生产先 staging：验证 client plugin 加载、Remote、task_spawn 审批、Worker 事件。

## 15. 测试接缝

| 层 | 用例 |
|---|---|
| domain | Session MAIN/WORKER 不变量；Task 状态迁移；Attention 幂等 |
| store | V7 迁移；MAIN 唯一；entry 唯一；Worker 多条；事件幂等 |
| application | TaskService/AttentionService/ResultPackService；MAIN 采纳并发 |
| plugin contract | `task_spawn` schema；拒绝不创建；Control 失败 dispose；原始 subagent deny |
| Remote | list/get/create/update/attention/result；跨 Principal 不可见 |
| e2e | A1–A12；重启；MainSession 休眠时 Worker 完成；焦点 actor=user |
| negative | 未审批 spawn=0；child 不能 spawn；无 focus 工具；文件不互覆盖 |

## 16. 风险与未决

| 风险 | 处理 |
|---|---|
| DSH client plugin 本地包加载不确定 | 第 5 关先 spike；失败则降级为一个页面，回所有者确认 |
| `startActivation` 是否接受工具生成的 `childId` | spike 验证；不接受则改为先启动再补记账，并缩小 child 首轮工具调用窗口 |
| `ctx.approval.request` 在 `tools/execute` 内可用性 | spike 验证；失败则退回 Tool Guard `ask` + Control 审批通道 |
| Worker 事件形状/`turn/end` 字段 | 用 spike-subagent 的真实 JSONL 校准 |
| ResultPack 的 artifacts 扫描 | v14 只扫 `files/` 新增文件；不做内容寻址版本 |
| MainSession 预创建 | v14 不预创建；第一个 root 成为 MAIN |
| Task 目录不是安全边界 | 明确不是；硬隔离仍靠 Principal UID |
| 旧 `moss-session-controller` 删除 | 需所有者确认；v14 先保留文件不加载 |
