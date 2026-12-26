# v44 · Project Agent 真实实例 · 需求

> 状态：**已锁定并实现（2026-12-26，所有者确认）**。出站 API 契约作为本版权威接口契约：[outbound-api-contract.md](outbound-api-contract.md)；技术设计：[technical-design.md](technical-design.md)；测试方案：[test-plan.md](test-plan.md)；边界决策：[ADR 0047](../../decisions/0047-project-agent-instance-boundary.md)。
>
> 架构背景：[Agent 协作第 0 步设计](../../architecture/agent-collaboration/step-0-design.md) · [P1 详细设计](../../architecture/agent-collaboration/p1-detailed-design.html) · [ROADMAP](../../architecture/agent-collaboration/ROADMAP.md) · **v43 发现协议**：[PRD](../v43-agent-discovery/prd.md) / [技术设计](../v43-agent-discovery/technical-design.md) / [ADR 0046](../../decisions/0046-agent-discovery-protocol.md)

## 用户与场景

| 用户 | 场景 | 现在用什么 | 本版之后 |
|---|---|---|---|
| 项目所有者（Principal） | 在自己的本地/服务器环境运行一个真实 Project Agent 实例，通过它管理项目、会话与待办，并让会话真正驱动 DSH 执行 | `core` 已有 Task、Session、Attention、Turn、SessionEvent 与 DSH runtime；v41 只有测试用 `FakeProjectAgentAdapter`，真实 Project Agent 尚未实现 | 一个可独立运行、可被 Agent Network 发现和调用的真实 `moss.project-agent` 实例；项目和会话数据仍归实例侧 |
| Main Agent / 自动化调用方（后续 UI 与主会话使用） | 先看到实例的一句话描述，再读取说明与 operation 契约，按契约创建项目/会话、追加消息、订阅事件 | v43 网络层已完成 L0–L2 发现协议与 WSS 契约，但目录里没有可用的真实 Project Agent 实例 | 能通过 Agent Network 完成发现 → describe → help → command → result/events 的真实闭环，并作为 T9 合规 Adapter 被验收 |
| 平台/实例开发者 | 一套 Project Agent 业务代码可部署在本地或服务器，不把节点发现、网络协议和业务数据混在一起 | 业务模型在 `core`，网络协议在 `services/agent-network`，缺少把两者接起来的真实实例适配层 | Project Agent 复用 `core` 业务能力与 DSH，只实现实例适配层与 Gateway 出站连接；不 fork `core`、不把业务逻辑写进网络层 |

## 范围

### 做

1. **真实 Project Agent 实例与出站连接**
   - 新增可独立运行的 Project Agent 实现；每个实例有独立 `agentId`、`agentType=moss.project-agent`、运行配置与实例凭据，以出站 WSS 连接 Agent Network Gateway。
   - **L0/L1 实例资料配置化**：同一套 Project Agent 架构可服务不同项目；每个实例必须通过配置声明 `description`（一句话说明本实例用来做什么项目/用途）与 `instructions`（该项目的详细上下文、约定与用法），随 `hello` 上报；不设代码内置通用默认值。
   - **L2 标准 help 协议**：响应 v43 `catalog.request`，返回完整 `OperationDescriptor[]`，按顶层 `sourceRef` 做目标侧可见性策略（默认只读集合），不信任自报来源；不另造发现端点。
   - **L3 实现接口**：完成 Gateway v1 连接生命周期（`hello` 含 `description`/`instructions`/`capabilities` 与 `capabilitySummary`（双发同一份摘要，兼容 v43 网络读取 `capabilities`）/`catalogVersion`、心跳、断线重连，不实现节点发现或控制面注册）；处理 `command`：先 `ack`，再实现 L2 help 声明的 14 个 operation 并发送 `result`；支持网络层幂等键语义，重复请求不重复产生副作用；命令失败返回稳定错误码/消息。
   - 把会话/轮次事件发送为 Gateway `event` 帧（含 `streamId`、递增 `sequence`），支持断线后按事件存储/游标补齐；不改变 v42/v43 网络层事件语义。

2. **完整 Project Agent operation catalog（14 个，复用现有 Moss 数据模型）**
   - `project.*` 映射现有 `Task`（项目），`session.*` 映射现有 `Session`，`todo.*` 映射现有 `Attention`（待办/注意项），`todo.*` 固定 producer=`moss.project-agent`、kind=`TODO` 命名空间；不另建第二套项目/会话/待办数据模型。
   - 支持以下 **14 个** operation，并按 v43 `OperationDescriptor` 提供 `inputSchema`、`outputSchema`、`sideEffect`、`requiredActions`、`idempotent`、`timeoutMs`、`errors`、`examples`、`metadata`（完整 schema/错误/幂等/事件以 [outbound-api-contract.md](outbound-api-contract.md) 为准）：
     - `project.list`、`project.get`、`project.create`；
     - `session.list`、`session.get`、`session.create`、`session.message.append`、`session.rename`、`session.markRead`、`session.cancel`、`session.events.subscribe`；
     - `todo.list`、`todo.create`、`todo.update`。
   - 语义对齐 API 契约：同步操作返回结果；`session.message.append` / `session.cancel` 为异步受理语义（先返回受理/turnId 或取消结论，终态与事件通过事件流完成）；分页使用不透明 `nextCursor`；输入校验、资源不存在、状态冲突、取消/停止等返回稳定错误码/重试标志。
   - `session.message.append` 真正驱动现有 DSH turn 执行：通过 `core` 的 Turn/TurnGateway/Session/DSH 适配层提交消息，把轮次结果与工具/审批/产物等事件写入现有 SessionEvent/事件流，并经 Gateway `event` 上报；`session.cancel` 停止当前轮次；`session.markRead` 推进已读游标。会话 `title` 与已读游标复用现有 `sessions` 表做加法列迁移、扩展 `Session` 域字段（所有者已确认共享面，不新增表）；`SessionEventType` 追加 API 契约 §5.2 白名单事件值（复用 `session_events` 表、无新表/列，所有者已确认）。
   - 复用现有 `core` 的存储适配器（PostgreSQL/文件系统/DSH runtime）和 `MossAssembly`/Host 能力；若为实例启动需要少量组合适配，放在 Project Agent 层，不 fork `core`、不改变现有业务语义。

3. **实例启动、配置与安全边界**
   - 通过外部配置/环境变量提供实例身份、Gateway 地址、实例凭据、租户/Principal/Workspace/数据目录、DSH profile 等；公开仓库不含密钥，凭据由管理面/部署侧注入。
   - 实例启动后只操作配置的 Principal/Workspace 范围内的数据；`sourceRef` 仅作为目标侧策略输入，不把 owner/Grant/Delegation 带回网络层；原有 `core` 文件隔离与 Tool Guard 边界保持不变。
   - 提供最小启动/健康检查入口与运行日志，便于本地验收与后续部署；不新增用户界面。

4. **验收与测试**
   - 为 Project Agent 提供自动化契约/集成测试：WSS 假 Gateway 测试、operation 合同测试、真实 `core` 存储/领域测试、DSH 执行与事件流测试（快测可用可控 Fake Kernel；真实 DSH 作为独立本地探针/可选验收）、以及一条真实 Project Agent 连接本地 Agent Network 的端到端 T9 验收。
   - 同步更新文档：v44 PRD/出站 API 契约/技术设计/测试方案、必要的 ADR 与架构/ROADMAP 指针。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| Main Agent 建模与统一 UI 聚合（`/moss/view`、read-through、桌面/手机一致、移除 iframe fallback） | UI 聚合是独立交付单元（[ROADMAP](../../architecture/agent-collaboration/ROADMAP.md) P1c）；本版先把真实实例与可调用契约做对 | 本版 T9/真实实例通过后，另开 Main Agent/UI 单元 |
| v44 跨 Principal Grant、委托、共享与 per-subject 授权 | 本版由单个实例的配置与目标侧策略保证边界；跨 Principal 授权需要共享 SDK/目标侧数据与审计，不能塞回网络层 | 后续授权单元；网络层继续只保留 `listed` 与连接认证 |
| 外部协议适配（A2A Agent Card/Task、MCP、ACP） | 先完成内部 Project Agent 与 v43 L0–L2 的端到端闭环，外部协议是独立边界 | 内部实例稳定后另开适配单元 |
| 新的业务数据库模型/第二套项目、会话、待办表 | 现有 `core` Task/Session/Attention/SessionEvent 已是业务真相；复制会造成双写与漂移 | 只有现有领域模型确实无法表达时，先在设计阶段讨论迁移方案 |
| 节点发现、`moss node` 注册、Node Registry 与本地节点配对 | 节点入网属于控制面/节点代理（v38 Draft 资产）；Project Agent 业务代码不做节点发现 | v38 资产复用或节点控制面单元 |
| 多实例自动部署、调度、自动扩容、生产发布 | 本版交付一个可运行的真实实例与可复现本地验收；部署和编排由后续发布/运维单元决定 | 实现完成并通过检查点后，由所有者决定部署 |
| 修改 Agent Network 网络层协议或业务边界 | v43 L0–L2 与 Gateway v1 已上线；Project Agent 是实例侧实现与消费者，不为它改网络层语义 | 仅当实现发现协议缺陷时另立 bugfix/ADR；评估后再定 |
| 审批策略新模型、Tool Guard 改造、Tool 清单扩展 | 复用现有 Tool Guard/Turn/Approval 机制；本版只把轮次与事件接入 Project Agent | 现有 Tool Guard 需求出现时另立单元 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `docs/versions/v44-project-agent/prd.md` / `outbound-api-contract.md` / `technical-design.md` / `test-plan.md` | 否（新增交付单元文档） | 本单元评审与实现验收 |
| [`docs/decisions/0047-project-agent-instance-boundary.md`](../../decisions/0047-project-agent-instance-boundary.md) | 否（新增 ADR） | 后续 Project Agent/网络边界引用 |
| Project Agent 模块/服务代码、配置与测试（已定：`core/project-agent/**`，Maven 模块 `moss-project-agent`，纳入 `core/pom.xml` 反应堆） | 新增面（所有者已在技术设计阶段确认进入 `core/pom.xml` 反应堆） | 本单元实现、后续部署与 T9 验收 |
| **已确认共享面**：`core/domain` `Session` 与 `sessions` 表加法列（会话 `title`/已读游标，新增迁移，不新增表）；`core/application` 会话元数据端口/服务；`SessionEventType` 追加事件白名单值 | **是（`core/domain`、`core/application`、`core/adapters/postgres` 共享面）** | 现有 portal/turn/DSH 调用方；实现时同步架构测试与迁移校验，不改变既有字段/语义 |
| `.github/workflows/ci.yml` | **是（共享 CI）** | 所有分支；若新增构建/测试命令，需与并行 PR 协调 |
| `docs/architecture/overview.md`、`code-map.md`、`ROADMAP.md` 等架构/路线图指针 | **是（共享文档）** | 后续版本与维护者；只在实现完成后补指针，不重写历史 |
| `services/agent-network/**` | 否（原则上不改；发现协议缺陷另立 bugfix） | 已上线网络服务；本版只消费其 WSS/HTTP 契约 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 真实 Project Agent 实例可作为 `moss.project-agent` 接入 Agent Network：启动后能 `hello` 上线，L0/L1 通过实例配置提供非空 `description` 与 Markdown `instructions`（可声明服务不同项目），L2 返回合法完整 operation catalog；`listed` 由管理面控制 | 测试方案 T1/T2：实例启动→hello→`GET /api/v1/agents`/`GET /api/v1/agents/{id}`/`GET .../help` 契约断言，含不同 L0/L1 配置、重启/断线重连 |
| A2 | operation catalog 完整且遵循 v43 协议：上述 14 个 operation 均有合法描述符（schema/副作用/requiredActions/idempotent/timeout/errors/examples/metadata），输入输出与错误码稳定，`help` 列表摘要与单 operation 完整契约一致 | 测试方案 T3：catalog 合同测试 + 每个 operation 的参数校验/未知 operation/错误断言 |
| A3 | Project Agent 复用现有数据模型：`project.*` 正确读写 Task（含分页/归档规则）、`session.*` 正确读写 Session、`todo.*` 正确读写 Attention；不出现第二套项目/会话/待办表或双写漂移 | 测试方案 T4：使用现有 store/领域对象验证 CRUD、跨实例/跨 Principal 数据隔离、重启后数据仍在 |
| A4 | `session.message.append` 真正驱动 DSH 执行并回传结果/事件；`session.cancel` 能停止执行；`session.events.subscribe`/Gateway event 流可收到有序、可续传的事件；`session.rename`/`session.markRead` 的领域语义保持 | 测试方案 T5：可控 Fake Kernel 契约测试 + 真实 DSH 本地探针；取消/失败/断线续流场景断言 |
| A5 | `todo.*` 映射 Attention 的现有状态机与权限校验：创建/列表/更新状态合法，越权/不存在/非法状态返回稳定错误，不绕过核心领域规则 | 测试方案 T6：Attention 领域/存储契约测试与错误码断言 |
| A6 | Gateway 客户端可靠：heartbeat/重连/epoch 更新、命令 ack/result 与幂等去重、事件序号严格递增、旧 epoch 不污染新连接；重复 command 不重复执行副作用 | 测试方案 T7：WSS 假 Gateway 单元/契约测试 + 重连/重复请求/失败场景 |
| A7 | 目标侧调用方边界与安全：`catalog.request.sourceRef` 仅作为实例过滤输入，默认策略/配置来源明确且可测；不信任自报 `sourceRef`/`headers`；实例凭据与密钥不进公开仓库，日志不输出密钥；现有文件隔离/Tool Guard 不被绕过 | 测试方案 T8：多 `sourceRef` 过滤策略测试、默认可见集合测试、秘密/日志与权限边界检查 |
| A8 | 端到端验收与文档交付：真实 Project Agent 连接本地 Agent Network 完成 discover → describe → help → command（创建项目/会话、追加消息）→ result/events；所有 v42/v43 现有测试与新增测试全绿；v44 文档与 ADR 链接检查、编号检查通过，循环审计无 blocker/high | 测试方案 T9/T10：本地真实服务端到端验收脚本、全量验证命令与审计记录 |

## 依赖与前置

- **已上线网络层**：`services/agent-network` v42 Gateway/WSS 契约与 v43 L0–L2 发现协议（PR #83 / `f1ccd1a`，ADR 0042–0046）；Project Agent 消费其 HTTP/WSS 契约，不重定义协议。
- **现有 `core` 能力**：`Task`/`TaskService`、`Session`/`SessionService`、`Attention`/`AttentionService`、`TurnGateway`/`TurnService`、`SessionEvent`/`SessionEventStore`、`WorkbenchEventService`、DSH adapter/runtime、PostgreSQL/文件系统适配器，以及 `core/harness` 的 `MossAssembly`/Host 组合能力；尽量复用现有端口与领域规则。
- **运行环境**：JDK 25、Maven 3.9+、Docker 29+（Testcontainers PostgreSQL 16）；真实 DSH 本地验收需要现有 DSH 安装/profile 与模型 API key（按既有本地探针方式，不写入仓库）；CI 使用可控 Fake Kernel 与内存/临时存储完成确定性测试。
- **架构/路线图**：Agent 协作第 0 步设计（草案）、P1 详细设计、ROADMAP；本版不与 v38 Draft 的节点配对/Registry 深度耦合。
- **已定接口契约**：[outbound-api-contract.md](outbound-api-contract.md)（2026-12-26 所有者确认）——L0/L1 配置化、L2 标准 help、L3 operation 实现接口、14 个 operation schema、`sourceRef` 最小策略、事件/错误/幂等语义；实现与测试按此执行，改形状需回写契约。技术设计与测试方案已确认：[technical-design.md](technical-design.md)、[test-plan.md](test-plan.md)。
- **技术设计已收口**：模块边界、与 `MossAssembly`/DSH 的组合方式、会话 `title`/已读游标 V14 加法列、`SessionEventType` 新值清单与事件映射、实例启动/凭据配置均由 [ADR 0047](../../decisions/0047-project-agent-instance-boundary.md)、[technical-design.md](technical-design.md) §5 与 [outbound-api-contract.md](outbound-api-contract.md) 锁定。
