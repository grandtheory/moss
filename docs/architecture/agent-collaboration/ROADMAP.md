# Moss · Agent 协作架构重构 · 工作清单

> 状态：草案（2026-12-25；2026-12-26 补交付指针）。第 0 步设计进行中；**版本划分已确认：v41–v45 架构优先；v38 Draft 保留、v39 暂停；原 v41 M4 后移 v47+**。
>
> 已交付事实（2026-12-26）：v42 Agent Network 独立服务（ADR 0042–0045；生产网络服务与 SDK 已迁独立 Lattice 仓库）、v43 Agent 发现协议 L0–L2（PR #83 / `f1ccd1a`，ADR 0046）、v44 Project Agent 真实实例（[PRD](../../versions/v44-project-agent/prd.md) / [契约](../../versions/v44-project-agent/outbound-api-contract.md) / [技术设计](../../versions/v44-project-agent/technical-design.md) / [ADR 0047](../../decisions/0047-project-agent-instance-boundary.md)）。v44 预发共享服务部署与本地/staging 同时入网验证通过（38/38；PR #86–#88，#88 已合入 `main`）。Main Agent 建模/统一 UI 聚合与跨 Principal 授权仍未实现，保留在后续版本队列。
>
> 进行中（2026-12-27）：v46 按所有者架构讨论返工为 `core` 共享内核 + `services/portal` + `services/project-agent`（Project Agent 依赖同版本 core 制品 + 已发布 Lattice SDK 1.2.0 的 `LatticeNode`，去除 core 源码/资源副本）；[PRD](../../versions/v46-project-agent-sdk/prd.md) / [ADR 0050](../../decisions/0050-core-shared-kernel-and-two-services.md)，实现与本地验证完成、2 轮循环审计无 blocker/high，PR #91 已合并（main `f0088df`）。
>
> 进行中（2026-12-27）：v47 Portal 接入 Lattice 与本地 Project Agent（只读、严格 read-through）：每 Principal 一个 Main Agent Lattice 节点（`main@<principalId>`、`moss.main-agent`）、PEER 有效边自动发现（不做交互/绑定 UI）、Portal 管理员确保实例/轮换内存凭据、5 个只读 op + SSE 代理与生命周期复检、工作台项目列表 v38 式融合（无独立本地 Agent 入口/缓存）；[v47 需求](../../versions/v47-portal-agent-onboarding/prd.md) / [界面](../../versions/v47-portal-agent-onboarding/interface.md) / [技术设计](../../versions/v47-portal-agent-onboarding/technical-design.md) / [ADR 0051](../../decisions/0051-portal-main-agent-nodes-and-local-project-agent-readonly.md)。
>
> 唯一事实源：v42 起薄网络模型以 [ADR 0042–0045](../../decisions/0042-agent-network-topology-model.md) 与 [v42 拓扑模型图](agent-network-topology-v42.html) 为准；早期调研与背景见 [Agent 网络调研与技术架构](agent-network-architecture.html)
> 调研文档：[Agent 网络、能力暴露与权限协作调研](../research/agent-network-collaboration.md)
> 历史草稿：第 0 步设计 · [step-0-design.md](step-0-design.md) · [HTML](step-0-design.html)
> P1 详细设计：[p1-detailed-design.html](p1-detailed-design.html)
> 现有架构基线：[overview.md](../overview.md) · [code-map.md](../code-map.md)

## 目标

把当前「三条执行路径、三套会话视图」收敛为「一套 Agent 实例模型 + 一个 Agent 网络管理层 + 一个主会话绑定的 UI 聚合层」：

- **Project Agent** 是一套业务代码，多端部署；每个运行实例是独立 Agent（独立 `agentId`、owner、node、数据）；
- **Main Agent** 是个人助手/调度 Agent，与 Project Agent 是**同级 Agent**；差别是 persona 与授权，不是上下级；
- **Agent 网络管理 backplane**负责 Directory、可见性、权限、节点/实例注册、路由、审计；横切所有 Agent，不是上级；
- **通信层**负责 message / command / ack / event；所有同级 Agent 共用，A2A 作为边界适配；
- **UI** 绑定在主会话上，聚合可见实例的项目/会话视图并渲染，不加载 Runtime/iframe；
- 本地节点实例默认私有；服务器节点可多 Principal 共享，但 Agent 身份不共享；
- 保持现有 Principal 隔离、Tool Guard、DSH stock、确认/派发/通知/模型路由等行为不变。

## 重构原则

1. **Agent 网络，不是总分架构**：Main Agent 与 Project Agent 同级；调度来自授权，不来自层级。
2. **垂直切片，不做大爆炸重写**：每阶段可独立上线、可回退。
3. **实例即 Agent，共享类型不共享 ID**：`agentType`/package 共享，`agentId` 每个实例独立。
3. **节点入网属于控制面**：节点发现/注册/健康/路由由 Node Registry / node-agent 负责，不放进 Project Agent 业务代码。
4. **可见性属于网络管理层**：`Principal → Main Session → Grant → Agent ID`，不靠节点、不靠提示词、不靠 UI 隐藏。
5. **UI 聚合，不直连实例**：主会话绑定 UI 经 Control/Gateway fan-out；主 Agent 只拿摘要或按需查询。
6. **先内部协议化，后外部协议化**：A2A/MCP/ACP 后续适配，不进入 core 依赖。
7. **功能不变是迁移约束**：旧用户流程、安全不变量、现有 API 保持不变；iframe 可在过渡期 fallback。
8. **v38 作为资产而不是目标**：保留节点配对、出站 WSS、Node Registry、确认方案、目录规则、文件 RPC；不保留 iframe 长期架构。

## 版本队列（已确认 2026-12-25）

| 版本 | 主题 | 内容 |
|---|---|---|
| **v41** | Agent 网络地基（P1a） | 实例契约、Grant + 委托令牌、Directory 与可见性、Project Agent operation catalog、message/command/ack/event、Fake Adapter + 契约测试、独立服务边界/部署形态锁定；不接真实 DSH、不改 UI |
| **v42** | Agent Network 独立服务与实例接入（P1b） | 新目录 `services/agent-network` 独立 Agent Network Service 进程（自有 PG schema/Flyway）、AgentInstance 唯一拓扑节点、Agent Gateway WSS（v1 契约）、每实例凭据、心跳/epoch/fencing、异步命令/聚合回复/事件回放、传输审计；网络层不做 owner/Grant/Delegation/审批；参考实例 Adapter 在独立模块/进程；不切 UI |
| **v43** | Agent 发现协议（L0–L2，已实现并上线） | L0 可见实例列表、L1 实例资料（description/instructions）、L2 `/help` 与 `catalog.request/response`、`?capability=` 过滤；见 [v43 技术设计](../../versions/v43-agent-discovery/technical-design.md) / ADR 0046。原 P1c Main Agent/统一 UI 聚合留待后续 |
| **v44** | Project Agent 真实实例（已实现并通过预发验证，待生产发布） | 原 `core/project-agent`（v46 已迁出）：出站 WSS Gateway、L0/L1 配置、L2 catalog、L3 14 个 project/session/todo operation、DSH 执行/取消/事件续传、重启恢复、`sourceRef` 最小策略；[v44 文档](../../versions/v44-project-agent/prd.md) / ADR 0047。原 v44「跨 Principal 授权与共享（P2a）」后移为后续版本 |
| **v45** | 外部协议适配（P2b） | A2A Agent Card/Task、MCP、ACP 边界适配、外部 Agent 身份/信任/健康 |
| **v46** | core 共享内核 + services 双服务归位与 Lattice SDK 接入（PR #91 已合并） | `core` 只留 `domain/application/adapters/harness`；`core/portal` → `services/portal`（独立 Spring Boot POM，行为/产物/部署名不变）；`services/project-agent` 去除 core 源码/资源副本，依赖同版本 core 制品 + `cn.grandtheory:lattice-sdk:1.2.0` 的 `LatticeNode` 入网；v43/v44 对外契约不变；[v46 文档](../../versions/v46-project-agent-sdk/prd.md) / ADR 0050 |
| **v47** | Portal 接入 Lattice 与本地 Project Agent 只读视图（实现中） | 每 Principal Main Agent 节点（`moss.main-agent`）、PEER 有效边、只读 5 op + SSE 代理、工作台 v38 式项目列表融合、严格 read-through 不缓存；[v47 文档](../../versions/v47-portal-agent-onboarding/technical-design.md) / ADR 0051 |
| **v47+** | 多节点调度与可靠性（原 M3/M4） | 基于新会话模型重排队列、槽位、并行调度、故障恢复；v39 暂停、原 v41 M4 后移 |

依赖：**v41 → v42 → v43 → v44/v45；v46 在 v44 后；v47 在 v46 后；v47+ 在 v43 后**。v38 保持 Draft（PR #78 已解决与 v44 的 V14 冲突，节点迁移顺延为 `V15__nodes.sql`）；v42 核心服务与 Gateway 契约已落地，v43 发现协议与 v44 Project Agent 已实现并通过预发验证；Main Agent/统一 UI 聚合、跨 Principal 授权与真实 DSH 可选探针留待后续，不复用 iframe/本地 JSONL 真相假设。

## 工作清单

### 第 0 步 · 设计（进行中）

- [x] 调研并记录学界、产业协议、GitHub 代码
- [x] 重写第 0 步设计为「一套代码多实例 + 网络管理层 + UI 聚合」模型
- [ ] **P0.1 现状与兼容基线**：现有用户流程、API、安全不变量、数据表、测试资产
- [ ] **P0.2 实例契约**：`agentId` / `agentType` / owner / node / capabilities / dataScope / visibility
- [ ] **P0.3 可见性与权限**：`Principal → Main Session → Grant → Agent ID`；本地 private 默认
- [ ] **P0.4 通信层**：message / command / ack / event；correlationId、idempotencyKey、错误模型
- [ ] **P0.5 UI 聚合**：主会话绑定列表、Control/Gateway fan-out、去重排序、撤销处理
- [ ] **P0.6 ADR 草案**：形成待评审的架构决定
- [ ] **P0.7 评审关卡**：确认目标架构、兼容契约、切片顺序与版本/分支策略

**第 0 步完成判据**：`step-0-design.md` / HTML 经评审，开放决策有结论，ADR 草案可进入评审；**没有代码改动**。

### v41 · 实例契约与通信层（P1a）

- [ ] 定义 `AgentInstance` / `agentType` / capabilities / dataScope / visibility
- [ ] 定义 Project Agent 操作目录：`project.*`、`session.*`、`todo.*`
- [ ] 定义通信帧：message / command / ack / event；correlationId、idempotencyKey、sequence
- [ ] 定义错误码、权限所需动作、幂等与重试策略
- [ ] 现状兼容映射：现有 Task/项目、Session、SessionEvent、Assignment 如何映射到操作目录
- [ ] 锁定 Agent Network 独立服务边界/契约（v41 契约与 Fake，v42 独立进程/WSS）
- [ ] 主目录迁移后置：v41 不改 `core/portal`/现有构建与部署；`services/agent-network` 为独立 Maven 工程，v41 契约/Fake/测试全部放该目录（不动 core），上线验证后再迁移主目录（v46 已将 portal 迁至 `services/portal`）

**完成判据**：契约文档与 schema 评审通过；现有功能映射表完整；无外部协议依赖。

### v42 · 多实例接入（P1b）

- [x] 新增 `services/agent-network` 独立目录，落地 Agent Network Service 进程与 Agent Gateway WSS（自有 `agent_network` schema/Flyway；现有 `core/portal` 暂不迁移；v46 已迁至 `services/portal`）
- [x] 薄网络边界：AgentInstance 唯一拓扑节点、Gateway 接入基础设施/适配器、网络只做连接认证/目录/拓扑/路由/传输审计；无 owner/Grant/Delegation/审批
- [x] 实例注册/凭据/WSS hello/心跳/epoch/fencing/异步命令/聚合 result/事件回放/SSE/审计（按 v42 ADR 0042–0045）
- [ ] 服务端/本地参考实例 Adapter（独立模块/进程，按 WSS + OperationCatalog 契约接入；本地实例数据留在实例侧）
- [ ] 节点离线/重连/迟到事件对账；实例侧 durable inbox/outbox；不引入离线队列/调度器

**完成判据**：服务端与本地节点各有一个可见 Project Agent 实例；主会话能创建项目/会话/追加消息并收到事件；断线可恢复。

### v43 · Agent 发现协议（L0–L2，已实现；原 P1c 后移）

- [x] L0 可见实例列表（`/api/v1/agents`，含 `description`、隐藏 `instructions`、`health/listed`）
- [x] L1 单实例资料（`/api/v1/agents/{id}`，含 `description`/`instructions`）
- [x] L2 标准 help 协议（`/help` 摘要/单 op、`catalog.request/response` 与 `sourceRef` 过滤）
- [x] `?capability=` 与 `capabilitySummary` 过滤（ADR 0046）
- [ ] 原 P1c：Main Agent 建模、主会话绑定/统一 UI 聚合、read-through、iframe fallback 移除（留待后续）

**完成判据（v43 发现协议）**：网络层无需改动实例即可发现/描述/帮助任意注册 Agent；见 [v43 技术设计](../../versions/v43-agent-discovery/technical-design.md) 与 PR #83。

### v44 · Project Agent 真实实例（已实现；跨 Principal 授权后移）

- [x] `core/project-agent` 可执行实例：出站 WSS Gateway、hello/心跳/epoch/重连、L0/L1 配置、L2 14 op catalog（v46 已迁到 `services/project-agent`）
- [x] L3 14 个 operation 与 DSH 执行/取消/事件流/重启恢复，复用 Task/Session/Attention/SessionEvent
- [x] `sourceRef` 最小策略、领域测试、本地真实 Agent Network E2E、ADR 0047
- [x] 预发共享服务部署与本地/staging 同时入网验证（38/38，PR #86–#88）
- [ ] 真实 DSH 可选探针 T5.7（需本机模型 key，未在本次自动化中执行）
- [ ] 原 P2a：跨 Principal Grant/委托/共享与撤销审计（后移为后续版本；目标侧实现、网络层保持薄边界，见 ADR 0044）

**完成判据（v44 Project Agent）**：真实实例可被发现、help、调用 project/session/todo 并驱动 DSH、断线可重放；证据见 [v44 测试方案](../../versions/v44-project-agent/test-plan.md) §4。

### v46 · core 共享内核 + services 双服务归位与 Lattice SDK 接入（PR #91 已合并）

- [x] `core` 回归唯一共享内核：只保留 `domain`/`application`/`adapters/{dsh,filesystem,postgres}`/`harness`，移除 `core/portal`，不包含可部署入口
- [x] `core/portal` 整体迁出为 `services/portal`（独立 Spring Boot POM，artifactId/主类/行为/部署名不变；core 制品依赖）
- [x] `services/project-agent` 删除 core 源码/资源副本，改为依赖同版本 core 制品 + `cn.grandtheory:lattice-sdk:1.2.0`（GitHub Packages），保留 Project Agent 适配层与测试；删除自研 GatewayClient/Transport/Sender/Outbound/JdkWebSocketTransport
- [x] 保留 v43/v44 对外契约与业务语义；CatalogResponder/CommandDispatcher/EventPublisher/HealthServer/Runtime 适配 SDK 1.2
- [x] 测试、架构守卫、ADR 0050（取代 ADR 0049 复制/零 core 坐标部分）、架构文档与 CI/online-build/staging-build 路径更新
- [x] PR #91 返工、CI 全绿、循环审计收口与合并（main `f0088df`）
- [ ] `.dev-sop/profile.md`/`audit.md` 验证命令由所有者补充 `core`/`services/portal`/`services/project-agent`（agent 只提议）

**完成判据（v46）**：`core` 只含共享内核且服务内无 core 源码/资源副本；`services/portal` 与 `services/project-agent` 以独立 POM 依赖同版本 core 制品构建并可执行 jar 内嵌；Portal 零回归；Project Agent 89 tests + SDK/契约/E2E 62/0 通过；证据见 [v46 测试方案](../../versions/v46-project-agent-sdk/test-plan.md)。

### v47 · Portal 接入 Lattice 与本地 Project Agent（只读，实现中）

- [x] 决策/界面/技术设计/测试方案与 ADR 0051；`core` 仅追加 3 个 `PortalEventType` 枚举值（C3 已允）
- [x] Portal 后端：`LocalAgentProperties` 默认关闭、管理员确保 Main Agent 实例/内存凭据、按 Principal 节点管理与冷却、PEER 有效边过滤与目标校验、5 个只读 op 白名单/解包/错误映射、BFF 投影严格 read-through、SSE 代理/复检/事件白名单、审计与安全入口
- [x] 工作台前端：项目列表融合本地项目与离线/不可用占位行、只读项目详情（能力/会话/待办/分页/刷新）、只读会话详情（36px 上下文栏/最近结果/事件流重连与关闭）、v38 风格样式；本地 Agent 数据不写 PG/进程缓存
- [ ] 生产/预发私有配置接入与真实 Lattice + PostgreSQL + Project Agent 本地 E2E（T1/T2/T3/T4）；C4 审计、PR 与 CI 收口（进行中）
- [ ] `.dev-sop/profile.md`/`audit.md` 验证命令与共享面约束由所有者按需更新（agent 只提议）

**完成判据（v47）**：默认关闭不影响既有工作台；启用后每 Principal 只读看到自己 Main Agent 有效边对应本地 Agent 的项目/会话/待办/事件；写操作与跨 Principal 请求在 Portal 拒绝；离线/不可用时侧栏只保留占位行且不展示旧数据；证据见 [v47 测试方案](../../versions/v47-portal-agent-onboarding/test-plan.md)。

### v45 · 外部协议适配（P2b，按需）

- [ ] A2A Agent Card / Task 适配
- [ ] ACP session API 适配
- [ ] MCP tools/resources 适配
- [ ] 外部 Agent 入网、身份与健康检查

**完成判据**：内部模型不需要改动即可暴露/接入外部 Agent；外部协议不成为 core 依赖。

## 已拍板（2026-12-25）

| # | 决策 | 结论 |
|---|---|---|
| 1 | 实例身份 | 每实例独立 `agentId`；共享 `agentType`/package；不共享 Agent ID |
| 2 | 服务器多 Principal | 共享节点、不共享 Agent 身份；每 Principal 独立 Project Agent 实例，默认 owner-scoped |
| 3 | 本地实例可见性 | 默认 `private`，仅 owner Principal 的主会话/UI 可见；跨 Principal 需显式 Grant |
| 4 | 可见性层 | Agent 网络管理 backplane：`Principal → Main Session → Grant → Agent ID`；Directory 过滤 |
| 5 | 全局视图 | 绑定主会话的 UI，经 Control/Gateway fan-out；read-through，不直连实例 |
| 6 | 通信层 | message / command / ack / result / event；A2A 作为边界适配 |
| 7 | 授权链 | Grant 底账 + 委托令牌（`sub/act/aud/scope/exp/depth`）；tenant 从认证派生；禁止信任 `from`/token passthrough |
| 8 | 连接拓扑 | B-ready 协议 + 首版 A 部署（每实例 WSS + 实例凭据；node token 只注册/心跳） |
| 9 | 数据边界 | read-through；控制面不持久化本地内容；元数据缓存；离线 last known |
| 10 | 交付语义 | at-least-once + 幂等；durable inbox/outbox；snapshot/cursor；epoch/fencing；超时 UNKNOWN 不自动重试 |
| 11 | 版本划分 | v41–v45 架构优先；v46 为 Project Agent 独立服务化（已返工为 core 共享内核 + services 双服务归位）；原 v41 M4 后移 v47+；v38 Draft 保留；v39 暂停 |
| 12 | 部署形态 | Agent Network 按独立可部署服务设计；v41 锁定边界/契约，v42 独立进程 + WSS；不拥有业务真相/内容/DSH/UI/Tool Guard；`core` 仍是唯一内核 |
| 13 | 仓库形态 | 先保持现有目录不动；`services/agent-network` 独立目录/部署，上线验证后再迁移主目录（v46 已实施 `core/portal` → `services/portal`；是否根聚合构建另立单元）；不拆 repo |

## 仍待拍板

| # | 问题 | 建议 |
|---|---|---|
| A | 操作确认/审批写在哪 | operation schema 的 `requiresConfirmation` + Control policy；继承 v38 用户确认方案 |
| B | Main Agent 首版身份 | 建模为 `moss.main-agent` 实例；若保留现有 Main Session，明确过渡例外 |
| C | v44/v45 是否合并 | 先分开；v44 Project Agent 已交付，跨 Principal 授权与 v45 外部协议各自独立 |

## 不在本工作清单内

- 持久化队列/槽位/调度器（v47+，v39 暂停）；
- 跨节点自动改派/离线排队；
- 外部 A2A/MCP/ACP 完整实现；
- DSH 内核 fork/patch；
- 重新设计 Principal/Workspace/POSIX 隔离；
- 未完成兼容评估前删除旧 API 或 iframe 路径。

## 关联

- [调研文档](../research/agent-network-collaboration.md)
- [第 0 步设计](step-0-design.md) · [HTML](step-0-design.html)
- [多节点路线图](../multi-node-assignment/ROADMAP.md)
- [系统总览](../overview.md)
- [代码地图](../code-map.md)
