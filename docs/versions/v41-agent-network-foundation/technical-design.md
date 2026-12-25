# v41 · Agent 网络地基（P1a）· 技术设计

> 状态：已锁定（2026-12-25，经所有者确认）。
>
> 唯一事实源：[Agent 网络调研与技术架构](../../architecture/agent-collaboration/agent-network-architecture.html)
> 服务详细架构（接口 / 数据表 / 持久化 / 业界复用）：[service-architecture.html](service-architecture.html)
> PRD：[prd.md](prd.md) · 测试方案：[test-plan.md](test-plan.md)

## 1. 目标与边界

v41 只建立 Agent 网络的可测试契约与参考实现：

- 同级 Agent 网络的实例、能力、Grant、委托令牌、目录、操作目录、命令/事件语义；
- 进程内 Fake Adapter/Fake Transport 验证语义；
- **不接真实 DSH、不改现有 UI、不改变现有运行时行为/用户流程**；现有目录/构建/部署路径不动；新服务按 §2.5 放独立 `services/agent-network`，主目录迁移后置；新代码在 feature flag 后或仅测试/内部可调用；
- **通用层红线**：Agent Network 是通用的 Agent 网络协议、拓扑与传输层，**不绑定 Moss 工作台、Main Session/项目/会话/Task 模型、Portal/UI，也不绑定 DSH 或任何特定 runtime**。通用契约只认 `AgentInstance`、`Capability/Operation`、`Grant/Delegation`、`Command/Ack/Result/Event`、`Connection/Topology`、`Audit`；通用身份用 `subject` / `contextId` / `actor`，Moss 的 Principal/MainSession 与 DSH 的 Operation/Event 由 Adapter 映射。`project.*` / `session.*` / `todo.*` 是 Moss Adapter 的 operations，不是网络核心操作；`projectId` / `sessionId` 只作为 args 或 event 扩展；
- 网络契约与实现全部放独立目录 **`services/agent-network`**（独立 Maven 工程、独立构建/测试），**不改 core 的 domain/application/harness**；服务内按 `network.domain` / `network.application` / `network.harness`(test) 分层，服务自有 ArchUnit 禁止依赖 Moss 业务域、DSH、Portal；Moss Control/Portal 与 DSH 都作为网络服务的 Adapter/消费者接入；
- v42 在此基础上接真实 WSS、本地/服务器实例和 DSH Adapter。

## 2. 服务边界与部署形态（v41 决策）

### 2.1 结论

**Agent Network 是 Agent 网络的基础设施，按独立可部署服务（独立 bounded context / 部署单元）设计；不是 Portal 的 controller，也不是 UI 或 DSH 的附属模块。**

但分两步落地，避免在契约未稳定时引入分布式复杂度：

| 阶段 | 形态 | 做什么 | 不做什么 |
|---|---|---|---|
| **v41** | 独立服务边界 + 进程内参考实现 | 在独立目录 `services/agent-network` 的 `network.domain` / `network.application` 新增实例、Grant、委托、目录、operation catalog、transport 契约；用 Fake Adapter / InProcessTransport 验证；独立 Maven 构建；不触碰 core | 不启动独立生产进程、不接 WSS/DSH/UI、不改变现有运行时行为/用户流程、不迁移旧目录 |
| **v42** | 独立 `Agent Network Service` 进程 | 独立入口、连接注册、Agent Gateway WSS、目录/Grant/委托/审计持久化、路由/重连；Portal/Control/实例通过契约访问 | 不拥有 Principal/Session/Task 业务真相、不读项目/DSH 内容、不接管 Tool Guard |

说明：

- **v41 决定的是目标形态和服务边界**，不是提前拆进程。v41 仍可在测试/开发进程内运行 `InProcessAgentTransport`；它只是部署适配器，不改变领域模型和端口契约。v42 把同一套契约换成独立进程/WSS 实现即可。
- 独立服务自包含通用网络领域/端口/适配器（`services/agent-network`），**不依赖 Moss core、DSH、portal 或 harness**；Moss 通过 Adapter/客户端把 Principal/MainSession/Project/Session 映射成通用 `subject/contextId` 与 operation/event；DSH 也是实例侧 Adapter。`core` 仍是 Moss 唯一内核，二者是独立 bounded context，不 fork、不复制 Moss 领域模型进网络层。
- 独立部署的目的不是“拆微服务”，而是让 Agent 接入、Agent 类型扩展、外部协议适配（v45）和多实例连接增长时不修改 Portal 主流程、不修改 DSH 内核；Agent 扩展通过标准协议和 Adapter 接到网络上。

### 2.2 服务拥有与不拥有

| 归属 | 内容 |
|---|---|
| **Agent Network Service 拥有** | AgentInstance Directory（实例摘要、能力标签、`catalogVersion`、health、endpoint 绑定）；Visibility 与 Grant、effectiveActions；委托令牌的签发/校验/衰减/撤销；Agent Gateway 连接注册与路由（v42 WSS）；网络层协议传输（command/ack/result/event）与 connection epoch/fencing；网络操作审计 |
| **不拥有（留在原主）** | Principal / Workspace / Session / Task / Attention 的业务真相（Control）；项目/会话正文、DSH JSONL、文件与运行环境（Agent 实例）；operation 的详细 schema 与业务执行（Agent 实例的 OperationCatalog）；UI 聚合与渲染（客户端/Control）；工具执行审批与 Tool Guard（Control）；POSIX / UID 隔离 |
| **只引用不复制** | Network 只引用 `subjectId` / `contextId` / `agentId` / `projectId` / `sessionId` 等不透明 ID；认证上下文由 Control/OIDC 认证链路提供，tenant/principal 从认证派生；不维护第二份 Principal 真相，不跨边界 join 业务表 |

边界原则：

1. **网络层只做门禁 + 目录 + 路由 + 审计**；不执行 `project.*` / `session.*` 业务，不解析 DSH JSONL，不嵌入 DSH UI。
2. **数据留在实例**；Network 只缓存目录/路由/授权必要的元数据，不持久化本地项目/会话正文。
3. **故障语义明确**：Network 不可用时，已有本地会话可继续运行；新的跨 Agent 发现/路由 fail closed 或返回 `E_UNAVAILABLE`；超时/结果不明返回 `E_UNKNOWN`；不能绕过 Network 直连实例。
4. **不做跨服务分布式事务**：以幂等键、outbox、事件与最终一致衔接；Network 与 Control 各自拥有自己的写入边界。
5. **外部 Agent 扩展不侵入核心**：v45 的 A2A/MCP/ACP 适配器接在 Network 边界；新增 Agent 类型/运行时不改 Portal 或 DSH 内核。

### 2.3 数据与部署

- **数据归属**：v42 起 Network 拥有自己的 schema（建议 `agent_network`）或独立库/表集合，例如 `agent_instances`、`agent_grants`、`delegations`、`connections`、`network_audit`；不与其他服务共享表、不建跨边界外键/join。初期可复用同一 PG 实例，但迁移与访问必须归 Network；后续可独立拆库而不改领域/端口。
- **v41 持久化**：仍按 §9 保持端口 + 内存/Fake；不提前建 `V15+` 表。v42 为 Network 建迁移与持久化实现。
- **部署关系（v42）**：Network Service 与 Portal/Control 各自有健康检查、指标、升级和回滚；Portal/Control 通过契约 API 调用 Network，Project Agent 实例通过 per-instance WSS 连接 Agent Gateway。v41 不改变现有 Portal 部署单元。
- **扩缩容**：连接数/事件扇出增长时先独立扩 Network Service；Portal Web 请求量与 Agent 网络连接数不再绑在一个进程生命周期里。
- **演进路线**：v41 边界/契约 → v42 独立进程与 WSS → v43 UI 经 Control/Gateway 聚合 → v44 跨 Principal 可见性加固 → v45 外部协议适配；每步保持同一套领域/端口契约。

### 2.4 主要风险与约束

| 风险 | 约束/缓解 |
|---|---|
| 服务拆分带来分布式复杂度 | v41 只定契约 + Fake；v42 才起独立进程；不做跨服务事务；幂等 + outbox + 事件；保留进程内适配器用于本地开发/测试 |
| 网络层边界蔓延成“第二内核” | Network 不拥有业务操作/schema/内容/UI/Tool Guard；operation 由实例执行；`ArchitectureTest` + 契约测试守住依赖与边界 |
| Network 不可用成为单点 | 本地会话不依赖 Network 继续运行；新跨 Agent 调用 fail closed/UNKNOWN；连接恢复重放 outbox；v42 基础健康/指标，可靠性加固在 v46+ |
| 认证与委托耦合 | tenant/principal 从认证上下文派生；Grant 是底账、委托令牌是单次通行证；不信任帧内 `from`；令牌可本地校验并支持撤销/过期 |
| 运维多一个进程 | 同一 PG 实例先分 schema；独立 health/metrics/部署清单；feature flag 灰度；v41 不改变生产部署路径 |
| 契约与实现漂移 | Network 与实例共用 v41 契约测试；Fake Adapter 与真实 DSH Adapter 跑同一套 L0–L3/幂等/事件用例 |

**结论一句话**：Agent Network 是独立基础设施服务；v41 先把它作为独立边界和契约建正确，v42 再把独立进程和 WSS 真正落地。

### 2.5 代码与仓库形态：先独立做 Agent Network，主目录迁移后置

**决策（2026-12-25）：现有目录与代码先不动；Agent Network 先在独立目录 `services/agent-network` 做好、独立部署并测试通过，再迁移主目录（`core/portal` → `services/portal`、根聚合构建等）。**

当前阶段结构：

```text
moss/
  core/                      # 现有共享内核/适配器/harness，位置不动、不改
    domain/
    application/
    adapters/
    harness/
    portal/                  # 现有可部署服务保持原位，不动
  services/
    agent-network/           # 通用网络服务独立目录（v41 契约 + Fake；v42 WSS/持久化/服务进程）
      pom.xml                # 独立 Maven 工程；不依赖 core/pom
      src/main/java/io/github/grandtheory/moss/network/domain/
      src/main/java/io/github/grandtheory/moss/network/application/
      src/test/java/io/github/grandtheory/moss/network/harness/
  web/
  deploy/
  docs/
  scripts/
```

说明：

- **旧结构保持可用**：不移动 `core/portal`，不改现有 `core/pom.xml` 构建路径，不改 staging/online 部署路径和 `.dev-sop` 验证命令；现有 `mvn -B -f core/pom.xml verify` 继续可用。历史版本与 ADR 中的路径不追溯改写。
- **先做新目录、独立验证**：Agent Network 代码（v41 契约/Fake 与 v42 真实服务）都在 `services/agent-network`，独立 Maven 工程/独立构建/独立部署；v41 验证命令 `mvn -B -f services/agent-network/pom.xml test`，不触碰 core 代码或构建。
- **v41 / v42 分工不变**：v41 在 `services/agent-network` 内完成 `network.domain` / `network.application` 契约与 `network.harness` Fake/契约测试，不启动独立生产进程、不接 WSS/DSH/UI；v42 在同一目录落真实 Agent Network Service 与 Agent Gateway WSS。Agent Network 不依赖 Moss core、DSH、portal 或 harness。
- **通用契约、不 fork core**：`services/agent-network` 拥有自己的通用契约；Moss 的 Principal/MainSession/Project/Session 与 DSH 的 Operation/Event 由 Adapter 映射；不复制 Moss 领域模型进网络层，不跨服务共享内存或业务表；服务间只走 API/WSS/事件。
- **主目录迁移后置**：等 Agent Network 在预发/生产部署、测试通过后，再单独做主目录迁移：`core/portal` → `services/portal`、根 `pom.xml` parent/aggregator、统一 `mvn -B verify`、CI/deploy/现役文档更新。迁移不是当前版本前置条件。
- **v38 Draft 兼容**：v38 工作区仍在旧路径；后续复用时无需先做目录迁移，直接按 `services/agent-network` 边界适配。
- **不拆新 repo**：先保持 Moss 单仓库；独立目录 + 独立部署即可，避免跨仓版本对齐和协议测试同步成本。

## 3. 组件与端口

```text
services/agent-network/src/main/java/io/github/grandtheory/moss/network/domain
  AgentInstance / AgentDescriptor / Capability / OperationDescriptor
  AgentGrant / DelegationToken / AuthContext / AgentEvent / AgentEventSnapshot / AgentError
  CommandEnvelope / Ack / Result / CommandOutcome / AgentMessage
  AgentQuery / AgentPage / AgentAuditRecord / AuditDecision

services/agent-network/src/main/java/io/github/grandtheory/moss/network/application
  AgentNetworkService / GrantCapabilityAuthorizer
  application/port:
    AgentDirectory / AgentGrantStore / DelegationTokenPort / AgentAuditStore
    CapabilityAuthorizer / AgentEndpointControl / AgentTransport / OperationCatalog

services/agent-network/src/test/java/io/github/grandtheory/moss/network/harness
  InMemoryAgentDirectory / InMemoryAgentGrantStore / InMemoryDelegationTokenPort / InMemoryAgentAuditStore
  FakeProjectAgentAdapter / InProcessAgentTransport
  AgentNetworkServiceTest / AgentNetworkArchitectureTest
```

依赖方向遵守 `ArchitectureTest`；`domain` 不依赖 DSH/Spring/JDBC；`application` 不依赖 adapter 实现；不新增 DSH 依赖。

## 4. 领域模型（草案）

### 3.1 AgentInstance

```text
AgentInstance
  agentId            实例身份；稳定、路由与审计主键
  agentType          共享业务类型，如 moss.project-agent
  instanceId         部署实例 ID
  tenantId
  ownerPrincipalId
  nodeId             未来绑定；v41 Fake 可为 "fake-local"
  runtimeRef         运行引用；v41 可为 "fake-runtime"
  capabilities       Capability[]（或 capability IDs）
  dataScope          如 local-projects / shared-none
  visibility         PRIVATE | OWNER_SCOPED | SHARED | ...
  health             ONLINE | OFFLINE | DEGRADED | UNKNOWN
  protocolVersion
  adapterVersion
  runtimeVersion     v41 可为 null
```

约束：`agentId` 唯一；`agentType` 不承担权限；`name`/displayName 仅展示，不作为路由键；owner/tenant 不可由帧内字段覆盖。

**Main Agent 不是网络层特殊实体**：Main Agent 只是某一 `AgentInstance` / `agentType` 的角色实例（例如 Moss 的 `moss.main-agent` Adapter），与 Project Agent 一样通过同一注册、WSS、OperationCatalog 和授权协议接入；网络层不建模 MainSession，也不给 Main Agent 隐式特权。Moss 的 Main Session 是 Control 的业务对象，由 Moss Adapter 映射为通用 `contextId`。

### 3.2 Capability / OperationDescriptor

```text
Capability
  id                 如 project.create / session.read
  description
  sideEffects        read | write | execute
  requiredActions   如 [project:create]
  visibility         public | inspect | granted

OperationDescriptor
  name              如 session.create
  version
  description
  inputSchema       JSON Schema
  outputSchema      JSON Schema
  sideEffects
  requiredActions
  idempotent
  requiresConfirmation  ❌ 不在网络核心：业务确认/审批由 Agent 实例或 Moss Control/工作台负责
  timeoutMs
  errors[]
  examples[]
```

### 3.3 Grant / Delegation / AuthContext

```text
AgentGrant
  grantId / tenantId / grantorPrincipalId / granteePrincipalId
  agentId / actions[] / resourceScope / expiresAt / revokedAt

AuthContext（委托令牌载荷）
  sub                原始用户 Principal
  act[]              中间 Agent 链（main-agent:...）
  aud                目标 agentId
  scope[]            允许的 action/operation
  resourceScope      projectId/sessionId 等
  exp / iat
  depth              剩余可委托深度
  delegationId       链绑定/防拼接
  issuedBy / signature
```

v41 参考实现：`InMemoryDelegationTokenPort`（测试/内部可用；v42 用 Nimbus JOSE+JWT ES256 实现同一端口）；后续可替换 OAuth Token Exchange / 事务 token。校验必须：

- `aud` 匹配目标；`exp` 未过期；
- `sub`/`act` 链完整；tenant/principal 从认证上下文派生，不取帧内 `from`；
- 请求 scope/resource 是令牌的子集；每次再委托只能收紧；
- 撤销/拒绝检查；失败不泄漏细节。

## 5. Directory 与可见性

查询必须带 `SubjectContext`（含 tenantId、subjectId、contextId 可选）：

```text
findVisible(principalContext, query { agentType?, capability?, tag?, health? })
  → 过滤：
     1) tenant 匹配
     2) 实例 visibility：PRIVATE 仅 owner；OWNER_SCOPED 仅 owner；SHARED 需 Grant
     3) Grant actions 包含 discover（或 owner 默认）
     4) 返回排序/分页；不返回数量泄漏
```

- 未授权/不存在统一错误（建议 `E_NOT_FOUND`），先授权再解析路由；
- 不把 `displayName` 当路由键；
- v41 不做跨 Principal 共享实现（v44），但可测试默认拒绝和显式 Grant 的数据模型；
- 目录缓存应在 v42+ 设计；v41 每次查询按当前 Grant。

## 6. Operation catalog 与渐进暴露

### 5.1 操作目录

最小目录见 PRD；实现可映射：

- `project.*` → 现有 Moss Task（项目）
- `session.*` → 现有 Session
- `todo.*` → 现有 Task/Attention 待办；不另造第二套
- `agent.describe` / `agent.help` 是元操作

### 5.2 L0–L3 流程

| 级别 | 调用方动作 | 网络层 | Agent 实例 |
|---|---|---|---|
| L0 存在 | 查目录 | Directory 按 Principal / Main Session / Grant 过滤，返回摘要 | 注册/更新摘要、能力标签、catalogVersion、health |
| L1 描述 | `agent.describe` | 校验 `discover`/`inspect`；路由；审计 | 返回 AgentDescriptor |
| L2 契约 | `agent.help` / `agent.help(operation)` | 校验 `inspect`；传入 effective actions / AuthContext；审计 | 从自己的 OperationCatalog 过滤出调用方可见的 operation，返回 schema、requiredActions、副作用、错误码、示例 |
| L3 调用 | 执行 operation | 校验 Grant、委托令牌、资源范围；生成 command 并路由 | 再次校验 AuthContext / requiredActions / 资源 / 幂等；按自己的业务策略处理确认/审批（若有）；执行；返回 ack / result / event |

原则：

- 每一步重新检查；L1 的 `describe` 不能作为 L3 的通行证；
- 未授权与不存在统一返回不泄漏存在性的错误；
- `agent.help` 不返回无权 operation；直接调用同样拒绝；
- 能列出 ≠ 能看详情 ≠ 能调用。

### 5.3 网络层职责

网络层是**门禁 + 目录 + 路由 + 审计**：

1. **身份与上下文**：认证 Principal / Main Session / Agent；tenant/principal 从认证凭据派生，不信任帧内 `from`。
2. **可见性与 Grant**：`discover / inspect / observe / message / delegate / control`；本地 private 默认不出现；计算调用方对目标实例的 effective actions。
3. **委托令牌**：签发/校验 `sub/act/aud/scope/exp/depth/delegationId`；请求权限必须是令牌子集；每次再委托只能收紧；禁止 token passthrough。
4. **路由与版本**：`agentId → endpoint`；`protocolVersion` / 能力协商；缺失能力 `E_UNSUPPORTED`；离线返回 offline/unknown。
5. **调用前授权**：目标 Grant、operation `requiredActions`（如目录/索引有）、资源范围；写审计。**不处理操作确认/审批**：业务确认归 Agent 实例或 Moss Control/工作台；Network 不解析、不执行、不保存审批状态。
6. **传输与协议**：message/command/ack/result/event、correlationId、idempotencyKey、sequence；不拥有业务命令语义，不读 DSH JSONL。

**边界**：网络层不需要理解所有 operation 的具体 schema；它主要掌握「谁能发现/调用哪个 Agent、调用范围是否合法」，详细 schema 以实例 `agent.help` 为准。它可以在注册/目录索引缓存能力摘要，但不能把缓存当权威 schema。

### 5.4 Agent 实例职责

Agent 实例是**能力目录 + 执行器 + 数据所有者**：

1. **OperationCatalog 所有者**：定义操作、input/output schema、sideEffects、requiredActions、idempotency、errors、examples；版本升级更新 `catalogVersion` / `adapterVersion`。业务确认/审批（如创建子会话/项目的人工确认）属于实例或 Moss Control/工作台的业务逻辑，不是网络协议字段。
2. **`describe` / `help` 生成**：实例知道完整能力；收到网络层传入的 effective actions / AuthContext 后过滤；无权 operation 不返回，直接调用与不存在一致。
3. **业务执行与数据**：项目/会话/待办状态、执行操作、ack/result、事件（turn/message/tool/approval/title 等）。
4. **实例级防御**：不因网络层放行而信任；校验 AuthContext、资源、幂等、fencing；即使绕过网络层也拒绝。
5. **能力变化**：只有 Adapter 声明的能力才出现在目录/help；DSH 升级新增能力需重新注册 `catalogVersion` / `capabilitySet` 后才出现；删除/降级返回 `E_UNSUPPORTED`。

### 5.5 过滤算法（参考）

```text
effectiveActions = Authorizer.effectiveActions(principal, mainSession, targetAgent)
helpEntries = Catalog.operations.filter(op =>
    op.visibility 允许当前上下文
    && op.requiredActions ⊆ effectiveActions
)
```

- 网络层先校验 agent 级 `inspect`；实例按 `effectiveActions` 过滤；
- 网络层若缓存 `requiredActions` 仅供路由/粗过滤，必须以 `catalogVersion` 失效；详细 schema 以实例为准；
- `help` 结果可以按 `(agentId, effectiveActionsHash, catalogVersion)` 缓存，但必须按 Principal 分区、撤销失效；v41 建议不缓存。

### 5.6 示例

Alice 的 Main Agent 对本地 Project Agent 有 `discover`、`inspect`、`project:read`、`session:read`、`session:create`，没有 `session:control`：

1. 查目录：网络层返回 `agent-local-alice` 的 L0 摘要；
2. `agent.describe`：返回描述；
3. `agent.help`：实例只返回 `project.*`、`session.list/get/create`、`session.message.append` 等，不返回 `session.rename` / `session.cancel`；
4. 调用 `session.create`：网络层校验 Grant + 委托令牌；实例再校验；成功；
5. 直接调用 `session.rename`：返回与不存在一致的错误，审计记录拒绝。

### 5.7 版本与能力逐步出现

- 目录/help 只展示 Adapter 当前声明且健康的 operation；
- DSH 升级 → 更新 Adapter → 重新注册 `catalogVersion`/`capabilitySet` → 新操作才出现；
- 旧调用方调用已移除操作返回 `E_UNSUPPORTED`；
- v41 Fake Adapter 模拟 catalogVersion 变更与权限过滤；v42 真实 Adapter 复用同一契约测试。

## 7. 通信包络与语义

### 6.1 帧

```json
{
  "v": 1,
  "type": "command",
  "id": "cmd-01",
  "correlationId": "req-01",
  "idempotencyKey": "create-session-p1-20261225",
  "target": "agent-local-alice",
  "operation": "session.create",
  "args": { "projectId": "p_1", "title": "修复登录" },
  "authContext": { "sub": "principal:alice", "act": ["main-agent:alice"], "aud": "agent-local-alice", "scope": ["project:read", "session:create"], "exp": "...", "depth": 0, "delegationId": "dl-01" }
}
```

类型：message / command / ack / result / event / error。`ack` 表示接收（持久化后，v42 真正持久化；v41 内存参考），`result` 表示同步/最终结果；`event` 有 `eventId`、`sessionId`、`sequence`、`occurredAt`、`payload`。

### 6.2 幂等/顺序/快照

- 同一 `idempotencyKey` 返回首个结果或 `duplicate:true`；v41 使用内存参考 `IdempotencyStore`；保留期配置化；
- `session.get` / snapshot 返回 `latestEventSeq`；`subscribe` 支持 `sinceSeq`/cursor；
- 事件 ordering 按 session 单调 `sequence`；跨实例无全局顺序；
- 错误码：`E_NOT_FOUND` / `E_VALIDATION` / `E_UNSUPPORTED` / `E_CONFLICT` / `E_UNAVAILABLE` / `E_UNKNOWN` / `E_INTERNAL`；不区分无权/不存在；离线/无活性连接用 `E_UNAVAILABLE`，超时/结果不明用 `E_UNKNOWN`。

## 8. Fake Adapter 与 Fake Transport

- `FakeProjectAgentAdapter` 实现 `AgentEndpointControl` + operation catalog；
- 内存存储 projects/sessions/todos；事件按 session 递增 sequence；支持 snapshot/cursor；
- `InProcessAgentTransport` 模拟 command → ack → result/event；不依赖 WebSocket；
- 用于证明：网络/目录/授权/协议层不需要 DSH 类型；v42 用真实 Adapter 复用同一契约测试。

## 9. 存储与事务

v41 先以内存参考实现验证契约；**PG 持久化随 v42 真实实例接入**（或由 ADR 决定提前）。v41 需要定义端口与事务边界，不急于改 `V15+` 迁移；若增加表，应独立 ADR/迁移并保持现有 store 契约测试。

## 10. 与现有 Moss 兼容

- 不重载现有 `Agent`（Principal 执行配置）；新实体 `AgentInstance` 独立；
- 现有 Task/Session/Attention/Tool Guard/Principal UID 隔离不变；
- v41 新路径默认不进入生产请求链；测试/Fake 驱动；
- 与 v38 关系：不合并 v38；v42 复用其节点配对/Registry/确认/目录/文件 RPC；
- 不修改 DSH；不引入 iframe。

## 11. 安全与审计

- tenant/principal 由调用方认证上下文提供（v41 测试用 `SubjectContext`；v42 从 token 派生）；
- 帧内 `from` 不作授权依据；
- 委托令牌禁止放大；禁止 token passthrough（v41 仅语义测试）；
- 审计字段：tenantId、subjectId、contextId、agentId、action、operation、decision、reason、correlationId、occurredAt；
- 默认拒绝、deny 优先、未知 scope 不视为全权限；
- 本地 private 默认；默认错误不泄漏存在性。

## 12. 兼容/测试挂点

- `ArchitectureTest`：domain 无 DSH 依赖；application 端口不依赖 adapter；
- Fake Adapter 契约测试：server/local 同一 operation 结果一致；
- 测试矩阵见 [test-plan.md](test-plan.md)。

## 13. 已锁定决策（2026-12-25）

1. **操作确认/审批不归网络层**：创建子会话/项目等人工确认属于业务逻辑，由 Agent 实例或 Moss Control/工作台负责。审批可以作为业务层的一种特殊 operation/指令（如 `approval.request` / `approval.resolve`）由 Control 或 Agent 实例的 OperationCatalog 定义、编排和执行；网络层只把它当普通 command/event 传输与审计，不定义网络级 `requiresConfirmation` 字段、不解析、不执行、不保存审批状态。Control 若作为调用方/Agent 接入，也遵循同样的注册、Grant、委托协议，网络层没有“Control 特权类型”。
2. **Main Agent 不是网络层特殊实体**：Main Agent 作为普通 `AgentInstance` / `agentType`（Moss Adapter 可用 `moss.main-agent`）通过同一注册/WSS/OperationCatalog/Grant 协议接入；无隐式特权；Moss 的 Main Session 是 Control 的业务对象，由 Adapter 映射为通用 `contextId`。v41 Fake 可把 `moss.main-agent` 当作普通测试实例，不给核心加特例。
3. **v41 不含 PG 持久化**：仅端口 + 内存/Fake；v42 才建 `agent_network` schema/Flyway。
4. **委托令牌实现**：v41 参考 HMAC/内存；v42 使用 **Nimbus JOSE+JWT + ES256**，JWK `kid` 轮换、短期 `exp`、`delegationId` 撤销；`DelegationTokenPort` 接口不变。
5. **Moss 操作命名**：`project.*` / `session.*` / `todo.*` 是 Moss Adapter 的 operation namespace；对外统一 `todo.*`，v42 Adapter 映射现有 Task/Attention，不另造第二套；网络核心只定义 `agent.describe` / `agent.help` 元操作和任意 operation 路由，不认识 Moss 业务语义。
6. **操作目录版本**：`v1` 起步；字段新增保持兼容，删除/破坏性变更升主版本；每个实例独立 `catalogVersion`。
7. **北向事件流**：v42 先用 HTTP SSE + `Last-Event-ID`/cursor；Agent Gateway 使用 WSS；需要双向控制再评估北向 WSS。
8. **命令 payload 持久化**：Network 只保存命令元数据（不存 args/正文）；实例 durable inbox/outbox + 调用方同 `idempotencyKey` 重试；若将来要求网络侧强投递，再引入加密临时 outbox。
9. **离线/超时错误码**：离线/无活性连接用 `E_UNAVAILABLE`；超时/结果不明用 `E_UNKNOWN`；非幂等命令不自动重试。
10. **事件订阅/回放**：v42 最小协议为 `subscribe/unsubscribe` + `event`/`event_ack` + snapshot/cursor；网络只转发，不持久化正文；复杂过滤/多订阅者回放 v43+ 迭代。
11. **Agent Gateway 横向扩展**：v42 单服务 + 共享 PG 连接注册表；连接数增长后再评估 Gateway 节点路由或 B 拓扑。
12. **策略引擎**：v42 使用 PG Grant + 纯 Java 授权器；不引入 OpenFGA/SpiceDB/Cedar/OPA；v44 跨 Principal 共享关系复杂化后再评估。
13. **Control/工作台调用身份**：用户触发操作采用 **用户主体 + Control 代理**：`sub = 用户 Principal`，`act = ["control:portal"]`（或对应 Control actor）；权限仍来自用户 Grant，Control 不能放大；审计同时记录主体与 actor。后台自动化/系统任务使用独立 service/agent 身份（自己的 subject/Grant），不冒用用户身份；Control 不是网络层特权类型。
14. **v42 首个真实实例**：先做**服务端 Project Agent**（注册、WSS、Grant、调用、事件、部署验证），再接本地 Mac Project Agent；本地节点复用 v38 配对/Registry 资产，但 v42 先验证服务端实例，后续再接入本地。
