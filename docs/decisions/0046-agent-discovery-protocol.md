# 0046 · L0–L2 发现协议归网络层定义，目录/契约内容与调用方过滤归实例

- **状态**：已接受（2026-12-25，所有者确认）
- **日期**：2026-12-25
- **相关**：[ADR 0042](0042-agent-network-topology-model.md) · [ADR 0044](0044-network-routing-vs-endpoint-authorization.md) · [ADR 0045](0045-gateway-contract-and-async-command-semantics.md) · [v42 Gateway 契约](../versions/v42-agent-network-service/gateway-protocol.md) · [v43 需求](../versions/v43-agent-discovery/prd.md) · [v43 技术设计](../versions/v43-agent-discovery/technical-design.md)

## 背景

v41 的早期设计把 `Principal → Main Session → Grant → Agent ID` 的可见性、`effectiveActions` 和授权判断放进网络管理层，并把 L0–L3 描述为网络层统一执行的发现/调用流程。v42 按 [ADR 0044](0044-network-routing-vs-endpoint-authorization.md) 收薄网络边界：网络层只做拓扑、连接认证、路由转发与传输审计，不存 owner、Grant、Delegation，不做 per-subject 过滤与业务授权。

v42 已落地 L0–L2 的基础端点：

- L0：`GET /api/v1/agents`、`GET /api/v1/topology` 目录/拓扑；
- L1：`GET /api/v1/agents/{agentId}` 与 `AgentDescriptor` 目录摘要（v42 只有基础摘要；v43 增加 `description`/`instructions`）；
- L2：`GET /api/v1/agents/{agentId}/help` 经 WSS `catalog.request/catalog.response` 获取 operation catalog。

但 L0–L2 的协议归属和边界还没有独立定稿：

- L2 的 `catalog.request` 没有携带已认证调用方身份，实例无法按调用方过滤可见 operation；
- operation 描述只有 `name/description/metadata`，无法承载渐进暴露所需的 schema、requiredActions、副作用、错误码、示例；
- 需要回答“发现协议是不是放在网络层、授权是不是也要一起放回来”。

可选方案：

1. **完整发现+授权收进网络层**：网络层按 Principal/Main Session/Grant 过滤目录、缓存并过滤 operation catalog；（与 ADR 0044 冲突，把业务身份与授权模型带回网络核心。）
2. **网络层不管发现**：每个调用方/Main Agent 自行维护目录与 operation 发现；（没有统一目录和协议，行为不一致，重复实现协议。）
3. **协议与路由归网络层，内容与调用方过滤归实例**：网络层定义并承载 L0/L1/L2 协议信封、目录索引、健康派生、路由与信封校验；实例提供摘要内容、operation catalog 内容并按调用方过滤；网络层把已认证的 opaque `sourceRef` 传给实例，不做业务授权。

## 决定

1. **L0/L1 发现协议与目录归网络层，并借鉴 Skill 渐进披露**：`GET /api/v1/agents`、`GET /api/v1/agents/{agentId}`、`GET /api/v1/topology` 的 HTTP 契约、`listed`/排序/过滤/分页语义、`AgentDescriptor` 通用信封、由 `ConnectionHub` 派生的健康状态，均属于网络层协议与目录职责。L0 目录项增加一句话 `description`（类似 Skill frontmatter 的 `description`，可选、≤1024 字符），L0 列表不返回详细 `instructions`；L1 增加详细 `instructions`（Markdown，类似 `SKILL.md` 正文，可选、≤32 KiB），只在单查返回。目录只保存通用身份/描述字段，不包含 owner、dataScope、visibility、Grant 或业务标签列；`capabilitySummary`、`metadata` 对网络层不透明。
2. **L1 由目录摘要提供，不新增路由到实例的实时 `agent.describe` RPC**：`GET /api/v1/agents/{agentId}` 返回注册/`hello` 更新后的通用摘要（含 `description`/`instructions`）与派生健康。调用方按需从 L0 一句话描述进入 L1 详细说明；不把业务描述 RPC 放进发现协议。若未来确实出现“离线也要可描述且摘要不足”的需求，再单独设计通用扩展。
3. **L2 help 协议与路由归网络层，采用 CLI help 式渐进获取，catalog 内容与调用方过滤归实例**：网络层定义 `GET /api/v1/agents/{agentId}/help` 与 WSS `catalog.request/catalog.response` 的信封、目标在线校验、requestId/connection/epoch 绑定、超时和错误映射；无 `operation` 参数时返回紧凑 `OperationSummary[]`（命令名、一行描述、版本、`sideEffect`、`requiredActions`、`idempotent`、`metadata`），带 `?operation=<name>` 时返回完整 `OperationDescriptor`（增加 `inputSchema`/`outputSchema`/`timeoutMs`/`errors`/`examples` 等）。目标 Agent 提供 operation 列表并自行决定不同调用方能看到哪些 operation。网络层不按主体过滤 operation，不强制执行 `requiredActions`，不解析业务 schema。
4. **调用方上下文只传网络认证的 opaque `sourceRef`**：网络层在认证 HTTP 调用方后，将 `sourceRef` 注入 `catalog.request` 顶层；它来自 `CallerAuthenticator`（如 `HttpCallerAuthenticator` 的 token 映射或 `anonymous`），不是调用方自报字段。网络层不转发原始 `Authorization` token、不转发任意 HTTP headers；目标 Agent 只信任顶层 `sourceRef`，不得信任 body/header 中自报的来源。目标 Agent 按自己的策略用 `sourceRef` 过滤 catalog，这是目标侧职责，不是网络层授权。
5. **L2 operation 使用通用 `OperationSummary`/`OperationDescriptor` 信封，网络层只校验/规范化/投影信封**：完整字段为 `name`（必填、唯一）、`version`、`description`、`inputSchema`、`outputSchema`、`sideEffect`、`requiredActions`、`idempotent`、`timeoutMs`、`errors`、`examples`、`metadata`；列表投影保留七个摘要字段（`name/version/description/sideEffect/requiredActions/idempotent/metadata`）并省略 schema/errors/examples 等重字段。网络层只校验字段类型、必填/重复名、按需投影与规范化默认值；不解释 schema、`requiredActions` 或副作用语义；目标专属扩展放 `metadata`。
6. **兼容性**：发现协议保持 `v1`，只做向后兼容的加法（`description`/`instructions` 可选、`catalog.request.sourceRef` 为可选字段、operation 字段可选；旧 v42 实例忽略 `sourceRef`、返回最小 operation 描述仍可工作；旧 v42 网络忽略新增字段仍可工作）。数据库只做一次加法迁移：在 `agent_instances` 增加可空列 `description`、`instructions`（`V2`），不新增表、不改既有列；旧行/旧实例这两列为 `null`。要求调用方级过滤的部署必须使用支持 `sourceRef` 的实例与网络版本。
7. **不把 per-subject 可见性与业务授权带回网络层**：`listed` 只控制目录/拓扑公开性；已认证调用方按已知 `agentId` 直接查询 descriptor 仍返回通用摘要（含 `listed=false` 与 `revokedAt`）。按主体的 discover/inspect 过滤、Grant、委托与审批继续属于目标 Agent/共享 SDK（v44）。
8. **入网准入分层：连接入网 ≠ 发现准入**：连接入网沿用 v42（实例注册、实例凭据、WSS `hello`、心跳/epoch）；要让实例成为 **listed 且可被发现的 Agent**，必须适配本 L0–L2 发现协议：L0 提供非空一句话 `description`，L1 提供详细 `instructions`（仅单查返回），L2 响应 `catalog.request` 并返回按 `sourceRef` 过滤（或无策略时默认可见集合）的合法 `catalog.response`（operations 可为空数组）。未适配的 v42 实例仅保留协议兼容；L3 命令执行不属于 L0–L2 入网准入。

## 理由

- **通用性**：网络层像注册中心/服务发现层，理解记录结构、健康、路由和发现信封，不理解具体服务的业务 schema，也不替服务决定权限。
- **与 ADR 0044 一致**：如果网络层按主体过滤 L0/L2，就必须引入 owner/Grant/effectiveActions，重新把业务授权带回网络核心；这与已确认的薄网络模型冲突。
- **渐进暴露（借鉴 Skill）**：L0 一句话描述满足“先知道存在和大致用途”的廉价目录；L1 `instructions` 类似 `SKILL.md` 正文按需展开；L2 先列命令、再按 operation 取完整 schema/示例，和 CLI `--help` / `<cmd> --help` 一样按需加载，避免把 schema 和说明塞进目录。
- **渐进暴露需要调用方上下文**：L2 的“哪些 operation 可见”本质上依赖调用方；不把 `sourceRef` 传给实例，实例就无法做到“能列出 ≠ 能看契约 ≠ 能调用”。传 opaque `sourceRef` 只解决身份传递，不把权限判断放进网络层。
- **单一目录与稳定协议**：L0/L1 留在网络层，Main Agent/UI 不需要各自维护一份 Agent 列表；协议信封统一后，后续参考实例 Adapter、A2A/MCP/ACP 适配都只需实现同一发现契约。
- **低风险演进**：沿用 v42 的 HTTP 路径、WSS 帧类型与数据库模型；新增字段均为可选，数据库只加两列可空文本（`description`/`instructions`），不破坏 v42 已部署实例和现有测试。

被否掉的方案：

- **把完整发现+授权放网络层**：违反 ADR 0044，会让网络层的 schema、过滤逻辑与业务身份模型耦合，且不同业务无法共用同一网络服务；
- **让每个调用方自行发现**：没有统一目录，健康/注册/生命周期语义重复，调用方容易对同一实例得到不一致结果；
- **只把 L2 完全交给实例、网络层不定义协议**：每个实例自行发明 help 协议，Main Agent/UI 无法统一消费，也无法保证调用方上下文可传递。

## 后果

- 网络层继续不建 `owner_subject_id`、`agent_grants`、`agent_delegations` 等表；`agent_instances` 仅通过加法迁移 `V2` 增加可空列 `description`、`instructions`，无新表、不改既有列。
- 后续实现需要改动 `services/agent-network`：
  - 新增迁移 `services/agent-network/src/main/resources/db/agent-network/migration/V2__agent_discovery_profile.sql` 为 `agent_instances` 增加 `description`/`instructions` 可空列；
  - 管理面注册与 WSS `hello` 接受可选的 `description`/`instructions`；L0 列表只返回 `description`，L1 单查返回两者；
  - `AgentDirectoryController.help` 把 `CallerAuthenticator.authenticate(...)` 返回的 `sourceRef` 传给 `OperationCatalogGateway.fetch(...)`，无 `operation` 时返回 `OperationSummary[]`，带 `?operation=` 时返回完整 `OperationDescriptor`；
  - `GatewayOperationCatalog` 在 `catalog.request` 中发送 `sourceRef`，并扩展 `OperationDescriptor` 的解析、校验与规范化；
  - `OperationDescriptor` 从当前三字段（`name/description/metadata`）扩展为通用信封字段，并增加摘要投影；
  - 增加 L0/L1/L2 契约测试、V2 迁移测试与 v42 兼容测试。
- 目标 Agent/Adapter 必须自行实现调用方过滤时才返回受限 catalog；不实现过滤的实例会返回其默认 catalog，部署方需要按安全需求选择支持的实现。
- 入网适配边界明确：连接入网按 v42 即可；要被 `listed` 发现并支持 `/help`，实例必须按本协议实现 L0–L2（`description`、`instructions`、`catalog.request/response` 与 `sourceRef` 过滤）；只完成连接、不实现 L2 catalog 的实例不算完整 L0–L2 合规。
- `listed=false` 的实例仍可通过已知 `agentId` 被已认证调用方直接 describe；若产品要求“按 ID 也不可见”，需要额外的目标侧授权/凭据语义，本 ADR 不做。
- 本 ADR 不改变 L3 命令执行、事件、幂等与审批边界；不引入语义搜索、外部协议适配或 UI 聚合。
