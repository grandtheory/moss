# v42 · Agent Network 独立服务与实例接入（P1b）· PRD

> 状态：已锁定（2026-12-25，所有者确认薄网络模型与最终审计）。
>
> 唯一事实源：[v42 技术设计](technical-design.md) · [v42 Gateway 接入协议](gateway-protocol.md)
> 背景调研与全局规划：[Agent 网络调研与技术架构](../../architecture/agent-collaboration/agent-network-architecture.html) · [Agent 协作架构重构](../../architecture/agent-collaboration/ROADMAP.md)
> 前置交付：[v41 · Agent 网络地基](../v41-agent-network-foundation/prd.md)
> 版本队列：v41 → **v42** → v43 → v44/v45 → v46+

## 1. 背景与目标

v41 已在 `services/agent-network` 落地通用 Agent 网络契约、端口、内存参考实现和 Fake Adapter，但还没有可运行的服务进程、真实持久化、Agent Gateway WSS、实例凭据和真实 AgentInstance 实例。

v42 的目标是把 Agent Network 从「契约与 Fake」推进到**可独立运行、可独立部署的真实服务**：

- `services/agent-network` 成为独立可部署服务，代码自成一体；
- Agent Network 自己拥有数据库 schema、Flyway migration、数据库适配器和 repository，不依赖 `core` 的数据库管理；
- 拓扑是一等数据模型：AgentInstance 是唯一网络节点（拓扑顶点）；运行环境（本地/服务器、Host/区域）由实例以不透明属性暴露；目录只按 `listed` 控制公开性，不做 per-subject 权限过滤；
- 落地 Agent Gateway WSS（每 AgentInstance 实例凭据）、实例注册/在线心跳/重连/fencing、命令/结果/事件转发；注册与在线分离；
- 网络层只做拓扑、连接认证与转发；owner/Grant/委托/审批归目标 Agent，不进入网络核心；
- 先接入服务端 AgentInstance，再接入本地/外部环境 AgentInstance；
- 保持通用网络层与业务系统（如 Moss/DSH/Portal）、UI 的边界：实例和 Adapter 可以接具体业务系统，网络核心不依赖任何业务系统。

## 2. 用户与场景

| 用户 | 场景 | 现在用什么 | v42 之后 |
|---|---|---|---|
| 部署/运维人员 | 独立部署、升级、回滚 Agent Network Service | 只能运行 `core/portal`，没有独立网络服务 | 可单独构建、配置、启动、健康检查 Agent Network Service；数据库连接与主机由部署提供 |
| 调用方 / 工作台 | 发现 Agent、查看帮助、调用 AgentInstance 操作、订阅事件 | v41 只有进程内 Fake | 通过服务 API/WSS 调用真实服务端/本地 AgentInstance |
| AgentInstance 接入方 | 让自己的实例接入网络并接受调用 | 无 | 每个 Runtime/AgentInstance 用自己的实例凭据出站 WSS 注册并保持心跳；Runtime 由实例/宿主/调用方侧触发启停；业务数据与业务授权留在实例侧 |
| 本地/外部环境实例接入方 | 本机 AgentInstance 接入网络 | v38 Draft 提供节点配对/出站能力 | 复用 v38 资产接入本地实例；离线/重连可恢复，本地数据不离开本机 |
| 服务开发者 | 维护和扩展 Agent Network | 只能改契约/Fake | 在独立服务内改自己的 domain/application/adapter/migration，不触碰 core |

**替代关系**：v42 不替换现有 `core/portal` 用户流程，也不切 UI；它是新 Agent 网络服务的第一次真实运行，先独立验证，v43 再接 UI 聚合。

## 3. 范围

### 做

1. **独立可部署服务**
   - 在 `services/agent-network` 提供可执行 Spring Boot 服务入口、独立配置、健康/就绪检查、独立构建与运行包；
   - 服务代码、类路径、构建、运行时、数据库管理均不依赖 `core`；
   - 生成独立部署所需的运行配置说明与初始化入口，实际生产部署在 v42 验收后由所有者执行。

2. **Service 自带数据库管理（最终决议，必须写入技术设计与 ADR）**
   - `services/agent-network` 自己拥有 PostgreSQL 持久化边界：
     - 自己的 DataSource / 连接池配置；
     - 自己的 Flyway 配置、schema、迁移脚本与迁移历史；
     - 自己的 repository / SQL；
     - 自己的 Testcontainers 迁移、重启恢复测试；
   - 使用独立 schema `agent_network`，不把网络层表写进 `core` 的 `public` schema 或 `core` migration；
   - 不复用 `core/adapters/postgres`、`core` 的 `PostgresDatabase`、`core` 的 `db/migration`；
   - database / role 由部署与私有配置创建，服务启动只负责连接、校验和运行自己的 migration；服务提供自己的初始化/部署说明，不在运行时执行 `CREATE DATABASE`。

3. **持久化模型与拓扑**
   - 网络层表：`agent_instances`、`agent_relations`、`agent_instance_credentials`、`agent_gateways`（基础设施注册表，非拓扑节点）、`agent_connections`、`agent_commands`（仅元数据）、`agent_audit`；
   - **不建抽象 Node**：无 `network_nodes` / `node_type` / `network_node_links` / `node_connections` / `network_node_credentials`；`AgentInstance` 是唯一网络节点；
   - **不建权限/委托表**：无 `agent_grants` / `agent_delegations`；网络层不存 owner、Grant、Delegation、审批；这些属于目标 Agent 侧策略（ADR 0044）；
   - `agent_instances` 精简为身份/目录字段：`agent_id`、`agent_type?`、`runtime_ref?`、`display_name?`、`protocol_version`、`catalog_version`、`capability_summary`、`listed`、`registered_at`、`updated_at`、`revoked_at?`、`metadata`；无 owner/visibility/health/last_heartbeat_at/description/adapter_version/runtime_version；`listed` 仅表示是否公开出现在目录/拓扑，不是访问权限；`health` 是由内存 `ConnectionHub` 派生的 API 运行时字段；
   - 拓扑边只表达 Agent 逻辑关系：`PARENT_OF` / `PEER`（`agent_relations`）；`DELEGATES`/`GRANTS` 不是网络拓扑边；
   - 提供 `GET /api/v1/topology` 返回 `listed=true` 的 AgentInstance 节点与两端 `listed=true` 的 PARENT_OF/PEER 边；`listed=false` 不进入列表；无 per-subject 权限过滤；
   - 实例侧 durable inbox/outbox 与幂等/事件游标；服务侧命令只保存路由元数据，不保存 args/headers/正文；
   - 请求/回复非 1:1：`correlationId`、`idempotencyKey` 可选；多条 command 可共享 `correlationId` 并由目标 Agent 聚合为一次 `result`（`commandIds[]` 引用多条命令）；一条 command 可产生多条事件；
   - 连接 epoch / fencing、幂等键、传输审计与过期/撤销语义可跨重启恢复；事件 `sequence`/snapshot/cursor 的 v42 读取为进程内回放缓冲（重启清空），跨重启事件恢复由实例 outbox + `subscribe(sinceSeq)` 重建。

4. **Agent Gateway WSS 与实例接入（per-AgentInstance）**
   - 每 AgentInstance 一条出站 WSS + 实例凭据（v41 A 部署）；多个 Runtime 可在同一 JVM/Host 中运行，但各有独立 agentId/凭据/连接/数据；
   - Gateway 是接入基础设施/适配器，不属于网络层核心，也不是拓扑节点；网络核心通过端口对接 Gateway；Gateway 的接入方式、连接/心跳/epoch/fencing、内部端口与版本规则固定为 `gateway-protocol.md` 契约；
   - hello/心跳、连接注册表、重连、epoch/fencing；**注册≠在线**：Runtime 启动并连接 hello 后 `ConnectionHub` 标记 ONLINE；心跳只更新内存，不逐次写表；
   - command / ack / result / event / error 帧；
   - `subscribe/unsubscribe` + `event` / `event_ack` + snapshot/cursor 最小协议；
   - 离线 `E_UNAVAILABLE`、超时/结果不明 `E_UNKNOWN`；非幂等命令不自动重试。

5. **连接级认证与目标侧授权边界**
   - 网络层只做连接级认证：实例凭据 + WSS 握手绑定 `agentId`；入口调用方身份认证只派生 opaque `sourceRef`，不做 owner/Grant/委托/业务权限判断；
   - 消息来源由网络连接绑定（`sourceAgentId`/`sourceRef`；`fromAgentId` 仅概念说明），不能由消息体伪造；无效凭据/未认证连接直接拒绝；
   - 调用方 token、context、delegation、owner 声明等作为 opaque `headers`/claims 随命令转发给目标 Agent；网络层不持久化、不解释、不验证业务授权；
   - 目标 Agent 自行验证调用方身份、owner、Grant、委托、审批和业务规则；公开 Agent 可自行接受所有认证调用方；网络层不保存 `agent_grants`/`agent_delegations`。

6. **北向 API 与事件**
   - HTTP API 提供实例目录/描述/help、调用、事件查询/快照；
   - 事件流采用 HTTP SSE + `Last-Event-ID` / cursor；
   - 调用方可在提供 `idempotencyKey` 时重试；`correlationId` 用于可选关联/分组；网络层做连接认证、路由、传输审计，不解释业务审批或目标授权。

7. **真实 AgentInstance 实例**
   - **先服务端实例 Host**：Host JVM 承载多个 per-subject Runtime/AgentInstance；各实例独立 WSS 注册，接收 command、返回 ack/result/event；OperationCatalog 由实例 Adapter 定义（operation 名称对网络层不透明）；
   - **再本地/外部 AgentInstance**：复用已有外部实例接入资产（配对 / Registry / 出站 WSS 等）；本地数据留在本机，断线重连和迟到事件可对账；
   - 实例侧提供 stock DSH Adapter/Plugin 所需的最小接入边界；DSH 只作为实例侧 Adapter/Plugin，不进入网络核心。

8. **审计与可观测性**
   - 实例注册/撤销、凭据签发/撤销、连接/断开（重连替换记录旧连接 `DISCONNECT/SUPERSEDED`；Gateway 批量清理/重启以 `GATEWAY_STATUS`/`GATEWAY_REGISTER` 汇总）、命令转发、协议错误写入传输审计；不记录业务授权 ALLOW/DENY；
   - 服务健康/就绪（就绪包含数据库检查）、结构化日志；连接/命令指标规划在后续可观测性版本补齐；
   - 日志不输出密钥、密码、完整敏感 payload。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 不迁移 `core/portal` → `services/portal`、不改主目录构建/CI/deploy 路径 | v42 先验证独立服务；主目录迁移后置，避免大爆炸重写 | `services/agent-network` 上线验证后单独迁移 |
| 不改 `core/domain` / `core/application` / `core/adapters/postgres` 业务代码与迁移 | 保持唯一内核与现有行为不变；网络层数据库必须归服务自己 | 主目录迁移或独立 ADR 批准后 |
| 不切 UI、不做 Main Agent 运行形态、不做 UI 聚合/iframe 替换 | 属于 v43；v42 先完成服务与实例接入 | v43 |
| 不做网络层 owner / Grant / Delegation / 可见性权限模型 | 网络层定位为拓扑+连接认证+转发；业务授权归目标 Agent/Adapter（ADR 0044） | 不改变；目标 Agent 或共享 SDK 实现 |
| 不做 A2A / MCP / ACP 外部协议适配 | 属于 v45；v42 只保留通用边界 | v45，按需 |
| 不做持久化队列/槽位/调度器、离线排队、跨节点自动改派 | 属于 v46+；v42 不做离线队列或调度器 | v46+ |
| 不把审批/确认做成网络帧或网络状态 | 审批是业务逻辑，属于实例或调用方侧；网络只传普通 command/event 并记录传输审计 | 不改变；由业务层 OperationCatalog 定义 |
| 不在网络侧持久化命令 args、headers、业务正文或业务日志 | 数据边界：网络只存路由元数据；内容/业务真相归实例 | 若未来需要网络侧强投递，单独 ADR 评估加密临时 outbox |
| 不做多 Gateway 实例/横向扩展路由 | v42 单服务 + 共享 PG 连接注册表已满足；Gateway 横向扩展/多实例路由在 v46+ | 连接数/可用性触发后 |
| 不在运行时 `CREATE DATABASE` / 自动创建数据库实例 | 数据库/角色由部署与私有配置提供；服务只运行自己的 schema migration | 若交付形态要求全自助初始化，提供部署初始化脚本并单独评审 |
| 不实现 v38 iframe 路线、不 fork/patch DSH | v38 Draft 只作为节点资产复用；DSH 保持 stock | v43 移除旧 iframe fallback 时统一处理 |
| 不执行生产部署 | 开发边界到自洽绿 PR；部署由所有者在 v42 验收后执行 | v42 合并并验收后 |

## 4. 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `services/agent-network/**`（服务入口、domain/application/adapter、WSS、PG migration/repository、测试、运行配置/部署说明） | 否（本交付单元独占；v41 契约在此目录继续演进） | v42 服务、后续 v43/v44/v45 |
| `docs/versions/v42-agent-network-service/{prd,technical-design,test-plan,gateway-protocol,deployment}.md` | 否（本版本专属） | 本交付单元 |
| `docs/decisions/0041-agent-network-service-boundary.md`（独立服务边界与数据库归属决议） | 是（决策库，四位编号） | 全仓架构 |
| `docs/decisions/0042-agent-network-topology-model.md`（AgentInstance 唯一网络节点决议） | 是（决策库，四位编号） | 全仓架构 |
| `docs/decisions/0043-registration-vs-online-lifecycle.md`（注册与在线分离/生命周期决议） | 是（决策库，四位编号） | 全仓架构 |
| `docs/decisions/0044-network-routing-vs-endpoint-authorization.md`（薄网络/目标侧授权决议） | 是（决策库，四位编号） | 全仓架构 |
| `docs/decisions/0045-gateway-contract-and-async-command-semantics.md`（Gateway 契约/异步命令语义决议） | 是（决策库，四位编号） | 全仓架构 |
| `docs/architecture/agent-collaboration/ROADMAP.md` 与 `agent-network-architecture.html` 的 v42 指针/状态 | 是（架构共享文档，只改 v42 相关事实，不与 v38 文档交叉） | 架构/后续版本 |

**明确不碰**：`core/**`、`core/adapters/postgres/**`、`core/pom.xml`、`docs/versions/v41-agent-network-foundation/**`（已锁定，仅引用）。

## 5. 多面对应

本版本无 GUI；外部面为 HTTP API、SSE、Agent Gateway WSS 和部署配置。

| 操作 | 外部面 |
|---|---|
| 实例连接/心跳/注册 | Agent Gateway WSS（每 AgentInstance 出站） |
| 拓扑查询（AgentInstance 图） | HTTP API `GET /api/v1/topology` |
| 目录/describe/help | HTTP API |
| 调用 command / 获取结果 | HTTP API + Agent Gateway WSS |
| 事件订阅/回放/快照 | HTTP SSE + `Last-Event-ID` / cursor |
| 审计查询/运维健康 | HTTP 管理面 + 健康/就绪端点 |
| 数据库/服务启动 | 部署配置 + 启动 migration / 初始化说明 |

## 6. 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | `services/agent-network` 可独立构建、打包、启动；类路径/构建/运行时不需要 `core` | 独立 `mvn -f services/agent-network/pom.xml verify` 通过；ArchUnit 校验 network 不依赖 core/业务系统/DSH/Portal；启动测试不加载 core 类 |
| A2 | Agent Network 自己管理数据库：独立 schema/migration/repository，不引用 core 数据库管理 | 服务内 Flyway 在空库创建 `agent_network` 表；迁移历史在独立 schema；重复启动幂等；迁移失败 fail fast；代码中无 `core/adapters/postgres` 引用 |
| A3 | AgentInstance 以实例凭据建 WSS，服务端/本地 AgentInstance 可被发现、调用、接收事件 | 集成测试：实例 hello/心跳、目录可见、Agent 间 `command.request`→`command`→`ack`/`result`→`command.result` 与 event 转发；无效/撤销实例凭据被拒绝；同 JVM 多实例互不影响 |
| A4 | 实例断线重连、epoch/fencing、幂等、聚合回复与事件游标可恢复 | 集成/重启测试：实例重连 epoch 递增、旧 epoch 帧被拒；提供 `idempotencyKey` 时同 key 不重复执行、未提供时不去重；多条 command 共享 `correlationId` 可由目标聚合为一次 `result.commandIds[]` 并原子更新状态；SSE/snapshot 游标在进程内断线重连可续传，网络服务重启由实例 outbox + `subscribe(sinceSeq)` 重建；超时 `E_UNKNOWN` 且非幂等不自动重试 |
| A5 | 本地/外部 AgentInstance 可通过既有接入资产连接并保持本地数据边界 | 本地节点接入测试：注册、调用、事件；断线重连/迟到事件对账；网络侧不保存本地业务正文或业务日志 |
| A6 | 连接级认证与目标侧授权边界正确 | 测试：实例凭据/连接绑定 `agentId`、伪造 `from`/`source*` 字段被忽略且不能改变连接绑定来源、`hello.agentId` 与凭据不匹配被拒、无效/撤销凭据被拒、调用方身份不可伪造；网络层无 owner/Grant/Delegation 表与匹配；目标 Agent 可通过 opaque headers 自行校验；传输审计覆盖连接/断开（重连替换写旧连接 `DISCONNECT/SUPERSEDED`）、转发与协议错误；Gateway 批量清理/重启以 `GATEWAY_STATUS`/`GATEWAY_REGISTER` 汇总，不逐连接写 `DISCONNECT` |
| A7 | 审批/业务确认不归网络层 | 契约测试：网络层无 `requiresConfirmation` 字段/审批状态表；审批由实例/调用方侧的普通 operation/event 表达 |
| A8 | 服务可独立部署：自带配置、健康/就绪、数据库连接与初始化说明 | 部署验收：按 deployment.md 独立进程启动（无需 `core/portal`）、健康/就绪（含 DB 检查）通过、使用独立 DB/schema/角色；预发/生产实际部署在验收后由所有者执行 |
| A9 | AgentInstance 是唯一网络节点，拓扑只含 `listed=true` 节点与 PARENT_OF/PEER 边 | 集成测试：`agent_instances` / `agent_relations` 可查询；`GET /api/v1/topology` 返回 `listed=true` AgentInstance 节点及两端 `listed=true` 的 PARENT_OF/PEER 边；`listed=false` 不出现在列表/边；无抽象 Node/Node 类型；无 owner/visibility/Grant/Delegation 字段；无 per-subject 过滤 |
| A10 | 注册与在线分离，Runtime 生命周期 trigger 不在网络层 | 集成测试：注册后 API 派生 `health=OFFLINE`、调用 `E_UNAVAILABLE`；Runtime 侧启动并 WSS hello 后派生 `ONLINE`；心跳不写数据库；空闲回收/进程退出/断线/超时后派生 `OFFLINE`、`agent_connections` 更新、注册与 agentId 保留；网络层无启动/唤醒 Runtime API；`revokedAt` 与 OFFLINE 区分 |

**指标**：A1–A10 均有对应测试用例并在测试方案中编号；服务测试与 v41 契约测试全绿；文档链接检查通过。

## 7. 依赖与前置

- v41 已合并 main（PR #80 / `37fd41e`），提供通用契约、端口、Fake 与测试基线；
- 本版本需要新增 ADR 0041：**Service 代码自成一体、独立部署；Agent Network 数据库归 Agent Network 自己管理**；
- 本版本需要新增 ADR 0042：**AgentInstance 是唯一网络节点；无抽象 Node/node_type；Gateway 是服务组件；每实例 WSS/凭据**；
- 本版本需要新增 ADR 0043：**注册与在线分离；Runtime 生命周期 trigger 属于 Agent 实例/宿主/调用方，不归网络层**；
- 本版本需要新增 ADR 0044：**网络层只做拓扑、连接认证与转发；owner/Grant/委托/审批归目标 Agent**；
- 本版本需要新增 ADR 0045：**Gateway 接入契约、Agent 间异步命令与聚合回复语义**；
- 服务端 AgentInstance 先验收；本地/外部 AgentInstance 依赖既有节点接入资产（按需复用，不把外部 UI/本地数据真相假设带入网络层）；
- 数据库实例/角色/权限由部署与私有配置提供；仓库不包含密钥；
- stock DSH Adapter/Plugin 仅作为实例侧依赖/边界，不进入网络核心；
- 生产部署不在开发 PR 内执行；v42 验收后由所有者按发布流程部署。

## 8. 最终决议（必须同步到技术设计与 ADR 0041–0045）

1. **Service 代码自成一体、独立部署**：`services/agent-network` 是一个独立的 Maven 工程、独立的可执行服务进程、独立的配置与运行产物；构建、启动、运行、健康检查、数据库迁移均不依赖 `core`/`core/portal`/DSH/Portal。一个 Service 必须能单独交付、单独部署。
2. **网络层数据库归网络服务自己管**：Agent Network 拥有自己的 PostgreSQL schema、Flyway migration、迁移历史、DataSource/连接池、repository 与持久化测试；不得复用 `core/adapters/postgres` 或写 core migration。数据库实例与角色由部署创建，schema 与表由服务自己的 migration 创建。
3. **通用边界继续有效**：网络核心不依赖任何业务模型、DSH、Portal/UI；业务系统只通过 Adapter 接入。
4. **审批不归网络层**：操作确认/审批由实例或调用方侧的业务逻辑处理，网络只做传输与审计。
5. **接入顺序**：先服务端实例 Adapter，再本地/外部实例 Adapter；v42 不切 UI、不迁移主目录、不执行生产部署。
6. **AgentInstance 是唯一网络节点**：网络层不维护抽象 Node 或 node_type；运行环境属性由实例/Adapter 不透明暴露；Gateway 是服务接入/路由组件，不是拓扑节点；拓扑边仅 PARENT_OF/PEER，无 DELEGATES/GRANTS。
7. **薄网络边界**：网络层只做拓扑、连接级认证、路由转发与传输审计；不存 owner_subject_id，不建 agent_grants/agent_delegations，不做 per-subject 可见性/业务权限匹配；目标 Agent 自行授权。
8. **注册与在线分离**：注册是持久身份；Runtime 启动并连接/heartbeat 后才 ONLINE；Runtime 被销毁/断线后 OFFLINE，注册保留；激活 trigger 归 Agent 实例/宿主/调用方，不归网络层；网络层无自动启动/唤醒 Runtime。
9. **Gateway 接入契约与异步命令**：Gateway 由接入基础设施/适配器实现，通过 `gateway-protocol.md` v1 契约接入；`agent_gateways` 是基础设施注册表，不是拓扑节点；请求/回复不 1:1，`correlationId`/`idempotencyKey` 可选，聚合回复可用 `commandIds[]`；Agent 间经 WSS `command.request` / `command.result` 交互。
