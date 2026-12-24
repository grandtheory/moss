# v37 · Assignment 账本地基 · 技术设计

> 状态：草案（2026-12-24，第 3 关技术设计；PRD 已锁定）。
> 关联：[`prd.md`](prd.md) · [多节点路线图](../../architecture/multi-node-assignment/ROADMAP.md)

## 1. 设计目标与边界

本版只解决一件事：把「一笔委托」变成 Control 持有的持久事实，并接入现有单节点派发路径。

- **事实，不是状态机**：PG 存 `assignments` / `assignment_deliveries` / `assignment_reports`；阶段由 Control 统一派生，不落 `status` / `stage` 列。
- **Control 是权威**：`MossWebControl` + `AssignmentService` + store；MAIN / Worker 通过 Control API 读写，不直连 PG。
- **只存控制事实**：聊天、prompt、思考、工具输出、完整 Report 正文与产物内容留在 DSH JSONL / artifact；PG 只存摘要与引用。
- **不改 DSH 内核**：内部信封用 stock prompt content 的 `text` parts 承载；不 fork / patch DSH。S1 Spike 另验证本地节点与代理；v37 只跑内置 `server` 节点。
- **不改 UI / 工具面**：不新增模型工具、不改 MAIN/WORKER 提示词；旧 `session_events`、`SESSION_CONTINUED`、`SESSION_REPORTED`、`ResultPack`、`lastTurn` 继续保留。

## 2. 分层与组件

| 层 | 组件 | 职责 |
|---|---|---|
| `domain` | `Assignment`、`AssignmentDelivery`、`AssignmentReport`、`AssignmentMode`、`AssignmentReportKind`、`AssignmentStage`、`SessionEventSource`；`SessionEvent` / `AttentionItem` / `Session` / `Task` 增量字段 | 无 IO 的模型、字段校验、不可变更新方法（取消、ack、失败、reconcile） |
| `application` | `AssignmentService`、`AssignmentStageProjector`、`AssignmentSummary`；`port/AssignmentStore` | 幂等创建、写入事实、派生阶段、查询摘要、取消、重启 reconcile |
| `adapters/postgres` | `JdbcAssignmentStore`、`V13__assignments.sql` | 三表 + 既有表增量列；唯一约束幂等；PG 实现 |
| `harness` | `MossWebControl` Assignment API、`MossAssembly` 装配、`memory/InMemoryAssignmentStore` | 回环 Control 接口、内存实现、测试与无数据库模式 |
| `web/src` | `moss-envelope.mjs`（或等价 helper）、`moss-session-tools.mjs`、`moss-task-tools.mjs`、`moss-main-dispatch.mjs`、`moss-runtime-plugin.mjs`、Attention 插件最小改动 | 派发前创建 Assignment、发送/解析信封、Report 写入、事件归因、取消/停止落账 |

不改 `core/adapters/dsh` 与 `@deepseek-ai/*`；节点协议与 Node Bridge 留给 v38。

## 3. 数据模型：`V13__assignments.sql`

### 3.1 `assignments`

```sql
CREATE TABLE assignments (
    assignment_id          TEXT PRIMARY KEY,
    tenant_id              TEXT NOT NULL,
    principal_id           TEXT NOT NULL,
    workspace_id           TEXT NOT NULL,
    node_id                TEXT NOT NULL DEFAULT 'server' CHECK (node_id <> ''),
    dispatcher_session_id  TEXT NOT NULL,
    target_session_id      TEXT NOT NULL,
    request_id             TEXT NOT NULL CHECK (request_id <> ''),
    mode                   TEXT NOT NULL CHECK (mode IN ('continue', 'spawn')),
    title                  TEXT,
    brief_message_id       TEXT,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    cancel_requested_at    TIMESTAMPTZ,
    cancelled_at           TIMESTAMPTZ,
    cancel_reason          TEXT,
    UNIQUE (tenant_id, principal_id, request_id),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id),
    FOREIGN KEY (dispatcher_session_id) REFERENCES sessions (session_id),
    FOREIGN KEY (target_session_id) REFERENCES sessions (session_id),
    CHECK (cancelled_at IS NULL OR cancel_reason IS NOT NULL)
);

CREATE INDEX assignments_target_idx
    ON assignments (tenant_id, principal_id, target_session_id, created_at DESC);
CREATE INDEX assignments_dispatcher_idx
    ON assignments (tenant_id, principal_id, dispatcher_session_id, created_at DESC);
CREATE INDEX assignments_workspace_idx
    ON assignments (tenant_id, principal_id, workspace_id, created_at DESC);
```

- `request_id` 全局由调用方生成 UUID；同 `(tenant, principal, request_id)` 只能有一行。
- `mode`：`continue` = `session_continue` / `session_dispatch` 的接续目标；`spawn` = 新建 Worker / `session_spawn` / `session_dispatch` 的新建目标。
- `title` 仅作列表标签（上限 200 code point，domain 校验）；完整 brief 在 DSH，`brief_message_id` 只存引用。
- 取消是事实：`cancel_requested_at` 可先写；`cancelled_at` + `cancel_reason` 表示已取消。不删除行。
- 不存 `status` / `stage`；不存 prompt 正文。

### 3.2 `assignment_deliveries`

```sql
CREATE TABLE assignment_deliveries (
    delivery_id        TEXT PRIMARY KEY,
    assignment_id      TEXT NOT NULL REFERENCES assignments (assignment_id),
    node_id            TEXT NOT NULL CHECK (node_id <> ''),
    attempt_no         INTEGER NOT NULL CHECK (attempt_no > 0),
    lease_id           TEXT,
    dispatched_at      TIMESTAMPTZ,
    acked_at           TIMESTAMPTZ,
    lease_expires_at   TIMESTAMPTZ,
    failed_at          TIMESTAMPTZ,
    failure_code       TEXT,
    reconciled_at      TIMESTAMPTZ,
    UNIQUE (assignment_id, attempt_no),
    CHECK (acked_at IS NULL OR dispatched_at IS NOT NULL),
    CHECK (failed_at IS NULL OR failure_code IS NOT NULL)
);

CREATE INDEX assignment_deliveries_assignment_idx
    ON assignment_deliveries (assignment_id, attempt_no);
```

- v37 每笔 Assignment 一条 `attempt_no = 1` 的 delivery；内置 `server` 节点在 prompt 成功返回后写 `acked_at`。
- 结构支持 v38 多节点多次 attempt；v37 不做自动重试/调度。
- `lease_expires_at` 在 v37 记录（可在重启后用于派生 `UNKNOWN`），不做 heartbeat。

### 3.3 `assignment_reports`

```sql
CREATE TABLE assignment_reports (
    report_id          TEXT PRIMARY KEY,
    assignment_id      TEXT NOT NULL REFERENCES assignments (assignment_id),
    kind               TEXT NOT NULL
        CHECK (kind IN ('progress', 'waiting', 'ready', 'blocked', 'failed', 'dropped')),
    summary            TEXT NOT NULL CHECK (summary <> ''),
    artifact_refs      JSONB NOT NULL DEFAULT '[]'::jsonb,
    reported_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    source_session_id  TEXT NOT NULL,
    source_turn_id     TEXT,
    message_id         TEXT NOT NULL CHECK (message_id <> ''),
    UNIQUE (assignment_id, message_id)
);

CREATE INDEX assignment_reports_assignment_idx
    ON assignment_reports (assignment_id, reported_at DESC, report_id);
```

- 按 `assignment_id` 存档，绝不以 `session_id` 覆盖；同一 Session 多笔委托的 Report 各自独立。
- `summary` 是短卡片摘要（domain 限 2000 code point）；完整正文在 DSH / artifact。
- `kind`：`progress` / `waiting` 可非终态；`ready` / `blocked` / `failed` / `dropped` 为终态 Report。
- 幂等键 `(assignment_id, message_id)`；重复提交返回已有行，不重复写/不重复唤醒。
- `result_packs` 保持原样（按 Session 一份），本版不修改。

### 3.4 既有表增量

- `attention_items`：新增 `assignment_id TEXT NULL REFERENCES assignments (assignment_id)`；索引 `(assignment_id, state)`。`AttentionItem` record 末尾加 `assignmentId`，保留旧构造重载；`AttentionEnvelope` 末尾加可选 `assignmentId`，保留旧构造重载。
- `tasks` / `sessions`：新增 `node_id TEXT NOT NULL DEFAULT 'server' CHECK (node_id <> '')`；`Task` / `Session` record 末尾加 `nodeId`，保留旧构造重载/默认 `server`。v37 不写其他节点。
- `session_events`：新增 `assignment_id TEXT NULL`、`source TEXT NOT NULL DEFAULT 'SYSTEM' CHECK (source IN ('HUMAN','MAIN_ASSIGNMENT','CHILD_REPORT','SYSTEM'))`、`message_id TEXT NULL`；索引 `(assignment_id, seq)`。`SessionEvent` record 末尾加三字段，保留旧 9 参构造（默认 `null, SYSTEM, null`）。`JdbcSessionEventStore` 读写新列；旧事件默认 `SYSTEM`。
- 不新增 `assignment_events` 表；Assignment 时间线复用 `session_events`。
- 不新增 `nodes` 表；v38 再建。

## 4. 领域规则与命名

### 4.1 值对象

```text
Assignment(
  assignmentId, tenantId, principalId, workspaceId, nodeId,
  dispatcherSessionId, targetSessionId, requestId, mode,
  title, briefMessageId, createdAt,
  cancelRequestedAt, cancelledAt, cancelReason
)
AssignmentDelivery(
  deliveryId, assignmentId, nodeId, attemptNo, leaseId,
  dispatchedAt, ackedAt, leaseExpiresAt, failedAt, failureCode, reconciledAt
)
AssignmentReport(
  reportId, assignmentId, kind, summary, artifactRefs,
  reportedAt, sourceSessionId, sourceTurnId, messageId
)
```

- `nodeId` v37 恒为 `server`；`mode` 为 `continue|spawn`；ID 沿用 `DomainChecks.requireId`。
- 取消方法只追加/更新取消事实；不允许删除。
- `AssignmentDelivery` 的 `ack/fail/reconcile` 为不可变更新，保持单行事实；PG 更新按 `delivery_id`。
- 完整文本字段长度：`title <= 200`、`summary <= 2000`、`cancel_reason <= 100` code point；`artifact_refs` 由 application 校验为 JSON 数组（JSON 解析在 application/harness，domain 不依赖 Jackson）。

### 4.2 派生阶段（不落库）

`AssignmentStageProjector.project(facts, now)` 是纯函数；`AssignmentService` 与 `sessionDetail` 共用同一个投影。

| 优先级 | 条件 | 派生阶段 |
|---|---|---|
| 1 | `cancelled_at != null` | `CANCELLED` |
| 2 | 最新 Report 为终态（ready / blocked / failed / dropped） | `REPORTED` |
| 3 | 存在 `assignment_id` 的 OPEN Attention，或最新 Report 为 `waiting` | `WAITING_INPUT` |
| 4 | 最新 delivery 已 `acked_at` 或 `dispatched_at` 且 `acked_at` 非空 | `RUNNING` |
| 5 | 最新 delivery 已 dispatched、未 ack，且 lease 未过期 | `DISPATCHING` |
| 6 | 最新 delivery 已 dispatched、未 ack，且 `lease_expires_at <= now`（或 reconcile 标记） | `UNKNOWN` |
| 7 | 无 delivery | `QUEUED` |

实现补充：
- 没有 Open Attention 查询依赖时，可先用 `report.kind == waiting` 判定；查询 summary 时由 `AssignmentService` 查 AttentionStore。
- `progress` Report 不改变阶段（仍按 delivery 事实：RUNNING / DISPATCHING / QUEUED）。
- `blocked` / `failed` / `dropped` 视为终态 Report → `REPORTED`（kind 保留结果语义，不把失败伪装成成功）。
- `UNKNOWN` 只读派生；迟到 Report 写入后自动变 `REPORTED`，不自动重发。

### 4.3 幂等与归属

- `createIfAbsent(candidate)`：
  - 已有同 `(tenant, principal, request_id)` 的行：比较 `dispatcher_session_id`、`target_session_id`、`mode`、`node_id`；完全一致则返回已有行（`created=false`）；不一致返回 `E_ASSIGNMENT_CONFLICT`。
  - 新行：`INSERT ... ON CONFLICT (tenant_id, principal_id, request_id) DO NOTHING`，冲突后重读（PG）；内存实现同步锁。
- `appendReport`：`INSERT ... ON CONFLICT (assignment_id, message_id) DO NOTHING`，冲突后重读并返回已有；application 校验 `source_session_id == assignment.target_session_id`（除非迁移/手工对账），否则 `E_REPORT_SESSION_MISMATCH`；`assignment` 必须存在。
- `delivery`：`UNIQUE(assignment_id, attempt_no)`；v37 只创建 1；重复创建返回已有。
- 取消：`cancel(assignmentId, reason, requestedAt, cancelledAt)`；已 `cancelled_at` 不重复写；已终态 Report 的 Assignment 可写 `cancel_requested_at` 但不覆盖 Report；是否允许取消由 application 判定（PRD：已 REPORTED 不受停止/清队影响）。
- 所有 Control API 都以当前 `PrincipalContext` 校验 tenant/principal/workspace/session 归属；不存在/不属于返回 404/403。

## 5. `Moss Agent Envelope v1`

### 5.1 形状

```json
{
  "schema": "moss.agent.v1",
  "messageId": "msg_...",
  "kind": "ASSIGNMENT | REPORT",
  "parts": [{ "type": "text", "text": "..." }],
  "artifacts": [{ "artifactId": "art_...", "name": "..." }],
  "metadata": {
    "assignmentId": "asg_...",
    "requestId": "req_...",
    "fromSessionId": "s_main",
    "toSessionId": "s_worker",
    "nodeId": "server",
    "source": "MAIN_ASSIGNMENT"
  }
}
```

- `kind=ASSIGNMENT`：`parts[0].text` 是模型可读的 brief；`metadata.source=MAIN_ASSIGNMENT`。
- `kind=REPORT`：`parts[0].text` 可读摘要/正文；`metadata.source=CHILD_REPORT`；`artifacts` 只存引用列表。
- 人类消息：`[{ "type": "text", "text": "..." }]`，无 `schema`、无 `metadata`。

### 5.2 stock DSH 承载

- v37 不修改 DSH。**在 stock DSH prompt content 只接受文本 parts 的约束下，通过多个 `text` part 承载**：第一个 part 是现有可读文本；第二个 part 是 canonical JSON envelope（`JSON.stringify`，不含换行）。
- `web/src/moss-envelope.mjs` 提供 `assignmentEnvelope(...)`、`reportEnvelope(...)`、`isAgentEnvelope(...)`、`envelopePart(...)`；只由受信任工具/插件调用。人类输入永远不经过该 helper。
- 受信任性由 Control 侧保证：`assignmentId` / `requestId` / `messageId` 必须在 `assignments` / `assignment_reports` 可查到；前端后续可按 `metadata` 识别卡片，但**不得仅凭用户正文里的 JSON 认定 Agent 消息**；v37 不改 UI。
- 若 S1 证明 stock DSH / 本地代理不能可靠保留多 text parts，可回退为「单 text part 内含 canonical JSON block」；协议形状不变，但在技术设计备注记录；v37 先按 part 承载实现并用测试固定。

### 5.3 事件归因

- `MossWebControl` 的 `/moss/web/events` 接受可选 `assignmentId` / `source` / `messageId`（顶层或 payload 中读取，顶层优先）；写入 `session_events` 新列。
- `moss-runtime-plugin` 在 `agent/inbox/claimed` / `agent/pre-step` 匹配到 dispatch origin 时，把 `assignmentId` 放入 `turnOrigins`；在 `TURN_STARTED` / `TURN_ENDED` 事件中写入 `assignmentId`、`source`、`messageId`。
- 报告轮：`source=CHILD_REPORT`；主会话派发轮：`source=MAIN_ASSIGNMENT`；人类直接轮：`source=HUMAN`（无法判定时 `SYSTEM`）。
- 不复制 turn 正文；`lastAssistantMessage` 等既有字段保持不变。

## 6. Control API

新增/扩展 `MossWebControl`；全部回环 + 现有 bearer token 鉴权。路径以 `/moss/web/assignments` 为前缀（具体 JSON 字段名以实现和测试为准）：

| 方法与路径 | 请求（最小） | 行为 |
|---|---|---|
| `POST /moss/web/assignments` | `requestId`、`targetSessionId`、`mode`、`title?`、`briefMessageId?`、`nodeId?` | 以当前 Principal 的 MAIN/actor 为 dispatcher（或显式 `actorSessionId`），校验目标 Session 属于当前 scope、目标为 WORKER；`createIfAbsent`；返回 `{assignment, created}` |
| `POST /moss/web/assignments/{id}/delivery` | `action: dispatched|acked|failed`、`leaseExpiresAt?`、`failureCode?`、`nodeId?` | 写 delivery 事实；幂等；v37 只允许内置 server |
| `POST /moss/web/assignments/{id}/reports` | `messageId`、`kind`、`summary`、`artifacts?`、`sourceSessionId`、`sourceTurnId?` | 校验归属 + 幂等写入；返回 report；重复返回已有 |
| `POST /moss/web/assignments/{id}/cancel` | `reason`、`requestedAt?`、`cancelledAt?` | 写取消事实；已终态不覆盖 Report；返回 assignment 摘要 |
| `GET /moss/web/assignments/{id}` | — | 返回 Assignment + deliveries + latest report + 派生 stage |
| `GET /moss/web/assignments` | `requestId?`、`dispatcherSessionId?`、`targetSessionId?`、`taskId?`、`limit?` | 按当前 Principal 过滤列表；不跨租户 |
| `POST /moss/web/assignments/reconcile` | `now?`（测试/运维用） | Host 启动时/显式调用一次对账；只读事实，必要时写 `reconciled_at` / 过期 lease（不重发） |

`MossWebControl` 既有接口的 additive 变更：
- `session_detail` / `sessionView`：可选附 `latestAssignment`（id、stage、title、latestReport 摘要），不改旧字段。
- `stopSession`：按 `targetSessionId` + active Assignment 写取消事实（stopped / queue-cleared）；不清除已终态。
- `workbenchEvents`：透传并落新列；旧事件默认 `source=SYSTEM`。
- Attention 创建：`AttentionEnvelope.assignmentId` 可选；`attentionView` 附 `assignmentId`（可空）。
- 任务/会话 `node_id`：`taskView` / `sessionView` 可附 `nodeId`（默认 server），不改旧字段。

## 7. 写路径与集成

### 7.1 派发前创建

```text
session_continue / session_spawn / session_dispatch execute
  -> 校验目标（沿用现有 dispatch-context / task 校验）
  -> 生成 requestId、messageId
  -> POST /moss/web/assignments {requestId, targetSessionId, mode, title, briefMessageId: messageId}
  -> 若失败：E_*；不发 prompt
  -> registry.register({..., assignmentId, messageId})
  -> controller.prompt({requestId, content:[textBrief, envelopePart]})
  -> 成功：POST /delivery {action: acked}
     失败：POST /delivery {action: failed, failureCode} + POST /cancel {reason:'delivery-failed'}
```

- `session_dispatch` 的 plan 仍只在内存（TTL）；execute 时对每个目标单独落 Assignment，`planId`/`batchId` 可作为 `session_events`/事件 payload 元数据，不新增账本表。
- `session_spawn` 新建会话在取得 `childId` 后才创建 Assignment 并发第一条 prompt；创建失败不建 Assignment（沿用 spawn-failed 清理）。
- 兼容：`mossMainDispatch`/`turnOrigins` 保留；`mossMainDispatch.register` 增加 `assignmentId`/`messageId`；旧调用未带时按 requestId 查询 Control 或降级（best-effort）。

### 7.2 Report

- `moss-runtime-plugin` 的 `deliverTurnReport` 改为：
  1. 先写 `assignment_reports`（`kind=ready` 正常完成，`kind=failed` 失败；`summary` 沿用现有精简摘要；`artifacts` 引用；`sourceSessionId=worker`、`sourceTurnId`、`messageId`）。
  2. 写 `session_events` `SESSION_REPORTED`（保留旧字段，补 `assignmentId`/`source=CHILD_REPORT`/`messageId`）。
  3. 再走既有主会话唤醒路径（v37 不新增 outbox；唤醒失败保持现有降级）。
- 若 `origin` 不在内存（Host 重启后 late report / 迟到 turn）：按 `requestId` 调 `GET /moss/web/assignments?requestId=...` 找回 assignmentId；找不到则按旧逻辑 best-effort，不伪造归属。
- 重复 turn/end / 重复 `SESSION_REPORTED`：Report store 幂等；既有 `handledTurns`/`reportTurns` 保留。
- `aborted/user`、`session_stop`、`forked` 维持不产生正常 Report；`session_stop` 只写 cancel 事实。

### 7.3 取消 / 清队

- `stopSession` 在 DSH stop/clearQueue 结果确定后，按目标 Session 查未终态 Assignment 写 cancel 事实：
  - 停当前轮：`reason=stopped`；
  - clearQueue：逐条 `reason=queue-cleared`（或请求体传入 cleared 数量不可逐条对应时，按当前 active 集合写事实并审计）。
- `session_continue`/`dispatch` 的 prompt 失败：`delivery-failed`。
- 用户显式取消调用 `POST /cancel`。
- 取消写入失败只记日志/不影响已完成的停止结果；但读接口必须能解释。

### 7.4 重启对账

- `MossAssembly` / Host 启动后调用 `AssignmentService.reconcile(now)`（或首个读请求懒执行一次）：
  - 对 `dispatched_at` 非空、`acked_at` 为空、`lease_expires_at` 已过/未设置的 delivery 写 `reconciled_at=now`，读模型派生 `UNKNOWN`；
  - 不自动重发、不改派、不删除；
  - 迟到 Report 到达时按 assignmentId 幂等写入，读模型自动变 `REPORTED`；
  - 已终态不重复处理。
- v37 单节点内置 server 的 ack 在 prompt 返回后立即写；重启窗口很小，但契约测试必须覆盖。

## 8. 文件与代码影响面

| 文件 / 目录 | 变更 |
|---|---|
| `core/domain/.../Assignment*.java`、`SessionEvent*.java`、`Session.java`、`Task.java`、`AttentionItem.java` | 新增值对象/枚举；既有 record 末尾加字段并保留旧构造重载 |
| `core/application/.../AssignmentService.java`、`AssignmentStageProjector.java`、`AssignmentSummary.java`、`port/AssignmentStore.java`、`AttentionEnvelope.java` | 新增服务/端口/投影；AttentionEnvelope 加可选 assignmentId |
| `core/adapters/postgres/.../JdbcAssignmentStore.java`、`V13__assignments.sql`、`JdbcAttentionStore.java`、`JdbcSessionStore.java`、`JdbcTaskStore.java`、`JdbcSessionEventStore.java` | 新 store、迁移、既有表映射 |
| `core/harness/.../MossWebControl.java`、`MossAssembly.java`、`memory/InMemoryAssignmentStore.java` | Control API、装配、内存实现 |
| `web/src/moss-envelope.mjs`、`moss-session-tools.mjs`、`moss-task-tools.mjs`、`moss-main-dispatch.mjs`、`moss-runtime-plugin.mjs`、Attention 插件（最小） | 派发/报告/事件/Attention 接入 |
| `web/test/*.test.mjs`、`core/**/src/test/**` | 契约、插件、迁移、回归测试 |
| 文档：`docs/architecture/overview.md`、`code-map.md`、`README.md`、ADR `0038` | 实现完成后同步；ADR 由 `next_number.py` 确认 |

## 9. 分步实现（v37-A/B/C/D）

1. **v37-A**：V13 迁移 + domain 值对象 + `AssignmentStore` + PG/内存实现 + 契约测试；Schema 含既有表 `node_id` / `attention_items.assignment_id` / `session_events` 列。
2. **v37-B**：`AssignmentService` + `AssignmentStageProjector` + `MossWebControl` Assignment API + Envelope helper/校验 + 单测。
3. **v37-C**：派发工具（continue/spawn/dispatch）、runtime plugin、Report/取消/Attention/事件归因接入；更新既有测试。
4. **v37-D**：重启对账、读取摘要 additive 字段、全量回归、ADR/架构文档、PR。

每一步独立可测；v37-A/B 不依赖 S1 Spike 结论；v37-C 的 envelope/代理细节若 S1 有变，以 S1 结论调整并记录。

## 10. 未决与风险

- **stock DSH 多 text parts**：需验证 prompt 内容是否稳定保留第二个 JSON part；若不可靠，回退为单 text part 内的 canonical JSON block（受信任性仍由 Control 查 ID 保证）。
- **Host 重启对 UNKNOWN 的事实表达**：本设计用 `reconciled_at` / 过期 lease 派生；若技术验证发现需要显式 `unknown` 事实，再评估是否加列（不引入 `status` 字段）。
- **Attention 关联**：v37 通过 `AttentionEnvelope.assignmentId` / `attention_items.assignment_id`；未显式携带时优先按该 Session 当前未结束 `TURN_STARTED` 的归因 `assignmentId` 关联（人类轮次/无 Assignment 不伪造），只有完全没有轮次事件时才回退到当前未终态最新 Assignment 的 best-effort。
- **S1 Spike**：本地节点、WSS、代理与多 Host 行为不影响 v37 单节点表结构；S1 结论回写 v38 与 envelope 承载备注。
