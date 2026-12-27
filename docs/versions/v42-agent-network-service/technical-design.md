# v42 · Agent Network 独立服务与实例接入（P1b）· 技术设计

> 状态：已定稿（2026-12-25，所有者确认薄网络模型与最终审计）。
>
> PRD：[prd.md](prd.md) · 测试方案：[test-plan.md](test-plan.md)
> 架构图：[agent-network-topology-v42.html](../../architecture/agent-collaboration/agent-network-topology-v42.html)
> Gateway 接入协议：[gateway-protocol.md](gateway-protocol.md)
> 边界决议：[ADR 0041 · 独立服务与自带数据库](../../decisions/0041-agent-network-service-boundary.md)
> 拓扑决议：[ADR 0042 · AgentInstance 是唯一网络节点](../../decisions/0042-agent-network-topology-model.md)
> 生命周期决议：[ADR 0043 · 注册与在线分离](../../decisions/0043-registration-vs-online-lifecycle.md)
> 薄网络决议：[ADR 0044 · 网络层只做拓扑与转发，授权归目标 Agent](../../decisions/0044-network-routing-vs-endpoint-authorization.md)
> Gateway/异步命令决议：[ADR 0045 · Gateway 接入契约与异步命令语义](../../decisions/0045-gateway-contract-and-async-command-semantics.md)
> 契约基线：[v41 技术设计](../v41-agent-network-foundation/technical-design.md)

## 1. 架构

### 1.1 边界与核心模型

`services/agent-network` 是独立可部署的 **Agent 网络传输/目录服务**。它只依赖 JDK、Spring Boot（Web/WebSocket/JDBC/Actuator）、PostgreSQL/Flyway 和本服务自己的代码；v42 不引入 JWT/JWKS/Nimbus 依赖。**不依赖 `core` 的构建、类路径、业务模型、数据库适配器或 migration**。数据库实例/角色由部署提供，Agent Network 自己拥有 `agent_network` schema、Flyway migration、迁移历史、连接池和 repository（见 [ADR 0041](../../decisions/0041-agent-network-service-boundary.md)）。

核心原则（见 [ADR 0042](../../decisions/0042-agent-network-topology-model.md)、[ADR 0044](../../decisions/0044-network-routing-vs-endpoint-authorization.md)）：

- **`AgentInstance` 是唯一网络节点**：`agentId` 是寻址、路由、连接、命令、审计的主键；
- **没有抽象 Node，也没有 `node_type`**：不建 `network_nodes` / `network_node_links` / `node_connections` / `network_node_credentials`；
- **Gateway 是接入基础设施/适配器，不属于网络层核心，也不是网络节点**：负责 `/ws/agent-gateway` 的 WSS 接入、实例凭据认证、连接注册、心跳、epoch/fencing、命令路由和事件转发；网络核心通过 `AgentTransport`/连接注册端口对接 Gateway，不在核心 domain/application 内实现 WSS 或会话状态；
- **网络层只做拓扑、连接认证和转发**：
  - 网络层负责：实例接入认证、连接与 `agentId` 绑定、目录/拓扑、在线状态、路由、幂等、超时、传输审计；
  - 网络层**不做**：owner 匹配、Grant 授权、委托令牌验证、业务审批、可见性权限过滤、业务资源权限；
  - 目标 Agent 收到消息后，自行验证调用方身份、owner、Grant、委托和业务规则；
- **运行环境属性由 AgentInstance/Adapter 暴露**：`runtimeRef`、`metadata` 是通用的不透明属性，网络核心不解释、不分叉；
- **一个 JVM / Host 可以承载多个 Runtime/AgentInstance**：每个 Runtime 有自己的 `agentId`、实例凭据、数据目录、连接和审计；不把多个 subject 合并成一个 AgentInstance；
- **注册与在线分离**（见 [ADR 0043](../../decisions/0043-registration-vs-online-lifecycle.md)）：
  - 注册 = AgentInstance 在 Directory 的持久身份（`registeredAt`）；Runtime 未启动时 API 派生 `health=OFFLINE`；
  - 在线 = Runtime 启动、认证连接、hello、心跳正常后由 `ConnectionHub` 的内存连接态派生 `health=ONLINE`；网络层不把 `health` 写成持久列；
  - Runtime 激活 trigger（访问/任务拉起、空闲回收、进程退出等）属于 Agent 实例/宿主/调用方侧，不归网络层；网络层不主动启动或唤醒 Runtime；
- v42 采用 **A 部署：每 AgentInstance 一条出站 WSS + 实例凭据**；Agent 间调用复用双方各自的 Gateway WSS，由 Gateway 路由，不建立 Agent 对 Agent 的直连 WSS；未来 B 形态（同 Host 连接复用多实例）是传输优化，不改变 AgentInstance 作为网络节点的模型；
- **身份与授权边界**：
  - 网络层只保证“连接来自哪个 agentId / 调用方身份不可伪造”（连接级认证）；
  - 目标 Agent 决定“这个调用方可不可以访问我、能不能执行这个 operation”（端点侧授权）；
  - `owner_subject_id`、Grant、Delegation、审批、业务角色都不属于网络层数据模型；如果 Agent 需要对外展示 owner，可以作为不透明 `metadata` 暴露，网络层不解释、不用于路由。

```text
                         ┌─────────────────────────────────────────────────────────────┐
                         │        Agent Network Service (services/agent-network)        │
                         │                                                             │
  Caller / Agent ───────►│  adapter/http (REST + SSE)                                  │
  (connection auth)      │        │                                                    │
                         │        ▼                                                    │
                         │  DirectoryService / CommandService / ConnectionService      │
                         │  EventService / TopologyService                             │
                         │  Transport/Routing layer (no owner/Grant authorizer)        │
                         │        │                       │                            │
                         │        ▼                       ▼                            │
                         │  adapter/postgres          adapter/gateway (WSS)            │
                         │  AgentNetworkDatabase      ConnectionHub / Gateway          │
                         │  schema agent_network      /ws/agent-gateway                │
                         └────────┬──────────────────────────────┬─────────────────────┘
                                  │ JDBC                         │ WSS (per AgentInstance)
                                  ▼                              ▼
                         PostgreSQL (instance/role       Agent Runtime / Host JVM
                         provided by deployment)         ├── Runtime A → agent-a
                         schema agent_network            └── Runtime B → agent-b
                                                          （同一 JVM 可承载多个 Runtime）
                                                                  │
                                                                  │
                                                         External Runtime(s)
                                                         （本地/远程实现细节）
```

**职责边界：**

- v42 实现位于 `network.service.*`：`network.service.domain` / `network.service.application` 只含通用网络核心与端口，不依赖 `network.service.adapter.*`、`network.service.config.*`、`core`（`io.github.grandtheory.moss.{domain,application,adapter,portal,harness,arch}.*`）、DSH、Portal 或 harness；
- `network.service.adapter.*` 依赖 `network.service.application` 端口与 `network.service.domain`，反向不依赖；v41 的 `network.domain`/`network.application` 仅作为基线与回归测试保留，不装配进 v42 服务；
- 网络核心只定义通用协议与端口；具体 Agent 的业务 Adapter/实例运行时位于网络服务之外，由 Adapter 接入；ArchUnit 检查核心不依赖任何业务 Adapter；
- Runtime 的启动/回收/退出等生命周期逻辑属于 Agent 实例/宿主侧，不进入网络服务；它们只通过实例 Adapter 产生「Runtime 启动 → WSS 连接 → 在线」或「Runtime 停止 → 断线 → 离线」结果；
- 目标 Agent 的授权逻辑（owner、Grant、委托、审批、业务规则）不属于网络服务；网络层只转发调用方提供的 opaque headers/claims，由目标 Agent 自行校验。

### 1.2 组件与代码落点

v42 服务实现位于 `services/agent-network/src/main/java/io/github/grandtheory/moss/network/service/`，使用
`io.github.grandtheory.moss.network.service.*` 包；v41 的 `network.domain` / `network.application` 类保留在
同一模块中作为 v41 契约基线与回归测试，但 **v42 服务不装配、不依赖它们**（`AgentNetworkApplication` 只扫描
`network.service` 包；ArchUnit 只扫描 `network.service`）。v42 的 `AgentInstance` / `AgentDirectory` 等是
面向薄网络模型的精简契约，不复用 v41 含 owner/Grant/Delegation 的模型。

v42 实现的组件落点：

| 组件 | 文件 / 包 | 职责 |
|---|---|---|
| 服务入口 | `service/AgentNetworkApplication.java` | Spring Boot 入口、独立进程启动 |
| 配置 | `service/config/AgentNetworkProperties.java`、`NetworkBeans.java`、`WebConfig.java`、`GatewayBootstrap.java`、`HeartbeatScheduler.java`、`CommandSweeper.java`、`AgentNetworkHealthIndicator.java` | DB、端口、WSS、心跳/命令清扫、入口认证配置与 Bean |
| 自有数据库 | `service/adapter/postgres/AgentNetworkDatabase.java`、`AgentNetworkSettings.java` | HikariCP + Flyway（`classpath:db/agent-network/migration`，schema `agent_network`）；连接初始化设置 search_path |
| 持久化适配器 | `service/adapter/postgres/JdbcAgentDirectory.java`、`JdbcAuditStore.java`、`JdbcCredentialStore.java`、`JdbcGatewayStore.java`、`JdbcConnectionStore.java`、`JdbcCommandStore.java`、`JdbcRelationStore.java`、`JsonCodec.java` | 映射目录/凭据/连接/命令/关系/Gateway/审计端口；不引用 core |
| 领域模型 | `service/domain/AgentInstance.java`、`AgentRelation.java`、`TopologyGraph.java`（内含 `TopologyNode`/`TopologyEdge`）、`AgentGateway.java`、`AgentConnection.java`、`AgentCredential.java`、`AgentCommand.java`、`AgentEvent.java`、`AgentHealth.java` 等 | AgentInstance 顶点、Agent 关系边、连接与命令元数据；无 Node 实体、无 owner/visibility/Grant 字段 |
| 拓扑/目录/命令/连接/事件服务 | `service/application/DirectoryService.java`、`CredentialService.java`、`GatewayService.java`、`ConnectionService.java`、`CommandService.java`、`EventService.java`、`TopologyService.java`、`AuditService.java` | 目录、凭据、连接生命周期、命令路由/状态机、内存事件回放与拓扑；不做 per-subject 权限过滤 |
| 端口 | `service/application/port/AgentDirectory.java`、`CredentialStore.java`、`GatewayStore.java`、`ConnectionRegistry.java`、`CommandStore.java`、`AgentRelationStore.java`、`AuditStore.java`、`AgentTransport.java`、`EventStore.java`、`LiveSessionControl.java`、`OperationCatalogGateway.java`、`CallerAuthenticator.java` | 应用层依赖抽象，适配器实现 |
| 入口身份认证 | `service/adapter/security/HttpCallerAuthenticator.java`、`AdminAuthInterceptor.java` | 静态 opaque token→`sourceRef` 映射（或显式允许的 `anonymous`）；不做 owner/Grant/委托判断；管理面独立 `X-Admin-Token`/Bearer 校验 |
| 接入适配器（Gateway） | `service/adapter/gateway/GatewayWebSocketHandler.java`、`GatewayHandshakeInterceptor.java`、`GatewayWebSocketConfig.java`、`ConnectionHub.java`、`GatewaySession.java`、`GatewayAgentTransport.java`、`GatewayOperationCatalog.java`、`GatewayFrameCodec.java`、`HeartbeatMonitor.java`、`InMemoryEventStore.java` | **Gateway 接入基础设施/适配器**：实例 WSS 认证、hello/心跳、per-agent 连接/epoch/fencing、command/ack/result/event、catalog/subscribe/event_ack；连接生命周期通过 `ConnectionRegistry` 端口交给核心 |
| 北向 API | `service/adapter/http/AgentDirectoryController.java`、`AgentCommandController.java`、`AgentEventController.java`、`AdminController.java`、`ApiExceptionHandler.java`、`ApiModels.java`、`ApiMapper.java` | REST + SSE + 管理面；错误码映射与传输审计 |
| 架构守护 | `src/test/java/io/github/grandtheory/moss/network/service/AgentNetworkArchitectureTest.java` | 禁止 v42 核心依赖 adapter/core/DSH/Portal；禁止 Grant/Delegation 业务授权；v41 harness 测试保持原样 |

### 1.3 启动、注册、激活与离线

1. `AgentNetworkApplication` 启动，读取 `AgentNetworkProperties`；
2. `AgentNetworkDatabase.open(settings)` 建立自己的 HikariCP，执行 `Flyway.configure().schemas("agent_network").defaultSchema("agent_network").locations("classpath:db/agent-network/migration").load().migrate()`；失败直接启动失败；
3. `NetworkBeans` 将 PG 版 `AgentDirectory`、`CredentialStore`、`GatewayStore`、`ConnectionRegistry`、`CommandStore`、`AgentRelationStore`、`AuditStore`、`AgentTransport`（Gateway）、`EventStore` 与 `LiveSessionControl` 注入 `DirectoryService`/`CredentialService`/`GatewayService`/`ConnectionService`/`CommandService`/`EventService`/`TopologyService`；
4. **注册**：管理面/部署 bootstrap 创建 AgentInstance 记录并颁发实例凭据（持久；`registeredAt` 写入；`listed` 默认 `false`；此时尚无连接，API 派生 `health=OFFLINE`）；
5. **激活**：Agent 实例/宿主/调用方侧的 trigger 启动 Runtime（网络层不定义该 trigger；触发策略由实例/宿主侧决定）；
6. Runtime 用实例凭据连接 Gateway，发送 `hello`，Gateway 校验凭据与注册记录后调用核心 `ConnectionRegistry.open(...)`（原子关闭旧连接、分配 epoch、写入 `agent_connections`）并在 `ConnectionHub` 保存在线会话；DB 只在连接建立/切换/关闭时写；心跳只更新 Gateway 内存，不逐次写表；
7. Runtime 停止/被销毁/断线/心跳超时：关闭连接并更新 `agent_connections` 状态，`ConnectionHub` 移除连接，API 派生 `health=OFFLINE`；**注册记录、agentId、凭据保留**；
8. 网络层只做连接认证、目录、拓扑、路由、命令元数据与传输审计；命令 args/headers/结果正文/事件正文不写入 `agent_network` 表；实例侧 durable inbox/outbox 负责执行、业务授权与事件重放。

## 2. 数据模型

### 2.0 分层总览

全部表在 `agent_network` schema，由 `services/agent-network` 自己的 Flyway 管理；数据库实例/角色/database 由部署提供，服务不执行 `CREATE DATABASE`。

```text
┌─────────────────────────────────────────────────────────────────────┐
│ 1. 网络拓扑层 topology                                              │
│   agent_instances（唯一网络节点/顶点；含 runtimeRef / metadata 属性）  │
│   agent_relations（PARENT_OF / PEER 逻辑边）                         │
├─────────────────────────────────────────────────────────────────────┤
│ 2. 身份与接入层 identity / access                                   │
│   agent_instance_credentials（实例接入凭据；只存 hash）              │
│   agent_gateways（Gateway 基础设施注册表；不是拓扑节点）             │
├─────────────────────────────────────────────────────────────────────┤
│ 3. 连接与路由层 transport / routing                                 │
│   agent_connections（per-AgentInstance WSS 连接/epoch）             │
│   agent_commands（命令路由元数据，不存 args/正文）                   │
├─────────────────────────────────────────────────────────────────────┤
│ 4. 审计与运维层 audit                                               │
│   agent_audit（append-only，传输/路由审计）                         │
└─────────────────────────────────────────────────────────────────────┘
```

**不建的表：** `network_nodes`、`network_node_links`、`node_connections`、`network_node_credentials`、`agent_events`、`agent_subscriptions`、`agent_outbox`、`agent_grants`、`agent_delegations`、审批表/审批状态表。

> 网络层不建 `agent_grants` / `agent_delegations`：owner、Grant、委托令牌、审批、业务权限属于目标 Agent/Adapter 的策略层，不属于通用网络存储。

### 2.1 第 1 层：网络拓扑层 topology

#### 1) `agent_instances` · Agent 实例（唯一网络节点）

| 列 | 类型 | 空 | 说明 |
|---|---|---|---|
| `agent_id` | text | 否 | PK；稳定网络身份；寻址/路由/连接/审计主键 |
| `agent_type` | text | 是 | **可空 free text**；由 Adapter/实例定义的分类标签（如 `example.agent`）；网络层不解释、不用于授权 |
| `runtime_ref` | text | 是 | 不透明运行引用（Host/进程/JVM 标识；网络不解释） |
| `display_name` | text | 是 | 展示名；可空；更详细的描述放 `metadata` |
| `protocol_version` | text | 否 | 协议版本协商；默认 `v1` |
| `catalog_version` | text | 否 | 操作目录版本，默认 `v1` |
| `capability_summary` | jsonb | 否 | 目录/过滤摘要，**不是权威 schema**；默认 `{}` |
| `listed` | boolean | 否 | 是否公开出现在目录/拓扑列表，**不是访问权限**；默认 `false` |
| `registered_at` | timestamptz | 否 | 注册时间；有行 = 已注册 |
| `updated_at` / `revoked_at` | timestamptz | 否/是 | 更新时间 / 永久撤销（与 OFFLINE 不同） |
| `metadata` | jsonb | 否 | 不透明扩展元数据/标签（由实例/Adapter 定义；网络层不解释；默认 `{}`） |

约束与索引：

```text
PRIMARY KEY (agent_id)
INDEX (agent_type)
INDEX (listed)
INDEX (catalog_version)
-- metadata 是通用 jsonb，不建立依赖业务键的表达式索引
```

说明：

- **`agent_type` 可为空**：没有统一规范时，空值表示“未分类”；有值时只做目录展示/过滤，不参与路由和授权；
- **没有 `owner_subject_id` 列**：owner 是目标 Agent 自己的归属/策略信息，不是网络拓扑字段；如果 Agent 想公开，可放进自己发布的 `metadata`，网络层原样返回但不解释；
- **没有 `visibility` 列**：`listed` 只控制是否公开出现在目录/拓扑中；目标 Agent 决定谁能调用它；
- **`metadata` 不是业务策略引擎**：网络层只存储/返回，不根据其中的键做授权判断。

**注册 vs 在线：** 行存在表示 Registered；`revoked_at` 非空是永久撤销，不等于离线。

**在线状态与心跳（不逐次写表）：**

- `health` 不是 `agent_instances` 的持久列，而是 API/拓扑读取时从 `ConnectionHub` 派生的运行时值：
  - 有当前连接（hello 成功即初始化 `lastHeartbeatAt`）且最近心跳在超时窗口内 → `ONLINE`；
  - 无当前连接、已断线或心跳超时 → `OFFLINE`；
- 网络层只表达传输可达性，不定义 `DEGRADED`/`UNKNOWN`；更丰富的健康/业务状态由目标 Agent 在自身接口/metadata 中提供；
- 心跳帧（默认间隔 15s、超时 3 个间隔）只更新 `ConnectionHub` 内存中的 `lastHeartbeatAt`，**不写数据库**；
- 数据库只在以下事件写入：
  - 注册/元数据变更/撤销：`agent_instances`；
  - 连接建立/重连替换/断开/心跳超时关闭：`agent_connections`；
  - 不为每次心跳更新 `agent_instances` 或 `agent_connections`；
- 服务启动时 `ConnectionHub` 为空；历史 `agent_connections` 中残留的 `CONNECTED`/`DRAINING` 行置为 `CLOSED`（`close_reason=GATEWAY_RESTART`），所有实例在重新连接前均为 `OFFLINE`；
- `open`/`hello` 成功即初始化 `lastHeartbeatAt` 并派生 `ONLINE`，此后心跳刷新；心跳超时/断线后派生 `OFFLINE`；
- 未来多 Gateway 复制时再评估共享 presence（Redis TTL 等）；v42 单 Gateway 不为多实例预留逐心跳持久化。

#### 2) `agent_relations` · Agent 之间的逻辑关系（拓扑边）

| 列 | 类型 | 空 | 说明 |
|---|---|---|---|
| `relation_id` | text | 否 | PK |
| `relation_type` | text | 否 | `PARENT_OF` / `PEER` |
| `from_agent_id` | text | 否 | 源 Agent，引用 `agent_instances` |
| `to_agent_id` | text | 否 | 目标 Agent，引用 `agent_instances` |
| `status` | text | 否 | `ACTIVE` / `SUSPENDED` / `REVOKED`；**关系是否生效以 status 为准** |
| `attributes` | jsonb | 否 | 关系扩展属性；默认 `{}` |
| `created_at` / `updated_at` / `revoked_at` | timestamptz | 否/否/是 | 时间线；`revoked_at` 仅记录撤销时间，不用于判断 |

语义：`PARENT_OF` 有向 parent→child；`PEER` 对称，应用层按 `from_agent_id < to_agent_id` 规范化；`CHECK (from_agent_id <> to_agent_id)`；`CHECK (status IN ('ACTIVE','SUSPENDED','REVOKED'))`；唯一未撤销 `(relation_type, from_agent_id, to_agent_id) WHERE status <> 'REVOKED'`；索引 `(from_agent_id)`、`(to_agent_id)`。拓扑查询只返回 `status = 'ACTIVE'` 的边；`status` 是权威字段，`revoked_at` 只作撤销时间记录。

关系边只表达拓扑声明，不是权限：网络层不根据 `PARENT_OF`/`PEER` 授予调用权，也不根据关系推导委托。`DELEGATES`、`GRANTS` 不是网络拓扑边；委托/授权属于目标 Agent 侧策略。关系的写入由管理面/参与实例按控制面规则完成（v42 先提供管理面写入与查询）。

### 2.2 第 2 层：身份与接入层 identity

#### `agent_instance_credentials`

| 列 | 类型 | 空 | 说明 |
|---|---|---|---|
| `credential_id` | text | 否 | PK |
| `agent_id` | text | 否 | 引用 `agent_instances` |
| `token_hash` | bytea | 否 | 高熵随机 token hash；**只存 hash** |
| `issued_at` / `expires_at` / `revoked_at` | timestamptz | 否/是/是 | 生命周期 |
| `last_used_at` | timestamptz | 是 | 最近握手使用时间（不随心跳更新） |

约束：`UNIQUE (token_hash)`；`INDEX (agent_id, revoked_at)`。原始 token 只在创建响应返回一次；轮换产生新行并撤销旧行；撤销立即拒绝 WSS 握手/后续帧。没有 node credentials，也不存在共享的总进程凭据。凭据只证明“这是哪个 agentId 的连接”，不证明业务权限；业务权限由目标 Agent 判断。

#### `agent_gateways` · Gateway 基础设施注册表（不是拓扑节点）

| 列 | 类型 | 空 | 说明 |
|---|---|---|---|
| `gateway_id` | text | 否 | PK；Gateway 部署唯一标识 |
| `protocol_version` | text | 否 | Gateway 接入协议版本 |
| `endpoint` | text | 是 | 独立部署时的内部控制/转发地址；同进程适配器可为空 |
| `capabilities` | jsonb | 否 | Gateway 能力声明（不透明）；默认 `{}` |
| `status` | text | 否 | `ACTIVE` / `DRAINING` / `OFFLINE` |
| `registered_at` / `updated_at` / `revoked_at` | timestamptz | 否/否/是 | 生命周期 |
| `metadata` | jsonb | 否 | 扩展元数据；默认 `{}` |

约束：`PRIMARY KEY (gateway_id)`；`CHECK (status IN ('ACTIVE','DRAINING','OFFLINE'))`。该表只服务于 Gateway Contract 的注册/路由/运维，不进入拓扑图、不参与权限判断；v42 单 Gateway 时可由配置初始化一条记录。

### 2.3 第 3 层：连接与路由层 transport / routing

#### 1) `agent_connections` · per-AgentInstance WSS 连接

| 列 | 类型 | 空 | 说明 |
|---|---|---|---|
| `connection_id` | text | 否 | PK |
| `agent_id` | text | 否 | 引用 `agent_instances` |
| `gateway_id` | text | 否 | Agent Network Service/Gateway 实例标识（运维路由；**不是拓扑节点**） |
| `epoch` | bigint | 否 | per-agent 单调递增；重连/重新激活递增 |
| `state` | text | 否 | `CONNECTED` / `DRAINING` / `CLOSED` |
| `protocol_version` | text | 是 | 协商后协议版本 |
| `connected_at` / `disconnected_at` | timestamptz | 否/是 | 连接/断开时间线 |
| `close_reason` | text | 是 | 如 `SUPERSEDED` / `HEARTBEAT_TIMEOUT` / `RUNTIME_STOPPED` |

连接行逻辑上由 Gateway 通过 `ConnectionRegistry` 维护（v42 可落在 `agent_network` schema，但不是网络核心领域实体；`open`/`close` 契约见 [gateway-protocol.md](gateway-protocol.md)）；约束：唯一活跃 `UNIQUE (agent_id) WHERE state = 'CONNECTED'`；`INDEX (agent_id, epoch DESC)`、`(gateway_id, state)`；`CHECK (epoch > 0)`。重连由 `ConnectionRegistry.open` 原子完成：关闭旧 `CONNECTED` → 分配新 epoch → 插入新 `CONNECTED`；旧 epoch 帧被 fencing 拒绝。连接表不是拓扑边；连接表只在连接/重连/断开/超时时写，心跳不写表。**一行是 AgentInstance ↔ Gateway 的会话事实，不是 Agent 对 Agent 的连接；A→B 消息复用 A、B 各自到 Gateway 的 WSS，不会为每对 Agent 新建连接或新行。**

#### 2) `agent_commands` · 命令路由元数据（不存 payload）

| 列 | 类型 | 空 | 说明 |
|---|---|---|---|
| `command_id` | text | 否 | PK |
| `correlation_id` | text | 是 | 可选：调用方定义的不透明关联/分组键；可跨多条 command/result/event；不是其他命令的外键；为空时按 `command_id` 对应 |
| `idempotency_key` | text | 是 | 可选：调用方幂等键；仅非空时参与跨请求去重 |
| `source_ref` | text | 否 | 已认证发送方的 opaque 引用（如 agentId 或入口调用方 ref）；网络不解释其业务语义 |
| `source_agent_id` | text | 是 | 当发送方是已连接的 AgentInstance 时记录其 agentId，用于把 `result` 回传到源连接；不参与授权 |
| `target_agent_id` | text | 否 | 目标 Agent |
| `operation` | text | 否 | 目标 Agent/Adapter 定义的 opaque 分发键（非网络枚举）；网络只转发/记录；目标按 OperationCatalog 映射到执行器/渲染器；未知 operation 拒绝 `E_UNSUPPORTED` |
| `request_hash` | text | 是 | 同 key 不同请求检测；不存原文 |
| `status` | text | 否 | `ACCEPTED` / `ROUTED` / `ACKED` / `SUCCEEDED` / `FAILED` / `UNKNOWN` |
| `error_code` / `result_ref` | text | 是 | 错误码/可选结果引用；聚合结果覆盖多条命令时可共享同一 `result_ref`；**不存结果正文** |
| `attempts` | int | 否 | 尝试次数（不自动重试非幂等） |
| `connection_id` / `epoch` | text/bigint | 是 | 路由到的连接/epoch |
| `created_at` / `routed_at` / `acked_at` / `completed_at` / `deadline_at` | timestamptz | 否/是 | 时间线 |

约束：`UNIQUE (source_ref, target_agent_id, idempotency_key) WHERE idempotency_key IS NOT NULL`（空 key 不去重）；索引 `(correlation_id) WHERE correlation_id IS NOT NULL`、`(status, created_at)`、`(target_agent_id, created_at)`、`(source_agent_id, created_at)`。状态机：

```text
ACCEPTED ──► ROUTED ──► ACKED ──► SUCCEEDED
  │            │          ├────► FAILED
  ├────────────┼──────────┴────► UNKNOWN   // 超时/结果不明，不伪造成功
  └────────────┴───────────────► FAILED    // 路由/投递/目标拒绝
               └────────────────► SUCCEEDED // 目标可不先 ack 直接返回 result
```

`ACKED` 只表示目标收到/接受命令，不要求立刻有结果；目标 Agent 可以等待同一 `correlation_id` 下的后续命令，聚合完成后统一返回结果。

#### 请求与回复不 1:1（聚合回复）

网络层不强求“一条 command 对应一条 result”：

- 一条 command 可以有 0 条、1 条或多条事件，最终结果可选；
- 多条 command 可以共享一个可选 `correlation_id`，目标 Agent 自行决定合并/追加/修改/取消；
- 目标 Agent 可对每条 command 发 `ack`，最后返回一条聚合 `result`：
  - `commandId`：单条结果；
  - `commandIds[]`：聚合结果，引用多条 command；
  - `correlationId?`：可选关联键；
  - `resultId?`：可选结果 ID，可写入覆盖命令的 `result_ref`；
- `result.error` 可为 `{code, message?}`；`code` 缺失按 `E_REJECTED` 记失败，`message` 原样回传（live WSS/HTTP outcome 含 `errorMessage`，跨重启幂等仅回放元数据）；
- 网络核心在一个本地事务中更新所有被引用 command 的状态；聚合结果只能引用已经路由到该目标/连接的 command；终态不可被后续结果覆盖；
- 同一来源连接上的命令按接收顺序转发；网络层不解释合并、追加、修改、取消等业务语义；
- 若调用方不提供 `correlation_id` / `idempotency_key`，对应字段为 null：不分组、不做跨请求去重；仍可用 `command_id` 和 `result.commandId` 对应单条请求/回复。

字段边界：

- `commandId` / `correlationId` / `idempotencyKey` 分工：
  - `command_id`：单条逻辑 command 的唯一标识；`ack`/`result` 用它核对；
  - `correlation_id`：调用方定义的 opaque 关联/分组键，不是其他命令的外键；同一请求链/会话/任务的多条 command、result、event 可以共用；网络不解释、不校验存在性；
  - `idempotency_key`：可选的幂等去重键，非空时作用域 `(source_ref, target_agent_id, idempotency_key)`；同一 correlation 下可以有多个不同 idempotencyKey 的命令；为空时不做跨请求去重；
  - 若需要表达“这条命令由另一条命令触发”，可以由调用方在 correlation 分组或 opaque headers/args 中携带；网络不解释；
- `source_ref` 只用于幂等作用域和传输审计；网络层不解析它是个人、服务还是 Agent；不同 `source_ref` 使用同一 `idempotency_key` 属于独立作用域（不冲突、不串结果）；同 `source_ref` 下相同 key 但请求指纹（operation/args/headers）不同返回 `E_CONFLICT`；
- `source_agent_id` 是来源 Agent 的可选路由信息：来源是 WSS Agent 时由认证连接绑定，用于把结果回传给源 Agent；来源是外部 HTTP 调用方时为空；
- `operation` 是 opaque 字符串，但它是命令 envelope 的必填分发键：网络层只转发/记录、不解析；目标 Agent 用 `OperationCatalog` 映射执行器或渲染器；无结构化 operation 的 Agent 可以定义通用 fallback（如 `message.raw`），但不要省略该字段；
- `args`、`headers`（如调用方 token、context、delegation、owner 声明）、result 正文、event 正文都不落网络表；
- 目标 Agent 的拒绝/错误以 `result`/`error_code` 原样回传，网络层不做二次授权判断。

**进程内命令结果缓存**：`CommandService` 维护按 `commandId` 索引的 LRU 缓存（最多 10,000 条），保存最近终态 `CommandResult`（含 `result`、`errorMessage`、`resultRef`）供同步等待快速返回和同进程幂等重放；数据库 `agent_commands` 仍是状态/错误码/`resultRef` 的事实源。缓存淘汰或进程重启后，重复幂等请求仍返回 `duplicate=true` 与数据库元数据（`result={}`、`errorMessage=null`、`resultRef` 保留）；迟到/重复结果不覆盖终态缓存、不重复通知源 Agent。超时清扫的 `UNKNOWN` 也写入该缓存（`errorMessage=deadline exceeded`）。

**不建表的内容：** `agent_events`（事件正文/sequence 归实例 outbox）、`agent_subscriptions`（连接态，SSE 用 Last-Event-ID/sinceSeq）、网络侧 `agent_outbox`（v42 只转发，实例 durable inbox/outbox 负责重放）。

### 2.4 第 4 层：审计与运维层 audit

#### `agent_audit`

```text
audit_id bigserial PK / occurred_at / action / decision ACCEPTED|FORWARDED|REJECTED / reason?
source_ref? / agent_id? / gateway_id? / command_id? / correlation_id?
source API|WSS|ADMIN|SYSTEM / remote_addr? / request_id? / metadata jsonb
```

索引 `(occurred_at DESC)`、`(agent_id, occurred_at DESC)`、`(source_ref, occurred_at DESC)`、`(correlation_id)`。只 insert，不 update/delete，不级联删除。

这是**传输/路由审计**，不是业务授权审计：

- 记录：实例注册/撤销、凭据签发/撤销、Gateway 注册/状态变更、连接/断开（正常断开、撤销、手动关闭以及重连替换的旧连接 `DISCONNECT/SUPERSEDED`；Gateway 批量清理/重启以 Gateway 注册/状态审计为汇总，不逐连接写 DISCONNECT）、命令转发、不可达/协议错误；
- 不记录：`ALLOW/DENY` 业务授权结论、owner/Grant/Delegation 明细、业务正文；
- 目标 Agent 的授权结果由目标 Agent 自己的审计记录；网络层只记录“是否成功转发/是否因协议或连接问题拒绝”。

保留策略：`agent_connections` / `agent_commands` 默认 30 天；`agent_audit` 默认 ≥180 天；`agent_instances` 撤销后保留审计期。Flyway `flyway_schema_history` 在 `agent_network` schema 内，不是业务表。

### 2.5 拓扑模型（ADR 0042 / 0044）

**顶点：`listed=true` 的 AgentInstance**（默认包含已注册但 OFFLINE 的 `listed=true` 实例；`health` 是由 `ConnectionHub` 派生的响应字段，不是表列）：

```json
{
  "generatedAt": "2026-12-25T12:00:00Z",
  "nodes": [
    {
      "agentId": "agent-a",
      "agentType": "example.agent",
      "runtimeRef": "runtime-ref:a",
      "metadata": { "key": "value" },
      "displayName": "Agent A",
      "health": "ONLINE",
      "listed": true,
      "registeredAt": "2026-12-20T08:00:00Z"
    },
    {
      "agentId": "agent-b",
      "agentType": null,
      "runtimeRef": "runtime-ref:b",
      "metadata": {},
      "displayName": "Agent B",
      "health": "OFFLINE",
      "listed": true,
      "registeredAt": "2026-12-20T08:00:00Z"
    }
  ],
  "edges": [
    {
      "edgeId": "parent:rel-1",
      "edgeType": "PARENT_OF",
      "fromAgentId": "agent-a",
      "toAgentId": "agent-b",
      "attributes": { "relationId": "rel-1" }
    }
  ]
}
```

边类型：

| 边 | 来源 | 说明 |
|---|---|---|
| `PARENT_OF` | `agent_relations` | 有向父子关系；仅拓扑声明，不是权限 |
| `PEER` | `agent_relations` | 对称对等关系；仅拓扑声明，不是权限 |

- 没有 `DELEGATES` / `GRANTS` 边；授权/委托不属于网络拓扑；
- `agent_connections` 是传输状态，不是拓扑边；
- 可见范围：只返回 `listed=true` 节点，边只在两端都是 `listed=true` 时返回；`listed=false` 节点不泄漏在列表或边中；直接按已知 `agentId` 查询可以返回描述（是否允许调用由目标 Agent 决定）；
- 没有 per-subject 可见性过滤：网络层不保存 subject/Grant；拓扑是目录，不是访问控制表；
- v42 从 PG 读取 `agent_instances` / `agent_relations` 后在应用层组装平铺拓扑图（`listed=true` 节点与两端均为 `listed=true` 的边），不引入图数据库；父子树递归查询留待后续版本。

### 2.6 Migration 与所有权

- Flyway 目录：`services/agent-network/src/main/resources/db/agent-network/migration/`；
- `V1__init.sql` 创建四层表、索引、约束；后续 `V2__...` 递增，禁止改已发布版本；
- `schemas=agent_network`、`defaultSchema=agent_network`；迁移历史在 `agent_network`；
- 数据库实例/角色由部署提供；服务启动不执行 `CREATE DATABASE`；若角色无 `CREATE SCHEMA` 权限，部署初始化脚本先建 schema；
- 服务代码内只有 `AgentNetworkDatabase` 打开连接池并执行 migration；不使用 `core/adapters/postgres`；
- 数据库连接配置来自 `AgentNetworkProperties`/环境变量，密码不入库、不入日志。

## 3. 接口

### 3.1 北向 HTTP API

Base path `/api/v1`。公开 API 需要调用方入口认证：`Authorization: Bearer <callerToken>` 经 `HttpCallerAuthenticator` 映射为 opaque `source_ref`；显式配置 `allow-anonymous-callers=true` 时无 token 才得到保留的 `sourceRef=anonymous`（无效 token 永不降级匿名）。管理面 `/api/v1/admin/**` 需独立管理凭据 `X-Admin-Token: <adminToken>` 或 `Authorization: Bearer <adminToken>`（配置键 `moss.agent-network.admin-token` / `MOSS_AGENT_NETWORK_ADMIN_TOKEN`，为空时管理面 fail-closed）。网络层不做 owner/Grant/委托/业务权限判断。调用方可以把 token/context/delegation 放在 opaque `headers` 中，由目标 Agent 验证。

| 方法 / 路径 | 入参 | 出参 | 说明 |
|---|---|---|---|
| `GET /api/v1/agents` | `agentType?`、`capability?`、`health?`、`cursor?`、`limit?` | `AgentPage` | 只列 `listed=true` 且未撤销实例；可返回已注册但 OFFLINE 的实例；`health` 由 `ConnectionHub` 内存连接态派生；无 per-subject 过滤 |
| `GET /api/v1/agents/{agentId}` | path | `AgentDescriptor` | 已知 `agentId` 直接查询（含 `listed=false`）；不存在 `E_NOT_FOUND`；不做授权过滤 |
| `GET /api/v1/agents/{agentId}/help` | `operation?` | `OperationSummary[]`（v42 为 `OperationDescriptor[]`；v43 扩展）/ 单个 `OperationDescriptor` | 通过 WSS `catalog.request`/`catalog.response` 向在线实例查询 OperationCatalog；网络层不按权限过滤；离线 `E_UNAVAILABLE`、超时 `E_UNKNOWN`、实例返回 `catalog.response.error` 映射 `E_UNSUPPORTED`、缺失/非法 `operations` 映射 `E_VALIDATION`；v43 兼容扩展见 [v43 技术设计](../v43-agent-discovery/technical-design.md) 与 [ADR 0046](../../decisions/0046-agent-discovery-protocol.md) |
| `POST /api/v1/agents/{agentId}/commands` | `{operation,args?,headers?,idempotencyKey?,correlationId?,deadlineAt?}` | `CommandOutcome` / 超时 `E_UNKNOWN` | 网络层只路由；OFFLINE `E_UNAVAILABLE`；不自动唤醒；目标 Agent 自行鉴权并拒绝/接受；`source_ref` 来自入口认证 |
| `GET /api/v1/agents/{agentId}/commands/{commandId}` | path | `AgentCommand`（路由元数据） | 查询命令状态/关联/路由/时间线；不返回 payload/headers/结果正文 |
| `GET /api/v1/agents/{agentId}/events` | `streamId`、`sinceSeq?` | `AgentEvent[]` | 从网络进程内存事件回放缓冲读取（不落库）；重启后清空，跨重启恢复由实例 outbox + SSE `subscribe` 负责 |
| `GET /api/v1/agents/{agentId}/snapshot` | `streamId`、`sinceSeq?` | `AgentEventSnapshot`：`{streamId,latestEventSeq,events}` | 同上；`latestEventSeq` 是网络内存缓冲当前最大 sequence |
| `GET /api/v1/agents/{agentId}/streams/{streamId}/events` | SSE、`Last-Event-ID`/`sinceSeq` | `text/event-stream` | 先回放内存缓冲，再按**已回放最大 sequence**向实例发送 `subscribe`（每个 SSE 订阅独立 `subscriptionId`/游标，断开发送 `unsubscribe`）；实例重连后 Gateway 重发有效订阅；`Last-Event-ID` 与 `sinceSeq` 同时出现时取两者较大值（EventSource 重连不因 URL 旧 `sinceSeq` 回退）；若请求游标早于保留窗口，只回放窗口尾部，窗口外缺口在 v42 不由事件流补齐（无窗口大小配置或 gap 补查协议，需实例/客户端通过自身业务通道或重建流程处理） |
| `GET /api/v1/agents/{agentId}/relations` | `relationType?` | `AgentRelation[]` | PARENT_OF/PEER 关系；无 DELEGATES/GRANT 视图 |
| `GET /api/v1/topology` | `agentType?`、`health?`、`agentId?` | `TopologyGraph`：`{generatedAt,nodes:[AgentInstance...],edges:[PARENT_OF|PEER...]}` | 只返回 `listed=true` 且未撤销节点和两端 `listed=true` 的边；`health` 为派生字段；无 per-subject 过滤 |
| `POST /api/v1/admin/instances` | 管理面：`agentId`、`agentType?`、`runtimeRef?`、`displayName?`、`listed?`、`metadata?` | 创建注册记录（Registered；API 派生 OFFLINE） | 管理面需独立 admin 凭据；不启动 Runtime；无 owner/visibility |
| `GET /api/v1/admin/instances` | 管理面 | `AgentDescriptor[]` | 查看全部实例（含 `listed=false` 与已撤销） |
| `POST /api/v1/admin/instances/{agentId}/credentials` | 管理面，可选 `{expiresAt?}` | `{credentialId,agentId,token,issuedAt,expiresAt}`（原始 token 只此一次） | 保存 hash；`expiresAt` 缺省不过期，显式传入时必须晚于当前时间（否则 `E_VALIDATION`）；用于 WSS 握手/认证 |
| `POST /api/v1/admin/instances/{agentId}/credentials/rotate` | 管理面，可选 `{expiresAt?}` | 同上（新 token） | 撤销该实例现有可用凭据、签发新凭据并关闭旧连接（`close_reason=REVOKED`）；`expiresAt` 同校验 |
| `DELETE /api/v1/admin/instances/{agentId}/credentials/{credentialId}` | 管理面 | 204 | 撤销指定凭据；仅当当前会话使用该凭据时关闭连接，不影响其他有效凭据 |
| `POST /api/v1/admin/instances/{agentId}/revoke` | 管理面 | 撤销后的 `AgentDescriptor` | 永久撤销实例（`revokedAt`）；关闭当前连接；与 OFFLINE 不同；拒绝连接/调用；保留审计 |
| `GET /api/v1/admin/gateways` | 管理面 | `Gateway[]`（`gatewayId/protocolVersion/endpoint/status/capabilities/metadata/...`） | 查看 Gateway 基础设施注册状态；不是拓扑节点 |
| `POST /api/v1/admin/gateways/{gatewayId}/status` | 管理面：`{status: ACTIVE|DRAINING|OFFLINE}` | 更新后的 `Gateway` | `DRAINING` 停止新连接（`open`/`hello` 返回可重试 `E_UNAVAILABLE`）并标记现有连接 `DRAINING`；`OFFLINE` 以 `1013 GATEWAY_OFFLINE` 关闭该 Gateway 现有会话并置 `CLOSED`；v42 单 Gateway |
| `POST /api/v1/admin/relations` | 管理面：`relationType`、`fromAgentId`、`toAgentId`、`attributes?` | 创建关系 | 管理面写入；不作为权限 |
| `DELETE /api/v1/admin/relations/{relationId}` | 管理面 | 撤销后的关系 | 仅拓扑维护 |
| `GET /api/v1/admin/audit` | 管理面 | `AuditRecord[]`（按 `audit_id` 倒序） | 传输/路由审计只读查询；不记录业务 ALLOW/DENY |

错误 JSON：`{"error":{"code":"E_...","message":"...","retryable":false,"correlationId":"..."}}`。`CommandOutcome` 字段：`commandId/correlationId/status/duplicate/result/errorCode/errorMessage/resultRef`。状态映射：`E_NOT_FOUND`→404（仅表示资源或撤销实例不可用）；`E_VALIDATION`→400；`E_UNSUPPORTED`→422；`E_CONFLICT`→409；`E_UNAUTHORIZED`→401；`E_UNAVAILABLE`→503；`E_UNKNOWN`→504；`E_INTERNAL`→500。目标 Agent 的业务拒绝以其 result/error 原样返回，网络层不把业务拒绝改写成网络错误（只写 `agent_commands.error_code`；`result.error` 缺失 `code` 时按 `E_REJECTED` 记失败；`ack accepted=false` 也按 `E_REJECTED` 记失败）。

### 3.2 Agent Gateway WSS（per-AgentInstance）

> **完整契约见 [gateway-protocol.md](gateway-protocol.md)。** Gateway 是**接入基础设施/适配器**，独立于网络层核心（可独立部署/由部署基础设施提供）；网络核心通过 `AgentTransport`/`ConnectionRegistry` 端口对接它，不把 WSS 会话逻辑写进 domain/application。AgentInstance 侧只运行 Runtime/Adapter 和出站 WSS client，不部署 Gateway，也不监听网络入站端口。

- Endpoint：`GET /ws/agent-gateway`（HTTP Upgrade；TLS 由部署终止）；
- 握手：`Authorization: Bearer <instanceToken>`；`CredentialService.authenticate` 校验 hash/exp/revoked 并以条件更新 `last_used_at`（不覆盖并发撤销），得到绑定 `agentId`；失败拒绝（401/4401）；
- 首帧 `hello`：`{v:1,type:"hello",agentId,agentType?,runtimeRef?,metadata?,displayName?,protocolVersion?,catalogVersion?,capabilities?}`；
  - 服务端校验 token 绑定 `agentId`、实例已注册且未撤销；**不校验 owner**（网络层没有 owner 字段）；
  - 在 `ConnectionHub` 记录在线连接；仅在 hello 携带的元数据有变化时更新 `agent_instances`（不写 `health`/心跳列）；`listed` 以注册/管理配置为准，hello 不能把 `listed=false` 强制改成 `true`（除非管理策略允许）；
  - Gateway 调用 `ConnectionRegistry.open(...)` 原子替换该 agent 旧连接并由核心分配新 epoch；Gateway 非 `ACTIVE` 时返回可重试 `E_UNAVAILABLE`（不是 `4401`）；`open` 前发现非 `ACTIVE` 时保持连接打开并允许重试 `hello`（建议退避），`open` 后离开 `ACTIVE` 时发送 `E_UNAVAILABLE` 并以 `1013 GATEWAY_NOT_ACTIVE` 关闭；同 agent 的 open+activate 串行化，并在 activate 后再次校验凭据/实例仍有效；返回 `hello.ack`（connectionId/epoch/heartbeatIntervalMs/heartbeatTimeoutMs/serverTime/protocolVersion），随后重发该 agent 现有 SSE 订阅的 `subscribe`；
- 心跳：`heartbeat`/`heartbeat.ack`；只更新 `ConnectionHub` 内存 `lastHeartbeatAt`，**不写数据库**；超时（默认 3 个间隔）→ `ConnectionHub` 立即视为不新鲜（`health=OFFLINE`、不参与路由/订阅/fencing），周期清扫关闭连接、更新 `agent_connections` 状态为 `CLOSED`；Runtime 停止/断开同理；**注册保留**；
- 命令：网络 → 实例 `command`（commandId/correlationId?/idempotencyKey?/targetAgentId/sourceRef?/sourceAgentId?/operation/args?/headers?/deadlineAt/connectionId/epoch）；`args`/`headers` 是 opaque JSON object，网络不持久化、不解释；`sourceRef`/`sourceAgentId` 由认证连接绑定并附带，目标不得信任 body 自报的 `from`；
- Agent 发起命令：源 Agent 通过已建立的 WSS 发送 `command.request`（同样携带 operation/args/headers 等），Gateway 校验来源连接并交给网络核心创建 command；返回 `command.accepted`（`status` 仅 `ACCEPTED`/`REJECTED`，重复请求可带 `duplicate:true` 并在终态时补发 `command.result`）；目标结果由网络以 `command.result` 回传给源 Agent（若源是 Agent 且在线）；外部 HTTP 调用方走 REST/SSE；
- 实例 → 网络 `ack`/`result`；结果正文只转发，不落网络表；`ack` 必须显式带 `accepted` 布尔值；
- 命令超时/清扫：周期清扫把过期命令置 `UNKNOWN`；若源是 Agent 且在线，网络以 `command.result`（`commandId`/`commandIds`、`error:{code:"E_UNKNOWN",message:"deadline exceeded"}`、源当前 `connectionId/epoch`）通知源 Agent；源离线时丢弃通知（命令元数据仍持久化，不自动重试）；
- 事件：实例 → 网络 `event`（`sequence` 为正整数且同 stream 严格递增；回放窗口内重复 `eventId` 幂等 ack，乱序序列或窗口外旧事件返回 `E_CONFLICT`）；网络 → 实例 `event_ack`；网络 → 实例 `subscribe`/`unsubscribe`（subscriptionId/streamId/sinceSeq；每个 SSE 订阅独立游标，SSE 初始 `subscribe.sinceSeq` 使用已回放最大 sequence，回放与实时事件都会推进游标；游标早于保留窗口时只回放窗口尾部，窗口外缺口不由事件流补齐）；事件正文只存在进程内回放缓冲（每流最多 10,000 条，payload 与 eventId 去重窗口共用该上限），不写网络表、重启丢失；v42 在 stream 锁内同步通知 SSE listener，慢客户端背压属于已记录限制；
- OperationCatalog：网络 → 实例 `catalog.request`（requestId/connectionId/epoch；v43 增补可选 `sourceRef`）；实例 → 网络 `catalog.response`（requestId/operations/connectionId/epoch/error?；v43 扩展 operation 字段，见 [v43 技术设计](../v43-agent-discovery/technical-design.md)）；`GET /help` 使用该请求-应答查询在线实例；
- Fencing：帧绑定 `connectionId+epoch`；`ConnectionHub` 只接受当前 `CONNECTED` 连接；旧 epoch 拒绝（`E_CONFLICT`/`E_UNAVAILABLE`）；重连关闭旧连接（4409）；
- 路由：`GatewayAgentTransport` 实现传输端口；`send(command)` 查 `ConnectionHub` 中目标 Agent 当前连接（含心跳新鲜度窗口，超时后 `byAgent`/`byConnection`/`isCurrent` 立即过滤）；无连接/已超时抛 `E_UNAVAILABLE`（不查持久 health）；命令路由用条件更新（终态不再派发），取得命令锁后再次检查 deadline，过期不发送并置 `UNKNOWN`；超时/结果不明 HTTP 映射 `E_UNKNOWN`；非幂等不自动重试；v42 `GatewaySession.send` 为同步写且无写超时，慢目标背压属于已记录限制；
- 连接 ≠ 身份：实例凭据绑定 `agentId`；一条连接只代表该实例；同一 JVM 多 Runtime 各自连接、各自 epoch；无共享总进程凭据；
- **激活 trigger 不在网络层**：网络层不提供启动/唤醒 Runtime 的 API；只有 Runtime 主动连接/heartbeat 才 ONLINE；Runtime 侧 trigger 仍在 Agent 实例/宿主/调用方侧。

### 3.3 连接级认证与目标侧授权边界

**网络层只做连接级认证：**

- 实例侧：`CredentialService` + `GatewayHandshakeInterceptor` 完成 WSS 握手，确定 `agentId`；消息来源由连接绑定（envelope 顶层 `sourceAgentId`/`sourceRef`），body/header 自报来源不改变顶层来源；`headers` 是 opaque 不可信输入，网络不解析/不剥离，目标 Agent 不得从 `headers` 读取来源身份；
- 调用方侧（如北向 HTTP）：`HttpCallerAuthenticator` 将已配置静态 token 映射为 opaque `sourceRef`；若允许匿名/公开调用，必须显式配置 `allow-anonymous-callers=true`，匿名只能得到保留的 `sourceRef=anonymous`，不能获得任何 owner/特权标记；无效 token 不得降级为匿名；
- 网络层不读取/判断 owner、Grant、委托、审批或业务角色；不保存这些表。

**目标 Agent 侧做授权：**

- 目标 Agent 收到 `command` 后，自行校验 `headers` 中的调用方 token/签名、context、delegation、owner/Grant 和业务规则；
- 目标 Agent 可以维护自己的 owner、Grant、委托、审批、权限和审计；这些数据不进入网络 schema；
- `skillmaster` 这类公开 Agent：可以把网络注册为 `listed=true`，并在自己的策略里接受所有认证调用方（或部署配置允许的匿名调用方）；它仍可把 owner 信息放在自己的 `metadata` 或目标侧配置中，网络层不解释；
- 目标 Agent 拒绝时返回业务错误/结果，网络层原样转发；网络层的 `agent_audit` 只记录传输/路由事实，不记录业务 `ALLOW/DENY`。

### 3.4 实例侧 Adapter 边界（不属于网络核心）

- 具体 Agent 的业务操作、数据存储、Runtime 启停、owner/Grant/委托/审批、Adapter 实现都在网络服务之外；
- 网络服务只接受实例通过 WSS 注册/心跳/命令/事件；OperationCatalog 由实例定义，`operation` 字符串对网络层不透明，网络核心不定义任何业务 operation；
- 一个 Host/JVM 可以承载多个 Runtime/AgentInstance，每个实例拥有独立 `agentId`、实例凭据、连接、epoch、数据目录；网络核心不依赖这些 Adapter；
- 网络服务只存元数据，不存业务内容；实例侧 durable inbox/outbox 负责执行、幂等、业务授权和事件重放；
- v42 的参考实例 Adapter 可以在独立 Adapter 模块/进程实现，按同一 WSS/Operation 契约接入；网络层不规定其内部业务语义。

## 4. 分期

| 期 | 交付 | 验收 |
|---|---|---|
| P1 · 服务骨架、自有数据库与拓扑表 | 独立 Spring Boot 入口、`AgentNetworkProperties`、`AgentNetworkDatabase`、`V1__init.sql`（四层表：`agent_instances`/`agent_relations`/`agent_instance_credentials`/`agent_gateways`/`agent_connections`/`agent_commands`/`agent_audit`）、PG 版端口 | A1、A2、A9（表/查询基础）通过；空库迁移、重启幂等、启动失败 fail fast |
| P2 · 实例注册、凭据与 per-instance WSS | `CredentialService`、握手、hello/心跳、`ConnectionHub`、epoch/fencing、`GatewayAgentTransport`；注册 vs 在线状态 | A3、A4、A10 通过 |
| P3 · 入口认证、北向 API 与事件转发 | `HttpCallerAuthenticator`（仅身份、不授权）、REST/SSE、拓扑 API、幂等/超时错误映射、传输审计与 `/admin/audit` | A4、A6、A7、A9 通过（A6 改为“连接认证与目标侧授权边界”） |
| P4 · 实例侧 Adapter 参考实现（服务端/共享 Host） | 可承载多个 per-subject Runtime 的实例侧 Adapter；loopback WSS、durable inbox/outbox、操作目录、目标侧策略示例 | A3、A4、A5（服务端部分）通过 |
| P5 · 实例侧 Adapter 参考实现（外部/本地） | 外部/本地 Runtime 通过同一 WSS 协议接入；实例侧数据边界与重连对账 | A5（本地部分）通过；环境不可用时如实记未执行 |
| P6 · 独立部署收口 | 运行配置、健康/就绪、部署初始化说明、独立启动验收；不执行生产部署 | A1、A8、A9 通过；所有者确认后进入部署流程 |

## 5. 开放问题

1. **Q1：实例 Host 的多实例形态？** 当前倾向：一个 Host JVM 承载多个 per-subject Runtime/AgentInstance（每实例独立凭据/数据目录/连接）；部署可先只跑一个实例。
2. **Q2：入口调用方身份认证的部署方式？** v42 实现为静态 opaque token→`sourceRef` 映射（`moss.agent-network.caller-tokens`）或显式匿名模式；不引入 JWT/JWKS。网络层不检查 owner/Grant/委托；是否允许匿名公开调用由部署策略决定。
3. **Q3：实例注册与凭据首次颁发方式？** 当前倾向：管理面 `POST /api/v1/admin/instances` + `/credentials` + 部署注入的 admin 凭据；原始 token 只返回一次，数据库只存 hash；不作为用户 API 暴露。
4. **Q4：Agent 关系写入方式？** 当前倾向：v42 提供管理面 `POST/DELETE /api/v1/admin/relations`；参与实例自行声明关系的接口可后续再评估；关系只做拓扑展示，不做权限。
5. **Q5：目标 Agent 之间的调用授权规范？** 目标 Agent 侧可复用 v41 的 Grant/Delegation 契约库或自行实现；网络层只负责转发 opaque headers/token。统一验证库可以放到共享 SDK，不回写网络核心表。


## 6. 部署与运行配置

独立部署、环境变量、管理面凭据、调用方 token、数据库初始化与健康检查见 [deployment.md](deployment.md)。
