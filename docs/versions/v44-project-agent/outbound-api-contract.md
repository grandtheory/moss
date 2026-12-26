# v44 · Project Agent 出站 API 契约

> 状态：**已确认定稿（2026-12-26，所有者确认）；实现与测试的权威线上契约**。本文件是 Project Agent 对外暴露的完整 API 设计：L0/L1 可配置实例资料、L2 标准 help/catalog 协议、L3 实现接口（command/result/event 与 14 个 operation schema）、错误与 `sourceRef` 策略。配套需求：[PRD](prd.md)；技术设计：[technical-design.md](technical-design.md)；测试方案：[test-plan.md](test-plan.md)；边界决策：[ADR 0047](../../decisions/0047-project-agent-instance-boundary.md)。
>
> 协议依据：[v43 L0–L2 发现协议技术设计](../v43-agent-discovery/technical-design.md) · [v42 Gateway 接入协议 v1](../v42-agent-network-service/gateway-protocol.md) · ADR [0044](../../decisions/0044-network-routing-vs-endpoint-authorization.md) / [0045](../../decisions/0045-gateway-contract-and-async-command-semantics.md) / [0046](../../decisions/0046-agent-discovery-protocol.md) · [P1 详细设计](../../architecture/agent-collaboration/p1-detailed-design.html)

## 0. 定位与边界

Project Agent 是**实例侧**业务 Agent：只主动出站连接 Agent Network Gateway，不开放公网/局域网入站端口，不直接访问网络层数据库。它复用 `core` 的 `Task`（项目）、`Session`（会话）、`Attention`（待办）、`Turn`/`SessionEvent` 与 DSH runtime，把业务能力适配为 v43/v42 的通用协议。

本契约只规定 Project Agent 的**线上行为**，层次命名按所有者口径统一：

- **L0 / L1 · 实例资料（可配置）**：同一套 Project Agent 架构可部署为服务不同项目的实例；每个实例通过配置声明自己的 `description`（L0 一句话：用来做什么项目/用途）与 `instructions`（L1 详细说明：项目上下文、约定与用法），经 WSS `hello` 上报，由网络层目录投影。L0/L1 不做协议扩展。
- **L2 · 标准 help 协议**：网络层与任意 Agent 通用的 `catalog.request`/`catalog.response` 与 HTTP `/help`；Project Agent 只负责响应 catalog 内容并按顶层 `sourceRef` 过滤可见 operation。L2 是标准协议，不绑定具体项目。
- **L3 · L2 所声明 operation 的实现接口**：`command` / `ack` / `result` / `event` 帧语义与 §4 的 14 个 operation 输入输出、错误码、幂等、事件流；L3 实现 L2 help 中声明的 interface，不另造一套发现/描述协议。
- **不改变** v42/v43 线协议：不新增帧类型，不新增请求字段，不改网络层语义；不实现发现/目录过滤（`listed` 由管理面控制）。

不在本契约内：Main Agent/UI 聚合、跨 Principal Grant/委托/共享、A2A/MCP/ACP、节点发现、多实例编排/部署、审批策略新模型、逐 token 流式输出（DSH JSONL 仍是会话正文真相）。

## 1. 身份、运行配置与连接

### 1.1 实例身份

| 项 | 值/规则 |
|---|---|
| `agentType` | 固定 `moss.project-agent` |
| `agentId` | 实例独立 ID，由管理面注册/配置提供；必须与实例凭据绑定的 `agentId` 一致，≤128 字符 |
| `runtimeRef` | 可选，默认 `project-agent:<hostname>`；不透明 |
| `displayName` | 可配置，默认 `Project Agent · <principalId>` |
| `protocolVersion` | 固定 `v1` |
| `catalogVersion` | 固定 `v1`；operation catalog 发生不兼容变更时递增 |
| `listed` | 仅管理面 `POST /api/v1/admin/instances/{agentId}/listed` 控制；`hello` 不改 `listed` |
| `capabilitySummary` | 见 §1.2 |
| `metadata` | 固定 `{"packageVersion": "0.1.0", "domains": "project,session,todo"}`；不配置扩展键；禁止放密钥/凭据/用户数据 |

**运行配置（逻辑字段，env/配置文件具体命名由技术设计定）**

- 必填：`agentId`、实例凭据（由管理面签发，经环境变量或 600 权限的受保护文件注入，公开仓库不含任何密钥）、Gateway WSS 地址（`wss://<agent-network-host>/ws/agent-gateway`；不接受 userinfo/query/fragment，非回环地址必须 wss）。
- 必填：实例归属的 `tenantId`、`principalId`、`workspaceId`，数据目录/PostgreSQL 连接，DSH profile 与模型 Provider 配置（复用现有 Moss 配置方式）。
- 必填：实例 L0/L1 资料 `description`（一句话声明本实例服务什么项目/用途）与 `instructions`（该项目的详细说明），必须满足 §1.3 约束；没有代码内置的通用项目默认值。
- 可选：`displayName`、`runtimeRef`、`allowedSourceRefs`（见 §7）、`defaultOperations`（见 §7）；不提供自定义 `metadata` 配置。

实例只读写配置指定的 `Principal` / `Workspace` 范围内的数据；所有查询/写入都复核归属，跨 Principal 的 ID 视为不存在（不泄露存在性）。

### 1.2 `hello` 帧

```json
{
  "v": 1,
  "type": "hello",
  "agentId": "agent-project-alice",
  "agentType": "moss.project-agent",
  "runtimeRef": "project-agent:mac-alice-01",
  "displayName": "GrandTheory 项目代理 · alice",
  "description": "GrandTheory 项目协作代理：管理 GT 需求、项目会话与待办，并驱动 DSH 执行。",
  "instructions": "…该项目的 Markdown 说明，见 §1.3…",
  "protocolVersion": "v1",
  "catalogVersion": "v1",
  "capabilities": {
    "domains": "project,session,todo",
    "project": true,
    "session": true,
    "todo": true,
    "streaming": true,
    "operations": [
      "project.list", "project.get", "project.create",
      "session.list", "session.get", "session.create",
      "session.message.append", "session.rename", "session.markRead",
      "session.cancel", "session.events.subscribe",
      "todo.list", "todo.create", "todo.update"
    ]
  },
  "capabilitySummary": {
    "domains": "project,session,todo",
    "project": true,
    "session": true,
    "todo": true,
    "streaming": true,
    "operations": [
      "project.list", "project.get", "project.create",
      "session.list", "session.get", "session.create",
      "session.message.append", "session.rename", "session.markRead",
      "session.cancel", "session.events.subscribe",
      "todo.list", "todo.create", "todo.update"
    ]
  },
  "metadata": { "packageVersion": "0.1.0", "domains": "project,session,todo" }
}
```

- `capabilitySummary` 供 L0 `?capability=` 过滤：顶层 key `project`/`session`/`todo`/`streaming` 均有布尔标量；`operations` 列出当前完整 catalog（不受调用方 `sourceRef` 过滤；过滤只发生在 `catalog.response`）。
- **v43 网络层兼容**：网络层把 `hello.capabilities` 映射进 `AgentInstance.capabilitySummary`（不读 `hello.capabilitySummary`），因此 Project Agent 在 `hello` 同时发送同一份摘要到 `capabilities` 与 `capabilitySummary`；两字段内容保持一致。
- `description`、`instructions` 由实例配置提供、必须非空（用于声明本实例服务什么项目/用途）；空白字符串不被接受（启动校验失败，不发送不完整 `hello`）。`hello` 重发时沿用 v43 规则：字段缺失/空不覆盖既有值；这里始终携带非空值。
- 连接后遵循 `hello.ack` 的 `heartbeatIntervalMs`/`heartbeatTimeoutMs`，周期发 `heartbeat`；15s/45s 默认值由 Gateway 下发。
- 同一 `agentId` 重连由 Gateway 替换旧连接并递增 `epoch`。Project Agent 行为：收到 `4401 REVOKED`、`4400 UNSUPPORTED_PROTOCOL` 或 `4409 SUPERSEDED` 停止自动重连并记录告警（`4409` 表示已有新连接取代本连接，自动重连会造成重复实例互相抢占/epoch 抖动）；收到 `4408`/`1013`/`1011` 或网络断开时按指数退避（如 1s→2s→…→30s，带抖动）重连并重新 `hello`；发出 `hello` 后握手超时（默认 10s）同样断开重连；重连后丢弃旧 `connectionId/epoch` 的待发送/迟到帧。
- 不发送管理面请求、不自行改 `listed`、不实现节点发现/注册。

### 1.3 L0/L1 资料（实例配置化）

L0/L1 是**配置驱动的实例资料**：同一套 Project Agent 代码可用于多个项目/用途，差别通过实例配置声明，而不是写死在代码里。每个实例必须提供：

- **`description`（L0）**：一句话，≤1024 Unicode code point，必须明确本实例用于什么项目/用途。示例：
  - `GrandTheory 项目协作代理：管理 GT 需求、项目会话与待办，并驱动 DSH 执行。`
  - `Moss 开发协作代理：管理 Moss 仓库任务、会话与待办，并驱动 DSH 执行。`
- **`instructions`（L1）**：Markdown，非空，UTF-8 ≤32 KiB；描述该项目的上下文、约定、操作流程与约束。除项目专属内容外，必须覆盖以下通用要点（模板示例，不是代码内置默认值）：

```markdown
# Moss Project Agent（moss.project-agent）

本实例管理一个 Principal/Workspace 下的项目、会话与待办，并可驱动 DSH 执行会话轮次。
数据归本实例所有；本实例不是任务调度器，也不跨 Principal 访问数据。

## 渐进发现
1. L0 `GET /api/v1/agents?agentType=moss.project-agent`：看一句话描述与健康。
2. L1 `GET /api/v1/agents/{agentId}`：读本说明（instructions）。
3. L2 `GET /api/v1/agents/{agentId}/help`：看当前 `sourceRef` 可见的 operation 清单；
   带 `?operation=<name>` 获取单个操作的完整输入/输出 schema、错误码与示例。

## 调用方式
- 通过 Agent Network `POST /api/v1/agents/{agentId}/commands` 或 WSS `command` 提交
  `{operation, args, correlationId?, idempotencyKey?, deadlineAt?}`。
- 同步操作在 `result.result` 返回 `{accepted:true, result:<payload>, correlationId?}`。
- `session.message.append` 与 `session.cancel` 是异步受理：先返回 `{accepted:true, turnId?}`，
  之后的进度与终态通过会话事件流交付；`turn.ended` 为轮次终态。
- 事件流：先调用 `session.events.subscribe` 取得 `streamId` 与 `latestSequence`，
  再连接网络 SSE `/api/v1/agents/{agentId}/streams/{streamId}/events?sinceSeq=<seq>`；
  事件按 `sequence` 严格递增，断线后用最后收到的 `sequence` 作为 `sinceSeq` 续传。
- 所有 ID 都是不透明字符串；分页用 `{items, nextCursor}`，`nextCursor` 不透明。

## 领域映射
- `project.*` ↔ Moss Task（项目文件夹，不是执行单元）；`relativePath` 固定为 `tasks/<projectId>`。
- `session.*` ↔ Moss Session；会话挂在项目下，父会话为该 Principal 的 MAIN 会话。
- `todo.*` ↔ Attention 中 producer=`moss.project-agent`、kind=`TODO` 的事项；
  不读取/修改其他 producer 的 Attention 事项。

## 身份与可见性
- 本实例只信任网络层注入的顶层 `sourceRef`；`headers`/`args` 中自报的来源一律忽略。
- 你能看到和调用的操作由本实例的 `sourceRef` 策略决定：help 只列出可见操作；
  未授权的操作即使知道名字也会返回 `E_FORBIDDEN`。
- 不要传 Principal/租户/工作区参数；实例只操作自身配置的归属范围。

## 错误与重试
- 错误统一为 `{code, message, retryable, details?}`；`retryable=true` 才可在退避后重试。
- 非幂等创建操作重试时请携带同一个 `idempotencyKey`；
  `session.message.append` 必须为同一消息重试复用同一个 `requestId`。
- 未知 operation 返回 `E_UNSUPPORTED`；资源不存在返回 `E_*_NOT_FOUND`；
  状态冲突返回 `E_CONFLICT` 或具体状态错误（如 `E_SESSION_ENDED`/`E_SESSION_BUSY`）。
```

- L0 列表由网络层返回 `description` 且不返回 `instructions`；L1 单查由网络层返回两者。配置在实例启动时校验并生效（缺省/空白/超限启动失败）；修改 L0/L1 配置后需重启实例并重新 `hello` 更新目录摘要。

## 2. L2 · 标准 Help / Catalog 协议

### 2.1 `catalog.request` → `catalog.response`

- 请求：v43 网络层发送 `{v:1, type:"catalog.request", requestId, connectionId, epoch, sourceRef?}`。
- 目标侧只读顶层 `sourceRef`（缺失视为未知来源），按 §7 计算可见集合；忽略任何 `headers`/自报字段。
- 响应：成功必须返回完整 `OperationDescriptor[]`（未按网络层摘要投影），顺序固定为 §4 目录顺序，且只含当前 `sourceRef` 可见的操作：

```json
{
  "v": 1,
  "type": "catalog.response",
  "requestId": "catalog-8f2c...",
  "connectionId": "conn-1",
  "epoch": 3,
  "operations": [ { "name": "project.list", "version": "v1", "...": "…" } ]
}
```

- 可见集合可为空：返回 `"operations": []`，不返回 `error`。
- 无法提供 catalog（关闭中、catalog 未加载）返回：

```json
{ "v": 1, "type": "catalog.response", "requestId": "...", "connectionId": "...", "epoch": 3,
  "error": { "code": "E_UNAVAILABLE", "message": "operation catalog unavailable" } }
```

  网络层按 v43 将其映射为 HTTP 422 `E_UNSUPPORTED`；Project Agent 正常运行时必须 100ms 级返回，不触发网络层 5s 超时。
- `catalog.response` 不产生业务副作用、不审计（help 访问的审计策略按实例配置，默认只在 debug 日志记录 sourceRef + 可见操作数，不记录 token/headers）。
- 每个 operation 描述符字段遵循 v43：`name`、`version`（`v1`）、`description`、`inputSchema`、`outputSchema`、`sideEffect`（`READ`/`WRITE`/`EXECUTE`）、`requiredActions`、`idempotent`、`timeoutMs`、`errors`、`examples`（JSON 编码的 args 示例字符串数组）、`metadata`。
- `inputSchema`/`outputSchema` 使用 JSON Schema 子集：`type`、`properties`、`required`、`additionalProperties:false`、`enum`、`minLength`/`maxLength`、`minimum`/`maximum`、`items`、`oneOf`；网络层不解释内容。
- `requiredActions` 使用 P1 标签（`project:read`、`session:control` 等），仅作调用方/未来 Grant 的声明；v44 的实际执行授权由 §7 可见集合统一判定。

### 2.2 网络层 HTTP `/help` 的最终形态

沿用 v43：`GET /api/v1/agents/{agentId}/help` 返回 `OperationSummary[]`；`?operation=<name>` 返回单个完整 `OperationDescriptor`（不可见/不存在均为 404 `E_NOT_FOUND`）。Project Agent 不单独实现 HTTP help 端点。

## 3. L3 · 实现接口的命令/结果框架（command / ack / result / event）

### 3.1 收到的 `command` 帧

```json
{
  "v": 1, "type": "command",
  "commandId": "cmd-...", "correlationId": "req-1", "idempotencyKey": "idem-1",
  "sourceRef": "main-agent:alice", "sourceAgentId": "agent-main-alice",
  "targetAgentId": "agent-project-alice",
  "operation": "session.message.append",
  "args": { "sessionId": "s_...", "message": "你好", "requestId": "req-1" },
  "headers": {},
  "deadlineAt": "2026-12-26T10:01:00Z",
  "connectionId": "conn-...", "epoch": 3
}
```

处理前置校验：

1. 必须具备 `commandId`、`connectionId`、`epoch`、`operation`、`args`（JSON object）；缺失/类型错 → 发送 `error` 帧 `E_VALIDATION`，不执行、不 ack。`commandId`/`correlationId` 还须 ≤256 字符，超限同样返回 `E_VALIDATION`（错误帧回显未超限的字段）；`hello.ack` 的 `connectionId` 须非空且 ≤256 字符，否则实例按非法握手断开重连。
2. `connectionId`/`epoch` 必须等于当前连接；否则发送 `error` 帧 `E_CONFLICT`，不执行。
3. `headers` 中任何自报身份字段（`sourceRef`/`sourceAgentId`/`from*`/`principalId` 等）一律忽略；策略只读帧顶层 `sourceRef`。`args` 按各 operation 的严格 schema（`additionalProperties:false`）校验，额外字段（包括自报身份字段）返回 `E_VALIDATION`；`payload` 仅作为数据保存，不参与身份与策略判定。
4. 同一 `commandId` 重复投递：先做 `operation`/`sourceRef` 策略检查；已终态且原条目 `(operation, sourceRef)` 一致则原样重发同一 `result`；不一致返回 `E_CONFLICT`（策略不可见时返回 `E_FORBIDDEN`），不返回其他来源结果；执行中且同来源同 operation 则重发 `ack(accepted:true)`，不重复执行；未知则正常处理。
5. `operation` 不在 catalog → ack `accepted:true` 后发送 `result` 错误 `E_UNSUPPORTED`。
6. `operation` 可见性不在当前 `sourceRef` 的可见集合 → ack `accepted:true` 后发送 `result` 错误 `E_FORBIDDEN`。
7. `deadlineAt` 已过期 → 不执行副作用，ack `accepted:true` 后发送 `result` 错误 `E_TIMEOUT`（`retryable:true`）。实现顺序为 operation 策略检查 → `deadlineAt` 检查 → operation 内 `args`/资源校验，因此过期且 args 同时非法时优先返回 `E_TIMEOUT`。

### 3.2 `ack`

- 除上述帧级错误外，Project Agent 对首次处理的命令及执行中重复投递先发 `ack {accepted:true}`，再执行并发送 `result`；已终态 `commandId` 命中缓存时直接重发原 `result`（不再 ack，见 §3.1 #4）。
- 不依赖 `ack accepted:false` 表达业务错误（网络层会归一为 `E_REJECTED` 且丢失具体错误码）；业务失败统一走 `result` 的 `error`。
- `ack` 携带 `commandId`、`connectionId`、`epoch`。

### 3.3 `result` 成功/异步受理信封

同步成功：

```json
{
  "v": 1, "type": "result",
  "commandId": "cmd-...", "correlationId": "req-1",
  "connectionId": "conn-...", "epoch": 3,
  "result": {
    "accepted": true,
    "result": { "projectId": "t_...", "title": "示例项目", "...": "…" },
    "correlationId": "req-1"
  }
}
```

- `correlationId`：有则原样回显；没有则省略。
- 异步受理（`session.message.append` / `session.cancel`）：`result.result` 为 `{accepted:true, ...}`（见 §4），终态与后续数据通过事件流交付。
- 成功响应不带顶层 `error`。

### 3.4 `result` 失败信封

网络层可靠解析的 `result.error` 只有 `{code, message}`；为把 P1 的 `retryable`/`details` 完整交给调用方，失败时同时发送顶层 `error`（驱动网络层命令状态为 FAILED）和 `result` 内的结构化错误（网络层原样保留并转发 `result`）：

```json
{
  "v": 1, "type": "result",
  "commandId": "cmd-...", "correlationId": "req-1",
  "connectionId": "conn-...", "epoch": 3,
  "error": { "code": "E_SESSION_BUSY", "message": "session 已有在途轮次" },
  "result": {
    "accepted": false,
    "error": {
      "code": "E_SESSION_BUSY",
      "message": "session 已有在途轮次",
      "retryable": true,
      "details": { "sessionId": "s_...", "activeTurnId": "turn_..." }
    },
    "correlationId": "req-1"
  }
}
```

- HTTP `CommandOutcome` 侧：`status=FAILED`，`errorCode=E_SESSION_BUSY`，`errorMessage=…`，`result` 为上面的结构化错误对象。
- 所有失败都使用 §6 稳定错误码；`details` 只放可公开诊断字段（资源 ID、字段名、当前状态、约束值），不放内部堆栈、模型密钥、文件绝对路径或用户敏感内容。

### 3.5 幂等与并发

- **Gateway 幂等**：`idempotencyKey` 由网络层按 `(sourceRef, targetAgentId, idempotencyKey)` 去重并重放首个结果；Project Agent 遵循同一语义，不重复执行。
- **命令重投**：目标侧按 `commandId` 保留最近结果（至少最近 1024 条或 10 分钟）；同 `(operation, sourceRef)` 重复投递返回同一结果，不同来源/operation 按 §3.1 冲突处理。
- **操作级幂等**：
  - `session.message.append`：`(sessionId, requestId)` 为幂等键；相同 `requestId` + 相同 `message` 返回同一 `turnId`/`messageId`，不启动第二个轮次；相同 `requestId` + 不同 `message` 返回 `E_CONFLICT`。幂等记录必须持久化（至少跨实例重启；实现复用现有 append-only `session_events` 或等价存储，新增业务表不在本版范围）。
  - `session.rename`：目标标题已一致时无副作用、不重复发事件，返回当前视图。
  - `session.markRead`：游标只增不减；不超过当前已读游标时不写、不发事件。
  - `session.cancel`：无在途轮次时返回 `cancelled:false`，不报错。
  - `todo.create`：同一 `(producer=moss.project-agent, kind=TODO, dedupeKey)` 的 OPEN 事项由核心 `AttentionService` 去重，返回已有事项。
  - 其他创建类操作（`project.create`、`session.create`）无操作级幂等键，依赖网络层 `idempotencyKey`；调用方重试应带同一个 `idempotencyKey`。
- **并发**：同一 session 同时只允许一个在途轮次；已有时返回 `E_SESSION_BUSY`（`retryable:true`），不排队。不同 session 可并行；同一 session 的 `markRead`/`rename`/`cancel` 与轮次执行不互斥，均以核心存储为准。

## 4. Operation Catalog（14 个）

> 计数说明：P1 表列出的 14 个 `project.*` / `session.*` / `todo.*` operation 即完整 catalog；`agent.describe` / `agent.help` 分别由 L1/L2 协议提供，不作为 operation 重复计入（PRD 草稿中的“15 个”为计数笔误，确认后同步修正为 14）。

### 4.1 公共视图与分页

**ProjectView**（映射 `core.domain.Task`）

```json
{
  "projectId": "t_...",
  "title": "登录问题排查",
  "description": "可选",
  "instructions": "可选",
  "relativePath": "tasks/t_...",
  "archived": false,
  "createdAt": "2026-12-26T10:00:00Z",
  "updatedAt": "2026-12-26T10:00:00Z",
  "archivedAt": null,
  "nodeId": "server"
}
```

- `description`/`instructions` 可为 `null`；`title` 非空 ≤200 code point；`relativePath` 总是 `tasks/<projectId>`（不接受调用方指定 `projectDir`）。
- `archivedAt` 可空；`archived = archivedAt != null`。

**SessionView**（映射 `core.domain.Session` + 会话标题/已读状态）

```json
{
  "sessionId": "s_...",
  "projectId": "t_...",
  "parentSessionId": "s_main...",
  "role": "WORKER",
  "status": "ACTIVE",
  "title": "排查登录回归",
  "subagentLabel": null,
  "nodeId": "server",
  "resumable": true,
  "running": false,
  "lastActiveAt": "2026-12-26T10:00:00Z",
  "lastEventSequence": 42,
  "lastReadSequence": 40,
  "unread": true,
  "lastTurn": {
    "turnId": "turn_...",
    "status": "FINISHED",
    "finalTextPreview": "已定位原因…",
    "error": null,
    "endedAt": "2026-12-26T10:00:30Z"
  }
}
```

- `projectId`/`parentSessionId`/`title`/`subagentLabel`/`lastTurn` 可为 `null`；MAIN 会话的 `projectId` 为 `null`、`role="MAIN"`。
- `role`: `MAIN|WORKER`；`status`: `ACTIVE|IDLE|DORMANT|ENDED`；`resumable = status != ENDED`。
- `running`: 该会话当前是否有 Project Agent 受理的在途轮次。
- `lastEventSequence`: 该会话事件流最新 `sequence`（无事件为 `0`）；`lastReadSequence`: 已读游标（初始 `0`）；`unread = 最近一条非 session.read 事件的 sequence > lastReadSequence`（没有非 read 事件时为 `false`；`session.read` 是已读游标自身的簿记事件，不把会话重新标成未读）。
- `lastTurn`: 由最近一条 `turn.ended` 投影，无则为 `null`；`finalTextPreview` 截断到 ≤500 code point；`status` 取 `FINISHED|STOPPED|FAILED|ABORTED|INTERRUPTED`。
- `title` 是 Project Agent API 维护的会话标题（`session.create` 可设、`session.rename` 可改，跨重启持久）；未设置时为 `null`。

**TodoView**（映射 `core.domain.AttentionItem`，仅 `producer=moss.project-agent`、`kind=TODO`）

```json
{
  "todoId": "att_...",
  "projectId": "t_...",
  "sessionId": "s_...",
  "producer": "moss.project-agent",
  "kind": "TODO",
  "state": "OPEN",
  "title": "确认发布范围",
  "body": "请确认是否包含 staging",
  "payload": { "release": "v44" },
  "actions": [ { "id": "open", "label": "打开会话", "target": "session" } ],
  "dismissible": true,
  "dedupeKey": "release-scope-v44",
  "expiresAt": null,
  "createdAt": "2026-12-26T10:00:00Z",
  "updatedAt": "2026-12-26T10:00:00Z",
  "resolvedAt": null,
  "resolvedBy": null,
  "assignmentId": null
}
```

- `projectId`/`sessionId`/`body`/`payload`/`dedupeKey`/`expiresAt`/`resolvedAt`/`resolvedBy`/`assignmentId` 可为 `null`。
- `state`: `OPEN|RESOLVED|EXPIRED|CANCELLED`；`producer`/`kind` 固定；`payload`/`actions` 为解析后的 JSON 值（`payload` 默认 `null`，`actions` 默认 `[]`）。
- 领域上限沿用 `AttentionItem`/`AttentionEnvelope`：`title` ≤200 字符、`body` ≤4000 字符、`dedupeKey` ≤200 字符、`payload` JSON 对象 ≤64 键且 UTF-8 ≤16 KiB、`actions` JSON 数组 ≤16 项且 UTF-8 ≤8 KiB。

**分页约定**

- 列表输出统一 `{ "items": [...], "nextCursor": string | null }`。
- `cursor` 不透明，由上一页 `nextCursor` 返回；游标绑定 operation 与归一化过滤条件（`archived`/`projectId`/`state`/`sessionId`），无效/跨 operation/跨过滤条件游标 → `E_VALIDATION`。
- `limit` 整数，默认 `20`，范围 `1..100`；越界/非整数 → `E_VALIDATION`。
- 排序稳定（见各 operation）；数据变化时游标不保证对应项仍存在，但不会重复返回同一项。

### 4.2 operation 清单总表

| # | operation | sideEffect | requiredActions | 形态 | idempotent | timeoutMs | 主要错误 |
|---|---|---|---|---|---|---|---|
| 1 | `project.list` | READ | `project:read` | sync | true | 5000 | `E_VALIDATION` `E_FORBIDDEN` `E_INTERNAL` |
| 2 | `project.get` | READ | `project:read` | sync | true | 5000 | `E_VALIDATION` `E_PROJECT_NOT_FOUND` `E_FORBIDDEN` |
| 3 | `project.create` | WRITE | `project:create` | sync | false | 10000 | `E_VALIDATION` `E_FORBIDDEN` `E_INTERNAL` |
| 4 | `session.list` | READ | `session:read` | sync | true | 5000 | `E_VALIDATION` `E_PROJECT_NOT_FOUND` `E_FORBIDDEN` |
| 5 | `session.get` | READ | `session:read` | sync | true | 5000 | `E_VALIDATION` `E_SESSION_NOT_FOUND` `E_FORBIDDEN` |
| 6 | `session.create` | WRITE | `session:create` | sync | false | 10000 | `E_VALIDATION` `E_PROJECT_NOT_FOUND` `E_PROJECT_ARCHIVED` `E_FORBIDDEN` |
| 7 | `session.message.append` | EXECUTE | `session:message` | async | true | 15000 | `E_VALIDATION` `E_SESSION_NOT_FOUND` `E_PROJECT_NOT_FOUND` `E_SESSION_ENDED` `E_SESSION_BUSY` `E_PROJECT_ARCHIVED` `E_UNAVAILABLE` `E_CONFLICT` `E_FORBIDDEN` |
| 8 | `session.rename` | WRITE | `session:control` | sync | true | 5000 | `E_VALIDATION` `E_SESSION_NOT_FOUND` `E_FORBIDDEN` |
| 9 | `session.markRead` | WRITE | `session:read` | sync | true | 5000 | `E_VALIDATION` `E_SESSION_NOT_FOUND` `E_FORBIDDEN` |
| 10 | `session.cancel` | EXECUTE | `session:control` | async | true | 15000 | `E_VALIDATION` `E_SESSION_NOT_FOUND` `E_UNAVAILABLE` `E_FORBIDDEN` |
| 11 | `session.events.subscribe` | READ | `session:observe` | sync（返回流描述） | true | 5000 | `E_VALIDATION` `E_SESSION_NOT_FOUND` `E_FORBIDDEN` |
| 12 | `todo.list` | READ | `todo:read` | sync | true | 5000 | `E_VALIDATION` `E_PROJECT_NOT_FOUND` `E_SESSION_NOT_FOUND` `E_FORBIDDEN` |
| 13 | `todo.create` | WRITE | `todo:create` | sync | false | 10000 | `E_VALIDATION` `E_PROJECT_NOT_FOUND` `E_SESSION_NOT_FOUND` `E_FORBIDDEN` `E_INTERNAL` |
| 14 | `todo.update` | WRITE | `todo:update` | sync | false | 10000 | `E_VALIDATION` `E_TODO_NOT_FOUND` `E_TODO_NOT_OPEN` `E_FORBIDDEN` |

所有 operation 的 `version` 均为 `v1`；`idempotent` 按 v43 要求为布尔值（不写幂等键名）：`session.message.append=true` 的幂等语义是 `(sessionId, requestId)`，`todo.create=false` 的重复去重语义由 `dedupeKey` 在 OPEN 作用域内完成（不视为 operation 幂等描述符）。除列出的错误外，统一可能返回 `E_FORBIDDEN`（策略隐藏）、`E_UNAVAILABLE`（运行时/存储暂不可用）、`E_TIMEOUT`（deadline 到期）和 `E_INTERNAL`（未预期错误）；完整 result 帧超过 256KiB 时返回 `E_VALIDATION`（提示减小 `limit` 或过滤条件）。`metadata` 至少包含 `{"domain":"project"|"session"|"todo","async":true|false}`；`examples` 提供合法 `args` JSON 字符串。

### 4.3 逐个 operation 契约

#### 1) `project.list`

- 描述：列出当前实例 Principal 的项目（含归档过滤），按 `updatedAt` 降序、`projectId` 升序。
- 输入：

```json
{ "archived": "all", "cursor": null, "limit": 20 }
```

  - `archived`：`"all"`（默认）| `"hide"` | `"only"`，精确区分大小写；其他值（含空串/空白）→ `E_VALIDATION`。
  - 其余均可选（显式 `null` 按省略处理，schema 对应可选字段标记 nullable）；`additionalProperties:false`。
- 输出：`{ "items": [ProjectView], "nextCursor": "..." | null }`。
- 语义：只返回归属当前 `tenantId`+`principalId` 的 Task；不跨 Principal。

#### 2) `project.get`

- 输入：`{ "projectId": "t_..." }`（必填）。
- 输出：`ProjectView`。
- 不存在或不属于当前 Principal → `E_PROJECT_NOT_FOUND`。

#### 3) `project.create`

- 描述：在当前 Principal 的 Workspace 下创建项目（Task 文件夹）。
- 输入：

```json
{ "title": "登录问题排查", "description": "可选，≤8000 code point", "instructions": "可选，≤8000 code point" }
```

  - `title` 必填、trim 后非空、≤200 code point。
  - `description`/`instructions` 可选；空白字符串归一为 `null`；超过 8000 code point → `E_VALIDATION`。
  - 不接受调用方指定目录/路径；`relativePath` 由实例生成 `tasks/<projectId>` 并创建目录。
- 输出：`ProjectView`（含新 `projectId`）。
- 副作用：创建 Task 记录与项目目录；不发出任何会话事件（项目本身无事件流）。

#### 4) `session.list`

- 描述：列出会话，按 `lastActiveAt` 降序、`sessionId` 升序。
- 输入：`{ "projectId": "t_...", "cursor": null, "limit": 20 }`（均可选）。
- 语义：
  - `projectId` 存在时：校验项目归属（不存在/非本 Principal → `E_PROJECT_NOT_FOUND`），只返回该项目的 `WORKER` 会话。
  - `projectId` 缺省时：返回当前 Principal 的全部会话（`MAIN` 会话 + 所有项目的 `WORKER` 会话），`MAIN` 的 `projectId=null`。
- 输出：`{ "items": [SessionView], "nextCursor": "..." | null }`。

#### 5) `session.get`

- 输入：`{ "sessionId": "s_..." }`（必填）。
- 输出：`SessionView`。
- 不存在或不属于当前 Principal → `E_SESSION_NOT_FOUND`。

#### 6) `session.create`

- 描述：在项目下创建一个新会话（Moss `WORKER`），父会话为当前 Principal 的 `MAIN` 会话。
- 输入：

```json
{ "projectId": "t_...", "title": "排查登录回归" }
```

  - `projectId` 必填；不存在/非本 Principal → `E_PROJECT_NOT_FOUND`；已归档 → `E_PROJECT_ARCHIVED`。
  - `title` 可选；提供时非空白、≤200 code point；空白/省略 → `null`。
- 输出：`SessionView`（`role="WORKER"`、`status="ACTIVE"`、`parentSessionId`=当前 MAIN、`lastReadSequence=0`、`lastEventSequence=0`）。这是 `session.created` 事件写入前的创建快照；随后 `session.get` 会看到 `session.created` 的 `sequence`（按 unread 定义计为未读）。
- 语义：实例确保该 Principal 存在可续跑的 `MAIN` 会话（启动时或首次需要时创建；失败返回 `E_UNAVAILABLE`/`E_INTERNAL`）；在核心 `sessions` 中登记 Worker 会话并持久化标题；创建快照在事件写入前计算（`lastEventSequence=0`），随后写入并发布 `session.created` 事件（事件帧可能在 command `result` 之前发出）。
- 侧效应：创建会话记录与 DSH 会话元数据（首次 message.append 时启动/恢复 DSH runtime）；无项目目录改动。

#### 7) `session.message.append`

- 描述：向会话追加一条用户消息并启动 DSH 轮次（异步受理）。
- 输入：

```json
{ "sessionId": "s_...", "message": "请检查登录回归", "requestId": "req-20261226-001" }
```

  - `sessionId` 必填；不存在/非本 Principal → `E_SESSION_NOT_FOUND`。
  - `message` 必填、trim 后非空、UTF-8 ≤32 KiB。
  - `requestId` 必填、1..128 字符、字符集 `[A-Za-z0-9_.:@-]+`；同一 `(sessionId, requestId)` 幂等（§3.5）。
- 校验顺序：会话存在 → 若 `session.projectId` 非空则所属项目存在且未归档（不存在/非本 Principal → `E_PROJECT_NOT_FOUND`；已归档 → `E_PROJECT_ARCHIVED`；MAIN 会话 `projectId=null` 跳过项目校验并允许追加）→ 会话未结束（`E_SESSION_ENDED`）→ 幂等重放检查（同 `(sessionId, requestId)` 命中直接返回原受理结果，即使原轮次仍在途；并发同 key 不同 message 也返回 `E_CONFLICT`）→ 无在途轮次（`E_SESSION_BUSY`，`retryable:true`）→ 提交 DSH 轮次（启动/恢复 Runtime 失败 → `E_UNAVAILABLE`，`retryable:true`）。
- 输出（命令 `result.result`）：

```json
{ "accepted": true, "sessionId": "s_...", "turnId": "turn_...", "messageId": "msg_...", "requestId": "req-20261226-001" }
```

- 异步语义：`result` 只表示消息已持久化受理并提交给执行内核；随后在会话流发出 `message.appended`、`turn.started`，终态发 `turn.ended`（`status` 为 `FINISHED|STOPPED|FAILED|ABORTED|INTERRUPTED`；失败带 `error`；`finalText` UTF-8 ≤32 KiB，超出截断并 `finalTextTruncated=true`）。事件帧带 `commandId`/`correlationId` 便于关联。
- 幂等：相同 `(sessionId, requestId)` 相同 `message`（原始字符串逐字符相等，含空白，不做 trim/规范化）返回同一 `turnId`/`messageId`；不同 `message` → `E_CONFLICT`。幂等记录跨重启保留；已存在对应的 `message.appended` 事件不得再次启动轮次。`message.appended` 与 `turn.started` 原子批量落库，且在 result 发出后才发布到事件流。
- 重启恢复：实例重启时若某会话有 `turn.started` 而无对应 `turn.ended`，补发 `turn.ended`（`status="INTERRUPTED"`，`error="project agent restarted"`），允许后续新消息继续该会话；不得自动重放旧轮次。

#### 8) `session.rename`

- 描述：设置会话标题。
- 输入：`{ "sessionId": "s_...", "title": "新标题" }`；`title` 必填、非空白、≤200 code point。
- 输出：`SessionView`。
- 语义：标题持久化（跨重启保留），只影响当前会话元数据，不改变 DSH 正文；值未变化时幂等返回、不发事件；变化时在会话流发 `session.title.changed`（`{title, previousTitle}`）。
- 会话不存在/非本 Principal → `E_SESSION_NOT_FOUND`；已结束会话允许改标题。

#### 9) `session.markRead`

- 描述：推进会话已读游标。
- 输入：`{ "sessionId": "s_...", "upToSequence": 42 }`；`upToSequence` 可选（schema nullable）、非负整数。
- 语义：
  - 提供 `upToSequence` 时，游标更新为 `max(current, min(upToSequence, latestNonReadEventSequence))`（clamp 到当时最新非 `session.read` 事件 seq；重复极大值也幂等）。
  - 省略 `upToSequence` 时推进到最新「非 `session.read`」事件的 `sequence`；`session.read` 簿记事件自身不推动游标，因此重复省略调用幂等、不发新事件。
  - 游标只增不减（并发调用由存储层 `GREATEST`/max 保证单调）；无变化时幂等返回、不发事件；变化时持久化并在会话流发 `session.read`（`{lastReadSequence}`；该簿记事件不计入 `unread` 判定，见 §4.1）。
  - 负数/非整数 → `E_VALIDATION`；会话不存在/非本 Principal → `E_SESSION_NOT_FOUND`。
- 输出：`SessionView`（更新后的 `lastReadSequence`/`unread`）。
- 说明：P1 草稿写 `upToEventId?`；事件流以 `sequence` 为唯一顺序游标，v44 统一用 `upToSequence`，避免 eventId→sequence 的额外索引（`markRead` 在实现中可直接定位到事件表）。

#### 10) `session.cancel`

- 描述：停止会话当前在途轮次，不结束会话、不删除历史。
- 输入：`{ "sessionId": "s_...", "reason": "用户停止" }`；`reason` 可选、≤500 字符。
- 输出（命令 `result.result`）：

```json
{ "accepted": true, "sessionId": "s_...", "cancelled": true, "activeTurnId": "turn_..." }
```

  - 无在途轮次（含已结束会话）→ `cancelled:false`、`activeTurnId:null`，幂等成功。
  - 有在途轮次 → 调用核心停止 Runtime（`MossServer.stopSession` / `TurnGateway.stop` 语义），该轮收口为 `STOPPED`，随后流上发 `turn.ended(status="STOPPED", error=reason?)`；返回 `cancelled:true`。
  - 竞态：停止尝试/等待终态期间若该轮已自然完成（终态非 `STOPPED`），以 `turn.ended` 终态为准并返回 `cancelled:false, activeTurnId:null`。
  - 停止动作本身失败（Runtime 无法关闭等）→ `E_UNAVAILABLE`（`retryable:true`），不谎报 `cancelled:true`。
- 会话不存在/非本 Principal → `E_SESSION_NOT_FOUND`。
- 说明：`session.cancel` 先同步完成停止尝试再返回受理结果，因此结果即最终取消结论；后续 `turn.ended` 是事件流对账，不产生第二份命令结果。并发重复 `cancel` 仅首个调用执行停止尝试，后者等待其收口并复用同一 `cancelled/activeTurnId` 结论，不重复 stop、不覆盖取消原因。

#### 11) `session.events.subscribe`

- 描述：校验会话可观察性并返回该会话的事件流描述（真正的订阅由 Gateway SSE / `subscribe` 帧建立）。
- 输入：`{ "sessionId": "s_...", "sinceSequence": 0 }`；`sessionId` 必填；`sinceSequence` 可选、非负整数（默认 `0`）。
- 输出（命令 `result.result`）：

```json
{
  "streamId": "session:s_...",
  "sessionId": "s_...",
  "sinceSequence": 0,
  "latestSequence": 42,
  "replayable": true
}
```

  - `streamId` 规则固定：`session:<sessionId>`，不透明字符串（调用方原样使用）。
  - `sinceSequence` 原样回显请求值；`latestSequence` 为处理时该会话最新事件 `sequence`（无事件为 `0`）。
  - 不执行服务端记录订阅/游标；重复调用幂等只读。
- 后续交付：调用方使用网络 SSE `GET /api/v1/agents/{agentId}/streams/{streamId}/events?sinceSeq=<seq>`（或 HTTP `/events`/`/snapshot`）；网络层按 v42 向 Project Agent 发送 `subscribe`/`unsubscribe` 帧。Project Agent 对每个 `subscribe` 从持久化 `SessionEvent` 存储重放事件（升序，普通流从 `sequence > max(min(sinceSeq,latestSeq), 当前连接已发送位点)`，重启/历史流见 §5.3）再继续发送实时事件；`unsubscribe` 取消该订阅尚未完成的重放。事件持久化、有序、可续传；Gateway 每流最多保留 10,000 条回放窗口，超出窗口的历史由调用方携带最后收到的 `sequence` 重新订阅并等待目标侧按游标补齐（不保证跨窗口零丢，遵循 v42 语义）。注意：v42 事件通道按调用方 token 认证、不按 `sourceRef` 过滤（见 §7 已知边界）。
- 错误：`E_SESSION_NOT_FOUND`、`E_VALIDATION`。

#### 12) `todo.list`

- 描述：列出当前实例创建的待办（Attention `producer=moss.project-agent`、`kind=TODO`），按 `createdAt` 降序、`todoId` 升序。
- 输入：

```json
{ "projectId": null, "sessionId": null, "state": "OPEN", "cursor": null, "limit": 20 }
```

  - `projectId`/`sessionId`/`cursor`/`limit` 可选；存在时校验归属（不存在/跨 Principal → `E_PROJECT_NOT_FOUND` / `E_SESSION_NOT_FOUND`）。
  - `state` 可选：`OPEN`（默认）| `RESOLVED` | `EXPIRED` | `CANCELLED` | `all`；其他值 → `E_VALIDATION`。
- 输出：`{ "items": [TodoView], "nextCursor": "..." | null }`。
- 语义：只返回本 producer/kind 的事项，不返回/不修改其他 Attention producer（审批、TURN_ERROR 等）的事项。

#### 13) `todo.create`

- 描述：为项目/会话创建待办（映射 `AttentionService.emit`；实例启动时注册 producer=`moss.project-agent`、kind=`TODO` 策略为启用）。
- 输入：

```json
{
  "projectId": "t_...",
  "sessionId": "s_...",
  "title": "确认发布范围",
  "body": "请确认是否包含 staging",
  "payload": { "release": "v44" },
  "actions": [ { "id": "open", "label": "打开会话", "target": "session" } ],
  "dismissible": true,
  "dedupeKey": "release-scope-v44",
  "expiresAt": "2026-12-27T00:00:00Z"
}
```

  - `title` 必填、非空白、≤200 字符；`body` 可选 ≤4000 字符；`payload` 可选 JSON 对象（≤64 键、UTF-8 ≤16 KiB）；`actions` 可选 JSON 数组（≤16 项、UTF-8 ≤8 KiB，默认 `[]`）；`dismissible` 可选布尔（默认 `true`）；`dedupeKey` 可选 ≤200 字符；`expiresAt` 可选 RFC3339 时间且必须晚于当前时间。
  - `projectId`/`sessionId` 均可选但至少一个建议提供；同时提供时会复核 session 归属且属于该 project；引用不存在/跨 Principal 按对应 `E_*_NOT_FOUND` 返回；session 与 project 不一致 → `E_VALIDATION`。
  - 创建成功发 `todo.created` 事件到会话流（仅当 `sessionId` 非空）；无 sessionId 的待办不进入 Gateway 事件流。
- 输出：`TodoView`（去重命中时返回已存在的 OPEN 事项，`todoId` 不变）。
- 领域规则：直接复用 `AttentionItem`/`AttentionEnvelope` 校验与 `AttentionPolicyService`，不绕过领域状态机；不创建新表。

#### 14) `todo.update`

- 描述：把 OPEN 待办迁移到 `RESOLVED` 或 `CANCELLED`（映射 `AttentionService.transition`）。
- 输入：

```json
{ "todoId": "att_...", "state": "RESOLVED", "reason": "已确认" }
```

  - `todoId` 必填；`state` 必填且仅接受 `RESOLVED`/`CANCELLED`（`OPEN`/`EXPIRED` 及其他 → `E_VALIDATION`）；`reason` 可选 ≤500 字符。
  - 仅可更新本 producer/kind 的事项；不存在、跨 Principal 或属于其他 producer → `E_TODO_NOT_FOUND`；已非 OPEN（含重复调用）→ `E_TODO_NOT_OPEN`（`retryable:false`；带网络层 `idempotencyKey` 重试由 §3.5 重放首个结果）。
  - `resolvedBy` 记录为网络注入的顶层 `sourceRef`（为空时 `"unknown"`），不接受调用方自报身份。
- 输出：`TodoView`（更新后状态与 `resolvedAt`/`resolvedBy`）；状态变化发 `todo.resolved` 或 `todo.cancelled` 到会话流（仅当事项有 `sessionId`）。

## 5. 事件流契约

### 5.1 事件帧与信封

Project Agent 发送的 Gateway `event` 帧（v42 帧结构）：

```json
{
  "v": 1,
  "type": "event",
  "eventId": "evt_...",
  "streamId": "session:s_...",
  "sequence": 42,
  "commandId": "cmd-...",
  "correlationId": "req-1",
  "connectionId": "conn-...",
  "epoch": 3,
  "payload": {
    "eventId": "evt_...",
    "sessionId": "s_...",
    "sequence": 42,
    "type": "turn.ended",
    "occurredAt": "2026-12-26T10:00:30Z",
    "payload": { "turnId": "turn_...", "status": "FINISHED", "finalText": "…", "finalTextTruncated": false, "error": null, "usage": { "inputTokens": 120, "outputTokens": 45 } }
  }
}
```

- `payload` 内部携带 P1 事件信封 `{eventId, sessionId, sequence, type, occurredAt, payload}`，调用方无论经 Gateway SSE（`AgentEvent.payload`）还是订阅结果都能得到完整事件。
- `streamId` 固定 `session:<sessionId>`；`sequence` 等于 `SessionEvent.seq`（持久化 append-only 事件表的全局自增序号，筛选到同一 session 后严格递增，允许有间隔）；`eventId` 等于 `SessionEvent.eventId`（幂等键）。
- `commandId`/`correlationId`：由触发该事件的命令带入（例如 `turn.*`/`message.appended` 来自 `session.message.append`）；系统/其他来源事件可省略。当前由核心 `AttentionService` 写入的 `todo.*`/`approval.*` 投影事件属于系统来源，可省略 `commandId`/`correlationId`。
- 发送顺序：事件必须按 `sequence` 升序发送；同一 session 同一时刻只发送一个事件，先持久化再发送；发送失败/重连后按 `event_ack` 与 `subscribe(sinceSeq)` 续传；旧 `connectionId/epoch` 上不发送。

### 5.2 事件类型目录

| wire `type` | 触发 | `payload` 字段 | 对应 `SessionEventType` |
|---|---|---|---|
| `session.created` | `session.create` | `projectId`, `title?`, `role` | `WORKER_CREATED` |
| `session.title.changed` | `session.rename` | `title`, `previousTitle?` | 新增 `SESSION_TITLE_CHANGED` |
| `session.read` | `session.markRead` | `lastReadSequence` | 新增 `SESSION_READ_MARKED` |
| `session.ended` | 会话真正结束（v44 Project Agent 不产生；共享库/Portal 写入后经投影/重放可见，不保证实时帧） | `reason?` | `SESSION_ENDED` |
| `session.disposed` | Host 释放休眠（同上，仅投影/重放） | `reason` | `SESSION_DISPOSED` |
| `message.appended` | `session.message.append` 受理 | `messageId`, `requestId`, `turnId`, `text` | 新增 `MESSAGE_APPENDED` |
| `turn.started` | `session.message.append` 受理并落库（概念对应 DSH `turn/start`；raw `turn/start` 不重复投影） | `turnId`, `requestId`, `messageId` | `TURN_STARTED` |
| `turn.ended` | DSH `turn/end` / 停止 / 恢复补发 | `turnId`, `requestId?`, `messageId?`, `status`（`FINISHED\|STOPPED\|FAILED\|ABORTED\|INTERRUPTED`）, `finalText`, `finalTextTruncated`, `error?`, `usage:{inputTokens,outputTokens}` | `TURN_ENDED` |
| `tool.called` | DSH `tool/call` 摘要 | `turnId`, `callId?`, `toolName?` | 新增 `TOOL_CALLED` |
| `tool.result` | DSH `tool/result` 摘要 | `turnId`, `callId?`, `toolName?`, `status`（`COMPLETED\|ERROR\|UNKNOWN`）, `preview?`（≤500 code point） | 新增 `TOOL_RESULT` |
| `artifact.created` | 轮次结束扫描项目 `files/`（best-effort；按相对路径排序取前 200 个文件，逐个检查事件表尚无该 session+path 的 `ARTIFACT_CREATED` 即生成（预置旧文件首轮也会生成）） | `turnId?`, `path`（项目目录内相对路径，不含正文） | 新增 `ARTIFACT_CREATED` |
| `todo.created` | `todo.create`（有 sessionId） | `{ "todo": TodoView }` | `ATTENTION_CREATED`（producer=`moss.project-agent`, kind=`TODO`） |
| `todo.resolved` | `todo.update(RESOLVED)` | `{ "todo": TodoView }` | `ATTENTION_RESOLVED`（同上） |
| `todo.cancelled` | `todo.update(CANCELLED)`（外部 Portal/共享库 `cancelForTask` 等取消经投影/重放可见；v44 operation 不提供归档/批量取消触发） | `{ "todo": TodoView }` | `ATTENTION_CANCELLED`（同上） |
| `todo.expired` | 到期扫描（`AttentionService` 在 `todo.list/create/update` 等入口惰性过期；本进程提交后实时投影） | `{ "todo": TodoView }` | `ATTENTION_EXPIRED`（同上） |
| `approval.requested` | 审批类 Attention 创建（`kind=APPROVAL/TOOL_APPROVAL/ASK_QUESTION`） | `attentionId`, `projectId?`, `producer`, `kind`, `title`, `state:"OPEN"` | `ATTENTION_CREATED`（审批 kind） |
| `approval.resolved` | 审批类 Attention 处理完成 | `attentionId`, `projectId?`, `producer`, `kind`, `title`, `state` | `ATTENTION_RESOLVED`（审批 kind） |
| `approval.cancelled` | 审批类 Attention 取消 | 同上 | `ATTENTION_CANCELLED`（审批 kind） |

- 事件 payload 均为 JSON object；`text`/`finalText`（UTF-8 ≤32KiB）/`turn.ended.error`（UTF-8 ≤4KiB）长度限制保证帧远小于 Gateway 256KiB 文本帧上限；单条投影事件按与发送一致的完整 JSON 帧预算（含字段 JSON 转义与 256 字符 connectionId 上界）仍超限时记录日志并跳过该事件、推进发送位点，不永久阻塞流。回放/发送占用流发送锁时，实时 `onEvent`/`release` 不阻塞调用线程，由合并的异步 drain 在回放后按序补发。
- **不进入事件流的内容**：逐 token 输出、DSH 原始事件全文（reasoning 片段、完整工具入参/大输出）、文件内容、密钥。工具事件只保留摘要；产物只发路径；完整会话正文仍以 DSH JSONL 为真相。
- 审批/Attention 事件：v44 不新建审批模型；本进程 `AttentionService` 提交的审批类/待办类 Attention 事件在事务提交后经 `setEventListener` 实时投影；外部进程（例如独立 Portal）写入共享库的 Attention 事件在 `subscribe(sinceSeq)` 重放时投影，不保证实时帧。若某部署未启用审批插件，则不会出现 `approval.*` 事件，不影响其他事件类型。
- 表中"新增 `SessionEventType`"值属于 `core/domain` 的事件白名单扩展（复用 `session_events` 表，不新增表/列）；技术设计阶段列入共享面确认。若最终决定不扩展枚举，wire 事件与存储映射可保持上表、存储层用既有 JSON payload 承载，但事件重放与 `session_events` 类型需在技术设计给出一致方案（不允许双写漂移）。

### 5.3 事件恢复与窗口

- 事件先写 `SessionEventStore`（`eventId` 幂等、`seq` 递增），再发 `event` 帧；`event_ack` 视为网关已收讫，但仅接受已发送/发送中且与事件存储 `(sessionId, sequence, eventId)` 匹配的确认，伪造或超大 ack 不推进位点。
- 连接重建（新 `epoch`，同一进程内）：Project Agent 停止旧连接事件发送；对已知流从 `max(ackedSeq, baselineSeq)` 按 `sequence` 升序重发尚未 `event_ack` 的事件，再继续实时事件；已确认事件不重复发送。跨进程重启的未确认事件由 Gateway `subscribe(sinceSeq)`/回放补齐（目标侧持久化事件不丢）；新进程对已有历史的流在收到 subscribe 游标前不自动发送更高 seq，避免越过未确认旧事件。
- Gateway 发送 `subscribe(subscriptionId, streamId, sinceSeq?)`：Project Agent 从持久化事件存储补发该流事件（升序，必要时分批），并继续发送该流的实时事件；`sinceSeq` 缺省视为 `0`，并先 clamp 到 `min(max(0,sinceSeq), 当前存储最新 seq)`（防止超大游标吞掉后续实时事件）。普通运行流从 `sequence > max(effectiveSince, 当前连接已发送位点)` 开始；重启/历史流在收到首个 subscribe 游标前不自动发送更高 seq，收到后以该游标为起点重放（可低于初始基线，并同步下调重连重发下界），空重放/追平后推进发送位点避免重复历史。`unsubscribe` 取消该订阅尚未完成的重放任务（包含回放线程尚未启动的竞态），但网关 `event` 帧是 stream 级的（无 `subscriptionId`），实时事件仍会发送以维持 Gateway 回放缓冲。
- `session.events.subscribe` 返回的 `latestSequence` 是快照值；调用方以 SSE `Last-Event-ID`/`sinceSeq` 和事件 `sequence` 为准。
- 回放窗口：Gateway 每流保留最近 10,000 条事件；目标侧持久化存储不丢历史。目标侧补发必须遵守 Gateway 对同一 stream `sequence` 严格递增的约束（不得向前补发低于当前连接已发送位点的旧事件）；跨窗口/跨重启的精确游标协调在技术设计按 v42 现有 `subscribe/event_ack` 语义实现并测试。

## 6. 错误模型

### 6.1 业务错误码

| code | 含义 | retryable | 典型 operation |
|---|---|---|---|
| `E_VALIDATION` | 参数缺失/类型/schema/长度/枚举/游标非法 | false | 全部 |
| `E_FORBIDDEN` | 当前 `sourceRef` 的策略不可见/不可调用该 operation（或越权资源、主体/归属已停用） | false | 全部 |
| `E_UNSUPPORTED` | 未知 operation | false | 全部 |
| `E_CONFLICT` | 幂等键冲突（同键不同内容）或状态冲突 | false | `session.message.append` 等 |
| `E_PROJECT_NOT_FOUND` | 项目不存在或不属于当前 Principal | false | `project.get` / `session.*` / `todo.*` |
| `E_PROJECT_ARCHIVED` | 项目已归档，拒绝新建会话/追加消息 | false | `session.create` / `session.message.append` |
| `E_SESSION_NOT_FOUND` | 会话不存在或不属于当前 Principal | false | `session.*` / `todo.*` |
| `E_SESSION_ENDED` | 会话已 ENDED，不能追加消息 | false | `session.message.append` |
| `E_SESSION_BUSY` | 会话已有在途轮次（一次只允许一轮） | true | `session.message.append` |
| `E_TODO_NOT_FOUND` | 待办不存在/跨 Principal/非本 producer | false | `todo.update` |
| `E_TODO_NOT_OPEN` | 待办已不是 OPEN，不能再迁移 | false | `todo.update` |
| `E_UNAVAILABLE` | DSH/存储/运行时暂不可用，或实例关闭中 | true | 全部 |
| `E_TIMEOUT` | 命令处理超过 `deadlineAt` | true | 全部 |
| `E_INTERNAL` | 未预期内部错误 | false | 全部 |

### 6.2 传输/协议错误（由 Gateway/网络层产生或识别）

- 认证失败、不支持的协议、旧 `connectionId/epoch`、非法帧、超时、路由拒绝等按 v42 既有 `error` 帧与 `E_UNAUTHORIZED` / `E_VALIDATION` / `E_CONFLICT` / `E_UNAVAILABLE` / `E_UNKNOWN` 处理；Project Agent 不对这些错误重新定义语义。
- 帧失败时顶层 `error` 与 `result.error` 中 `code` 必填非空、`message` 非空人类可读（≤1000 code point；两者同源截断）；网络层按 `{code, message}` 记录并回传，完整 `retryable`/`details` 在 `result.error` 中。
- 日志只记录 `commandId`/`correlationId`/`operation`/`sourceRef`/错误码，不记录实例凭据、模型 key、`headers` 全文或用户消息全文。

## 7. `sourceRef` 可见性与最小策略

- **可靠来源**：只信任 Gateway 注入的顶层 `sourceRef`（来自网络层认证）。命令/目录帧的 `headers`、`args`、`callback` 等字段中的任何自报来源都不参与策略；缺失 `sourceRef` 视为未知调用方。
- **最小配置模型**（两字段，逻辑名；具体 env 名技术设计定）：
  - `allowedSourceRefs`：可选，逗号分隔的精确字符串列表（如 `main-agent:alice,anonymous`），或显式 `*`。匹配的调用方获得**完整 14 个 operation** 的可见集合。
  - `defaultOperations`：可选，逗号分隔的 operation 名；默认 `project.list,project.get,session.list,session.get,todo.list`（5 个只读查询）。未命中 `allowedSourceRefs` 或 `sourceRef` 缺失时使用该集合。可为空（全部隐藏）；出现未知 operation 名称时启动失败。
- **匹配规则**：配置项按逗号分隔后对每个值 trim；帧顶层 `sourceRef` 按原值精确匹配（区分大小写、不 trim，带空白不命中）；`*` 仅在显式配置时表示全部来源（仍需非空 `sourceRef`）；`anonymous` 是普通字面值，必须显式列入才会获得完整集合（默认只得到 5 个只读查询）。
- **一致性**：`catalog.response` 的过滤与 `command` 执行的可见性检查使用同一函数；隐藏 operation 不在 help 清单中出现，直接猜名调用返回 `E_FORBIDDEN`；未知 operation 仍返回 `E_UNSUPPORTED`（先判 operation 是否属于 catalog，再判当前 `sourceRef` 是否可见）。
- **不做**：v44 不按 `requiredActions` 逐项评估、不解析 Grant/委托令牌、不把 `sourceRef` 映射成 Principal；跨 Principal 授权后续单元处理。网络层仍只做认证/连接/转发。
- **已知边界（v42 事件通道）**：v42 网络层事件接口（SSE `/streams/.../events`、`/events`、`/snapshot`）只认证调用方 token，不按 `sourceRef` 过滤，且向实例发送的 `subscribe` 帧不携带 `sourceRef`。因此 v44 `sourceRef` 策略约束 catalog/command（包括隐藏 `session.events.subscribe` 命令），但不能阻止任意已认证调用方直接订阅事件流；彻底收口需另立网络层协议 bugfix/ADR；所有者已在 C4 接受该已知边界，权限模型留待后续详细讨论。
- **测试要求（对应 PRD A7/T8）**：显式 allowlist 命中→14 个 operation 全量；未命中/缺失→默认 5 只读；空 `defaultOperations`→`operations:[]` 且命令全部 `E_FORBIDDEN`；`headers`/`args` 伪造 sourceRef 不改变结果；`anonymous` 未列入时不获得写操作。

## 8. 健康检查与进程生命周期

- Project Agent 提供仅监听 `127.0.0.1` 的最小健康入口（供本地验收/服务管理）：`GET http://127.0.0.1:<healthPort>/healthz`（默认禁用，由 `--health-port`/`MOSS_PROJECT_AGENT_HEALTH_PORT` 显式开启（`0`=随机绑定，`1..65535`=固定）；仅精确路径 `/healthz`，其他路径 404）。
- 响应 200：

```json
{
  "status": "UP",
  "agentId": "agent-project-alice",
  "gatewayConnected": true,
  "connectionId": "conn-...",
  "epoch": 3,
  "storesOk": true,
  "startedAt": "2026-12-26T09:00:00Z"
}
```

  - 不返回凭据/令牌/模型 key/内部路径；存储不可用或关闭中时 `status:"DOWN"` 并返回 503；`gatewayConnected=false` 时仍返回 200（可能是断线重连中，或收到 4401/4400/4409 fatal 后已停止重连；响应不额外区分）。
- 关闭顺序：标记 shuttingDown 并停止接受新命令 → 等待短宽限期（在途同步命令收口；复用 `MossConfig.shutdownGrace` / `--shutdown-grace`）→ 关闭 DSH Runtime（在途轮次收口、终态写库，Gateway 仍保持连接）→ 等待 turn runner 终态/产物写入与事件发送 → 关闭 Gateway 出站连接（发送 `RUNTIME_STOPPED`，不再重连）→ 关闭存储 → 停健康端点。终态写库失败时由下次启动的 `SessionRecovery` 补 `INTERRUPTED`。
- 启动顺序：校验配置/密钥存在（缺失直接失败，不打印密钥）→ 初始化存储/核心服务（含注册 `moss.project-agent/TODO` Attention 策略、确保 MAIN 会话）→ 启动健康端点 → 建立 Gateway 出站连接并 `hello` → 开始心跳与事件补发。

## 9. 与 P1 草案的差异与已确认决定

| # | 主题 | P1 草稿 | 本契约 | 理由 |
|---|---|---|---|---|
| 0 | 层次口径 | L0–L2 发现协议 + L3 调用 | L0/L1 = 可配置实例资料（声明服务什么项目）；L2 = 标准 help 协议；L3 = L2 声明 operation 的实现接口 | 同一套架构多项目复用：项目差异放 L0/L1 配置，help 保持标准协议，L3 只实现 help 声明的接口 |
| 1 | operation 数量 | 表格 14 个（PRD 草稿误写 15） | **14 个** | `agent.describe`/`agent.help` 是 L1/L2 协议，不在 operation catalog；PRD 锁定前修正为 14 |
| 2 | `project.create` 参数 | `name, description?, projectDir?` | `title, description?, instructions?`；`relativePath` 固定 `tasks/<projectId>` | 对齐现有 `Task`/`TaskService`；不让调用方控制目录路径（安全边界） |
| 3 | `session.markRead` 游标 | `upToEventId?` | `upToSequence?`（默认推进到最新非 `session.read` 事件；只增不减） | 事件流唯一顺序游标是 `sequence`；`eventId` 是无序幂等键 |
| 4 | `session.events.subscribe` 输出 | "event stream" | 返回 `{streamId, sessionId, sinceSequence, latestSequence, replayable}`；真实事件经 Gateway SSE/`subscribe` 帧交付 | 命令 `result` 不能携带长连接流；沿用网络层事件流协议 |
| 5 | `sessionId?` 可选 | 可选（可订阅全部会话） | **必填**；`streamId=session:<sessionId>` 按会话分条流 | Gateway 订阅按 `streamId` 路由；全局流可后续无损新增，不破坏现有 stream 规则 |
| 6 | `todo.*` 范围 | 映射 Attention | 固定命名空间 producer=`moss.project-agent`、kind=`TODO`；不读改其他 producer | 避免远程调用绕过审批/TURN_ERROR 等其他 Attention 事实与状态机 |
| 7 | 错误帧结构 | `{code, message, retryable, details}` | 帧顶层 `error={code,message}` + `result.error={code,message,retryable,details}` | v42 网络层只可靠透传 `error.code/message` 与 `result` object；不改网络层 |
| 8 | 会话标题/已读状态存储 | 未指定 | API 要求跨重启持久 `title` 与 `lastReadSequence`；所有者已确认：**复用现有 `sessions` 表加法列（`title`、`last_read_seq` 等）+ `Session` 字段扩展**，不新增表 | 唯一事实来源放在 core 既有会话记录；共享面改动经所有者确认 |
| 9 | 事件类型扩展 | 列了 `message.delta`/`session.title.changed`/`tool.*`/`approval.*`/`artifact.*` 等 | v44 持久事件不包含逐 token `message.delta`；按 §5.2 目录投影轮次/消息/工具摘要/审批/产物/待办；所有者已确认：**扩展 `SessionEventType` 白名单值**（复用 `session_events` 表、无新表/列） | 「会话正文只归 DSH JSONL」，避免把 token 流双写进 `session_events`；满足轮次结果、工具、审批、产物事件要求 |

**已确认的共享面决定（2026-12-26）**：

1. 会话标题与已读游标复用现有 `sessions` 表做加法列迁移并扩展 `Session` 域字段，不新增表、不在实例侧另建第二份会话元数据；具体列名/迁移号/端口方法由技术设计确定。
2. 同意在 `SessionEventType` 增加 §5.2 标注的 wire 事件白名单值；复用 `session_events` 表，不新增表/列。

## 10. 验收映射（供测试方案展开）

| PRD 验收 | 本契约对应 |
|---|---|
| A1 实例接入/L0/L1 配置化/L2/健康 | §1（hello、可配置 description/instructions、capabilitySummary、重连）、§2（catalog）、§8（健康） |
| A2 catalog 完整/错误稳定 | §2、§4（14 个 schema/errors/examples/metadata）、§6 |
| A3 复用 Task/Session/Attention | §4 视图与 operation 语义、§4.1 分页/隔离 |
| A4 DSH 执行/取消/事件续传 | §4.3 `session.message.append`/`cancel`/`events.subscribe`、§5（事件目录/恢复） |
| A5 todo 状态机/越权/非法状态 | §4.3 `todo.*`、§6 错误码、§7 可见性 |
| A6 Gateway 客户端可靠/幂等/epoch | §1.2、§3.5、§5.3 |
| A7 sourceRef 与安全边界 | §7、§3.1（不信任自报来源）、§1.1（配置/密钥） |
| A8 E2E 与文档 | 本文档、[prd.md](prd.md)、[technical-design.md](technical-design.md)、[test-plan.md](test-plan.md) + 本地真实网络 E2E |
