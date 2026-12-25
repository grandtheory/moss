# v42 · Agent Gateway 接入协议 v1（Gateway Contract）

> 状态：已定稿（2026-12-25，v1 契约，所有者确认）。
>
> 技术设计：[technical-design.md](technical-design.md) · PRD：[prd.md](prd.md) · 测试方案：[test-plan.md](test-plan.md)
> 相关决议：[ADR 0042 · AgentInstance 是唯一网络节点](../../decisions/0042-agent-network-topology-model.md) · [ADR 0044 · 网络层只做拓扑与转发，授权归目标 Agent](../../decisions/0044-network-routing-vs-endpoint-authorization.md) · [ADR 0045 · Gateway 接入契约与异步命令语义](../../decisions/0045-gateway-contract-and-async-command-semantics.md)

本文件是 Gateway 与网络核心、AgentInstance 之间的接入契约，用于规范每一个 Gateway 接入 Agent Network 的方式。**Gateway 是接入基础设施/适配器，不属于网络层核心；它不是拓扑节点，也不做业务权限判断。** 本契约不依赖任何具体业务：`agentType`、`runtimeRef`、`metadata`、`operation`、`args`、`headers`、`capabilities` 等均为不透明字段，语义由实例/Adapter 定义。

## 0. 契约原则

- 只定义连接认证、会话生命周期、帧传输、连接注册与路由转发语义；
- 不定义任何业务身份、组织结构、租户、权限、审批或角色模型；
- `agentType`、`runtimeRef`、`metadata`、`capabilities`、`operation`、`args`、`headers` 等全部是不透明字段，Gateway 不解释、不枚举、不分支；
- Gateway 只验证实例连接身份；业务授权由目标 Agent/Adapter 自行处理；
- v1 的线协议绑定为 WSS + JSON 帧；语义契约与具体实现解耦，未来可以增加其他传输绑定；
- 协议按 major 版本演进，新增可选字段保持兼容。

## 1. 两个接口

```text
Agent Runtime/Adapter ── WSS v1 ──► Gateway ── Gateway Contract（内部端口/协议）──► Agent Network Core
```

1. **Agent ↔ Gateway（WSS v1）**：AgentInstance 的 Runtime/Adapter 如何建立连接、认证、hello、心跳、收发 command/result/event。
2. **Gateway ↔ Agent Network Core（Gateway Contract）**：Gateway 如何注册、报告连接生命周期、领取路由到的命令、回传结果/事件；网络核心如何分配 epoch、查询在线连接、执行 fencing。

v42 先运行单个 Gateway；任何 Gateway 实现只要满足本契约，都可以接入同一网络；多 Gateway 时使用相同的 `gateway_id`、连接注册和 epoch 语义。

## 2. Agent ↔ Gateway：WSS v1

### 2.1 连接与认证

- Endpoint：`GET /ws/agent-gateway`（HTTP Upgrade；TLS 由部署终止）；
- 认证：`Authorization: Bearer <instanceToken>`；
- Gateway 使用实例凭据校验 `agentId`：
  - token hash 存在；
  - `expires_at` 未过期；
  - `revoked_at` 为空；
  - 绑定的 `agentId` 已注册且未撤销。
- 认证失败：握手拒绝（HTTP 401 / WSS close 4401）；
- 连接只能绑定一个 `agentId`；同一条连接不能切换身份。

### 2.2 hello / hello.ack

Agent 在认证通过后发送首帧：

```json
{
  "v": 1,
  "type": "hello",
  "agentId": "agent-a",
  "agentType": "example.agent",
  "runtimeRef": "host-1:runtime-7",
  "displayName": "Agent A",
  "protocolVersion": "v1",
  "catalogVersion": "v1",
  "capabilities": {},
  "metadata": {}
}
```

- 除 `v`、`type`、`agentId` 外，其余字段均可选/可为空；`agentType`、`runtimeRef`、`displayName`、`metadata` 对 Gateway 不透明；
- Gateway 校验 `hello.agentId` 与实例凭据绑定的 `agentId` 一致；
- Gateway 调用网络核心 `ConnectionRegistry.open(agentId, gatewayId, protocolVersion, now)`：
  - 事务内校验 Gateway `ACTIVE`、agent 未撤销，关闭该 agent 旧的活跃连接（`close_reason=SUPERSEDED`）；
  - 由网络核心分配新的 `connectionId` 与单调 `epoch`；
  - 记录新的 `CONNECTED` 连接；
  - 核心返回 `connectionId`、`epoch`、`connectedAt`（`connectedAt` 为核心端口字段，不进入线上 `hello.ack`）；Gateway 合并本地心跳配置/`serverTime`/`protocolVersion` 后返回 `hello.ack`；会话在复核凭据/实例有效并发出 `hello.ack` 后才对路由/SSE/catalog 可见；
  - 凭据/实例撤销→关闭 `4401 REVOKED`；Gateway 非 `ACTIVE` 时 `open` 抛 `E_UNAVAILABLE`，Gateway 返回可重试 `error` 帧而不是 `4401`；在 `open` 前发现非 `ACTIVE` 时连接保持打开，Agent 可退避后在同一连接重试 `hello`（不要求重新握手）；若 Gateway 在 `open` 后离开 `ACTIVE`，Gateway 发送 `E_UNAVAILABLE` 并以 `1013 GATEWAY_NOT_ACTIVE` 关闭该会话；
- Gateway 返回：

```json
{
  "v": 1,
  "type": "hello.ack",
  "connectionId": "conn-2",
  "epoch": 2,
  "heartbeatIntervalMs": 15000,
  "heartbeatTimeoutMs": 45000,
  "serverTime": "2026-12-25T12:00:00Z",
  "protocolVersion": "v1"
}
```

- 目录公开性/发现状态由网络核心的注册或管理面控制；Agent 不能通过 `hello` 修改自身公开状态。

### 2.3 心跳

- Agent 周期发送 `heartbeat`，Gateway 回复 `heartbeat.ack`；
- 心跳只更新 Gateway 内存中的 `lastHeartbeatAt`，**不写数据库**；
- 默认：间隔 15s，超时 3 个间隔（45s）；
- 超时或连接断开：Gateway 关闭连接并调用 `ConnectionRegistry.close(connectionId, epoch, now, reason)`（`now` 为端口内部时钟参数，线上契约/伪代码可省略）；网络核心把连接置为 `CLOSED`；
- `health=ONLINE/OFFLINE` 是网络核心从活跃连接/心跳派生的运行时值；契约不要求把 `health` 持久化；
- Runtime 停止、进程退出、正常断开同样触发 `close`，`close_reason` 使用标准原因：`SUPERSEDED` / `HEARTBEAT_TIMEOUT` / `RUNTIME_STOPPED` / `GATEWAY_RESTART` / `REVOKED` / `GATEWAY_OFFLINE` / `GATEWAY_NOT_ACTIVE` / `UNSUPPORTED_PROTOCOL` / `INTERNAL_ERROR`；
- WSS close code 约定：`4401` 仅用于认证失败/凭据或实例撤销；`4400` 用于不支持的协议 major/版本协商失败（`UNSUPPORTED_PROTOCOL`）；`4408` 用于心跳超时（`HEARTBEAT_TIMEOUT`）；`4409` 用于重连替换（`SUPERSEDED`）；`1013` 用于可重试的 Gateway 生命周期关闭（`GATEWAY_OFFLINE` / `GATEWAY_RESTART` / `GATEWAY_NOT_ACTIVE`）；`1011` 用于内部/未知错误；

### 2.4 帧类型

| 方向 | 帧 | 内容 |
|---|---|---|
| Agent → Gateway | `hello` | 见 2.2 |
| Gateway → Agent | `hello.ack` | connectionId / epoch / heartbeat 配置 / 协议版本 |
| Agent → Gateway | `heartbeat` | 会话保活 |
| Gateway → Agent | `heartbeat.ack` | 保活确认 |
| Agent → Gateway | `command.request` | connectionId / epoch / correlationId? / idempotencyKey? / targetAgentId / operation / args? / headers? / deadlineAt? |
| Gateway → Agent | `command.accepted` | commandId? / correlationId? / status ACCEPTED/REJECTED / duplicate? / error? / connectionId / epoch |
| Gateway → Agent | `command` | commandId / correlationId? / idempotencyKey? / targetAgentId / sourceRef? / sourceAgentId? / operation / args? / headers? / deadlineAt / connectionId / epoch |
| Agent → Gateway | `ack` | commandId / connectionId / epoch / accepted |
| Agent → Gateway | `result` | resultId? / commandId? / commandIds?[] / correlationId? / connectionId / epoch / result? / error? |
| Gateway → Agent | `command.result` | resultId? / commandId? / commandIds?[] / correlationId? / result? / error? / connectionId / epoch |
| Agent → Gateway | `event` | eventId / streamId / sequence / commandId? / correlationId? / payload? / connectionId / epoch |
| Gateway → Agent | `event_ack` | eventId / streamId / sequence / connectionId / epoch |
| Gateway → Agent | `subscribe` | subscriptionId / streamId / sinceSeq? / connectionId / epoch |
| Gateway → Agent | `unsubscribe` | subscriptionId / streamId / connectionId / epoch |
| Gateway → Agent | `catalog.request` | requestId / connectionId / epoch |
| Agent → Gateway | `catalog.response` | requestId / operations[{name, description?, metadata?}]（必填数组） / connectionId / epoch / error? |
| 双向 | `error` | code / message / retryable / correlationId / commandId? / connectionId? / epoch?（hello 后且连接已建立时携带） |

> **v43 兼容扩展（协议仍为 v1）**：`catalog.request` 增加可选 `sourceRef`；`catalog.response.operations` 扩展为完整 `OperationDescriptor`（`version`/`inputSchema`/`outputSchema`/`sideEffect`/`requiredActions`/`idempotent`/`timeoutMs`/`errors`/`examples`/`metadata` 等可选字段）；HTTP `/help` 无 `operation` 时返回 `OperationSummary[]`，带 `?operation=` 时返回完整 `OperationDescriptor`。当前权威契约见 [v43 技术设计](../v43-agent-discovery/technical-design.md) 与 [ADR 0046](../../decisions/0046-agent-discovery-protocol.md)。旧 v42 实例可忽略新增字段继续工作；需要调用方过滤的部署须按 v43 适配。

规则：

- `operation`、`args`、`headers`、`payload` 对 Gateway 不透明；Gateway 不解析、不持久化、不解释；`headers` 可以承载调用方凭据、上下文、令牌等，但语法和语义由目标 Agent 定义；
- 来源身份由认证连接绑定：来源权威字段仅指 envelope 顶层的 `sourceAgentId`/`sourceRef`，由 Gateway/网络核心根据已认证连接注入；Agent 不得通过 body/header 伪造来源，body/header 中自报的 `fromAgentId`/`sourceAgentId`/`sourceRef` 不改变顶层来源，且 `headers` 是 opaque 不可信输入，网络不解析也不剥离，目标 Agent 不得从 `headers` 读取来源身份；`fromAgentId` 只是概念说明，线上字段为 `sourceAgentId`/`sourceRef`；
- `command.request` 只能由已认证的 Agent 连接发起；网络核心绑定 `sourceAgentId`/`sourceRef`，创建 command 并返回 `command.accepted`；`command.accepted.status` 仅取 `ACCEPTED` 或 `REJECTED`（拒绝帧可省略 `commandId`，可带 `error` 对象）；重复幂等请求仍返回 `ACCEPTED` 并带可选 `duplicate:true`，若命令已终态可随后补发 `command.result`（带同一 connectionId/epoch/resultId/error.message）；目标结果可通过 `command.result` 回传给在线的源 Agent；外部 HTTP 调用方走 REST/SSE；`command.request` 省略 `deadlineAt` 时服务端以 `command-timeout-ms`（默认 30s）填充并落 `deadline_at`，到期未完成由周期清扫置 `UNKNOWN`；若源是 Agent 且在线，清扫/超时以 `command.result` 通知源（`commandId`/`commandIds`、`error:{code:"E_UNKNOWN",message}`、源当前 `connectionId/epoch`），源离线时丢弃通知但保留命令元数据，不自动重试；`ack` 必须显式携带 `accepted` 布尔值，缺失返回 `E_VALIDATION`；
- `v`（必须为 1）与 `type` 必须随帧携带；`hello`/`hello.ack` 与 `heartbeat`/`heartbeat.ack` 是握手/保活例外，不要求 `connectionId`/`epoch`；其余所有 post-hello 会话帧必须携带 `connectionId` + `epoch` 且与当前连接一致，旧 epoch/不匹配帧返回 `E_CONFLICT`（`heartbeat` 若携带这两个字段也必须匹配）；`error` 帧是可出现在握手前/后的双向错误帧，`connectionId?`/`epoch?` 按 2.4 表仅在连接建立后携带；`error` 帧可携带相关 `correlationId`/`commandId`，由发送方上下文决定；
- `commandId` 是单条命令唯一标识；`correlationId` 是可选的不透明关联/分组键，不是其他命令的外键，可跨多条 command/result/event；`idempotencyKey` 是可选幂等去重键，仅在非空时参与去重；三者原样传递；
- `args` / `headers` / `result` / `payload` 必须为 JSON object（其内部键值由实例定义、可包含 `null`）；协议不限定其业务 schema；若字段存在但不是 JSON object，返回 `E_VALIDATION`，不静默丢弃；
- `operation` 是命令 envelope 的必填 opaque 分发键，由目标 Agent/Adapter 定义；Gateway 不解析/不枚举，只转发；目标 Agent 用它选择 OperationCatalog 执行器/渲染器；未知 operation 返回 `E_UNSUPPORTED`；
- 多条 command 可共用同一个 `correlationId`；目标 Agent 可合并处理，并用 `result.commandIds[]` 一次引用多条 command；网络按引用原子更新对应命令状态；网络层不解释合并/修改/取消等业务语义；
- `result` 可以只带 `commandId`（单条），也可以带 `commandIds[]`（聚合）；可带 `resultId?` 写入覆盖命令的 `result_ref`；至少引用一条 command；`correlationId` 只是可选关联，不替代引用；
- 聚合 `result` 只能引用已通过该连接/epoch 路由到该目标 Agent 的 command；网络核心必须校验全部引用归属并在本地事务中原子更新所有被引用命令；**任一引用不存在、目标不匹配或 connection/epoch 不匹配时整单拒绝（`E_CONFLICT`），不做部分更新**；终态不可被后续结果覆盖，迟到/重复 result 不覆盖缓存、不重复回传源 Agent；
- `result`/`event` 正文不落网络数据库；网络只保存命令路由元数据和传输审计；v42 事件正文仅驻留 Gateway 进程内回放缓冲（每流最多 10,000 条），服务重启后清空，跨重启恢复由实例 outbox + `subscribe(sinceSeq)` 负责；
- `result.error` 为 `{code, message?}`；`code` 缺失时网络按 `E_REJECTED` 记失败（不伪造成功），`message` 原样回传 `command.result.error.message` 与 HTTP `CommandOutcome.errorMessage`（跨重启仅元数据回放）；目标 Agent 的业务错误通过 `result.error` 透传；Gateway/网络核心不把业务拒绝改写成传输错误；
- `event.sequence` 为正整数且同 `streamId` 严格递增；回放窗口内重复 `eventId` 幂等 `event_ack`，新 `eventId` 但 `sequence` 不递增（含已被窗口淘汰的旧事件）返回 `E_CONFLICT` 且不 ack 为新事件；每个 stream 的 payload 与 eventId 去重窗口共用最多 10,000 条上限；
- SSE 事件流：每个 SSE 连接生成独立 `subscriptionId` 与游标；`cursor = max(sinceSeq, Last-Event-ID)`，EventSource 重连不会因 URL 中旧 `sinceSeq` 忽略 `Last-Event-ID`；建立连接时先回放进程内缓冲（`sequence > cursor`），再向实例发送 `subscribe`，其 `sinceSeq` 使用**已回放最大 sequence**（无事件时为请求 cursor；`subscribe` 帧省略 `sinceSeq` 等价于 0，即从头回放）；之后回放/实时事件推进该订阅游标，实例重连时按该游标重发 `subscribe`；若请求 cursor 早于保留窗口，只回放窗口尾部，窗口外缺口在 v42 不由事件流补齐（v42 无窗口大小配置或 gap 补查协议；需由实例/客户端通过自身业务通道或重建流程处理）；

### 2.4.1 请求与回复不 1:1

- 一条 command 可以有 0/1/多条事件；事件只是事件流，不强制作为最终 result；
- 一条 command 可以只有终态 result，也可以没有业务 result（由调用方/目标约定）；
- 多条 command 可以共享 `correlationId`；目标 Agent 可等待后续追加/修改命令，统一处理；
- 目标 Agent 可先对每条 command 发 `ack`，再返回一条 `result` 引用 `commandIds[]`；
- 网络核心只做路由、状态更新、审计；合并/修改/取消/聚合时机由目标 Agent 决定；
- 不提供 `correlationId` / `idempotencyKey` 时字段可为空/null：不分组、不去重。

### 2.5 重连与 fencing

- 同一 `agentId` 的新连接必须替换旧连接：
  - 旧连接 `CONNECTED` → `CLOSED`，`close_reason=SUPERSEDED`；
  - 新连接获得 `epoch = 旧最大 epoch + 1`；
  - 旧连接 close code 4409；
- 旧连接上的迟到帧携带旧 `connectionId+epoch`，Gateway 必须拒绝（`E_CONFLICT` / `E_UNAVAILABLE`），不写入命令结果或事件；
- 一个 AgentInstance 同一时刻最多一条 `CONNECTED` 连接。

### 2.6 协议版本

- v1 使用 `v: 1` 与 `protocolVersion: "v1"`；
- 新增可选字段保持向后兼容；
- 不支持的 major 版本：Gateway 拒绝握手（WSS close 4400）；
- `hello` 可协商 `protocolVersion`；Gateway 在 `hello.ack` 返回最终使用版本。

### 2.7 限制与背压

- v42 实现：最大文本帧 256KiB（容器级缓冲配置）；同一 Agent 同一时刻最多一条 `CONNECTED` 连接（重连替换旧 epoch）；每连接串行接收帧；心跳超时清理；命令 `deadline_at` 由周期清扫置 `UNKNOWN`；
- v42 暂未实现：单连接在途命令数、全局限流/速率与自定义过载错误帧；这些作为 v1 后续完善项，不静默丢弃协议错误；
- v42 实现限制：事件分发在 stream 锁内同步调用 SSE listener，慢 SSE 客户端可能阻塞同 stream 的事件 ack/心跳；目标 WebSocket 写为同步写且无写超时，慢目标可能占用命令锁；后续需异步 dispatcher/发送队列；
- 同一 Agent 连接的命令按接收顺序处理；同一 `streamId` 事件按 `sequence` 递增；
- Gateway 不提供离线队列；目标离线返回 `E_UNAVAILABLE`，超时/结果不明返回 `E_UNKNOWN`，非幂等命令不自动重试；
- `GET /events` 与 `GET /snapshot` 读取 Gateway 进程内回放缓冲，不是向实例查询；跨重启回放由实例 outbox 与 SSE `subscribe(sinceSeq)` 重建。

## 3. Gateway ↔ Agent Network Core：Gateway Contract

### 3.1 Gateway 身份与注册

- 每个 Gateway 部署有一个唯一的 `gateway_id`（由部署配置/管理员分配，不入库为拓扑节点）；
- v42 同进程 Gateway 由部署配置 `moss.agent-network.gateway-id` 自注册，进程边界即信任边界（无独立 Gateway 注册凭据）；独立部署 Gateway 时需由部署侧补管理凭据/白名单校验，v1 契约字段保留：
  - `gateway_id`、`protocol_version`、`endpoint`/控制通道、`capabilities`；
- 网络核心校验 Gateway 存在且 `status=ACTIVE`；启动注册时清理残留 `CONNECTED`/`DRAINING` 连接（`GATEWAY_RESTART`）；
- 注册成功后，Gateway 可接收 `Agent ↔ Gateway` 连接；连接记录关联 `gatewayId`；重新注册（进程重启）对已有 Gateway 行先置为非 `ACTIVE` 以阻塞并发 `open`，清理残留连接/会话后再置回 `ACTIVE`；
- 网络核心不把 Gateway 当作 `AgentInstance`，不写入 `agent_relations`/拓扑节点。

### 3.2 连接注册契约

Gateway 在 `hello` 校验后调用网络核心 `ConnectionRegistry`（v42 可为进程内端口；独立部署时为等价内部 RPC/HTTP）：

```text
open(agentId, gatewayId, protocolVersion, now) -> {connectionId, epoch, connectedAt}
close(connectionId, epoch, now, reason) -> void
current(agentId) -> ActiveConnection? {connectionId, epoch, gatewayId, connectedAt, state}
```

> v42 进程内端口对照：`ConnectionRegistry.open/close/closeAllForGateway/closeAllActive/markGatewayDraining/current/findById/listByGateway`；`ConnectionHub` 实现 `LiveSessionControl`（`subscribe/unsubscribe/updateSubscriptionCursor/closeAgent/closeCredential/closeGateway/isOnline`）；路由发送由 `AgentTransport.send/deliverResultToSource` 实现（`GatewayAgentTransport`）；Gateway 事件回调对应 `CommandService.onAck/onResult`、`EventService.publish`、`GatewayOperationCatalog.complete` 与 `GatewayWebSocketHandler` 的协议错误审计。下文契约名为语义说明，不要求同名方法。

语义要求：

- `open` 必须原子：关闭该 agent 旧活跃连接、递增 epoch、写入新连接；
- `close` 必须校验 `connectionId+epoch`，旧连接不能关闭新连接；
- `current` 返回当前 `CONNECTED`/`DRAINING` 连接行（持久化查询）；实时路由与 API `health` 使用 Gateway 内存会话/心跳（`ConnectionHub`），不依赖 `current`；
- Gateway 不直接写网络核心的身份/目录存储；连接生命周期由 `ConnectionRegistry`/网络核心持久化；
- 心跳只在 Gateway 内存维护；Gateway 超时后调用 `close(connectionId, epoch, now, HEARTBEAT_TIMEOUT)`，不按心跳调用核心；
- Gateway 重启：向网络核心注册时，将其名下残留 `CONNECTED`/`DRAINING` 连接置为 `CLOSED`（`GATEWAY_RESTART`），所有实例在重新 hello 前视为 `OFFLINE`。

### 3.3 路由与转发契约

```text
Network Core -> Gateway:
  deliverCommand(gatewayId, connectionId, epoch, commandFrame)
  subscribe(connectionId, epoch, subscriptionId, streamId, sinceSeq?)
  unsubscribe(connectionId, epoch, subscriptionId)

Gateway -> Network Core:
  onConnectionClosed(...)
  onCommandAck(...)
  onCommandResult(...)
  onEvent(...)
  onProtocolError(...)
```

- 操作目录查询：网络核心/HTTP `/help` 通过当前连接向实例发送 `catalog.request`（v42 基线的 requestId/connectionId/epoch；v43 增补 `sourceRef`，见上方说明），实例返回 `catalog.response`（operations/requestId/connectionId/epoch/error?）；离线 `E_UNAVAILABLE`、超时 `E_UNKNOWN`、`catalog.response.error` 映射 `E_UNSUPPORTED`、缺失/非法 `operations` 映射 `E_VALIDATION`；网络层不解析 operation 语义；
- 网络核心按 `targetAgentId` 查询当前活跃连接，再调用对应 Gateway 的 `deliverCommand`；
- Gateway 发送 `command` 帧，并把 `ack`/`result`/`event` 回传网络核心；网络核心负责命令状态、幂等元数据、事件转发/SSE 和传输审计；
- Gateway 不查询目录/拓扑、不判断任何授权或业务是否允许；
- 目标离线/无连接：网络核心返回 `E_UNAVAILABLE`；Gateway 不自动启动/唤醒 Runtime；
- Gateway 收到的 `headers`（凭据、上下文、令牌等）原样转发；网络核心不解释，目标 Agent 自行校验。

### 3.4 错误与审计边界

- Gateway 只产生传输/连接/协议错误：认证失败、协议版本不支持、帧非法、连接不存在、旧 epoch、超时、过载；
- 网络核心产生：命令无连接、命令超时/结果不明、幂等冲突、管理面校验错误；
- 目标 Agent 的业务拒绝/错误在 `result.error` 中原样透传，Gateway/网络核心不改写；
- 传输审计记录连接、转发、协议错误等事实；不记录业务 `ALLOW/DENY`。

### 3.5 生命周期

- **Draining**：v42 通过管理面 `POST /api/v1/admin/gateways/{gatewayId}/status` 置 `DRAINING`；`open` 在事务内校验 Gateway 必须 `ACTIVE`（否则 `E_UNAVAILABLE`，连接保持打开可重试 `hello`），已有 `CONNECTED` 行标记 `DRAINING`，等待后续下线/关闭；
- **Shutdown/Offline**：管理面置 `OFFLINE` 以 `1013 GATEWAY_OFFLINE` 关闭该 Gateway 全部会话并通知核心置 `CLOSED`；服务进程收到终止信号时直接关闭（SSE 长连接不阻塞进程退出）；
- **重启**：启动时以 `1013 GATEWAY_RESTART` 关闭内存会话并清理所有残留 `CONNECTED`/`DRAINING` 行为 `CLOSED`（`GATEWAY_RESTART`）；`close_reason` 标准值：`SUPERSEDED` / `HEARTBEAT_TIMEOUT` / `RUNTIME_STOPPED` / `GATEWAY_RESTART` / `REVOKED` / `GATEWAY_OFFLINE` / `GATEWAY_NOT_ACTIVE` / `UNSUPPORTED_PROTOCOL` / `INTERNAL_ERROR`；
- **DRAINING 细节**：Gateway 置 `DRAINING` 后 `open` 返回 `E_UNAVAILABLE`（`hello` 收到可重试 `error` 帧、不是 `4401`；在 `open` 前可保持连接重试，在 `open` 后则 `E_UNAVAILABLE` + `1013 GATEWAY_NOT_ACTIVE` 关闭），现有 `agent_connections.state='DRAINING'`；该行不再满足 `state='CONNECTED'` 唯一活跃约束但仍是该 agent 当前连接（`current(agentId)` 返回 `CONNECTED`/`DRAINING` 中最大 epoch）；Gateway 内存会话仍保持在线/可路由直至 `OFFLINE` 或关闭；`OFFLINE` 以 `1013 GATEWAY_OFFLINE` 关闭全部连接并清理内存会话；
- **多 Gateway（后续演进）**：所有 Gateway 使用同一契约；`gateway_id` 唯一；同一 `agentId` 全局仍只允许一条活跃连接，跨 Gateway 重连也必须由 `ConnectionRegistry.open` 原子替换旧 epoch；v42 单 Gateway 不实现跨 Gateway 路由。

## 4. 一致性测试

任何 Gateway 实现必须通过以下契约测试：

1. 有效/无效/过期/撤销实例凭据握手；
2. hello 绑定 `agentId`（`hello.agentId` 与凭据不匹配被拒），忽略 body 伪造的 `from*`/`source*` 字段且不改变连接绑定来源；
3. 重连替换旧连接、epoch 递增、旧 epoch 帧被拒；
4. 心跳只更新内存；心跳超时关闭连接并 `close` 一次；
5. OFFLINE/超时错误映射、非幂等不自动重试；
6. command/ack/result/event 顺序、correlationId/idempotencyKey 透传；
7. opaque `headers`（凭据/上下文/令牌等）不被解析/持久化；
8. Gateway 重启清理残留 `CONNECTED`；draining 行为；
9. 超限帧/过载/背压行为；
10. 网络核心使用 Fake Gateway 跑全部传输/路由测试；Gateway 使用 Fake Core 跑契约测试；
11. `catalog.request`/`catalog.response` 查询、离线 `E_UNAVAILABLE`、超时 `E_UNKNOWN`、非法 `operations` 校验与 requestId 绑定（v42 已实现，独立 Fake 契约套件待后续）。

## 5. 不在此契约内

- 任何业务授权、审批、角色或权限模型；
- operation 语义、args/result 内容、业务数据；
- Runtime 启停/回收；
- 拓扑关系的业务含义；
- AgentInstance 的业务权限。

这些属于目标 Agent/Adapter 或调用方侧策略，Gateway 与网络核心只转发、不解释。
