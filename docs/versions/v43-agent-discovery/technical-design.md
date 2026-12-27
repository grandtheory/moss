# v43 · L0–L2 Agent 发现协议 · 技术设计

> 状态：设计已定稿（2026-12-25，所有者确认）；实现单元已完成 `services/agent-network` 增量与 T1–T8 验证（2026-12-25），T9 参考/真实 Adapter 验收待后续。需求：[prd.md](prd.md) · 测试方案：[test-plan.md](test-plan.md) · 协议边界决议：[ADR 0046](../../decisions/0046-agent-discovery-protocol.md)
>
> 本文件是**实现与兼容性的权威契约**；设计阶段范围与拥有面记录在 PRD/测试方案中，实现变更以本文件与最终代码为准。

## 1. 架构

### 1.1 组件与职责

```text
Caller（Main Agent / 工作台 / 集成方）
  │  HTTP：/api/v1/agents、/api/v1/agents/{id}、/api/v1/agents/{id}/help、/api/v1/topology
  ▼
AgentDirectoryController（HTTP 适配器，services/agent-network）
  ├─ CallerAuthenticator ──► sourceRef（opaque；token 映射或 anonymous）
  ├─ DirectoryService ─────► agent_instances 目录摘要 / listed / revoked
  ├─ ConnectionService ────► ConnectionHub 内存连接态 → health（ONLINE/OFFLINE）
  ├─ TopologyService ──────► listed 节点与 PARENT_OF/PEER 边
  └─ OperationCatalogGateway ──► GatewayOperationCatalog ──► WSS catalog.request
                                                                     │
AgentInstance/Adapter（目标侧）◄── WSS v1 /ws/agent-gateway ──┘
  └─ 返回 catalog.response（只包含该 sourceRef 可见的 operations）
```

职责按 [ADR 0044](../../decisions/0044-network-routing-vs-endpoint-authorization.md) 与 [ADR 0046](../../decisions/0046-agent-discovery-protocol.md) 划分：

| 能力 | 网络层（`services/agent-network`） | Agent 实例 / Adapter | 不属于网络层 |
|---|---|---|---|
| L0 目录 | 目录索引、`listed`/active 过滤、`agentType`/`capability`/`health` 过滤、游标分页、拓扑；目录项返回一句话 `description`，不返回 `instructions` 详细内容（字段为 `null`） | 注册时提供通用字段与一句话 `description`；`hello` 更新摘要；不自行修改 `listed` | Principal/Grant 可见性过滤 |
| L1 描述 | `AgentDescriptor` 通用信封（含 `description` 与详细 `instructions`）、健康派生、直接按 `agentId` 查询 | 在注册/`hello` 中提供 `agentType`/`runtimeRef`/`displayName`/版本/`description`/`instructions`/`capabilitySummary`/`metadata` | owner、dataScope、visibility、业务评分/排名 |
| L2 help | `catalog.request/response` 信封、目标在线校验、路由、requestId/connection/epoch 绑定、超时/错误、将认证后的 `sourceRef` 注入请求；`help` 列表投影为 `OperationSummary`，单 `operation` 返回完整 `OperationDescriptor` | operation catalog 内容、schema、`requiredActions`、副作用、错误/示例、按 `sourceRef` 过滤可见 operation | 强制执行 `requiredActions`、审批/确认、业务授权 |
| 传输审计 | 保留 v42 的连接/路由/协议错误审计 | 可自行审计自己的 help 访问 | 业务 ALLOW/DENY 结论 |

### 1.2 现有代码位置（实现时改动面）

以下是 v42 基线已存在、实现阶段直接复用或已扩展的真实文件与符号：

- HTTP 发现入口：`services/agent-network/src/main/java/io/github/grandtheory/moss/network/service/adapter/http/AgentDirectoryController.java`
  - `agents(...)`：L0 列表；调用 `DirectoryService.listListed(...)` 与 `ConnectionService.health(...)`。
  - `agent(...)`：L1 描述；调用 `DirectoryService.get(agentId)`。
  - `help(...)`：L2；调用 `CallerAuthenticator.authenticate(...)`、`DirectoryService.getActive(agentId)`、`OperationCatalogGateway.fetch(...)`。
  - `topology(...)`：L0 拓扑；调用 `TopologyService.topology()` 后按查询参数过滤节点。
- 目录/连接/拓扑：`DirectoryService.listListed` / `get` / `getActive` / `updateHello`；`ConnectionService.health`；`TopologyService.topology`。
- 调用方认证：`CallerAuthenticator.authenticate(String authorizationHeader, String explicitSourceRef)`；实现 `HttpCallerAuthenticator`（`ANONYMOUS_SOURCE_REF = "anonymous"`）。
- L2 端口/适配器：`OperationCatalogGateway.fetch(String agentId, Duration timeout, String sourceRef)`（v42 基线两参数，v43 扩展 `sourceRef`）；`GatewayOperationCatalog.fetch(...)` / `complete(...)`；`GatewayWebSocketHandler.handleCatalogResponse(...)`；`GatewayFrameCodec`。
- 响应模型：`ApiModels.AgentDescriptor` / `AgentPage` / `ErrorEnvelope`；`ApiMapper.descriptor(...)`；`ApiExceptionHandler` 的错误码到 HTTP 状态映射。
- 当前 operation 描述（v43 已扩展）：`services/agent-network/src/main/java/io/github/grandtheory/moss/network/service/domain/OperationDescriptor.java`（v42 基线仅 `name/description/metadata`；v43 扩展为完整信封并新增 `ApiModels.OperationSummary` 投影）。
- 持久化：`services/agent-network/src/main/resources/db/agent-network/migration/V1__init.sql` 的 `agent_instances` / `agent_connections`；实现阶段只新增一次加法迁移（`services/agent-network/src/main/resources/db/agent-network/migration/V2__agent_discovery_profile.sql`，为 `agent_instances` 增加可空列 `description`、`instructions`），不新增表、不改既有列。
- v43 新增字段（已实现）：`ApiModels.AgentDescriptor` 增加可选 `description`（L0/L1）和 `instructions`（仅 L1 单查返回详细内容，L0 为 `null`）；管理面注册请求与 WSS `hello` 接受这两个可选字段（上限校验见 §2.2）。

### 1.3 L0/L1 数据流

1. 管理员通过管理面 `POST /api/v1/admin/instances` 注册实例（`listed` 默认 `false`，由管理面设置），可同时提供可选 `description`/`instructions`；实例建立 WSS 并发送 `hello` 后，`GatewayWebSocketHandler` 调 `DirectoryService.updateHello(...)` 写入 `agentType`/`runtimeRef`/`displayName`/版本/`description`/`instructions`/`capabilitySummary`/`metadata`；`listed` 不变。
2. L0 查询：调用方认证 → `DirectoryService.listListed` 只取 active 且 `listed=true` → 按 `ConnectionService.health` 派生健康 → 应用 `agentType`/`capability`/`health` 过滤 → `agentId` 升序与游标分页 → `ApiMapper.descriptor` 输出 `AgentDescriptor`（含一句话 `description`，`instructions` 为 `null`，不返回详细内容，保持列表载荷紧凑）。
3. L1 查询：调用方认证 → `DirectoryService.get(agentId)` → 派生健康 → 返回包含 `description` + 详细 `instructions` 的 `AgentDescriptor`；不向实例发 RPC。
4. 拓扑查询：`TopologyService.topology()` 从 `directory.list()` 中取 active 且 `listed=true` 的节点与两端均在节点集内的有效 `PARENT_OF`/`PEER` 边；控制器再按 `agentType`/`health`/`agentId` 过滤节点并裁剪边。

### 1.4 L2 数据流

1. 调用方请求 `GET /api/v1/agents/{agentId}/help[?operation=...]`。
2. `AgentDirectoryController.help` 先 `callers.authenticate(...)` 得到 `sourceRef`（未认证 401，不进入目录查询）；再 `directory.getActive(agentId)`（不存在/已撤销 404）。
3. 控制器调用 `OperationCatalogGateway.fetch(agentId, timeout, sourceRef)`（v42 基线两参数，v43 扩展 `sourceRef`）。`GatewayOperationCatalog` 从 `ConnectionHub.byAgent(agentId)` 取当前连接，校验 `hub.isCurrent(connectionId, epoch)` 后生成 `requestId`，登记 pending future，向目标发送：

   ```json
   {
     "v": 1,
     "type": "catalog.request",
     "requestId": "catalog-<uuid>",
     "connectionId": "conn-...",
     "epoch": 1,
     "sourceRef": "<authenticated caller sourceRef>"
   }
   ```

4. 目标 Agent 按自己的策略（可使用 `sourceRef`、自身的 owner/Grant/operation 可见性规则）从它的 operation catalog 中过滤出本次可见的 operations，返回 `catalog.response`（见 §3.4）。
5. `GatewayWebSocketHandler.handleCatalogResponse` 经 `GatewayOperationCatalog.complete(agentId, connectionId, epoch, requestId, frame)` 校验 requestId 与当前连接/epoch 的绑定；过期/不匹配响应被拒绝，不完成 pending future。
6. `GatewayOperationCatalog` 校验 `operations` 信封并规范化为 `List<OperationDescriptor>`；HTTP `help(...)` 无 `operation` 参数时返回 `OperationSummary[]` 投影（只保留 `name/version/description/sideEffect/requiredActions/idempotent/metadata`，省略 schema/errors/examples/timeoutMs 等重字段）；带 `operation` 参数时先按 `name` 精确筛选，找不到返回 404 `E_NOT_FOUND`（与 operation 不存在不可区分），命中则返回完整 `OperationDescriptor`。
7. 网络层**不**根据 `sourceRef` 再做一次主体过滤；目标返回什么可见集合，调用方就拿到什么集合（经过信封校验、列表摘要投影与可选 `operation` 名称过滤）。原始 `Authorization` token 与 HTTP headers 不进入 `catalog.request`。
8. 渐进层次与 Skill 类似：L0 只带一句话 `description`；L1 单查才带详细 `instructions`；L2 先看命令清单（`OperationSummary`），需要时再按 `operation` 取完整 schema/示例。网络层不把 L2 大字段塞进 L0/L1 响应。

### 1.5 一致性与失败边界

- 目标离线、无当前连接、连接已失效或发送失败 → `E_UNAVAILABLE`（HTTP 503，`retryable=true`）。
- 目标 5 秒内未返回 catalog（v42 `help` 使用 `Duration.ofSeconds(5)`，本版保持固定超时）→ `E_UNKNOWN`（HTTP 504，`retryable=true`）。
- `catalog.response` 存在 `error` 对象 → `E_UNSUPPORTED`（HTTP 422，`retryable=false`）；`error.message` 为非空字符串时透传，缺失/空白/空对象使用默认消息 `"operation catalog unavailable"`；`error` 非对象或 `error.message`/`error.code` 非字符串 → `E_VALIDATION`（HTTP 400）。
- `operations` 缺失、不是数组、条目不是对象、缺 `name`/空 `name`/重名、字段类型非法、`version` 空串 → `E_VALIDATION`（HTTP 400，`retryable=false`）。
- 请求已发出后、响应返回前目标连接断开或被新 epoch 替代时，不返回部分结果；pending 请求等待 5 秒超时返回 `E_UNKNOWN`（504），旧连接/旧 epoch/旧 requestId 的响应只返回 `E_CONFLICT` 错误帧，不完成当前请求。
- 迟到/旧连接/旧 epoch/未知 `requestId` 的 `catalog.response` 被忽略；若向目标返回错误帧则为 `E_CONFLICT`（保持 `GatewayWebSocketHandler.handleCatalogResponse` 现有语义）。
- L0/L1 只读目录与内存健康，不产生新的业务审计；不改变 v42 的传输审计与连接生命周期。

### 1.6 入网与 L0–L2 合规清单

入网分两层，避免把“能连上”和“可被发现/可被调用”混为一谈：

1. **连接入网（v42 已有）**：管理面注册 → 实例凭据 → WSS 握手 + `hello` → 心跳/epoch/fencing。只完成这一层可以收发命令，但不一定可被目录发现或提供 `/help`。
2. **发现准入（v43 L0–L2 合规）**：一个 `listed=true`、希望被 Main Agent/UI 发现并自助查看用法的 Agent，必须适配以下协议能力：

| 层级 | 合规要求 | 证据/用例 |
|---|---|---|
| L0 | 注册/`hello` 提供非空一句话 `description`（≤1024 Unicode 字符）；`listed` 由管理面设置；目录项返回 `description` 且不返回 `instructions` 内容；active 且 `listed=true` 可在 `GET /api/v1/agents` 查到，`health` 来自连接态 | T1、T2、T9 |
| L1 | 提供详细 `instructions`（Markdown，≤32 KiB UTF-8，非空）；`GET /api/v1/agents/{agentId}` 返回摘要 + `description` + `instructions`；健康派生正确 | T3、T9 |
| L2 | 在线时响应 `catalog.request`：5 秒内返回合法 `catalog.response`，`operations` 为合法数组（可为 `[]`）；按 `sourceRef` 过滤（无策略时返回默认可见集合）；网络层投影 `OperationSummary[]` / 按 `operation` 返回完整 `OperationDescriptor` | T4、T5、T6、T9 |
| L3 | 命令执行/结果/事件（v42 [ADR 0045](../../decisions/0045-gateway-contract-and-async-command-semantics.md)）；**不属于** L0–L2 入网准入，但真正被调用时仍需实现 | 现有 v42 测试/后续 Adapter |

兼容约定：协议字段在存储和传输上允许 `description`/`instructions` 缺失（`null`），以便 v42 旧实例和旧数据继续连接/读取；**未适配的 v42 实例只算连接兼容，不算完整 L0–L2 合规**。完整合规的 Adapter 必须通过 T9（以及 T1–T7 的协议用例）。协议层不在管理面强制拒绝旧 `listed=true` 数据，以免破坏 v42 兼容；合规由 Adapter 验收/运营检查保证。

## 2. 数据模型

### 2.1 持久化（V2 加法迁移）

复用 v42 `agent_network` schema，**不新增表或索引**；实现阶段仅增加一次加法迁移 `V2__agent_discovery_profile.sql`，为 `agent_instances` 增加两个可空文本列 `description`、`instructions`，旧行默认 `NULL`：

- `agent_instances`：`agent_id`（PK）、`agent_type`（free text，可空）、`runtime_ref`、`display_name`、`description`（text，可空，一句话描述，≤1024 字符）、`instructions`（text，可空，详细说明/Markdown，≤32 KiB UTF-8）、`protocol_version`、`catalog_version`、`capability_summary`（jsonb，不透明对象）、`listed`（boolean）、`registered_at`、`updated_at`、`revoked_at`、`metadata`（jsonb，不透明对象）。
- `agent_connections`：连接 `connection_id`/`agent_id`/`gateway_id`/`epoch`/`state`/`connected_at`/`disconnected_at`/`close_reason`；健康不在表中，由 `ConnectionHub` 内存态派生（见 `ConnectionService.health`）。
- `agent_relations`：`PARENT_OF`/`PEER` 拓扑边；`agent_audit` 保持 v42 传输/路由审计，不新增业务授权结论。

`agent_instances` 不包含 `owner_subject_id`、`visibility`、`tags`、`data_scope`、Grant/Delegation 列；L0/L1 的通用字段已经足够表达发现所需信息。`description`/`instructions` 的输入来源是管理面注册请求与 WSS `hello`；字段缺失、`null`、空串或仅空白表示不修改已有值（注册时初始为 `null`），超过长度上限返回 `E_VALIDATION`（HTTP 400 或 Gateway error 帧）。`description` 按 Unicode code point 计数 ≤1024；`instructions` 按 UTF-8 字节计数 ≤32 KiB。

### 2.2 实体与线模型

**`AgentDescriptor`（L0/L1 通用返回，对应现有 `ApiModels.AgentDescriptor`，在 v43 增加两个可选字段）**

| 字段 | 类型 | 可空 | 说明 |
|---|---|---|---|
| `agentId` | string | 否 | 网络主键、路由目标 |
| `agentType` | string | 是 | free text，不透明分类；用于 L0 精确过滤 |
| `runtimeRef` | string | 是 | 实例/Adapter 上报的运行标识，不透明 |
| `displayName` | string | 是 | 展示名 |
| `description` | string | 是 | 一句话描述（类似 Skill `description`，≤1024 Unicode 字符，按 code point 计数）；L0 列表与 L1 单查都返回；缺省 `null`；L0–L2 合规的 listed Agent 必须非空 |
| `instructions` | string | 是 | 详细说明/Markdown（类似 `SKILL.md` 正文，≤32 KiB UTF-8）；**仅 L1 单查返回内容，L0 列表 MUST NOT 返回详细说明**（实现返回 `null`）；缺省 `null`；L0–L2 合规的 listed Agent 必须非空 |
| `protocolVersion` | string | 否 | 实例/Gateway 协议版本；v42 默认 `v1` |
| `catalogVersion` | string | 否 | 实例 operation catalog 版本；v42 默认 `v1` |
| `capabilitySummary` | JSON object | 否 | 不透明能力摘要，默认 `{}`；网络层只在 L0 按顶层 key/标量值做精确匹配 |
| `listed` | boolean | 否 | 仅目录/拓扑公开性，不代表授权；由管理面设置，`hello` 不修改 |
| `health` | `ONLINE` \| `OFFLINE` | 否 | 从当前连接/心跳新鲜度派生 |
| `registeredAt` / `updatedAt` | RFC3339 instant | 否 | 注册/摘要更新时间 |
| `revokedAt` | RFC3339 instant | 是 | 非空表示实例已撤销 |
| `metadata` | JSON object | 否 | 不透明扩展，默认 `{}`，网络层不解释 |

**`OperationDescriptor`（L2 通用信封；v43 已由 v42 三字段模型扩展为下表完整信封）**

| 字段 | 类型 | 必填 | 默认/校验 | 网络层含义 |
|---|---|---|---|---|
| `name` | string | 是 | 非空；同一 catalog 内唯一，重名 `E_VALIDATION` | operation 分发键，原样返回 |
| `version` | string | 否 | 默认 `v1`；存在时必须为非空字符串（空串 `E_VALIDATION`） | 不透明版本标记 |
| `description` | string | 否 | 默认 `""` | 展示/帮助文本，不解释 |
| `inputSchema` | JSON object | 否 | 默认 `{}`；必须是对象 | 不透明 JSON Schema，不做业务校验 |
| `outputSchema` | JSON object | 否 | 默认 `{}`；必须是对象 | 不透明 JSON Schema |
| `sideEffect` | string | 否 | 存在时必须为 `READ`\|`WRITE`\|`EXECUTE`（复用 v41 取值） | 网络不据此拦截；仅供调用方/实例使用 |
| `requiredActions` | string[] | 否 | 默认 `[]`；元素非空字符串 | 不透明权限标签；网络不强制执行；目标过滤后返回 |
| `idempotent` | boolean | 否 | 默认 `false` | 调用方/实例提示；不改变网络命令幂等实现 |
| `timeoutMs` | integer | 否 | 存在时必须为正整数 | 实例建议超时；网络 L2 help 超时仍固定 5s |
| `errors` | string[] | 否 | 默认 `[]`；元素为字符串 | 不透明错误码/说明 |
| `examples` | string[] | 否 | 默认 `[]`；元素为字符串 | 不透明示例；结构化扩展示例放 `metadata` |
| `metadata` | JSON object | 否 | 默认 `{}`；必须是对象 | 目标专属扩展；网络原样透传 |

网络层校验/规范化后返回上述字段（缺失的可选字段用默认值补齐；`sideEffect`/`timeoutMs` 缺失时固定输出显式 `null`，测试已固定该形式）。目标 Agent 的扩展字段应放在 `metadata`；未知顶层字段网络层可忽略，不保证透传。`OperationVisibility`、effectiveActions 等授权字段不进入 L2 信封（目标在返回前完成过滤）。

**`OperationSummary`（L2 `help` 无 `operation` 参数的列表投影，类似 CLI `--help` 的命令清单）**

由网络层从校验/规范化后的 `OperationDescriptor` 投影得到，字段为：`name`、`version`、`description`、`sideEffect`、`requiredActions`、`idempotent`、`metadata`。**不包含** `inputSchema`、`outputSchema`、`timeoutMs`、`errors`、`examples`；需要完整契约时调用方带 `?operation=<name>` 获取单个 `OperationDescriptor`。该投影是网络层通用信封变换，不改变目标返回的可见集合。

## 3. 接口

所有 HTTP 接口沿用 v42 的认证与错误信封：

- 认证：`Authorization: Bearer <callerToken>`（`CallerAuthenticator` / `HttpCallerAuthenticator`）；缺失/无效 token 返回 401 `E_UNAUTHORIZED`；无效 token **不会**降级为匿名（即使 `allow-anonymous-callers=true`）。
- 匿名：仅当配置 `moss.agent-network.allow-anonymous-callers=true` 且未携带 token 时，派生 `sourceRef="anonymous"`。
- 错误响应：`{"error":{"code":"E_...","message":"...","retryable":true|false,"correlationId":...}}`；状态映射沿用 `ApiExceptionHandler`：`E_UNAUTHORIZED` 401、`E_VALIDATION` 400、`E_NOT_FOUND` 404、`E_CONFLICT` 409、`E_UNSUPPORTED` 422、`E_UNAVAILABLE` 503、`E_UNKNOWN` 504、`E_INTERNAL` 500。

### 3.1 L0 · 目录与拓扑（HTTP）

#### `GET /api/v1/agents`

查询参数：

| 参数 | 类型 | 默认 | 语义 |
|---|---|---|---|
| `agentType` | string | 空 | 精确匹配 `agentInstances.agentType`；空值忽略 |
| `capability` | string | 空 | 对 `capabilitySummary` 的顶层 key 或顶层标量值（string/number/boolean 的字符串形式）做精确匹配；不递归解析数组/对象（保持 v42 `DirectoryService.listListed` 的通用匹配范围，v43 明确标量语义） |
| `health` | string | 空 | 忽略大小写匹配派生健康 `ONLINE` / `OFFLINE`；未知值返回空结果（不报错） |
| `cursor` | string | 空 | 上一页最后一条的 `agentId`；按 `agentId` 字符串升序取严格大于 cursor 的项；不透明，不保证游标对应的实例仍然存在 |
| `limit` | integer | `50` | 解析后夹取到 `1..200`；非整数由 Spring 参数绑定返回 400 `E_VALIDATION` |

过滤/排序规则：

1. 仅返回 **active**（`revokedAt == null`）且 `listed=true` 的实例；`listed=false` / 已撤销不出现在列表；
2. 应用 `agentType`、`capability`、`health` 过滤；
3. 按 `agentId` 升序排序；应用 cursor；取 `limit` 条；
4. 若还有更多项，返回 `nextCursor` 为当前页最后一条 `agentId`，否则 `nextCursor=null`。

响应（`ApiModels.AgentPage`）：

```json
{
  "items": [
    {
      "agentId": "agent-a",
      "agentType": "example.agent",
      "runtimeRef": "host-1:runtime-7",
      "displayName": "Agent A",
      "description": "项目会话与任务协作助手",
      "protocolVersion": "v1",
      "catalogVersion": "v1",
      "capabilitySummary": { "ops": ["session.create", "session.list"], "kind": "project" },
      "listed": true,
      "health": "ONLINE",
      "registeredAt": "2026-12-25T12:00:00Z",
      "updatedAt": "2026-12-25T12:00:05Z",
      "revokedAt": null,
      "metadata": {}
    }
  ],
  "nextCursor": null
}
```

错误：无/错 caller token → 401 `E_UNAUTHORIZED`；`limit` 非整数 → 400 `E_VALIDATION`；其余按通用错误信封。

说明：L0 列表的 `AgentDescriptor` **包含一句话 `description`**，且 **MUST NOT 返回 `instructions` 详细内容**（实现为 `null`，即使实例已设置详细说明）；详细说明只在 L1 单查返回，保持目录载荷短小。

#### `GET /api/v1/topology`

- 查询参数：`agentType`（精确）、`health`（忽略大小写）、`agentId`（精确）；均可选。
- 节点：active 且 `listed=true` 的 `AgentInstance`；边：两端都在节点集合中的有效 `PARENT_OF`/`PEER` 关系（`TopologyService.topology` 现有语义）。
- 应用过滤后裁剪边：只保留 `fromAgentId`/`toAgentId` 都仍在过滤后节点集合中的边；`listed=false` 的节点/边不出现。
- 响应：`TopologyGraph { generatedAt, nodes, edges }`（现有 `TopologyGraph` record）。
- 无 per-subject 过滤：`listed` 只控制公开性；所有通过认证的调用方看到相同的公开拓扑结果。

### 3.2 L1 · 描述（HTTP）

#### `GET /api/v1/agents/{agentId}`

- 认证：同上；认证失败 401，不进入目录查询。
- `agentId` 不存在（从未注册）→ 404 `E_NOT_FOUND`。
- 存在则返回 200 `AgentDescriptor`（§2.2），统一来自 `DirectoryService.get(agentId)` + `ConnectionService.health(agentId)`：
  - `listed=false` 的已注册实例：直接按已知 `agentId` 查询仍返回 200，`listed=false`（`listed` 只控制 L0 公开目录/拓扑，不是访问授权；见 [ADR 0046](../../decisions/0046-agent-discovery-protocol.md)）。
  - 已撤销实例：返回 200，`revokedAt` 非空，`health` 为 `OFFLINE`；管理面/诊断可读取，L3 命令路由仍按 v42 拒绝（404/不可用）。
  - 健康变化不写库：`ONLINE` 由当前有效连接/心跳派生；断开/超时后变为 `OFFLINE`。
  - `hello` 更新 `agentType`/`runtimeRef`/`displayName`/`protocolVersion`/`catalogVersion`/`description`/`instructions`/`capabilitySummary`/`metadata`；`listed` 只能由管理面注册或 `POST /api/v1/admin/instances/{agentId}/listed` 更新控制，`hello` 即使携带 `listed` 也忽略。`description`/`instructions` 缺失、`null`、空串或仅空白不覆盖已有值；超过长度上限（`description` >1024 Unicode 字符或 `instructions` >32 KiB UTF-8）返回 `E_VALIDATION`（管理面 HTTP 400 / Gateway error 帧）。
  - L1 单查返回 `description` 与详细 `instructions`；L0 列表只返回 `description`，`instructions` 为 `null`（不返回详细内容）。
- 管理面更新 `listed`：`POST /api/v1/admin/instances/{agentId}/listed`，管理面认证（`X-Admin-Token`），请求体 `{"listed": boolean}`；返回更新后的 `AgentDescriptor`；`listed` 非布尔返回 400 `E_VALIDATION`，实例不存在/已撤销返回 404 `E_NOT_FOUND`。
- **不增加** WSS `describe` 帧或路由到实例的 `agent.describe` RPC：L1 是目录摘要（v41 `agent.describe` 的摘要缓存实现）；L2 需要实时 catalog 时再走 help。

### 3.3 L2 · 帮助目录（HTTP）

#### `GET /api/v1/agents/{agentId}/help`

- 查询参数：`operation`（可选，精确 operation 名）。
- 前置校验顺序（与现有 `AgentDirectoryController.help` 一致）：
  1. `callers.authenticate(...)` → 401 `E_UNAUTHORIZED`；得到 `sourceRef`；
  2. `directory.getActive(agentId)` → 不存在或已撤销 404 `E_NOT_FOUND`；
  3. 解析当前连接 → 离线/无连接/旧连接/写失败 503 `E_UNAVAILABLE`；
  4. 发送 `catalog.request`（含 `sourceRef`），等待 `catalog.response`（超时 5 秒）→ 504 `E_UNKNOWN`；
  5. 响应存在合法 `error` 对象（含 `{}`）→ 422 `E_UNSUPPORTED`（`message` 缺失/空白用默认消息）；`error` 非对象或 `message`/`code` 非字符串、`operations` 缺失/非法/字段非法/重名 → 400 `E_VALIDATION`；
  6. 若指定 `operation`，从已返回且已完成目标侧过滤的 catalog 中按 `name` 精确筛选；不存在 → 404 `E_NOT_FOUND`；
  7. 返回 `200`：`operation` 为空时返回 `OperationSummary[]`（CLI `--help` 式命令清单，字段见 §2.2）；`operation` 指定时返回单个完整 `OperationDescriptor`（含 schema、errors、examples 等重字段）。
- **语义边界**：网络层不检查 `requiredActions`、不做 per-subject 过滤、不把 `sourceRef` 再映射为主体权限；目标 Agent 的返回列表就是本次可见集合。目标过滤后不包含的 operation，在网络层与“不存在”一致，均为 404。目标 WSS 始终返回完整 descriptors；列表的 `OperationSummary` 是网络层对完整 catalog 的通用投影，不改变可见集合。
- 网络层不缓存 catalog（每次 help 实时向在线实例请求）；不落库；不审计业务拒绝。

### 3.4 L2 · Gateway WSS 帧（v1 向后兼容扩展）

#### `catalog.request`（Gateway → Agent）

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `v` | integer | 是 | 固定 `1` |
| `type` | string | 是 | `catalog.request` |
| `requestId` | string | 是 | 网络生成，配对 `catalog.response` |
| `connectionId` | string | 是 | 当前连接 |
| `epoch` | integer | 是 | 当前连接 epoch |
| `sourceRef` | string | 否（v43 网络**应发送**；v42 网络不发送） | 网络认证得到的 opaque 调用方标识；匿名调用方为 `anonymous`；不是调用方自报（网络层生成） |

规则：

- 除 `v`/`type` 外字段由 v1 post-hello 规则校验；`connectionId`/`epoch` 必须匹配当前连接。
- 目标 Agent 必须只信任顶层 `sourceRef`（由网络注入），忽略 `headers` 或任何自报的 `sourceRef`/`fromAgentId`/`from*` 字段；原始 `Authorization` token 永不出现在帧中。
- 旧网络不发送 `sourceRef` 时，目标应把它视为“未知调用方”，返回默认可见集合（不得默认当作全权限）；支持调用方过滤的目标必须依赖 v43 网络提供的 `sourceRef`。

#### `catalog.response`（Agent → Gateway）

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `v` | integer | 是 | `1` |
| `type` | string | 是 | `catalog.response` |
| `requestId` | string | 是 | 对应请求；未知/过期 requestId → 网络返回 `E_CONFLICT` 错误帧（现有语义） |
| `connectionId` | string | 是 | 当前连接 |
| `epoch` | integer | 是 | 当前 epoch |
| `operations` | array<OperationDescriptor> | 是（无 `error` 时） | 目标按 `sourceRef` 过滤后的 operation 列表；必须为数组，条目按 §2.2 校验 |
| `error` | object | 否 | 目标无法提供 catalog 时使用；`{message?: string, code?: string}`；存在且为对象时网络映射为 422 `E_UNSUPPORTED`，`message` 缺失/空白/空对象使用网络默认消息；非对象或 `message`/`code` 非字符串按信封非法返回 400 `E_VALIDATION` |

- 响应必须匹配当前 `agentId` + `connectionId` + `epoch` + `requestId`；`GatewayOperationCatalog.complete` 已验证失败返回 false，`GatewayWebSocketHandler.handleCatalogResponse` 发送 `E_CONFLICT`。
- 迟到的旧连接/旧 epoch/旧 requestId 响应不推进任何等待者；仅可能触发协议错误帧，不影响当前 catalog。

#### `OperationDescriptor` 规范化与校验

- 网络层对每个 `operations` 条目执行 §2.2 表校验；校验失败整体返回 400 `E_VALIDATION`（不返回部分 catalog）。
- 规范化默认值：`version="v1"`、`description=""`、`inputSchema={}`、`outputSchema={}`、`requiredActions=[]`、`idempotent=false`、`errors=[]`、`examples=[]`、`metadata={}`；`sideEffect`/`timeoutMs` 缺省固定为显式 `null`。
- 网络层不解释 `inputSchema`/`outputSchema` 内容、不执行 `requiredActions`、不依据 `sideEffect` 拦截；目标返回什么可见集合，调用方就拿到什么集合（再经可选 `operation` 名过滤）。
- HTTP `/help` 无 `operation` 参数时，网络层对校验后的完整 descriptors 做 `OperationSummary` 投影（§2.2），只返回摘要字段；带 `?operation=` 时返回完整 `OperationDescriptor`。投影属于协议信封处理，不是业务过滤。

#### 示例

```json
{
  "v": 1,
  "type": "catalog.request",
  "requestId": "catalog-8f2c...",
  "connectionId": "conn-1",
  "epoch": 1,
  "sourceRef": "main-agent:alice"
}
```

```json
{
  "v": 1,
  "type": "catalog.response",
  "requestId": "catalog-8f2c...",
  "connectionId": "conn-1",
  "epoch": 1,
  "operations": [
    {
      "name": "session.create",
      "version": "v1",
      "description": "Create a session",
      "inputSchema": { "type": "object", "properties": { "title": { "type": "string" } } },
      "outputSchema": { "type": "object" },
      "sideEffect": "WRITE",
      "requiredActions": ["session.create"],
      "idempotent": false,
      "timeoutMs": 15000,
      "errors": ["E_REJECTED"],
      "examples": ["{\"title\":\"Demo\"}"],
      "metadata": { "ui": { "group": "sessions" } }
    }
  ]
}
```

### 3.5 错误与重试语义

| 场景 | HTTP 状态 | `error.code` | `retryable` |
|---|---|---|---|
| 缺/非法 caller token | 401 | `E_UNAUTHORIZED` | false |
| 参数类型非法/`catalog.response` 信封非法/重名/`description`或`instructions`超长 | 400 | `E_VALIDATION` | false |
| agent 不存在、已撤销、`?operation=` 不在过滤后 catalog | 404 | `E_NOT_FOUND` | false |
| 目标离线/无当前连接/连接失效/发送失败 | 503 | `E_UNAVAILABLE` | true |
| catalog 5 秒超时 | 504 | `E_UNKNOWN` | true |
| 目标 `catalog.response.error` | 422 | `E_UNSUPPORTED` | false |
| 未预期服务错误 | 500 | `E_INTERNAL` | false |

### 3.6 兼容矩阵（协议保持 v1）

| 组合 | 行为 |
|---|---|
| v43 网络 ↔ v42 实例 | v43 网络发送含 `sourceRef` 的 `catalog.request`；v42 实例忽略未知字段并返回 `{name, description?, metadata?}`；v43 网络按可选字段默认值规范化并投影 summary/返回 full。v42 实例不做调用方过滤，返回其完整 catalog（部署方需知晓）；v42 `hello` 不带 `description`/`instructions`，两列保持 `null` |
| v42 网络 ↔ v43 实例 | v42 网络不发送 `sourceRef`；v43 实例把缺失视为未知调用方，返回默认可见集合；v42 网络只读取 `name/description/metadata` 并忽略新增字段，仍返回 200；v42 网络忽略 `hello` 中新增的 `description`/`instructions` |
| v43 网络 ↔ v43 实例 | 完整 `sourceRef` 传递、目标按调用方过滤、operation 全字段校验与返回、L0/L1 渐进描述 |
| HTTP 旧客户端 | `GET /api/v1/agents`、`/agents/{id}`、`/topology` 保持既有字段，只新增可选 `description`/`instructions`（`instructions` 仅在单查）；`/help` 列表保持 `name/description/metadata` 并增加摘要字段（旧 JSON 客户端忽略未知字段）；`?operation=` 返回完整 descriptor |

不改变 `v`/`type`/帧名；不新增 WSS 帧类型；数据库只新增一次加法迁移 V2（`description`/`instructions` 可空列，无新表/索引）。若未来需要破坏性变更（例如移除字段/改变语义），使用新 major/新协议版本并另立 ADR。部署/回滚注意：V2 是加法列，数据对 v42 兼容；若需回退到只识别 V1 的旧二进制，需按发布流程确认其 Flyway 对已应用新迁移的校验策略。

## 4. 分期

| 期 | 交付 | 验收 |
|---|---|---|
| **期 1（本单元）** | L0–L2 协议设计文档（借鉴 Skill 渐进披露：L0 一句话 `description`、L1 详细 `instructions`、L2 CLI help 列表/单命令）+ [ADR 0046](../../decisions/0046-agent-discovery-protocol.md) | 设计已由所有者确认定稿；`check_docs.py`、ADR 编号检查通过；Q1–Q5 已定 |
| **期 2（实现单元，2026-12-25 已完成）** | 在 `services/agent-network` 实现本设计的增量：新增 `V2__agent_discovery_profile.sql`（`description`/`instructions` 可空列）；管理面注册与 `hello` 接受可选字段；L0 列表带 `description`、`instructions` 为 `null`；`OperationCatalogGateway.fetch` 增加 `sourceRef`；`AgentDirectoryController.help` 传认证后的 `sourceRef`，列表投影 `OperationSummary[]` / 单 operation 返回完整 `OperationDescriptor`；扩展 `OperationDescriptor`；`GatewayOperationCatalog` 校验/规范化；新增 L0–L2、V2 迁移契约测试与 v42 兼容测试；必要时更新实现文档 | T1–T6、T8 通过；T7 网络侧通过（实例侧待 T9）；v42 原有 68 个测试不回归；仅 V2 加法迁移；无 `core` 依赖 |
| **期 3（后续）** | 参考 Project Agent Adapter 按本协议提供 L0/L1 摘要与按 `sourceRef` 过滤的 L2 catalog；Main Agent/UI 消费 L0–L2；v44 目标侧 Grant/委托 | T9 真实实例端到端发现→describe→help→调用；按主体过滤/撤销由目标侧验收 |

## 5. 已定问题（2026-12-25 所有者确认）

1. **Q1：持有 `agentId` 的已认证调用方是否应能直接 `GET /api/v1/agents/{agentId}` 读取 `listed=false` 的描述？**
   决定：**允许**（保持 v42 行为）。`listed` 只控制公开目录/拓扑，目标 Agent 才决定后续访问；若产品要求“按 ID 也不可见”，需要在 v44/目标侧引入可验证凭据或授权查找，不能悄悄把 per-subject 过滤塞回网络层。
2. **Q2：L1 `describe` 是否需要每次路由到实例获取实时描述，而不是使用目录/`hello` 摘要？**
   决定：**不新增实时 describe RPC**，保持目录摘要；只有当出现“离线也要可描述且摘要字段不够”的明确需求时，再增加一个通用、非业务的 describe 路由并单独评审。
3. **Q3：L2 的调用方上下文是否只传 `sourceRef`，还是需要额外的 opaque caller context / headers？**
   决定：**v1 只传网络认证的 `sourceRef`**；不在 `catalog.request` 转发原始 token/任意 HTTP headers；若目标需要更多调用方上下文，由目标侧通过命令 `headers` 或后续扩展字段处理。
4. **Q4：L0 是否需要在网络层增加 tag/关键字/语义搜索？**
   决定：**不在网络层做**；只保留结构化过滤（`agentType`/`capability`/`health`）与游标分页；语义检索/排序由 Main Agent 或未来独立索引服务负责，目录规模增长后再评估。
5. **Q5：L0/L1/L2 读取是否要逐次审计？**
   决定：**不新增逐次目录读取审计**；L2 的 help 访问由目标 Agent 按自己的安全策略审计；网络层保留 v42 的传输/路由/协议错误审计，不记录业务 ALLOW/DENY。
