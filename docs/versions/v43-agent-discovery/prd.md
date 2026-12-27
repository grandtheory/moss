# v43 · L0–L2 Agent 发现协议 · 需求

> 状态：设计已定稿（2026-12-25，所有者确认）。实现单元已完成 `services/agent-network` 增量；T1–T6、T8 通过，T7 网络侧通过（实例侧待 T9），T9 参考/真实 Adapter 验收待后续。下方“不做/拥有面”保留设计阶段范围记录。
>
> 技术设计：[technical-design.md](technical-design.md) · 测试方案：[test-plan.md](test-plan.md) · 协议边界决议：[ADR 0046](../../decisions/0046-agent-discovery-protocol.md)

## 用户与场景

| 用户 | 场景 | 现在用什么 | 本协议之后 |
|---|---|---|---|
| Main Agent / 工作台调用方 | 先发现有哪些 Agent 可用，查看一个 Agent 的描述，再按需查看它支持的操作契约 | v42 已有 `GET /api/v1/agents`、`/agents/{id}`、`/help`，但 L2 没有调用方上下文，operation 描述结构很薄，调用方只能按脚本客户端的约定猜 | 有稳定、可兼容演进的 L0–L2 发现协议；调用方可以按通用字段查目录、describe、help，并在 L2 拿到按调用方过滤后的 operation 契约 |
| Project Agent 实例/Adapter 开发者 | 让自己的实例进入目录、暴露摘要和 operation catalog，并决定不同调用方能看到哪些 operation | v42 有 WSS `catalog.request/response` 最小骨架，但不知道 `sourceRef` 怎么传、operation 字段怎么组织、旧版本怎么兼容 | 明确的实例侧职责：如何上报 L0/L1 摘要、如何响应带 `sourceRef` 的 L2 请求、如何按自己的策略过滤 operation、哪些字段是协议要求 |
| 平台/部署运维人员 | 保持 Agent Network 是通用基础设施，不把业务权限模型带进网络层 | v42 已按 ADR 0044 收薄网络边界；L0–L2 的归属和职责仍有解释空间 | 网络层只定义发现协议、目录、路由和信封校验；业务 operation 内容、按调用方过滤与授权留在实例侧 |

## 范围

### 做

1. **定义 L0–L2 发现协议及其归属**：明确网络层与 Agent 实例各自的职责；网络层负责 L0/L1 目录协议、L2 help 协议信封与路由；Agent 实例负责能力摘要内容、operation catalog 内容与调用方过滤。
2. **L0 目录契约（借鉴 Skill 渐进披露）**：
   - `GET /api/v1/agents` 的过滤、分页、排序、`listed`/健康语义与错误；
   - 目录项包含一句话 `description`（类似 Skill frontmatter 的 `description`，可选、简短、≤1024 字符），让调用方不展开详情就能知道 Agent 做什么；L0 列表**不返回**详细 `instructions`；
   - `GET /api/v1/topology` 的节点/边过滤语义；
   - `listed=false` 与直接按 `agentId` 查询描述的行为边界。
3. **L1 描述契约**：
   - 固定通用 `AgentDescriptor` 字段、类型、来源与更新时机；
   - 增加详细描述 `instructions`（Markdown 文本，类似 `SKILL.md` 正文，可选、≤32 KiB），只在单查 `GET /api/v1/agents/{agentId}` 返回；由实例在注册/`hello` 或管理面提供，网络层不解释内容；
   - 明确 L1 由目录/`hello` 摘要提供，不新增路由到实例的实时 `agent.describe` RPC；
   - 明确网络层不增加 owner、dataScope、visibility、tags 等业务字段；扩展信息只通过不透明 `capabilitySummary` / `metadata` 承载。
4. **L2 契约与调用方上下文（CLI help 式渐进获取）**：
   - `GET /api/v1/agents/{agentId}/help` 与 WSS `catalog.request/catalog.response` 的完整信封；
   - 无 `operation` 参数时返回紧凑 `OperationSummary[]`（命令名、一行描述、版本、`sideEffect`、`requiredActions`、`idempotent`、`metadata`）；带 `?operation=<name>` 时返回该命令的完整 `OperationDescriptor`（含 `inputSchema`/`outputSchema`/`timeoutMs`/`errors`/`examples` 等）；调用方按需从“命令列表”渐进到“单命令用法”；
   - 网络层把已认证调用方的 opaque `sourceRef` 注入 `catalog.request`；目标 Agent 按自己的策略决定返回哪些 operation；网络层不做 per-subject 过滤、不强制执行 `requiredActions`；
   - 定义通用 `OperationDescriptor`/`OperationSummary` 字段、网络层只做信封校验/规范化/投影、不解释业务语义；
   - 定义离线、超时、catalog 错误、非法响应、未知 operation 的错误映射；
   - 定义 v42 实例/网络与 v43 实例/网络的向后兼容规则；为 `description`/`instructions` 增加可空列的加法迁移。
5. **参考实例 Adapter 的协议行为要求**：作为实现阶段的验证替身，定义它需要满足的 L0 摘要上报、L1 字段、L2 `sourceRef` 过滤与最小 operation catalog 行为（不指定其代码目录/部署形态）。
6. **交付设计文档**：本版本目录的 PRD、技术设计、测试方案，以及 [ADR 0046](../../decisions/0046-agent-discovery-protocol.md)。
7. **明确入网与 L0–L2 合规清单**：
   - 连接入网沿用 v42（实例注册/凭据/WSS `hello`/心跳），与发现准入分开；
   - **listed 且可被发现的 Agent** 必须完成 L0–L2 适配：L0 提供非空一句话 `description`；L1 提供详细 `instructions`（Markdown，仅单查返回）；L2 响应 `catalog.request`，返回按 `sourceRef` 过滤（或无策略时默认可见集合）的合法 `catalog.response`（operations 可为空数组）；
   - 未适配 v42 的实例只保留协议兼容（可连接/可读取旧字段），不算完整 L0–L2 合规；L3 命令执行不属于 L0–L2 准入。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 实现代码、数据库迁移、参考实例 Adapter、部署 | 本单元只交付协议设计；先评审协议，实现另开工作区 | 设计确认后的下一实现单元 |
| 定义具体业务 operation（`project.*`、`session.*`、`todo.*` 等）及其 schema | operation 内容属于具体 Project Agent/业务实例；网络层不解释业务语义 | 各业务实例/Adapter 实现时；参考 Adapter 可作为示例 |
| per-subject 的 discover/inspect 可见性、Grant、委托、审批 | 按 [ADR 0044](../../decisions/0044-network-routing-vs-endpoint-authorization.md)，网络层只保留 `listed` 与连接认证；授权归目标 Agent/共享 SDK | v44 目标侧授权与共享 |
| 语义搜索、向量检索、标签索引、排序评分 | 网络层只做通用结构化过滤；语义匹配依赖业务词表/索引，放进网络层会引入业务语义 | Main Agent/独立索引需要时；目录规模上升后另行评估 |
| L3 命令执行、结果聚合、事件/SSE 语义变更 | 复用 v42 [ADR 0045](../../decisions/0045-gateway-contract-and-async-command-semantics.md) 与现有 command/event 契约 | 除非后续协议明确发现与执行需要联动 |
| Agent 之间经 WSS 发起的发现请求（WSS discover/describe 帧） | 本版 L0–L2 面向已认证 HTTP 调用方；L2 的实例侧传输只使用既有 `catalog.request/response` | 出现 Agent 直接互发现的需求时单独设计 |
| A2A / MCP / ACP 外部协议发现适配 | 外部协议适配属于 v45，不进入内部发现协议 | v45 |
| UI、主会话绑定、`/moss/view` 聚合 | L0–L2 是给 Main Agent/UI 使用的协议前提，但本单元不碰 UI | 后续主会话/UI 版本 |
| 修改已合并的 v42 文档、现有 `services/agent-network` 代码或 `docs/README.md` / `ROADMAP.md` 等共享文档 | 本单元只新增设计文档；共享文档与 PR #78 有并行改动，避免共享面冲突 | 设计确认/合并后由实现单元按需更新 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `docs/versions/v43-agent-discovery/prd.md` | 否（新增） | 本单元评审 |
| `docs/versions/v43-agent-discovery/technical-design.md` | 否（新增） | 本单元评审；后续实现按它写 |
| `docs/versions/v43-agent-discovery/test-plan.md` | 否（新增） | 本单元评审；后续实现按它验证 |
| `docs/decisions/0046-agent-discovery-protocol.md` | 否（新增 ADR；编号已用 `next_number.py --claim 0046` 校验） | 后续发现协议/授权边界引用 |
| `docs/README.md`、`docs/architecture/agent-collaboration/ROADMAP.md`、既有 v42 文档、`services/agent-network/**` | 是（本单元**不改**） | 共享文档/实现单元；留待设计合并后另开变更 |

说明：实现单元预计会修改 `services/agent-network` 的发现适配器/Gateway catalog 端口/测试（见技术设计），但不属于本单元拥有面；本 PR 只新增上述四个文件。

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 网络层/实例/授权责任边界在 PRD、技术设计与 ADR 0046 中一致：网络层只做目录、信封、路由、调用方 `sourceRef` 注入与传输审计；不做 per-subject 过滤或业务授权，不转发原始凭据 | 对照 ADR 0044/0046 审查文档；并按测试方案 T4/T8 验证（实现后补跑） |
| A2 | L0 契约完备且无歧义：列出 `GET /api/v1/agents`、`GET /api/v1/topology` 的过滤/分页/排序/`listed`/健康语义、直接 descriptor 查询行为与错误码；目录项包含一句话 `description` 且不返回 `instructions` | 技术设计接口表可直接映射到 T1、T2；实现后测试通过 |
| A3 | L1 描述契约完备：`AgentDescriptor` 字段/类型/来源/更新时机明确（含详细 `instructions`）；`listed` 与已撤销实例的直接查询行为明确；不新增业务字段 | 技术设计字段表可直接映射到 T3；实现后测试通过 |
| A4 | L2 调用方上下文可验证：HTTP 调用方认证后通过 `sourceRef` 注入 `catalog.request`；目标 Agent 可按 `sourceRef` 过滤；网络层不做 per-subject 过滤、不转发原始 token/header；未实现过滤的实例行为有兼容约定 | 技术设计 §3.4 与测试方案 T4；实现后测试通过 |
| A5 | L2 operation 渐进暴露与校验可判定：`help` 列表返回紧凑 `OperationSummary`，`?operation=` 返回完整 `OperationDescriptor`；字段、默认值、类型校验、重复名/缺失名/非法字段错误、未知 operation 返回 404、网络不解释 `requiredActions` 等业务语义 | 技术设计 §3.4–3.5 与测试方案 T5；实现后测试通过 |
| A6 | 失败与兼容语义完整：离线 503、超时 504、catalog error 422、非法响应 400、旧 v42 实例/网络与新 v43 实例/网络可互操作、`description`/`instructions` 为可空列的加法迁移（V2）且无新表 | 技术设计 §3.6 与测试方案 T6、T7（网络侧）；实例侧互操作由 T9 验收 |
| A7 | 文档交付完整、自洽：四份新增文档链接检查通过；ADR 编号 0046 已确认未被占用并落文件（下一个编号为 0047）；设计问题均有明确结论 | 运行 `python3 scripts/check_docs.py`、`python3 scripts/next_number.py`；对照技术设计 §5 审查 |
| A8 | 入网与 L0–L2 合规可判定：连接入网与发现准入分开；listed Agent 的非空 `description`、`instructions`、L2 `catalog.response` 与 `sourceRef` 过滤均有清单和验收用例；v42 未适配实例仅兼容、不算完整合规 | 技术设计 §1.6 与测试方案 T9；实现后对参考/真实 Adapter 验收 |

## 依赖与前置

- v42 已合并并上线生产（PR #81 / `c8b0dca`）：`services/agent-network` 已有 HTTP 发现端点 `GET /api/v1/agents`、`GET /api/v1/agents/{agentId}`、`GET /api/v1/agents/{agentId}/help`、`GET /api/v1/topology`，以及 WSS `catalog.request/catalog.response` 基础链路；
- [ADR 0042](../../decisions/0042-agent-network-topology-model.md)（AgentInstance 是唯一网络节点）、[ADR 0043](../../decisions/0043-registration-vs-online-lifecycle.md)（注册与在线分离）、[ADR 0044](../../decisions/0044-network-routing-vs-endpoint-authorization.md)（薄网络边界、业务授权归目标 Agent）、[ADR 0045](../../decisions/0045-gateway-contract-and-async-command-semantics.md)（Gateway 契约与命令语义）；
- v41 的 `OperationDescriptor` 参考字段（`name/version/description/inputSchema/outputSchema/sideEffect/requiredActions/idempotent/timeoutMs/errors/examples`；v42/v43 增加 `metadata`）；v41 的 Grant/visibility/effectiveActions 不重新引入网络层；
- 后续实现需要 JDK 25、Maven 3.9+ 与 PostgreSQL 16（Testcontainers/本地），以及参考实例 Adapter 或脚本化 WSS 客户端；
- 本单元不依赖实现工作区，可在评审通过后另开实现分支。
