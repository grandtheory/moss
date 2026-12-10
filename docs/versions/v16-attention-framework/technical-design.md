# v16 待处理 Inbox 与项目元数据 · 技术设计

> 状态：已确认（2026-12-10，C3）；原开放问题见 §5，均已定案。
>
> 输入：[需求](prd.md)、[界面](interface.md)。决策记录：ADR 0021（本阶段落盘）。
>
> 本文的「inbox」指 `AttentionService`；「producer」指任何向 inbox 投递事项的调用方；「事项」指 `AttentionItem`。

## 1. 架构

### 1.1 分层

```text
producers
  ├─ 工具：任意工具 / 用户新建工具 → POST /moss/web/attention
  ├─ 内置：moss.approval / APPROVAL（task_spawn）
  ├─ 内置：moss.tools / ASK_QUESTION（原生提问 hook）
  ├─ 内置：moss.tools / TOOL_APPROVAL（原生工具 / 沙箱审批）
  ├─ 事件：moss.core.events / TURN_COMPLETED、TURN_ERROR
  └─ 时间：expiresAt → EXPIRED
        │  AttentionEnvelope
        ▼
Attention Inbox（底层）
  ├─ AttentionService：emit / list / get / transition / expire
  ├─ AttentionState：OPEN / RESOLVED / CANCELLED / EXPIRED
  ├─ AttentionStore：信封、去重、状态迁移、到期
  └─ 审计：ATTENTION_CREATED / RESOLVED / CANCELLED / EXPIRED
        │  AttentionItem
        ▼
consumers
  ├─ moss-workbench-client（Web 待处理页）
  ├─ moss-task-tools.attention_list（agent 读取）
  └─ 未来通知渠道（v16 不做）
```

**策略层**横在 producer 与 inbox 之间：`AttentionPolicyService` 决定某个 `producer + kind` 是否允许投递、默认 TTL 多长。默认值写死在内置策略里，Principal 可以通过策略 API 覆盖。

### 1.2 组件与边界

| 组件 | 位置 | 职责 |
|---|---|---|
| `AttentionService` | `core/application`（改造） | 校验信封、策略、归属；去重；创建；列表；状态迁移；到期；审计 |
| `AttentionPolicyService` | `core/application`（新增） | 默认策略 + Principal 覆盖；`isEnabled` / `ttlSeconds` |
| `AttentionStore` | `core/application/port`（改签名） | 事项持久化；按状态 / refs 查询；状态迁移 |
| `AttentionPolicyStore` | `core/application/port`（新增） | 策略覆盖的持久化 |
| `MossWebControl` 到期线程 | `core/harness` | 每 60 秒把到期的 OPEN 事项置 EXPIRED |
| `MossWebControl` | `core/harness` | HTTP 适配：emit / list / get / transition / policies；事件适配器；Task API |
| `MossAssembly` | `core/harness` | 装配 inbox、策略、到期任务 |
| `moss-task-tools` | `web/src` | 删除 `attention_ask`，不新增 `attention_emit`；保留 `task_spawn` 的审批投递；`task_*` 去 status |
| `moss-attention` | `web/src`（新增） | DSH 服务插件：`ctx.provide('mossAttention')`；`emit` / `transition` / `withAttention` / `register` |
| `moss-attention-hooks` | `web/src`（新增） | DSH 原生提问适配：`tools/execute` 映射 `ask_user_question` |
| `moss-attention-approvals` | `web/src`（新增） | DSH 原生审批适配：`approval/request` 映射 `TOOL_APPROVAL`，`task_spawn` 跳过 |
| `moss-workbench-client` | `web/src` | 通用待处理页；项目去状态；`archived` |
| `moss-runtime-plugin` | `web/src` | Remote `updateTask` 透传 `archived`；事件桥不变 |
| `V8` 迁移 | `core/adapters/postgres` | inbox 字段、策略表、Task 去 status、旧事项收口 |

**信任边界**：Principal 由 Host 绑定决定；所有 API 只操作当前 Principal 的数据。`producer` 是审计与策略标签，不是认证边界——producer 是持有 Host Control token 的受信代码。需要插件级凭据时另开版本。

**DSH 边界**：DSH 只承载标准插件（host-side service / `tools/execute` hook / tool），不改 DSH 内核；inbox 的权威状态、策略、状态机和存储都在 Moss Control。DSH 插件只做信封转发、原生工具映射和 producer 注册，不持有事项状态。插件使用 DSH 公开的 `ctx.provide` / `inject` / `ctx.get` / `ctx.on` / `ctx.tools.register`，可随 DSH 升级独立演进。

### 1.3 数据流

| 场景 | producer | 入口 | 结果 |
|---|---|---|---|
| 原生提问 | `moss.tools` | `ask_user_question` hook → POST attention | 一条 ASK_QUESTION；用户回答后 hook transition |
| 启动子会话 | `moss.approval` | `task_spawn` → POST attention | 一条 APPROVAL；原生审批后 transition |
| 工具 / 沙箱审批 | `moss.tools` | `approval/request` hook → POST attention | 一条 TOOL_APPROVAL；原生允许 / 拒绝后 transition |
| 轮次完成 | `moss.core.events` | `TURN_ENDED` 适配器 → 策略检查 | 默认不投递；开启后一条 TURN_COMPLETED |
| 轮次异常 | `moss.core.events` | `TURN_ENDED` 适配器 → 策略检查 | 默认不投递；开启后一条 TURN_ERROR |
| 任意工具 | 自定义 producer | POST attention | 策略允许即可见 |
| 到期 | `system` | `MossWebControl` 到期线程 | OPEN → EXPIRED |
| 项目归档 | `system` | `PATCH tasks/{id}` | 该项目 OPEN → CANCELLED |
| 轮次结束结果 | — | `TURN_ENDED` → `deriveWorkerOutcome` | 只写 ResultPack，不经过 inbox |

`TURN_ENDED` 的处理顺序：先写 ResultPack（如果正常完成且有最终文本），再交给事件适配器；适配器是否投递由策略决定。`deriveWorkerOutcome` 的 REVIEW / BLOCKED 分支删除。

## 2. 数据模型

### 2.1 信封（输入）

| 字段 | 类型 | 必填 | 约束 |
|---|---|---|---|
| `schemaVersion` | int | 否 | 默认 1；只接受 1 |
| `producer` | string | 是 | `^[a-z0-9][a-z0-9._-]{0,63}$`；`moss.` 保留 |
| `kind` | string | 是 | `^[A-Z][A-Z0-9_]{1,63}$` |
| `title` | string | 是 | 1–200 字符 |
| `body` | string | 否 | 0–4000 字符 |
| `refs` | object | 否 | `{taskId?, sessionId?}`；必须属于当前 Principal；会话已归属项目时必须与 taskId 一致 |
| `actions` | array | 否 | 0–3 个；`{id,label,target}`；`target ∈ {main,session,task}` |
| `dismissible` | boolean | 否 | 默认 true；approval 由 producer 设 false |
| `dedupeKey` | string | 否 | 1–200 字符；作用域见 §3.4 |
| `expiresAt` | instant | 否 | ISO-8601；必须晚于当前时间；策略 TTL 可补 |
| `payload` | object | 否 | 不透明 JSON；≤ 16 KiB 且 ≤ 64 个键 |

`state` 不是输入；inbox 统一置 `OPEN`。

### 2.2 状态机

```text
OPEN ──resolve──> RESOLVED
  ├──cancel─────> CANCELLED
  └──expire─────> EXPIRED
```

| 从 | 到 | 触发 | 谁 | 审计 |
|---|---|---|---|---|
| OPEN | RESOLVED | 决定完成 | producer / user | `ATTENTION_RESOLVED` |
| OPEN | CANCELLED | 撤回 / 归档 | producer / user / system | `ATTENTION_CANCELLED` |
| OPEN | EXPIRED | `expiresAt <= now` | system | `ATTENTION_EXPIRED` |

- 终态不可逆；重复 transition 返回 409 `E_ATTENTION_TRANSITION`。
- 本期不做 `ACKED`（未读/已读）；需要时再加状态和 `readAt`。
- `transition` 的外部入口只允许 `RESOLVED` / `CANCELLED`；`EXPIRED` 只由到期任务产生。

### 2.3 表

`attention_items` 在 V7 基础上调整：

| 列 | 变化 |
|---|---|
| `producer` | 新增，`TEXT NOT NULL`；旧行为 `moss.core`，APPROVAL / CLARIFICATION 回填 `moss.task-tools` |
| `kind` | 保留，去掉四值 CHECK，改为格式 CHECK |
| `payload` | 由 `evidence` 重命名；语义变为不透明 JSON |
| `dismissible` | 新增，`BOOLEAN NOT NULL DEFAULT true` |
| `expires_at` | 新增，`TIMESTAMPTZ` |
| `state` | 保留 `OPEN / RESOLVED / EXPIRED / CANCELLED` |
| `dedupe_key` | 保留；唯一约束改为 OPEN 部分索引 |

```sql
ALTER TABLE attention_items RENAME COLUMN evidence TO payload;

ALTER TABLE attention_items
    ADD COLUMN producer TEXT NOT NULL DEFAULT 'moss.core',
    ADD COLUMN dismissible BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN expires_at TIMESTAMPTZ;

UPDATE attention_items SET producer = 'moss.task-tools'
WHERE kind IN ('APPROVAL', 'CLARIFICATION');

ALTER TABLE attention_items DROP CONSTRAINT attention_items_kind_check;
ALTER TABLE attention_items ADD CONSTRAINT attention_items_kind_check
    CHECK (kind ~ '^[A-Z][A-Z0-9_]{1,63}$');
ALTER TABLE attention_items ADD CONSTRAINT attention_items_producer_check
    CHECK (producer ~ '^[a-z0-9][a-z0-9._-]{0,63}$');

ALTER TABLE attention_items
    DROP CONSTRAINT attention_items_tenant_id_principal_id_dedupe_key_key;

CREATE UNIQUE INDEX attention_open_dedupe_idx
    ON attention_items (tenant_id, principal_id, producer, kind, dedupe_key)
    WHERE state = 'OPEN' AND dedupe_key IS NOT NULL;
```

`attention_policies`：

```sql
CREATE TABLE attention_policies (
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    producer     TEXT NOT NULL
        CHECK (producer ~ '^[a-z0-9][a-z0-9._-]{0,63}$'),
    kind         TEXT NOT NULL
        CHECK (kind ~ '^[A-Z][A-Z0-9_]{1,63}$'),
    enabled      BOOLEAN NOT NULL,
    ttl_seconds  INTEGER CHECK (ttl_seconds IS NULL OR ttl_seconds > 0),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, principal_id, producer, kind)
);
```

`tasks` 去状态：

```sql
UPDATE tasks SET archived_at = updated_at
WHERE archived_at IS NULL AND status = 'ARCHIVED';

DROP INDEX tasks_principal_status_idx;
ALTER TABLE tasks DROP COLUMN status;

CREATE INDEX tasks_principal_active_idx
    ON tasks (tenant_id, principal_id, updated_at DESC)
    WHERE archived_at IS NULL;
CREATE INDEX tasks_principal_archived_idx
    ON tasks (tenant_id, principal_id, archived_at DESC)
    WHERE archived_at IS NOT NULL;
```

### 2.4 迁移 V8

`V8__attention_inbox_and_task_metadata.sql`：

1. 按 §2.3 改 `attention_items`、新增 `attention_policies`、改 `tasks`。
2. 关闭旧 OPEN 的 REVIEW / BLOCKED：

```sql
UPDATE attention_items
SET state = 'CANCELLED', resolved_at = now(),
    resolved_by = 'system:v16', updated_at = now()
WHERE state = 'OPEN' AND kind IN ('REVIEW', 'BLOCKED');

INSERT INTO session_events (event_id, tenant_id, principal_id, task_id, session_id,
                            type, payload, occurred_at)
SELECT 'evt-v16-' || attention_id, tenant_id, principal_id, task_id,
       COALESCE(session_id,
                CASE WHEN task_id IS NOT NULL THEN 'task-' || task_id
                     ELSE 'principal-' || principal_id END),
       'ATTENTION_CANCELLED',
       jsonb_build_object('attentionId', attention_id, 'producer', 'moss.core',
                          'kind', kind, 'by', 'system:v16', 'reason', 'v16 migration'),
       now()
FROM attention_items
WHERE state = 'CANCELLED' AND resolved_by = 'system:v16'
ON CONFLICT (event_id) DO NOTHING;
```

3. 旧 `REVIEW` / `BLOCKED` 行保留；`kind` 字符串仍合法。
4. 规范化旧行：空 `title` 回填为 `迁移事项`；`title` / `body` / `dedupe_key` 分别截断到 200 / 4000 / 200，避免新列约束导致迁移失败。
5. `tasks` 的 `archived_at` 安全网在删除 `status` 前执行。

**破坏性说明**：`DROP COLUMN status`、旧唯一约束删除、`evidence` 重命名不可逆；预发 / 生产执行前需要所有者明确批准。

## 3. 接口（标准 I/O）

### 3.1 输入信封 JSON Schema

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "MossAttentionEnvelopeV1",
  "type": "object",
  "required": ["producer", "kind", "title"],
  "additionalProperties": false,
  "properties": {
    "schemaVersion": { "type": "integer", "enum": [1], "default": 1 },
    "producer": {
      "type": "string",
      "pattern": "^[a-z0-9][a-z0-9._-]{0,63}$"
    },
    "kind": {
      "type": "string",
      "pattern": "^[A-Z][A-Z0-9_]{1,63}$"
    },
    "title": { "type": "string", "minLength": 1, "maxLength": 200 },
    "body": { "type": "string", "maxLength": 4000 },
    "refs": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "taskId": { "type": "string" },
        "sessionId": { "type": "string" }
      }
    },
    "actions": {
      "type": "array",
      "maxItems": 3,
      "items": {
        "type": "object",
        "required": ["id", "label", "target"],
        "additionalProperties": false,
        "properties": {
          "id": { "type": "string", "minLength": 1, "maxLength": 32 },
          "label": { "type": "string", "minLength": 1, "maxLength": 40 },
          "target": { "type": "string", "enum": ["main", "session", "task"] }
        }
      }
    },
    "dismissible": { "type": "boolean", "default": true },
    "dedupeKey": { "type": "string", "minLength": 1, "maxLength": 200 },
    "expiresAt": { "type": "string", "format": "date-time" },
    "payload": { "type": "object", "maxProperties": 64 }
  }
}
```

### 3.2 输出事项

```json
{
  "schemaVersion": 1,
  "attentionId": "att_01J...",
  "producer": "acme.review",
  "kind": "REVIEW",
  "state": "OPEN",
  "title": "周报已生成，等你确认发布",
  "body": "本周 12 条进展、3 个风险。",
  "refs": { "taskId": "t_01...", "sessionId": "s_01..." },
  "actions": [{ "id": "open", "label": "去审阅", "target": "session" }],
  "dismissible": true,
  "dedupeKey": "review:weekly:2026-12-10",
  "expiresAt": "2026-12-17T00:00:00Z",
  "payload": { "week": "2026-W50" },
  "createdAt": "2026-12-10T08:00:00Z",
  "updatedAt": "2026-12-10T08:00:00Z",
  "resolvedAt": null,
  "resolvedBy": null
}
```

### 3.3 端点

| 方法 | 路径 | 用途 | 主要错误 |
|---|---|---|---|
| POST | `/moss/web/attention` | 投递一条事项 | 400 信封 / producer / kind / action / ref；403 策略 / 归属 |
| POST | `/moss/web/attention/producers` | 插件注册 producer / kind（内部，Host token） | 400 格式；403 归属 |
| GET | `/moss/web/attention` | 列表 | 400 过滤参数 |
| GET | `/moss/web/attention/{id}` | 单条 | 404 |
| POST | `/moss/web/attention/{id}/transition` | 状态迁移 | 400 `E_ATTENTION_STATE`；404；409 `E_ATTENTION_TRANSITION` |
| GET | `/moss/web/attention/policies` | 有效策略 | — |
| PUT | `/moss/web/attention/policies` | 覆盖策略 | 400 producer / kind / ttl |
| POST | `/moss/web/attention/{id}/resolve` | **兼容别名**，等价于 `{to:"RESOLVED"}` | 同 transition |

列表参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| `state` | `OPEN` | `OPEN / RESOLVED / CANCELLED / EXPIRED / ALL` |
| `producer` | — | 精确匹配 |
| `kind` | — | 精确匹配 |
| `taskId` / `sessionId` | — | 按 refs 过滤 |
| `limit` | `100` | 1–500 |

排序：`created_at DESC, attention_id`。无游标；超过 500 由调用方缩小过滤条件。

### 3.4 投递语义

```text
POST /moss/web/attention
201 Created         新事项
200 OK              dedupe 命中，返回已有事项
```

- **策略**：`AttentionPolicyService.isEnabled(principal, producer, kind)`；未启用返回 403 `E_ATTENTION_POLICY`。事件适配器未启用时静默跳过。
- **去重**：同一 `(tenant, principal, producer, kind, dedupeKey)` 只在 OPEN 内唯一；resolved 后可再次投递新事项。没有 `dedupeKey` 则总是新建。
- **归属**：`refs.taskId` / `refs.sessionId` 必须属于当前 Principal；两者同时给出时，若 session 已归属项目则必须等于 `taskId`；只给 `sessionId` 时，服务从 session 反填 `taskId`。
- **TTL**：信封有 `expiresAt` 用它；没有则读策略 `ttlSeconds`；都没有则不过期。`expiresAt` 必须晚于当前时间。
- **审计**：新建写 `ATTENTION_CREATED`，payload `{attentionId, producer, kind}`。

### 3.5 状态迁移语义

```json
POST /moss/web/attention/att_01.../transition
{
  "to": "RESOLVED",
  "by": "user",
  "reason": "answered"
}
```

- `to` 只接受 `RESOLVED` / `CANCELLED`；`EXPIRED` 由到期任务内部产生。
- `by` 省略时记为 `user`；producer 应传自己的 producer 名。
- `reason` 可选，只进审计 payload，不改变事项字段。
- 事项不是 OPEN → 409 `E_ATTENTION_TRANSITION`。
- 审计按目标状态写 `ATTENTION_RESOLVED` / `ATTENTION_CANCELLED`。
- `POST /attention/{id}/resolve` 保留为兼容别名：旧调用方传 `{state:"RESOLVED"}`，新调用方传 `{to:"RESOLVED"}`，两者都映射到 transition；旧 UI / 插件不改也能工作。

`POST /moss/web/attention/producers` 是服务插件的注册入口：

```json
{
  "producer": "acme.review",
  "kinds": [
    { "kind": "REVIEW", "defaultEnabled": true, "ttlSeconds": 604800 }
  ]
}
```

- 只插入缺失的 `attention_policies` 行；已有行（Principal 显式改过）不覆盖。
- `defaultEnabled` 只在首次插入时生效；Principal 后续 `PUT` 的值优先，重复 `register` 不会把它改回来。
- 审计 `ATTENTION_PRODUCER_REGISTERED`，payload `{producer, kinds}`。
- 由 `mossAttention.register` 调用，不对浏览器 / 普通工具开放。

### 3.6 接入步骤

- **用户工具 / 插件**：`inject: ['mossAttention']`，用 `ctx.get('mossAttention').forProducer(...)`；`register` 声明 producer/kind。不需要改全局映射。
- **DSH 原生工具**：用 `moss-attention-hooks` 按工具名映射，不改工具代码；例如 `ask_user_question`。
- **DSH 原生审批**：用 `moss-attention-approvals` 监听 `approval/request`，不改审批 UI；`task_spawn` 跳过。

1. 选一个 producer 命名空间，例如 `acme.review`；kind 用大写，例如 `REVIEW`。
2. 如果 `register` 声明了 `defaultEnabled:true`，注册时即写入默认策略；否则让 Principal 在策略里开启 `acme.review/REVIEW`（`PUT /moss/web/attention/policies`），未开启时投递返回 403。
3. `POST /moss/web/attention`，带上 §3.1 的信封；保存返回的 `attentionId`。
4. 用户处理或你的决定完成后，`POST /moss/web/attention/{id}/transition`，`{to:"RESOLVED"|"CANCELLED", by:"acme.review"}`。
5. 需要过期就带 `expiresAt`；需要幂等就带稳定的 `dedupeKey`。
6. 不要依赖 inbox 解释 `kind` / `payload`；它们只用于你自己的展示与关闭逻辑。

调用方只需要这六个动作；inbox 不要求你改 core 或新增工具。所有字段与错误码见 §3.1–§3.5。

### 3.7 策略 I/O

`GET /moss/web/attention/policies`：

```json
{
  "policies": [
    { "producer": "moss.approval", "kind": "APPROVAL", "enabled": true, "ttlSeconds": null },
    { "producer": "moss.tools", "kind": "ASK_QUESTION", "enabled": true, "ttlSeconds": null },
    { "producer": "moss.tools", "kind": "TOOL_APPROVAL", "enabled": true, "ttlSeconds": null },
    { "producer": "moss.core.events", "kind": "TURN_COMPLETED", "enabled": false, "ttlSeconds": null },
    { "producer": "moss.core.events", "kind": "TURN_ERROR", "enabled": false, "ttlSeconds": null }
  ]
}
```

`PUT /moss/web/attention/policies`：

```json
{
  "policies": [
    { "producer": "moss.core.events", "kind": "TURN_COMPLETED", "enabled": true, "ttlSeconds": 86400 }
  ]
}
```

- 只覆盖传入的 `producer + kind`；未传的规则保持默认 / 已有值。
- `producer` 不在默认列表里也可以新增；是否允许投递仍以该行 `enabled` 为准，`enabled:false` 时投递依旧 403。
- 审计写 `ATTENTION_POLICY_UPDATED`；`by` 为当前用户。
- 本期没有策略配置界面；API 是唯一入口。

### 3.8 Producer 适配器

#### 原生审批桥接 `moss-attention-approvals`

`web/src/moss-attention-approvals.mjs` 监听 DSH 的 `approval/request` waterfall：

```js
ctx.on('approval/request', async (request, next) => {
  if (request.toolName === 'task_spawn') return next() // 已有 moss.approval/APPROVAL
  if (request.signal?.aborted) return next()
  const itemPromise = attention.emit({
    kind: 'TOOL_APPROVAL',
    title: `审批：${request.toolName}`,
    body: request.reason,
    refs: { sessionId: request.agent.session.id },
    actions: [{ id: 'open', label: '去审批', target: 'session' }],
    dismissible: false,
    dedupeKey: `approval:${request.agent.session.id}:${request.callId ?? request.toolName}`,
  })
  const outcome = await next() // 原生审批卡继续工作，不等 emit
  void itemPromise.then(item => attention.transition(item.attentionId,
    request.signal?.aborted ? 'CANCELLED'
      : outcome === 'allowed-once' ? 'RESOLVED' : 'CANCELLED',
    request.signal?.aborted ? 'cancelled' : outcome))
  return outcome
}, { prepend: true })
```

- 插件用 `prepend:true` 抢在原生审批 answerer 之前进入 waterfall；`next()` 不能被吞掉，否则原生审批卡失效。
- 不转发 `request.signal` 给 `emit`：即使审批随后取消，也要拿到 `attentionId` 才能收口；`emit` 与 `next()` 并行，Control 慢不阻塞原生卡。
- `allowed-once` → RESOLVED；`rejected` / `cancelled` / `unavailable` → CANCELLED；signal 已取消时按 CANCELLED 收口。
- `callId` 可能在不同会话重复，`dedupeKey` 必须带 session。
- `task_spawn` 自己已经投递 `moss.approval/APPROVAL`，桥接必须跳过，避免重复。
- `tool-catalog.json` 删除 `attention_ask`；Portal / 部署 allowlist 同步移除，并补上原生 `ask_user_question` 的授权。agent 工具面只剩 `attention_list`。

#### 审批 producer

`task_spawn` 的 `openApprovalAttention` 改为：

```js
POST /moss/web/attention
{
  producer: "moss.approval",
  kind: "APPROVAL",
  title: "批准创建会话：" + label,
  body: brief,
  refs: { taskId, sessionId: mainSessionId },
  actions: [{ id: "open", label: "去审批", target: "main" }],
  dismissible: false,
  dedupeKey: "approval:" + childId
}
```

审批结果返回后 `resolveAttentionQuietly` 调用：

```js
POST /moss/web/attention/{id}/transition
{ to: "RESOLVED" | "CANCELLED", by: "moss.approval", reason: "approved" | "denied" }
```

#### 事件 producer

`MossWebControl.workbenchEvents` 在写事件后调用 `deriveWorkerOutcome`；事件适配器在 `emitTurnAttention` 里做策略检查与投递：

| 事件 | kind | 默认策略 | 标题 / 正文 | 去重 |
|---|---|---|---|---|
| `TURN_ENDED`，completed 且有最终文本 | `TURN_COMPLETED` | 关 | 「会话完成」/ 摘要 | `turn:<sessionId>:<turn>` |
| `TURN_ENDED`，其它原因 | `TURN_ERROR` | 关 | 「会话异常结束」/ 错误或原因 | `turn:<sessionId>:<turn>` |

- 适配器只处理 `role=WORKER && taskId != null` 的会话；entry Worker 不投递。
- 不论是否投递，正常完成仍写 ResultPack。
- 策略检查 `moss.core.events` + kind；关时静默跳过并 debug 日志。
- 动作：`[{ id:"open", label:"打开会话", target:"session" }]`。

#### 时间 producer

- `MossWebControl` 的到期线程每 60 秒调用 `AttentionService.expire(principal, now)`。
- `expire` 找出 `OPEN && expiresAt <= now`，逐条 transition 到 `EXPIRED`，写审计。
- `list` / `get` 前做一次懒到期，避免调度延迟导致列表出现过期项。
- 本期不做 `notBefore` / 重复提醒。

#### 用户工具 / 插件：服务插件 + 自注册

用户自定义工具**不 import 文件，也不改全局 hook**。平台提供一个 `moss-attention` 服务插件，其他插件用 `inject: ['mossAttention']` 注入，拿到的就是标准 client。

服务插件（DSH service，和 `ctx.provide('mossWorkbench', …)` 同一个模式）：

```js
// web/src/moss-attention.mjs
export const name = 'moss-attention'

export function apply(ctx) {
  ctx.provide('mossAttention', createAttentionService(ctx))
}

function createAttentionService(ctx) {
  const base = process.env.MOSS_WEB_CONTROL_URL?.replace(/\/+$/, '')
  const token = process.env.MOSS_WEB_CONTROL_TOKEN
  const runtimeSessionId =
    process.env.MOSS_ATTENTION_SESSION_ID ?? process.env.MOSS_TOOL_GUARD_SESSION_ID

  async function call(method, path, body, signal) { /* fetch + Bearer + timeout */ }

  async function register({ producer, kinds }) {
    return call('POST', '/moss/web/attention/producers', { producer, kinds })
  }

  function forProducer(producer) {
    const emit = (envelope, signal) =>
      call('POST', '/moss/web/attention', {
        schemaVersion: 1,
        producer,
        ...envelope,
        refs: { sessionId: runtimeSessionId, ...(envelope.refs ?? {}) },
      }, signal)

    const transition = (id, to, reason, signal) =>
      call('POST', `/moss/web/attention/${encodeURIComponent(id)}/transition`,
        { to, by: producer, reason }, signal)

    async function withAttention(envelope, run, { signal, bestEffort = true } = {}) {
      let item
      try {
        item = await emit(envelope, signal)
      } catch (error) {
        if (!bestEffort) throw error
        ctx.logger?.warn?.(`moss-attention: emit failed: ${error?.message ?? error}`)
        return run(signal)
      }
      try {
        const result = await run(signal)
        await transition(item.attentionId, 'RESOLVED', 'completed').catch(() => {})
        return result
      } catch (error) {
        await transition(item.attentionId, 'CANCELLED', 'failed').catch(() => {})
        throw error
      }
    }

    return { producer, emit, transition, withAttention }
  }

  return { register, forProducer }
}
```

用户插件只 inject 服务，不 import 文件：

```js
export const name = 'acme-review'
export const inject = ['tools', 'mossAttention']

export function apply(ctx) {
  const service = ctx.get('mossAttention')

  void service.register({
    producer: 'acme.review',
    kinds: [{ kind: 'REVIEW', defaultEnabled: true, ttlSeconds: 604800 }],
  }).catch(error => {
    ctx.logger.warn(`acme-review: attention register failed: ${error?.message ?? error}`)
  })

  const attention = service.forProducer('acme.review')

  ctx.effect(() => ctx.tools.register({
    name: 'run_review',
    description: '评审一份材料；结果进入待处理。',
    parameters: { /* … */ },
    async execute(args, exec) {
      return attention.withAttention({
        kind: 'REVIEW',
        title: `评审：${args.subject}`,
        body: args.summary,
        refs: { sessionId: exec.agent.session.id },
        actions: [{ id: 'open', label: '去查看', target: 'session' }],
        dedupeKey: `review:${exec.agent.session.id}:${args.subject}`,
      }, signal => doReview(args, signal), { signal: exec.signal })
    },
  }))
}
```

- `inject: ['mossAttention']` 让 DSH 等 service 就绪；`ctx.get('mossAttention')` 拿到 client。没有相对路径 import，没有文件布局耦合。
- `register` 就是插件的 manifest：`producer` + `kinds` + `defaultEnabled` + `ttlSeconds`。它调用 `POST /moss/web/attention/producers`，把默认值写进当前 Principal 的策略；`ON CONFLICT DO NOTHING`，Principal 显式改过的策略不会被覆盖。
- 服务插件统一拥有 HTTP、token、超时、producer 注入、session 默认值和 best-effort 迁移；用户插件不重复实现。
- `withAttention` 在工具执行前投递，成功置 RESOLVED，异常置 CANCELLED；`bestEffort=true` 时 inbox 失败不阻塞工具，`false` 时失败关闭。
- `defaultEnabled` 由插件决定：确实需要用户处理的内置 / 专用插件可以声明 `true`；纯可选或噪音风险高的第三方插件建议 `false`，由 Principal 首次开启。

内置 producer 也走同一个 service：

- `moss-task-tools` inject `mossAttention`；只注册 `moss.approval/APPROVAL` 并供 `task_spawn` 投递；不再暴露 `attention_ask`，也不新增通用 `attention_emit`。
- `moss-attention-hooks` inject `mossAttention`；注册 `moss.tools/ASK_QUESTION`（`defaultEnabled:true`；工具返回、用户已回答后置 RESOLVED）；`ctx.on('tools/execute')` 里用 `forProducer('moss.tools')` 包装 `ask_user_question`。映射表在 hook 插件内部，不进入全局配置。
- `moss-attention-approvals` inject `mossAttention`；注册 `moss.tools/TOOL_APPROVAL`（`defaultEnabled:true`）；监听 `approval/request`，`task_spawn` 跳过后投递，原生结果决定 RESOLVED / CANCELLED。

服务插件按 `install-profile.mjs` / `cordis.patch.yml` 的插件列表安装，排在消费者之前；`inject` 负责依赖顺序。

#### 用户 / 外部 producer

- 任何持有 Host Control token 的调用方按 §3.1 投递；策略未开启则 403。
- 用户插件推荐用 `mossAttention` 服务；也可以直接实现同一 HTTP 契约。
- `producer` 是审计与策略标签，不是认证边界；插件安装即信任。需要插件级凭据时另开版本。

### 3.9 消费面

`moss-workbench-client` 的 `AttentionPage`：

- 数据来自 `GET /moss/web/attention?state=OPEN`；计数 = OPEN 数。
- 主操作 = `actions[0]`；`target` 映射：
  - `main` → 打开主会话
  - `session` → 打开 `refs.sessionId`
  - `task` → 打开 `refs.taskId`
- 没有 actions：有 session 显示「打开会话」，有 task 显示「打开项目」，否则无主操作。
- `dismissible=true` 显示「标记已处理」，调用 `POST /{id}/transition {to:"RESOLVED", by:"user"}`。
- `body` 有就显示。
- 未知 producer / kind 通用渲染，不隐藏。
- resolve 失败行内提示，事项保留。
- 不显示 producer / kind 标签；它们只进审计。

`moss-task-tools.attention_list` 返回同一事项视图，供 agent 读取。

### 3.10 Task API

| 方法 | 路径 | 入参 | 出参 | 主要错误 |
|---|---|---|---|---|
| GET | `/moss/web/tasks?archived=all\|hide\|only` | 默认 `all`；`task_list` 默认 `hide` | `{tasks:[taskView]}` | `E_ARCHIVED_FILTER` 400 |
| POST | `/moss/web/tasks` | `{title, goal?, acceptance?, actorSessionId?}` | 201 `taskView` | `E_TITLE_REQUIRED` 400；`E_NOT_MAIN_SESSION` 403 |
| GET | `/moss/web/tasks/{id}` | — | `taskView + sessions + results` | `E_TASK_NOT_FOUND` 404 |
| PATCH | `/moss/web/tasks/{id}` | `{title?, goal?, acceptance?, archived?, actorSessionId?}` | 200 `taskView` | `E_TASK_ARCHIVED` 409；`E_TASK_FIELD` 400 |
| POST | `/moss/web/task/session` | `{taskId, sessionId, cwd}` | 200 `sessionView` | `E_TASK_ARCHIVED` 409 |
| POST | `/moss/web/task/reserve` | `{taskId, sessionId, parentSessionId, label}` | 200 `sessionView` | `E_TASK_ARCHIVED` 409 |

`taskView`：

```json
{
  "taskId": "t_01...",
  "title": "渠道复盘",
  "goal": "找出 10 月渠道掉量的原因",
  "acceptance": "对比表 + 3 条判断 + 来源链接",
  "archived": false,
  "relativePath": "tasks/t_01...",
  "cwd": "/…/workspace/tasks/t_01...",
  "createdAt": "…",
  "updatedAt": "…",
  "archivedAt": null
}
```

- `archived` 由 `archivedAt != null` 派生；PATCH 只接受布尔值。
- PATCH 收到 `status` → 400 `E_TASK_FIELD`。
- 归档后内容只读；取消归档后可编辑。
- 归档时取消该 Task 的所有 OPEN 事项（`AttentionService.cancelForTask`，`by=system:archive`），写 `ATTENTION_CANCELLED` 与 `TASK_UPDATED`。
- 列表默认返回全部，Workbench 客户端自己筛选；`task_list` 工具默认 `hide`。

工具面（`web/src/moss-task-tools.mjs`）：

| 工具 | 变化 |
|---|---|
| `task_create` | 不变 |
| `task_update` | 删除 `status`；增加 `archived: boolean` |
| `task_list` | 删除 `status`；增加 `archived: hide\|only\|all`，默认 `hide` |
| `task_get` | 输出 `archived` 替代 `status` |
| `task_spawn` | 只检查未归档；错误 `E_TASK_ARCHIVED` |
| `taskSummary` / `TASK_OUTPUT` | `status` 字段替换为 `archived` |
| `attention_ask` | 不提供；agent 只通过原生提问、`task_spawn` 和审批桥接产生事项，没有通用 `attention_emit` |
| `attention_list` | 输出新的信封字段（producer / actions / dismissible / expiresAt） |

`web/src/moss-runtime-plugin.mjs` 的 `updateTask` 透传 `archived`，不再透传 `status`。

`web/src/moss-workbench-client/client.js` 的项目部分：

- `task.status` 全部改为 `task.archived`；`isCreatableStatus` / `statusErrorCode` 删除。
- 项目行 `creatable = !task.archived && snapshot.mainSessionId !== null`。
- `updateTask(..., { archived: true|false })`。
- 项目详情的归档判断、错误文案去掉 DONE / WAITING。

### 3.11 审计事件

`SessionEventType` 增加 `ATTENTION_CANCELLED`、`ATTENTION_EXPIRED`、`ATTENTION_POLICY_UPDATED`、`ATTENTION_PRODUCER_REGISTERED`；`ATTENTION_CREATED` / `ATTENTION_RESOLVED` 保留。

| 事件 | payload |
|---|---|
| `ATTENTION_CREATED` | `{attentionId, producer, kind}` |
| `ATTENTION_RESOLVED` | `{attentionId, producer, kind, by, reason?}` |
| `ATTENTION_CANCELLED` | `{attentionId, producer, kind, by, reason?}` |
| `ATTENTION_EXPIRED` | `{attentionId, producer, kind}` |
| `ATTENTION_POLICY_UPDATED` | `{producer, kind, enabled, ttlSeconds}` |
| `ATTENTION_PRODUCER_REGISTERED` | `{producer, kinds}` |
| `TASK_CREATED` / `TASK_UPDATED` | `taskView`（无 status，含 archived） |
| `RESULT_READY` | 不变 |

事件流：有 `sessionId` 用会话流；否则 `task-<taskId>`；否则 `principal-<principalId>`。

## 4. 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | inbox 领域、端口、服务、策略服务、V8 迁移、Control API | A1–A5、A11 后端契约；迁移在空库与有数据副本上跑通 |
| 2 | `moss-attention` 服务插件、`moss-attention-hooks`、`moss-attention-approvals`、审批 / 提问 / 事件 / 时间 producer、Task 去状态 | A6–A10、A14–A15 契约与预发用例 |
| 3 | Web 通用待处理页、项目去状态、测试与审计 | A12–A13；`mvn verify`、`check_docs.py`、code-audit |

策略配置界面不在 v16；策略 API 在期 1。

## 5. 原开放问题（已定案）

1. **Q1 ACKED / 未读**：只做四个生命周期状态；未读计数留到后续。
2. **Q2 策略 UI**：本期只提供策略 API。
3. **Q3 原生 SubAgent**：保持禁用，留待后续交付单元。
4. **Q4 producer 凭据**：共享 Host token，`producer` 只做审计与策略。
5. **Q5 去重**：`dedupeKey` 只在 OPEN 内唯一。
6. **Q6 归档**：归档项目取消所有 OPEN 事项。
7. **Q7 默认 TTL**：默认不过期；只有显式 `expiresAt` 或策略 `ttlSeconds` 才过期。
8. **Q8 重复 transition**：已不是 OPEN 时返回 409。
