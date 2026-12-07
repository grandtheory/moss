# v14 个人工作台 · 技术设计

> 状态：已实现（v14，本地验证）；审计纠偏见 [ADR 0018](../../decisions/0018-v14-audit-corrections.md)。
>
> 前置：[v14 需求](prd.md)、[v14 界面](interface.md)、[ADR 0016](../../decisions/0016-personal-workbench-runtime.md)、[ADR 0017](../../decisions/0017-dsh-web-product-surface.md)。
>
> 可读版：[technical-design.html](technical-design.html)（历史可读版，以本文件为准）。
>
> 原则：DSH 是执行内核，Moss 是产品层；不另造子会话运行时，不另做三栏壳。

## 1. 目标与非目标

### 目标

- 一个 HumanPrincipal 一个 MainSession；MainSession 能立项、派活、收结果。
- Task 是文件夹/归类单位；Worker Session 是执行单位；一个 Task 可并行多个 Worker。
- 创建 Worker 必须经用户同意；Resume 不需要。
- Worker 完成产生 ResultPack；需要用户决定的事进入 Attention。
- UI 直接扩展 DSH Web：左栏「工作区」改为项目树（主会话置顶），「待处理」是独立页；聊天/会话/子智能体/审批全部复用。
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
| 项目行 `+` 直接建 root Session 再 `linkTaskSession` | 绕过 MainSession 派活，会话无法可靠归类 | 移除 `/moss/web/task/session` 与 Remote `linkTaskSession`；`+` 打开 MainSession，只有 `task_spawn` 建 Worker |
| 旧 `moss-session-controller.ts` 替换 DSH controller | 与「保留 DSH 界面」冲突 | v14 profile 不加载它；stock controller 保留 |

## 3. 目标架构

```text
┌────────────────────────────────────────────────────────────────────┐
│ 浏览器：DSH Web + Moss client plugin                               │
│  聊天 / 会话列表 / 子智能体 / 会话面板 / 原生审批（DSH 原样）        │
│  左栏：主会话置顶 + 项目树 + 待处理（Moss 扩展）                  │
└───────────────────────────────┬────────────────────────────────────┘
                                │ DSH connection / Remote `mossWorkbench`
┌───────────────────────────────▼────────────────────────────────────┐
│ DSH Web Host（每 Principal 一个）                                   │
│  stock session/workspace controller                                │
│  moss-runtime-plugin：Remote 适配、事件上报、Session 采纳            │
│  moss-task-tools：task_create/update/spawn + 只读/结果/澄清工具      │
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
- Portal 生产路径（`DshHostLauncher`）向 `MossWebControl` 注入 taskService / attentionService / resultPackService / workbenchEventService / sessionService，与 `moss web` 一致；工作台端点在 Portal 下不再 503。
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
    String relativePath,        // tasks/<task-id>，相对 DSH Runtime workspace 根
    Instant createdAt,
    Instant updatedAt,
    Instant archivedAt
) {}
```

- `relativePath` 相对 DSH Runtime workspace 根（`<principal>/workspace/`）；目录由 `TaskService` 创建。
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

- Task 级事件没有真实 Session，用 `task-<taskId>` 填 `session_id`；既无 Task 又无 Session 的 Attention 事件用 `principal-<principalId>`。该列保持 NOT NULL，不加新列。
- 事件白名单：`SESSION_ADOPTED/ENDED`、`TURN_STARTED/ENDED`、`SPAWN_PROPOSED/APPROVED/REJECTED`、`TASK_CREATED/UPDATED`、`ATTENTION_CREATED/RESOLVED`、`RESULT_READY`。
- `event_id` 只接受 `[A-Za-z0-9_.@-]+`（`DomainChecks.requireId`）。Host 上报前把 DSH `event.id`（若有）或 `session:seq` 中的非法字符替换为 `_`，例如 `session-child_3`。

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
List<Session> listEntry(String tenantId, String principalId);   // 收件箱
void adoptRoot(Session session);               // role=MAIN 或 entry WORKER
void adoptWorker(Session session);             // role=WORKER + task_id
```

`TaskFiles` 端口（现有 `WorkspaceFiles` 只 provision Principal 根，不建项目目录）：

```java
interface TaskFiles {
    void createTaskDirectories(TaskLocation location);
    record TaskLocation(
        String tenantId,
        String principalId,
        String principalRelativePath,   // Workspace.relativePath()：Principal 目录
        String taskRelativePath,        // 相对 DSH Runtime workspace 根：tasks/<id>
        int osUid) {}
}
```

### 6.2 服务

**`TaskService`**

- `create(principal, workspace, title, goal, acceptance)`：写 PG，创建 `workspace/tasks/<id>/{files,sessions}`；状态 `INBOX`。
- `update(taskId, ...)`：只允许合法状态迁移；归档写 `archived_at`，取消归档清 `archived_at`。
- 状态迁移白名单：`INBOX → ACTIVE|ARCHIVED`；`ACTIVE → WAITING|DONE|ARCHIVED`；`WAITING → ACTIVE|DONE|ARCHIVED`；`DONE → ARCHIVED`；`ARCHIVED → INBOX`（取消归档）。
- `markActive(taskId)`：第一次 `task_spawn` 预留（reserve）时把 `INBOX` 置 `ACTIVE`。
- `markWaiting(taskId)`：BLOCKED 派生且 Task 为 `ACTIVE` 时置 `WAITING`。
- `markDone(taskId)`：REVIEW 被用户置 `RESOLVED`、该 Task 有 Worker Session（`hasWorkers`）且没有其他 OPEN 待处理（不计 APPROVAL）时置 `DONE`；REVIEW 本身不把 Task 置 `WAITING`。
- 状态迁移由 `TaskService` 校验；非法迁移拒绝，不静默改正。
- `list`：按状态过滤 / 分组。
- 内容字段的清空语义由 Control 的 PATCH 入口负责：显式 `goal:""` / `acceptance:""` 清空字段，`title:""` 400，空 PATCH 不写 `TASK_UPDATED`；归档态内容编辑 409。

**`AttentionService`**

- `open(kind, taskId, sessionId, title, body, evidence, actions, dedupeKey)`：幂等创建；`dedupe_key` 冲突时返回已有项，且不重复写 `ATTENTION_CREATED`。
- `resolve(id, decision, user)`：状态迁移；写 `ATTENTION_RESOLVED` 事件。
- `AttentionService` 没有 `derive`；Worker 结果 / Attention 的派生在 `MossWebControl.deriveWorkerOutcome`。
- APPROVAL 由 `task_spawn` 为父 MainSession 创建，审批结果后置 RESOLVED / CANCELLED；CLARIFICATION 由 Worker 的 `attention_ask` 为当前会话创建。

**`ResultPackService`**

- `record(principal, task, session, summary, artifacts, evidence, openQuestions, nextSteps)`：
  - 结构化字段传 null 时保留已有 ResultPack 的对应字段；
  - 按 `session_id` upsert（一个 Session 一条）；`resultId` 一个 Session 一个，更新内容不换 id（内存与 JDBC 一致）；
  - 不自己读 JSONL，也不订阅 turn 事件。
- 自动派生在 `MossWebControl.deriveWorkerOutcome`：
  - 只处理 `task_spawn` 创建的 Worker（`subagentLabel` 非空）；
  - 只在 `turn/end` 且 `reason.kind == completed` 且存在 `lastAssistantMessage` 时写 ResultPack；
  - summary 截断到 2000 字符（`RESULT_SUMMARY_MAX_CHARS`）；artifacts 扫描 `workspace/tasks/<task-id>/files/` 下的普通文件，最多 `RESULT_ARTIFACT_MAX = 50` 个相对路径；
  - 扫描结果非空才使用扫描产物；扫描为空返回 null，保留 Worker 通过 `result_submit` 已提交的 artifacts；evidence/openQuestions/nextSteps 传 null，保留已有值；
  - 写 ResultPack 后写 `RESULT_READY`（`sessionId`、`taskId`、payload `resultId`）；
  - 非正常完成不写、不覆盖 ResultPack。
- MainSession 不读 child JSONL；它通过 DSH 自动结果 + ResultPack 摘要工作。

**Worker 结束派生矩阵**（`MossWebControl.deriveWorkerOutcome`）

| `reason.kind` | 最终文本 | ResultPack | Attention |
|---|---|---|---|
| `completed` | 有 | 写 / 更新 | REVIEW「等待验收」 |
| `completed` | 无 | 不写 | BLOCKED「会话完成但没有最终文本」 |
| `interrupted` / `aborted` | 任意 | 不写 / 不覆盖 | BLOCKED「会话已中断」 |
| `max-tokens` | 任意 | 不写 / 不覆盖 | BLOCKED「会话超出输出上限」 |
| `blocked` | 任意 | 不写 / 不覆盖 | BLOCKED「会话被阻塞」 |
| `error` / 其他 | 任意 | 不写 / 不覆盖 | BLOCKED「会话异常结束」 |

- REVIEW / BLOCKED 的去重键都包含 session；有 turn 时再带 turn，避免同一会话后续轮次被锁死。
- BLOCKED 在 Task 为 `ACTIVE` 时置 `WAITING`；REVIEW 不改 Task 状态。
- BLOCKED 的 `body` 优先取 `reason.error.message`（兼容旧的 `reason.message`）；非 completed、无 message 且有 code 时取 `运行时错误：<code>`；再回退最后一段文本或通用说明。`body` 与 `evidence.error` / `errorCode` 都受 `ATTENTION_BODY_MAX_CHARS` 限制。`evidence` 为 `{reason,turn[,errorCode][,error]}`。

**`WorkbenchEventService`**

- `append(event)`：幂等写 `session_events`；事件由 Host 插件、工具和 Control 用例上报。
- `RESULT_READY` 由 `deriveWorkerOutcome` 在写 ResultPack 后写，`result_submit` 成功也写一条；payload 含 `resultId`。
- `listAfter`：给 UI/调试使用；v14 UI 主要查 Task/Attention/ResultPack。

### 6.3 `SessionService` 扩展

- `adoptRoot(scope, sessionId, at)`：
  - 已存在：校验 scope；revive if ended；返回。
  - 不存在：如果 `findMain` 为空 → `role=MAIN`；否则 `role=WORKER, taskId=null`。
- `adoptWorker(scope, sessionId, taskId, parentSessionId, label, at)`：
  - 只允许由 `task_spawn` 调用；校验 parent 是该 Principal 的 MAIN；
  - 已存在则校验 task/parent，幂等返回。
- `findMain`：没有 MAIN 时返回空；v14 不预创建。没有 `requireMain`。
- `listEntry`：列出未归类的 entry Worker（`task_id` / `parent_session_id` 都为 null），供「收件箱」。
- Worker 两种形态：entry（`task_id=null`、`parent_session_id=null`）和 task-worker（两者非 null）。
- `end(sessionId)`：MAIN 可由 Host 停机/用户操作结束；下次 DSH 采纳会 revive。

## 7. DSH Host 插件

### 7.1 `moss-runtime-plugin`

职责：

- Remote `mossWorkbench` 适配（见 §10）。
- root Session 采纳：`session/created` → Control `/moss/web/session/adopted`，带 `role` 决策由 Control 做。
- Worker 事件：监听 `session/event`，对 `turn/start`、`turn/end` 上报 Control `/moss/web/events`（`TURN_STARTED` / `TURN_ENDED`）；Worker 的 `turn/end` 由 Control 触发 ResultPack/Attention 派生。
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

新 Host 插件，注册 9 个工具；`inject: ['tools','subagents','approval','sessions']`：

| 工具 | 用途 | 读 / 写 |
|---|---|---|
| `task_create` | 新建项目 | 写 |
| `task_update` | 改标题 / 目标 / 验收 / 状态 | 写 |
| `task_spawn` | 审批后创建 Worker | 写 |
| `task_list` | 列项目，可按状态过滤 | 只读 |
| `task_get` | 读项目详情（会话 / 结果摘要） | 只读 |
| `result_get` | 读某 Worker 的 ResultPack | 只读 |
| `attention_list` | 列当前用户 OPEN 待处理 | 只读 |
| `result_submit` | Worker 提交结构化结果 | 写 |
| `attention_ask` | Worker 提出澄清待处理 | 写 |

`task_list` / `task_get` / `result_get` / `attention_list` 不替用户做决定；`result_submit` / `attention_ask` 供 Worker 使用。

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

1. `GET /moss/web/tasks/{taskId}` 校验归属/状态；项目必须 `ACTIVE` 或 `INBOX`。
2. 生成 child 名（`name` 或 `worker-<随机>`）与 `childId`，计算 `workspace/tasks/<taskId>/sessions/<name>/`；目录已存在则拒绝。
3. 先为父 MainSession 开一条 APPROVAL 待处理（`dedupeKey=approval:<childId>`），再上报 `SPAWN_PROPOSED`。Control 见到 APPROVAL 就要求会话是 MAIN，否则 403 `E_NOT_MAIN_SESSION`；工具对 401/403 硬失败（不 bestEffort），因此 Worker 调用 `task_spawn` 在开 APPROVAL 时即被拒，不写 `SPAWN_PROPOSED`，也不会先弹审批再在 reserve 失败。
4. `ctx.approval.request({ agent: exec.agent, toolName: 'task_spawn', callId: exec.callId,
   reason: "创建会话：<label>\n\n<brief>" })`。
5. 结果不是 `allowed-once` → 把 APPROVAL 待处理置 CANCELLED，上报 `SPAWN_REJECTED`，
   `throw`（`E_SPAWN_DENIED` / `E_APPROVAL_UNAVAILABLE`）；不创建。`ctx.approval.request`
   自身抛异常时同样置 CANCELLED 并写 `SPAWN_REJECTED`（outcome=`approval-error`）。
6. 允许 → 把 APPROVAL 待处理置 RESOLVED，上报 `SPAWN_APPROVED`，创建 child 目录。
7. **先预留 ledger**：`POST /moss/web/task/reserve` `{ taskId, sessionId: childId,
   parentSessionId, label, cwd }`。Task 必须仍为 `INBOX` / `ACTIVE`，否则 409 `E_TASK_NOT_ACTIVE`（审批期间项目可能已 DONE / ARCHIVED）。预留成功才启动，避免 child 先发工具调用时 ledger 还没有它；预留失败清理目录并上报 `SPAWN_REJECTED`。
8. `ctx.subagents.startActivation({ provider:'spawn', childId, label, name,
   prompt:[{type:'text',text:brief}], parent: exec.agent, cwd, maxDepth: 1,
   signal: exec.signal, delivery:'parent' })`。
9. `POST /moss/web/task/spawned`：`{ taskId, sessionId: started.childId }`；确认预留。
10. 启动失败 → `POST /moss/web/task/spawn-failed` 标记预留为 ENDED，上报 `SPAWN_REJECTED`；抛错，不留下假 Worker。
11. 返回 `{ kind:'activation', name: started.name }`。

工具目录：

- `tool-catalog.json` 增加 9 个 Moss 工具（全部 `SELF`、`enabled:true`）：
  - 写 / 结果工具 `task_create`、`task_update`、`task_spawn`、`result_submit`、`attention_ask` 风险为 `INTERNAL`；
  - 只读工具 `task_list`、`task_get`、`result_get`、`attention_list` 风险为 `READ`。
- `subagent`、`subagent_fork` 改为 `enabled:false`；
- 如果 DSH 仍把原始工具暴露给模型，Tool Guard 返回 `E_USE_TASK_SPAWN`；模型看到错误后改用 `task_spawn`。
- `send_message`、`list_agents`、`wait_agent` 保留；Resume 不需要审批。

### 7.3 `moss-tool-guard`

- 继续沿 `parentSession` 归因到 root（MainSession）。
- `task_spawn` 是 SELF/INTERNAL，授权通过后进入工具；审批由工具内的 DSH `ctx.approval` 完成。
- `ask` 仍然失败关闭（v14 不把跨 Principal/外部审批接到 Web），表现为 BLOCKED；v14 只处理创建同意，不做「root 审批后执行外部动作」。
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
  │ 校验 Task；为父 MainSession 开 APPROVAL（非 MAIN 在此硬失败）
  │ 上报 SPAWN_PROPOSED
  │ ctx.approval.request(...)
  ▼
DSH 原生审批卡：允许 / 拒绝
  │ 允许 → APPROVAL 置 RESOLVED；上报 SPAWN_APPROVED
  ▼
创建 cwd；POST /moss/web/task/reserve
  │（Task 必须仍为 INBOX/ACTIVE；写 WORKER 行；INBOX → ACTIVE）
ctx.subagents.startActivation(provider=spawn, cwd=..., delivery=parent)
  │
  ├─ DSH 创建 child Session / JSONL / descriptor
  └─ POST /moss/web/task/spawned（只确认启动，不写 sessions 行）
  │
  ▼
child 运行；工具调用由 moss-tool-guard 归因到 MainSession root
  │
  ▼
child TURN_ENDED
  ├─ DSH 自动把结果回传 MainSession
  ├─ moss-runtime-plugin 上报 TURN_ENDED
  └─ Control 派生：completed + 最终文本 → ResultPack + REVIEW；
     中断 / 超限 / 阻塞 / 异常 / 完成无文本 → BLOCKED
```

拒绝：

```text
审批卡「拒绝」→ APPROVAL 置 CANCELLED；上报 SPAWN_REJECTED
→ task_spawn 抛 E_SPAWN_DENIED → 不创建 → MainSession 收到拒绝结果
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

Host plugin 注册（已实现）：

```text
getWorkbench() -> { mainSessionId, tasks: TaskDetail[], inbox: SessionView[], attention: AttentionView[] }
getTask({ taskId }) -> TaskDetail { task, sessions[], results[] }
createTask({ title, goal?, acceptance? }) -> TaskView
updateTask({ taskId, status?, title?, goal?, acceptance? }) -> TaskView
resolveAttention({ attentionId, state? }) -> AttentionView
getResultPack({ sessionId }) -> ResultPackView | null
```

`getWorkbench` 是左栏的一次轮询快照：`tasks` 已内嵌各自的 `sessions` 与
`results`，`inbox` 是未归类 entry Worker，`attention` 是全部 OPEN 项；
`mainSessionId` 来自 `GET /moss/web/session/main`，没有 MAIN 时为 `null`。
Remote 没有 `linkTaskSession`。

- 只返回当前 Principal 的数据；tenant/principal 来自 Host 绑定，不接受浏览器传。
- `getWorkbench` 对 tasks / attention / main / entry 分别返回 `errors`；单个 Task 详情失败给该 Task 标 `detailError`，客户端据此显示区域错误与重试，不把失败伪装成空态。`errors.tasks` 用「无法加载项目…」，`errors.main` 用「无法加载主会话…」，`errors.entry` 在分组、单列表、搜索都带重试。界面契约见 [interface.md §8](interface.md#8-状态与空态)。
- `resolveAttention` 用于关闭待处理项；审批本身仍在 DSH 原生卡上完成，非 APPROVAL 的「标记已处理」不替代审批。
- REVIEW 置 RESOLVED、Task 有 Worker Session（`hasWorkers`）且无其他 OPEN 项（不计 APPROVAL）时，Control 把 Task 置 DONE。
- Remote 失败返回 DSH 标准错误；client 页面显示「无法加载…你的登录仍然有效。」和重试。

### 10.2 Control 内部端点

在现有 `/moss/web/*` 上增加：

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/moss/web/session/adopted` | root 采纳（role 由 Control 决定） |
| POST | `/moss/web/task/reserve` | `task_spawn` 启动前预留 Worker 行；Task 必须是 INBOX/ACTIVE |
| POST | `/moss/web/task/spawned` | 确认 Worker 已启动 |
| POST | `/moss/web/task/spawn-failed` | 启动失败，标记预留 ENDED |
| POST | `/moss/web/attention` | 创建 APPROVAL / CLARIFICATION / REVIEW / BLOCKED（幂等；已有去重项时不重复写事件） |
| POST | `/moss/web/events` | Host / 工具上报白名单事件 |
| GET | `/moss/web/tasks` | Remote 适配：列表 |
| GET | `/moss/web/tasks/{id}` | 详情 |
| GET | `/moss/web/session/main` | 固定首行：当前 Principal 的 MainSession |
| GET | `/moss/web/session/entry` | 未归类 entry Worker（收件箱） |
| POST | `/moss/web/tasks` | 创建 |
| PATCH | `/moss/web/tasks/{id}` | 更新 |
| GET | `/moss/web/attention` | 列表 |
| POST | `/moss/web/attention/{id}/resolve` | 处理待处理项；REVIEW → DONE 规则见 §6 |
| GET | `/moss/web/results/{sessionId}` | ResultPack |
| POST | `/moss/web/results` | Worker `result_submit`：写 summary / artifacts / evidence / openQuestions / nextSteps |

- 已移除 `/moss/web/task/session`（项目行直接建会话）和 Remote `linkTaskSession`。
- `/session/adopted` 写 `SESSION_ADOPTED`；`/session/disposed` 写 `SESSION_ENDED`。
- 全部要求 `Authorization: Bearer <MOSS_WEB_CONTROL_TOKEN>`；只绑 127.0.0.1。
- 现有 `/moss/web/session/created` 保留兼容；新代码走 `/session/adopted`，旧路径映射到同一用例。
- 角色边界由服务端强制：`task_create` / `task_update` 的工具请求带 `actorSessionId`，Control 见到该字段就要求会话是 MAIN，否则 403 `E_NOT_MAIN_SESSION`；`POST /moss/web/attention` 的 `APPROVAL` 必须带 MAIN 会话，否则 403。UI / Remote 不传该字段，仍按 Principal 归属。
- `PATCH /moss/web/tasks/{id}`：显式 `goal:""` / `acceptance:""` 清空字段；`title:""` 400；空 PATCH 不写 `TASK_UPDATED`；非法迁移 409（`E_TASK_TRANSITION`），归档态内容编辑 409（`E_TASK_ARCHIVED`）。
- `POST /moss/web/events` 的 `eventId` 只接受 `[A-Za-z0-9_.@-]+`；派生失败只记日志、事件仍按 200 接受。

## 11. DSH client plugin

### 11.1 挂载

- 包：`@moss/workbench-client`（本地包）。
- `package.json`：
  - `main: index.mjs`（Host half，空实现）；
  - `exports["./client"]: client.js`；
  - `dsh.client: { platform: "web", inject: [...] }`。
- 浏览器 half 注册：
  - `sidebar.brand.mark` / `sidebar.brand.name`：顶部只做品牌，M 标 + Moss；品牌行点击也回主会话；
  - `sidebar.session.action`：原生「新会话」行改为「主会话」按钮，右侧只留运行/新结果灯；
  - `sidebar.workspaces`：接管渲染项目树；
  - `sidebar.panellist`：`moss-attention` 页面；
  - `sidebar.panellist.trailing`：`moss-attention` 计数；
  - root `main` keyed slot：待处理页面、项目详情页面。
- 项目树：
  - 主会话入口在品牌下面的「主会话」按钮，不在项目树里重复；
  - 默认只展开当前项目，点项目行展开/收起，不加箭头；状态更新时展开父项目，可同时展开多个；用户手动收起后轮询不强行展开。
  - 项目行只有项目 Icon + 标题；hover 显示 `+`（打开主会话）、文件夹（项目详情）、`…`（归档/取消归档）；
  - 项目组下面**只放会话行**；未归类 entry Worker 放「收件箱」组；
  - 点项目标题 → 选中并展开/收起，主区显示项目详情；点会话 → `ctx.uiWorkspace.openSession`。
  - 状态点只在会话行：6px，蓝=进行中、绿=完成未读、橙=待审批；其他会话不加点；聚焦中的会话不显示；带 `title` / `aria-label`。
  - 橙色待处理置顶（父项目置顶 + 会话在项目内置顶）；蓝/绿原位，不重排。
  - 搜索项目与会话、按项目/单列表分组、按创建顺序/最近更新/名称排序；默认创建顺序。单列表也渲染收件箱会话并应用当前排序；搜索命中包含收件箱会话，主会话标题显示为「主会话」。首次加载优先展开当前选中项目，没有选中才回退第一个项目。
- 使用 DSH `ui-primitives`；不引入第二套设计系统。

### 11.2 页面

**项目树（侧栏）**

- 主会话：顶部品牌下面的「主会话」按钮，点开 `openSession(mainSessionId)`；不提供无归属的新会话。
- 项目组：项目 Icon + 标题；hover 显示 `+`（打开 MainSession，标题「让主会话新建会话」）、文件夹（打开项目详情）、`…`（归档 / 取消归档）。
- 「项目」分组标题右边的 `+` → 打开「项目名称 / 目标 / 验收标准」对话框，创建项目（`mossWorkbench.createTask` → `POST /moss/web/tasks`）。
- 子行：会话标题 + 右侧 6px 状态点；不显示状态文字、时间、产物数。
- 点 `+` → 只打开 MainSession，不携带项目上下文，不直接建会话；旧 `ctx.sessions.create` + `linkTaskSession` 已移除。
- 点文件夹 → 打开项目详情，不直接打开 `workspace/tasks/<task-id>/`。
- 点项目标题 → 选中项目，展开/收起会话，并打开项目详情主面板。
- 项目行不挂状态；默认只展开当前项目；支持搜索、分组、排序，不支持拖拽。
- 客户端维护 `activeSessionId` 与 `seenDone`：`activeSessionId` 命中的会话不显示点；`done` 打开即标记已读；`needs` 只有处理后才消失；`running` 离开后恢复。
- 手动收起后轮询不强行展开；打开会话时展开父项目、选中并滚动到可见区域。
- 加载态是文字「正在读取项目…」；`errors.tasks` / `errors.main` 显示「无法加载项目。你的登录仍然有效。」+「重试」，`errors.entry` 显示「无法加载收件箱。」+「重试」。
- 状态更新只改项目树展开/顺序，不调用 `openSession`；焦点仍由用户点击决定。轮询遇到 `detailError` 不更新状态键，避免恢复时强制展开。

**项目详情**

- 标题、目标、验收、会话列表、ResultPack、产物；不做右栏元数据卡。
- 会话行显示「打开」；结果卡片显示摘要和产物相对路径；产物以文本列出，不在卡内直接预览。
- 操作：编辑配置 / 保存配置（非归档态）、刷新、回到主会话、归档项目；归档态 subtitle 显示「已归档」。
- 没有会话：「主会话还没有为这件事创建会话。」+「让主会话拆一下」。
- `detailError` 时显示「无法加载项目。你的登录仍然有效。」+「重试」；会话区「无法加载会话。」，结果区「无法加载结果。」，不显示上述空态。完整界面契约见 [interface.md](interface.md)。

**待处理**

- 标题显示计数「待处理 N」。
- 列表：标题、上下文、一个按类型的主操作；APPROVAL 行不显示次要「标记已处理」（避免与 DSH 原生审批结果矛盾），其他类型保留「标记已处理」；不显示 kind/tab/彩色标签。
- 上下文中的主会话称谓是「主会话」。
- 主操作：
  - APPROVAL →「去审批」打开对应 MainSession（原生审批卡在那里）；
  - REVIEW →「去验收」打开对应 Worker；
  - CLARIFICATION →「去回答」打开对应 Session；
  - BLOCKED →「查看原因」打开 Session。
- 加载失败显示「无法加载待处理。你的登录仍然有效。」+「重试」。
- 不自动切焦点；用户点击才导航。

### 11.3 构建与安装

- `web/src/moss-workbench-client/client.js` 直接按 DSH 编译产物的
  `window.__ModuleLoader__.load({ id, factory, meta })` 形状编写，React 与
  `@deepseek-ai/dsh-client-ui-primitives/client` 走 `require` external；不引入
  esbuild，也不需要 profile 安装 npm 依赖。
- `install-profile.mjs`：
  - 把整个 `moss-workbench-client/` 目录（`index.mjs`、`client.js`、`package.json`）复制到 `$DSH_HOME/profiles/<profile>/plugins/moss-workbench-client`；
  - 在 `cordis.patch.yml` 加一条 path entry，DSH 的 client-modules 扫描会读取
    该目录的 `package.json#dsh.client` 与 `exports["./client"]`；
  - 目录原子替换，失败保留旧包；不安装 npm 依赖、不做 esbuild。
- **Phase 0 spike 结论**：path entry + `package.json#dsh.client` 能被扫描，
  boot manifest 已包含 `@moss/workbench-client/client.js`；`sidebar.workspaces`
  以 `priority: -1` 遮蔽 stock 组件，保留 stock 的声明与其他 slot。

## 12. 文件布局

```text
<principal>/
  workspace/
    tasks/
      <task-id>/
        files/                  # 项目存储：输入 / 产物
        sessions/
          <child-name>/         # task_spawn 的 cwd；child 私有可写
  sessions/                     # DSH JSONL 根（现有），与 workspace/ 同级
```

- MainSession cwd = Principal workspace 根（`<principal>/workspace/`）。
- `task_spawn` 创建 `workspace/tasks/<id>/sessions/<name>/` 并作为 child cwd。
- child 的输入通过 brief 指向 `workspace/tasks/<id>/files/`；产物通过 `result_submit` 声明，或写入 `workspace/tasks/<id>/files/` 后被 ResultPack 扫描；没有自动 publish 步骤。
- 文件硬隔离仍是 Principal UID；Task 目录不是安全边界，v14 不做 per-task POSIX ACL。
- v14 假定每个 Principal 当前只有一个 Workspace；Task / Session / ResultPack 查询按 tenant + principal 收敛，未再加 workspace 维度。多 Workspace 进入产品范围时需要补这一层过滤。

## 13. 安全

- `task_spawn` 只能由 MainSession 调用，且由 Control API 强制：`task_create` / `task_update` 的工具请求带 `actorSessionId`，Control 见到就要求 MAIN；APPROVAL 待处理也要求 MAIN 会话。child `maxDepth=1`，不能继续 spawn。这是同 Principal 内的 API 护栏（共享 Host token），不是跨进程安全边界；文件隔离仍靠 Principal UID/POSIX。
- child `approval/policy=never`；外部动作审批不在 v14 范围，Tool Guard `ask` 失败关闭并表现为 BLOCKED，不做「root 审批后执行」。
- Tool Guard 仍沿 `parentSession` 把 child 工具调用归到 root；审计 actor 是 Principal。
- 项目进入 `DONE` / `ARCHIVED` 时，该 Task 仍 OPEN 的 APPROVAL 自动置 `CANCELLED`；`task_reserve` 拒绝非 `INBOX` / `ACTIVE` 项目，避免审批挂起期间项目已收口后仍启动 Worker。
- 默认 Web allowlist（`application.yml`）12 项：`read,glob,grep` 加 9 个工作台工具
  `task_create,task_update,task_spawn,task_list,task_get,result_get,result_submit,attention_list,attention_ask`。
- `MossAssembly.grantWebTools` 按 `tool-catalog.json` 每个工具的 `risk` 授予：写 / 结果工具
  （`task_create`、`task_update`、`task_spawn`、`result_submit`、`attention_ask`）是 `INTERNAL`，
  只读工具（`task_list`、`task_get`、`result_get`、`attention_list`）是 `READ`；不再一律授 READ。
- staging / online 部署脚本把上述 9 个工作台工具并集进 `MOSS_PORTAL_TOOL_GUARD_ALLOW`
  （并集后去空白），即使部署方显式设置了该变量。
- `task_spawn` 的 DSH 审批是用户同意，不是跨 Principal 审批；APPROVAL 待处理落 PG，spawn 结果写 `session_events`，不写 `tool_approvals`。
- Control 只绑 127.0.0.1；Remote 只暴露当前 Principal 数据。
- 不在浏览器放 Control token；不新增公网 API。
- 不引入 AgentPrincipal；文件隔离仍靠每 Principal UID/POSIX，项目目录不是安全边界。
- Worker 两种合法形态：entry（`task_id` / `parent_session_id` 都为 null）和 task-worker（两者非 null）。

## 14. 兼容与灰度

- 没有 `MOSS_WORKBENCH` feature flag；v14 工作台随 profile 插件一起启用。
- 迁移 V7 可回滚：新增表/列；旧索引 `sessions_one_open_moss` 被替换，回滚需重建。
- 现有 DSH root Session 回填 MAIN；不影响已有聊天记录。
- 旧 `moss-session-controller.ts` 不进入 v14 profile；保留文件，删除需所有者确认。
- 生产先 staging：验证 client plugin 加载、Remote、task_spawn 审批、Worker 事件、部署 allowlist 并集。

## 15. 测试接缝

| 层 | 自动化用例 |
|---|---|
| domain | 无独立 domain 测试；Task 状态迁移与目录由 `TaskServiceTest` 覆盖（含 `ARCHIVED → INBOX`） |
| store | `StoreContractTest` / `MemoryStoreContractTest` / `PostgresStoreContractTest` / `PostgresMigrationTest`：V7 迁移、MAIN 唯一、`session_events` 幂等、ResultPack 按 session 覆盖；entry 唯一只有索引定义断言；`listEntry` 过滤无独立断言，排序次键由两种实现对齐 |
| 服务（harness） | `TaskServiceTest`（创建目录 + 迁移白名单）、`PosixTaskFilesTest`（workspace/tasks 层级、700、符号链接、未 provision）、`SessionServiceWorkbenchTest`（MAIN / entry / Worker 采纳与 parent 校验）、`AttentionServiceTest`（去重 + resolve 事件） |
| application | 无独立 application 模块测试；REVIEW → DONE / BLOCKED → WAITING 由 `MossWebControlTest` 覆盖，其余按人工验收 |
| Control | `MossWebControlTest`：工作台端点、`actorSessionId` / APPROVAL 的 MAIN 约束、PATCH 清空与 409、ResultPack 派生与 artifacts 保留 / 覆盖、状态迁移 |
| plugin contract | `web/test/moss-task-tools.test.mjs`：9 工具参数、`result_submit` / `attention_ask`、`task_spawn` 审批后创建、非 MAIN 硬失败、abort 后清理 APPROVAL；`moss-tool-guard.test.mjs`：原始 subagent deny |
| Remote | `web/test/moss-runtime-plugin.test.mjs`：`getWorkbench` 含 inbox、分项 `errors`、`detailError`；跨 Principal 不可见按 e2e |
| e2e（人工） | A1–A12；重启；MainSession 休眠时 Worker 完成；焦点 actor=user；项目树搜索 / 分组 / 排序 |
| negative（人工） | 未审批 spawn=0；child 不能 spawn；无 focus 工具；非正常完成不写 ResultPack；文件不互覆盖 |
| deploy（人工） | staging / online 脚本把 9 个工作台工具并集进 `MOSS_PORTAL_TOOL_GUARD_ALLOW`（无脚本自动化） |

## 16. 风险与边界

| 事项 | 结论 / 处理 |
|---|---|
| client plugin 加载 | 已用 path entry + `package.json#dsh.client` 验证；`sidebar.workspaces` 以 `priority: -1` 遮蔽 stock 组件 |
| `task_spawn` 创建与审批 | 已实现：APPROVAL 待处理 → DSH 原生审批 → reserve → `startActivation` |
| Worker 事件形状 | 以 `turn/start` / `turn/end` 的 `reason.kind`、`reason.error.message` 与 `lastAssistantMessage` 校准；非正常完成不写 ResultPack，BLOCKED 正文与 evidence 带错误原因 |
| ResultPack artifacts | 只扫 `files/` 下普通文件，最多 `RESULT_ARTIFACT_MAX = 50` 个相对路径；扫描为空时保留 `result_submit` 已提交的 artifacts；不做内容寻址版本 |
| MainSession 预创建 | v14 不预创建；第一个 root 成为 MAIN |
| 项目目录不是安全边界 | 明确不是；硬隔离仍靠每 Principal UID |
| 外部动作审批 | 不在 v14 范围；Tool Guard `ask` 失败关闭并表现为 BLOCKED |
| 旧 `moss-session-controller` 删除 | 需所有者确认；v14 先保留文件不加载 |
