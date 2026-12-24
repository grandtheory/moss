# v37 · Assignment 账本地基 · 技术设计

> 状态：第 3 关已过；实现与审计修复已同步（2026-12-24；PRD 已锁定）。
> 关联：[`prd.md`](prd.md) · [多节点路线图](../../architecture/multi-node-assignment/ROADMAP.md)

## 1. 设计目标与边界

本版只解决一件事：把「一笔委托」变成 Control 持有的持久事实，并接入现有单节点派发路径。

- **事实，不是状态机**：PG 存 `assignments` / `assignment_deliveries` / `assignment_reports`；阶段由 Control 统一派生，不落 `status` / `stage` 列。
- **Control 是权威**：`MossWebControl` + `AssignmentService` + store；MAIN / Worker 通过 Control API 读写，不直连 PG。
- **只存控制事实**：聊天、prompt、思考、工具输出、完整 Report 正文与产物内容留在 DSH JSONL / artifact；PG 只存摘要与引用。
- **不改 DSH 内核**：内部信封用 stock prompt content 的 `text` parts 承载；不 fork / patch DSH。S1 Spike 另验证本地节点与代理；v37 只跑内置 `server` 节点。
- **不改工具面、UI 仅做展示层**：不新增模型工具、不改 MAIN 提示词与工具面；WORKER 提示词只补一句：关联为「新建项目会话 …」的指派是主会话刚创建的初始任务，属于本会话（避免新建会话把初始指派误判为不属于本会话）；工作台只注册 userText rule 与 keyed renderer 渲染信封 block，不 fork/修改 DSH 内核，不改模型输入、JSONL 与 Control/PG；旧 `session_events`、`SESSION_CONTINUED`、`SESSION_REPORTED`、`ResultPack`、`lastTurn` 继续保留。

## 2. 分层与组件

| 层 | 组件 | 职责 |
|---|---|---|
| `domain` | `Assignment`、`AssignmentDelivery`、`AssignmentReport`、`AssignmentMode`、`AssignmentReportKind`、`AssignmentStage`、`SessionEventSource`；`SessionEvent` / `AttentionItem` / `Session` / `Task` 增量字段 | 无 IO 的模型、字段校验、不可变更新方法（取消、ack、失败、reconcile） |
| `application` | `AssignmentService`、`AssignmentStageProjector`、`AssignmentException`；`port/AssignmentStore` | 幂等创建、写入事实、派生阶段、取消、重启 reconcile；摘要视图由 Control 构建 |
| `adapters/postgres` | `JdbcAssignmentStore`、`V13__assignments.sql` | 三表 + 既有表增量列；唯一约束幂等；PG 实现 |
| `harness` | `MossWebControl` Assignment API、`MossAssembly` 装配、`memory/InMemoryAssignmentStore` | 回环 Control 接口、内存实现、测试与无数据库模式 |
| `web/src` | `moss-envelope.mjs`、`moss-assignment-client.mjs`、`moss-session-tools.mjs`、`moss-task-tools.mjs`、`moss-main-dispatch.mjs`、`moss-runtime-plugin.mjs`；`moss-workbench-client` 信封 block 展示层；Attention 插件未改（关联由 Control 推导） | 派发前创建 Assignment、发送/解析信封、Report 写入、事件归因、取消/停止落账、聊天流 block 渲染 |

不改 `core/adapters/dsh` 与 `@deepseek-ai/*`；节点协议与 Node Bridge 留给 v38。

## 3. 数据模型：`V13__assignments.sql`

> Schema 唯一家是 [`V13__assignments.sql`](../../../core/adapters/postgres/src/main/resources/db/migration/V13__assignments.sql)；下面只摘要语义与关键约束，若与迁移文件有差异以迁移为准。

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
    source_session_id  TEXT NOT NULL REFERENCES sessions (session_id),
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

- `attention_items`：新增 `assignment_id TEXT NULL REFERENCES assignments (assignment_id)`；索引 `(assignment_id, state, created_at DESC)`。`AttentionItem` record 末尾加 `assignmentId`，保留旧构造重载；`AttentionEnvelope` 末尾加可选 `assignmentId`，保留旧构造重载。
- `tasks` / `sessions`：新增 `node_id TEXT NOT NULL DEFAULT 'server' CHECK (node_id <> '')`；`Task` / `Session` record 末尾加 `nodeId`，保留旧构造重载/默认 `server`。v37 不写其他节点。
- `session_events`：新增 `assignment_id TEXT NULL REFERENCES assignments (assignment_id)`、`source TEXT NOT NULL DEFAULT 'SYSTEM' CHECK (source IN ('HUMAN','MAIN_ASSIGNMENT','CHILD_REPORT','SYSTEM'))`、`message_id TEXT NULL`；索引 `(assignment_id, seq)`。`SessionEvent` record 末尾加三字段，保留旧 9 参构造（默认 `null, SYSTEM, null`）。`JdbcSessionEventStore` 读写新列；旧事件默认 `SYSTEM`。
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
- 完整文本字段长度：`title <= 200`、`summary <= 2000`、`cancel_reason <= 100` code point；`artifact_refs` 由 Control/harness 用 Jackson 解析并校验为 JSON 数组（application/domain 不依赖 Jackson），非法输入返回 400 `E_REPORT_ARTIFACTS`。

### 4.2 派生阶段（不落库）

`AssignmentStageProjector.project(assignment, deliveries, reports, hasOpenAttention, now)` 是纯函数；`AssignmentService` 与 Control 读视图共用同一个投影。

| 优先级 | 条件 | 派生阶段 |
|---|---|---|
| 1 | `cancelled_at != null` | `CANCELLED` |
| 2 | 存在终态 Report（ready / blocked / failed / dropped；一旦出现即单调保持） | `REPORTED` |
| 3 | 存在 `assignment_id` 的 OPEN Attention，或最新 Report 为 `waiting` | `WAITING_INPUT` |
| 4 | 最新 delivery 已 `acked_at` 且无终态 Report | `RUNNING` |
| 5 | 最新 delivery 已 dispatched、未 ack，且 lease 为空或未过期 | `DISPATCHING` |
| 6 | 最新 delivery 已 dispatched、未 ack，且 `lease_expires_at <= now`（或 reconcile 标记） | `UNKNOWN` |
| 7 | 无 delivery | `QUEUED` |

实现补充：
- 没有 Open Attention 查询依赖时，可先用 `report.kind == waiting` 判定；查询 summary 时由 `AssignmentService` 查 AttentionStore。
- `progress` Report 不改变阶段（仍按 delivery 事实：RUNNING / DISPATCHING / QUEUED）。
- `blocked` / `failed` / `dropped` 视为终态 Report → `REPORTED`（kind 保留结果语义，不把失败伪装成成功）。
- `UNKNOWN` 只读派生；迟到 Report 写入后自动变 `REPORTED`，不自动重发。

### 4.3 幂等与归属

- `createIfAbsent(candidate)`：
  - 已有同 `(tenant, principal, request_id)` 的行：比较 `workspace_id`、`dispatcher_session_id`、`target_session_id`、`mode`、`node_id`、`title`、`brief_message_id`；完全一致则返回已有行（`created=false`）；不一致返回 `E_ASSIGNMENT_CONFLICT`。
  - 新行：`INSERT ... ON CONFLICT (tenant_id, principal_id, request_id) DO NOTHING`，冲突后重读（PG）；内存实现同步锁。
- `appendReport`：`INSERT ... ON CONFLICT (assignment_id, message_id) DO NOTHING`，冲突后重读并返回已有；application 严格校验 `source_session_id == assignment.target_session_id`，否则 `E_REPORT_SESSION_MISMATCH`（v37 无旁路入口）；`assignment` 必须存在。
- `delivery`：`UNIQUE(assignment_id, attempt_no)`；v37 只创建 1；重复创建返回已有。
- 取消：`cancel(assignmentId, reason)`（时间由服务端 Clock 取当前）；已 `cancelled_at` 不重复写；存在终态 Report 的 Assignment 取消为空操作、不覆盖 Report；是否允许取消由 application 判定（PRD：已 REPORTED 不受停止/清队影响）。
- 所有 Control API 都以当前 `PrincipalContext` 校验 tenant/principal/workspace/session 归属；不存在/不属于返回 404/403。

## 5. `Moss Agent Envelope v1`

### 5.1 形状

```json
{
  "schema": "moss.agent.v1",
  "messageId": "msg_...",
  "kind": "ASSIGNMENT | REPORT",
  "parts": [{ "type": "text", "text": "..." }],
  "artifacts": ["files/price-compare.md"],
  "artifactTotal": 150,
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
- `kind=REPORT`：`parts[0].text` 可读摘要/正文；`metadata.source=CHILD_REPORT`；`artifacts` 只存相对路径字符串引用列表；可选 `artifactTotal` 仅在发送方去重并截断到前 100 项（账本/信封上限）且实际总数更大时出现，保留总数供展示折叠与计数。
- 人类消息：`[{ "type": "text", "text": "..." }]`，无 `schema`、无 `metadata`。

### 5.2 stock DSH 承载

- v37 不修改 DSH。**在 stock DSH prompt content 只接受文本 parts 的约束下，通过多个 `text` part 承载**：第一个 part 是现有可读文本；第二个 part 是 canonical JSON envelope（`JSON.stringify`，不含换行）。
- `web/src/moss-envelope.mjs` 提供 `assignmentEnvelope(...)`、`reportEnvelope(...)`、`envelopePart(...)`、`promptContent(...)`、`parseAgentEnvelope(...)`、`envelopeFromMessage(...)`；只由受信任工具/插件调用。人类输入永远不经过该 helper。
- 受信任性由 Control 与插件共同保证：事件写入校验 `assignmentId` 属于当前 Principal 且 session 为 target/dispatcher、`messageId` 符合 ID 格式；Report 写入校验 `sourceSessionId == targetSessionId` 与 `(assignment_id, message_id)` 幂等；runtime plugin 只接受本 Host 实际投出的 report requestId + 匹配信封；用户正文里的 JSON 不会被当成 Agent 消息。展示层只做绘制，不把前端判断当作受信任依据。
- 若 S1 证明 stock DSH / 本地代理不能可靠保留多 text parts，可回退为「单 text part 内含 canonical JSON block」；协议形状不变，但在技术设计备注记录；v37 先按 part 承载实现并用测试固定。

### 5.3 事件归因

- `MossWebControl` 的 `/moss/web/events` 只接受顶层可选 `assignmentId` / `source` / `messageId`（不回退 payload，避免与旧 `payload.source=MAIN/CHILD` 冲突）；显式 `assignmentId` 必须属于当前 Principal 且对应 target 或 dispatcher Session，否则 400 `E_EVENT_ASSIGNMENT`；写入 `session_events` 新列。
- `moss-session-tools` / `moss-main-dispatch` 写 `SESSION_CONTINUED` 的顶层归因；`moss-runtime-plugin` 在 `agent/inbox/claimed` / `agent/pre-step` 匹配到 dispatch origin（或重启后按 ASSIGNMENT 信封 + Control 回查恢复）时写入 `turnOrigins`，在 `TURN_STARTED` / `TURN_ENDED` / `SESSION_REPORTED` 事件中写入 `assignmentId`、`source`、`messageId`。
- **stock DSH 顺序**：DSH 先 append `turn/start`，随后在 `preStep()` 里 `inbox.claim()` 才发 `agent/inbox/claimed`。因此 `moss-runtime-plugin` 在 `turn/start` 时先挂起 `TURN_STARTED`，等 `claimed`/`pre-step` 匹配到来源（或 origin 恢复落定、报告信封校验）后补发并带归因；同步 claim 循环结束后仍未匹配的消息才判 `HUMAN`；`turn/end` 前 await 在途 flush（POST 完成后才清理 pending 条目）再发 `TURN_ENDED`；`TURN_STARTED` 上报失败只记日志，不产生未处理拒绝。
- 报告轮：`source=CHILD_REPORT`；主会话派发轮：`source=MAIN_ASSIGNMENT`；人类直接轮：`source=HUMAN`；带 ASSIGNMENT 信封但无法恢复归属的轮次不标 `HUMAN`（落 `SYSTEM`）。
- 不复制 turn 正文；`lastAssistantMessage` 等既有字段保持不变。

### 5.4 展示层 block（v37 界面定稿）

权威规格与视觉见 [`interface.md`](interface.md) 与 [`interface-preview.html`](interface-preview.html)；[`interface-prototype.html`](interface-prototype.html) 仅作交互演示。实现位于 `web/src/moss-workbench-client/client.js`（client-capable package），不新增独立插件包。

- **识别规则**：`uiConversation.userText.register` 一个 rule（id `moss-agent-envelope`，order 0），只在 `from === 0`、文本以 `【来自主会话` / `【来自子会话` 开头、末尾是 `{"schema":"moss.agent.v1"` 开头的 canonical JSON（`JSON.stringify(envelope) === tail`、形状校验 `messageId` / `metadata.assignmentId/fromSessionId/toSessionId` 非空、前缀与 `kind` 一致）时返回整段范围的节点；否则返回 `undefined`，人类消息、旧前缀无信封、损坏/非 canonical/缺前缀消息保持原普通文本。所有派发路径（含 `session_spawn` / `session_dispatch new_session`）由发送侧生成旧前缀（`legacyAssignmentText`），字段清理换行/`｜`/`】`/控制字符，避免裸 brief 绕过 rule；`mossEnvelopeView` 以行尾结束 `】` 解析前缀（字段内可含 `】`），兼容旧消息里的换行/分隔符异常。
- **展示数据**：`mossEnvelopeView` 解析旧前缀：ASSIGNMENT 取 `关联：…`；REPORT 取项目/会话摘要（先清洗首尾空白与控制字符；与内部 session id 相同或呈内部 ID 形状的 fallback label 不展示）、状态（`已完成` → success、含 `失败` → error、其他 → neutral）与 `原因：…`；正文为旧前缀后的文本（保留换行）。REPORT 旧正文只剥离发送方生成的头部 `项目 id/会话 id` 行、`task_get` 提示，以及仅当信封 `artifacts` 非空且非失败报告时存在的尾部 `产物：…` 生成块（含其前一个空行分隔）；Worker 正文自带的产物列表、多空行、正文中间的头/尾形态行保留；移除 `task_get` 提示时一并移除其后空行。`artifacts` 统一规范化为 Session 工作区相对路径（旧信封裸路径补 `files/` 前缀，拒绝绝对路径/盘符/`..`/空段/控制字符/孤立代理项）、最多 20 项；`artifactTotal` 优先取信封可选总数（须 ≥ 规范化后的可见列表数），否则取可见总数；旧前缀字段统一经清洗器替换控制字符并归一空白后再比较/展示；`fromSessionId` 存入隐藏路由字段 `artifactSessionId`（trim 后），仅供产物预览定位会话，不渲染、不复制。展示数据除该隐藏路由字段外不携带 `assignmentId` / `requestId` / `messageId` / session id，`artifactSessionId` 也不进入渲染文本或复制正文。v37 发送方不写 ASSIGNMENT `artifacts`，展示层结构兼容处理。
- **渲染组件**：`conversation.user.text.node` keyed renderer（key `moss-agent-envelope`，priority 100）输出语义化 `span role="group"` 卡片：头部图标块 + 标题 + 状态胶囊 + 纯图标复制按钮（`aria-label="复制正文"`，成功图标变对勾并显示 `已复制正文` 状态提示，失败提示 `无法复制正文`），摘要行（`原因：…` 红色标签），正文与折叠按钮（>12 行或 >1000 字符时折叠 8 行 / 176px，`aria-expanded`/`aria-controls`，折叠时正文容器 `aria-hidden="true"`，渐变遮罩 + 展开全文/收起；末尾换行不计额外行），产物行（文件图标路径按钮、前 4 项 + `还有 N 项` / `收起产物`，展开最多 20 项，>20 末尾 `等共 N 项`）。`interactive:false`（队列/待发送预览）只渲染单行紧凑文本，不渲染卡片按钮/产物/原始信封；宿主 QueueDock 的 Edit 编辑器仍显示原始文本（见已知限制）。
- **复制正文**：`mossCopyPlainText` 优先 `navigator.clipboard.writeText`，不可用时回退隐藏 `readonly` textarea（fixed top/left 0）+ `execCommand('copy')`（`finally` 移除 textarea 并恢复原焦点）；只复制渲染数据里的完整干净 `body`，不含信封、元数据、发送方生成的旧 ID 行/尾部产物列表与产物路径；展开/折叠与复制计时器只用组件本地状态，卸载时清理。
- **产物预览**：客户端插件把 `sidebarRight` 列入 `exports.inject` 与 `package.json` 依赖声明（宿主未提供该依赖时插件不激活）；`conversation.user.text.node` slot 的 `inject` 提供 `openArtifact(sessionId, path)`，调用时从 `ctx.sidebarRight` 或 `ctx.get('sidebarRight')` 取能力，以 `artifactSessionId`（缺省并 trim 当前会话）和 `dsh-resource://file/session/<sessionId>/<path>` 地址调用 `sidebarRight.openResource(address)`，打开宿主右侧文件预览；服务存在但缺少 `openResource`、抛错、返回 rejected Promise 或 `false` 时显示 `无法打开该产物` 状态提示，不跳转、不丢卡片状态；文件缺失/越界等异步读取错误由宿主预览器自行报错。
- **外壳重置与主题**：用语义选择器 `:is([data-chat-flow-kind="user"], [data-chat-flow-kind="steering"]):has(.mw-envelope-block)` + `[data-slot-factory="conversation.chat.user.content"]>div:has([data-message-bubble] .mw-envelope-block)`（宿主 factory anchor 本身是 `display:contents`，宽度上限必须落在实际 `.userStack` 盒子）+ `[data-message-bubble]:has(.mw-envelope-block)` 去掉蓝色气泡底/内边距并把卡片容器上限设为 `min(620px, 92%)`（窄屏 94%），保持右对齐；样式使用 `--dsw-alias-*` 语义变量 + `color-mix`，§2 的精确尺寸/圆角按定稿实现，自动跟随明暗主题；`:has` 不可用时卡片仍以自身宽度和隐藏内部字段回退。不依赖易变哈希类名。
- **不做**：引用回复、Assignment 明细页、产物下载/分享/外部应用打开、自建文件预览器；宿主消息操作区原复制行为不变。
- **已知限制**：宿主队列/待发送的 Edit 编辑器按原始消息文本编辑（会显示信封 JSON，保存后可能破坏信封识别），v37 不改宿主 QueueDock；卡片内复制、折叠、产物预览与队列紧凑预览不受影响。

## 6. Control API

新增/扩展 `MossWebControl`；全部回环 + 现有 bearer token 鉴权。路径以 `/moss/web/assignments` 为前缀（具体 JSON 字段名以实现和测试为准）：

| 方法与路径 | 请求（最小） | 行为 |
|---|---|---|
| `POST /moss/web/assignments` | `requestId`、`actorSessionId` 或 `dispatcherSessionId`（必填其一）、`targetSessionId`、`mode`、`title?`、`briefMessageId?`、`nodeId?` | 校验 actor 为 MAIN、目标 Session 属于当前 scope、目标为 WORKER；`createIfAbsent`；返回 `{assignment, created}` |
| `POST /moss/web/assignments/{id}/delivery` | `action: dispatched|acked|failed`、`leaseExpiresAt?`、`failureCode?`、`nodeId?` | 写 delivery 事实；幂等；`failed` 同时写 `cancel reason=failureCode`；v37 只允许内置 server |
| `POST /moss/web/assignments/{id}/reports` | `messageId`、`kind`、`summary`、`artifactRefs?` 或 `artifacts?`（JSON 数组或字符串）、`sourceSessionId`、`sourceTurnId?` | 校验归属与 JSON 数组 + 幂等写入；返回 report；重复返回已有 |
| `POST /moss/web/assignments/{id}/cancel` | `reason` | 写取消事实（服务端当前时间）；已终态 Report 为空操作；返回 assignment 摘要 |
| `GET /moss/web/assignments/{id}` | — | 返回 Assignment + deliveries + latest report + 派生 stage |
| `GET /moss/web/assignments` | 至少一个过滤：`requestId?`、`dispatcherSessionId?`、`targetSessionId?`、`taskId?`；`limit?` | 按当前 Principal 过滤列表；无过滤返回 400 `E_ASSIGNMENT_FILTER_REQUIRED`；不跨租户 |
| `POST /moss/web/assignments/reconcile` | 无（使用服务端 Clock） | Host 启动时/显式调用一次对账；只读事实，必要时写 `reconciled_at` / 过期 lease（不重发） |

`MossWebControl` 既有接口的 additive 变更：
- `sessionView`（含 `session_overview` / `task_get` 的会话行）与 `session_detail`：附 `latestAssignment`（assignmentId、stage、title、nodeId、latestReport 摘要）与 `nodeId`，不改旧字段；按 PRD，工作台 UI 不展示该明细，字段供系统/摘要消费。
- `stopSession`：按当前未结束 `TURN_STARTED` 归因精确取消当前轮（`stopped`）；`clearQueue` 按 `clearedRequestIds` 逐条写 `queue-cleared`（无清单时仅在无当前轮归因下兜底）；不清除已终态。
- `workbenchEvents`：顶层归因字段校验后落新列；旧事件默认 `source=SYSTEM`。
- Attention 创建：`AttentionEnvelope.assignmentId` 可选；未指定优先跟随当前轮 `TURN_STARTED` 归因；`attentionView` 附 `assignmentId`（可空）。
- 任务/会话 `node_id`：`taskView` / `sessionView` / `session_detail` 附 `nodeId`（默认 server），不改旧字段。

## 7. 写路径与集成

### 7.1 派发前创建

```text
session_continue / session_spawn / session_dispatch execute
  -> 校验目标（沿用现有 dispatch-context / task 校验）
  -> 生成 requestId、messageId
  -> POST /moss/web/assignments {requestId, targetSessionId, mode, title, briefMessageId: messageId}
  -> 若失败：E_*；不发 prompt；若 created=false（同 requestId 已有账）不再重复 prompt
  -> POST /delivery {action: dispatched, leaseExpiresAt: now+5min}
  -> registry.register({..., assignmentId, messageId})
  -> controller.prompt({requestId, content:[textBrief, envelopePart]})
  -> 成功：POST /delivery {action: acked}
     失败：POST /delivery {action: failed, failureCode}（Control 同时写 cancel） + POST /cancel {reason:'delivery-failed'}
```

- `session_dispatch` 的 plan 仍只在内存（TTL）；execute 时对每个目标单独落 Assignment，`planId`/`batchId` 可作为 `session_events`/事件 payload 元数据，不新增账本表。
- `session_spawn` 新建会话在取得 `childId` 后才创建 Assignment 并发第一条 prompt；建账/投递失败均走 `spawn-failed` 清理（outcome `assignment-failed`/`prompt-failed`）。
- 兼容：`mossMainDispatch`/`turnOrigins` 保留；`mossMainDispatch.register` 增加 `assignmentId`/`messageId`；旧调用未带时按 requestId 查询 Control 或降级（best-effort）。
- Host 重启后：`agent/inbox/claimed` / `agent/pre-step` 见到 ASSIGNMENT 信封且 `metadata.requestId == message.source.rpcId`、但 registry 无 origin 时，按 `requestId` 查 Control 恢复 origin（assignmentId、dispatcherSessionId、briefMessageId；缺失时回退信封 messageId）；恢复后照常写 Report、唤醒 MAIN 并归因事件，`session/event` 在 turn/start 与 turn/end 均等待恢复 promise 落定后再归因。

### 7.2 Report

- `moss-runtime-plugin` 的 `deliverTurnReport` 改为：
  1. 先写 `assignment_reports`（`kind=ready` 正常完成，`kind=failed` 失败；`summary` 沿用现有精简摘要；`artifacts` 经规范化、去重，写入账本/信封最多前 100 项，信封另带 `artifactTotal` 保留总数，避免超大列表撑爆账本或唤醒 prompt；`sourceSessionId=worker`、`sourceTurnId`、确定性 `messageId` 保证幂等）。
  2. 再走既有主会话唤醒路径（带 REPORT 信封；v37 不新增 outbox；唤醒失败保持现有降级）。
  3. 最后写 `session_events` `SESSION_REPORTED`（保留旧字段与 `delivered`，补 `assignmentId`/`source=CHILD_REPORT`/`messageId`/`reportWritten`）。
- Host 重启后 origin 不在内存：`claimed` / `pre-step` 按 ASSIGNMENT 信封 + `requestId` 查 Control 恢复 origin；若 origin 仍在但缺 `assignmentId`，`deliverTurnReport` 同样按 `requestId` 回查；找不到不伪造归属。report 唤醒消息只信任本 Host 投出的 `reportRequestId` + 匹配信封。
- 重复 turn/end / 重复 `SESSION_REPORTED`：Report store 幂等；既有 `handledTurns`/`reportTurns` 保留。
- `aborted/user`、`session_stop`、`forked` 维持不产生正常 Report；`session_stop` 只写 cancel 事实。

### 7.3 取消 / 清队

- `stopSession` 在 DSH stop/clearQueue 结果确定后写精确 cancel 事实：
  - 停当前轮：按目标 Session 当前未结束 `TURN_STARTED` 的 `assignmentId` 写 `reason=stopped`（无轮次事件时才取最新一笔未终态 Assignment 兜底）；只停当前轮时排队中的其他 Assignment 不受影响。
  - clearQueue：插件把实际移除的 `item.rpcId` 作为 `clearedRequestIds` 传给 `/stop`，Control 逐条按 `requestId` 写 `reason=queue-cleared`（未传清单且 `clearedQueue>0` 时仅在无当前轮归因下对剩余 active 集合兜底）。
- `session_continue`/`dispatch` 的 prompt 失败：`delivery-failed`（`/delivery {action:failed}` 同时写 cancel，`/cancel` 幂等兜底）。
- 用户显式取消调用 `POST /cancel`。
- 取消写入失败只记日志/不影响已完成的停止结果；但读接口必须能解释。

### 7.4 重启对账

- `MossAssembly` / Host 启动后调用 `AssignmentService.reconcile()`（使用服务端 Clock；也可由 `POST /moss/web/assignments/reconcile` 显式触发）：
  - 对 `dispatched_at` 非空、`acked_at` 为空、`lease_expires_at` 已过或为空（未设置 lease）的 delivery 写 `reconciled_at=now`，读模型派生 `UNKNOWN`；未 reconcile 前 lease 为空仍派生 `DISPATCHING`；
  - 不自动重发、不改派、不删除；
  - 迟到 Report 到达时按 assignmentId 幂等写入，读模型自动变 `REPORTED`；
  - 已终态不重复处理。
- v37 单节点内置 server 的 ack 在 prompt 返回后立即写；重启窗口很小，但契约测试必须覆盖。

## 8. 文件与代码影响面

| 文件 / 目录 | 变更 |
|---|---|
| `core/domain/.../Assignment*.java`、`SessionEvent*.java`、`Session.java`、`Task.java`、`AttentionItem.java` | 新增值对象/枚举；既有 record 末尾加字段并保留旧构造重载 |
| `core/application/.../AssignmentService.java`、`AssignmentStageProjector.java`、`AssignmentException.java`、`port/AssignmentStore.java`、`AttentionEnvelope.java` | 新增服务/端口/投影/异常；AttentionEnvelope 加可选 assignmentId |
| `core/adapters/postgres/.../JdbcAssignmentStore.java`、`V13__assignments.sql`、`JdbcAttentionStore.java`、`JdbcSessionStore.java`、`JdbcTaskStore.java`、`JdbcSessionEventStore.java` | 新 store、迁移、既有表映射 |
| `core/harness/.../MossWebControl.java`、`MossAssembly.java`、`memory/InMemoryAssignmentStore.java`、`core/portal/.../DshHostLauncher.java` | Control API、装配、内存实现、生产 Host 装配同步 |
| `web/src/moss-envelope.mjs`、`moss-assignment-client.mjs`、`moss-session-tools.mjs`、`moss-task-tools.mjs`、`moss-main-dispatch.mjs`、`moss-runtime-plugin.mjs`、`moss-session-prompt.mjs`、`install-profile.mjs` | 派发/报告/事件/Attention 接入、共享 helper 随插件复制；WORKER 提示词新建会话初始任务归属澄清 |
| `web/src/moss-workbench-client/client.js`、`package.json` | 信封 block 展示层：rule、renderer、复制、产物预览、折叠与 CSS 外壳重置；依赖声明补 `sidebarRight` |
| `web/test/*.test.mjs`、`core/**/src/test/**` | 契约、插件、迁移、回归测试 |
| 文档：`docs/versions/v37-delegation-core/{interface.md,interface-preview.html,interface-prototype.html}`、`docs/architecture/overview.md`、`code-map.md`、`README.md`、`docs/versions/v24-prompt-layers/prompts.md`、ADR `0038`、`docs/architecture/multi-node-assignment/` | 界面定稿与实现同步；WORKER 提示词澄清与 `prompts.md` 逐字同步；ADR 由 `next_number.py` 确认 |

## 9. 分步实现（v37-A/B/C/D/E）

1. **v37-A**：V13 迁移 + domain 值对象 + `AssignmentStore` + PG/内存实现 + 契约测试；Schema 含既有表 `node_id` / `attention_items.assignment_id` / `session_events` 列。
2. **v37-B**：`AssignmentService` + `AssignmentStageProjector` + `MossWebControl` Assignment API + Envelope helper/校验 + 单测。
3. **v37-C**：派发工具（continue/spawn/dispatch）、runtime plugin、Report/取消/Attention/事件归因接入；更新既有测试。
4. **v37-D**：重启对账、读取摘要 additive 字段、全量回归、ADR/架构文档、PR。
5. **v37-E（界面）**：`moss-workbench-client` 信封 block rule/renderer/CSS、复制与产物预览、折叠与多产物交互、单测与预发 UI 走查；以界面定稿 `interface.md` 为准。

每一步独立可测；v37-A/B 不依赖 S1 Spike 结论；v37-C 的 envelope/代理细节若 S1 有变，以 S1 结论调整并记录。

## 10. 未决与风险

- **stock DSH 多 text parts**：需验证 prompt 内容是否稳定保留第二个 JSON part；若不可靠，回退为单 text part 内的 canonical JSON block（受信任性仍由 Control 查 ID 保证）。
- **Host 重启对 UNKNOWN 的事实表达**：本设计用 `reconciled_at` / 过期 lease 派生；若技术验证发现需要显式 `unknown` 事实，再评估是否加列（不引入 `status` 字段）。
- **Attention 关联**：v37 通过 `AttentionEnvelope.assignmentId` / `attention_items.assignment_id`；未显式携带时优先按该 Session 当前未结束 `TURN_STARTED` 的归因 `assignmentId` 关联（人类轮次/无 Assignment 不伪造），只有完全没有轮次事件时才回退到当前未终态最新 Assignment 的 best-effort。
- **S1 Spike**：本地节点、WSS、代理与多 Host 行为不影响 v37 单节点表结构；S1 结论回写 v38 与 envelope 承载备注。
