# Agent 网络、能力暴露与权限协作调研

> 状态：调研记录（2026-12-25）。**不是架构决定，也不是 ADR**；架构决策另行写入 [`docs/decisions/`](../../decisions/)。
>
> 触发背景：v38 本地节点走查暴露了「本地会话标题不同步、主会话看不到轮次、手机端无数据、打开本地会话重新加载 DSH 插件」等问题。讨论从 v38 的具体同步缺陷上升到「Agent 如何入网、被发现、被授权、被操作、被渲染」的架构问题。
>
> 调研范围：学界论文、产业协议与标准、GitHub 开源代码、IETF 草案与厂商文档。资料检索截至 2026-12-25。
>
> 关联背景：[v38 技术设计（Draft 分支）](https://github.com/grandtheory/moss/blob/feat/v38-local-deployment/docs/versions/v38-node-onboarding/technical-design.md) · [多节点路线图](../multi-node-assignment/ROADMAP.md) · [系统总览](../overview.md)

---

## 0. 摘要

1. **大方向成立**：智能体协作正在从「消息互通」转向「能力可发现 + 动作可授权 + 状态可观测 + 信任可验证」。单纯的消息协议不足以支撑协作。
2. **不是「完全暴露能力」**：业界实际做法是「公开摘要卡 → 鉴权后的完整契约 → 按需加载/调用 → 可观测」。完全暴露既不安全，也超出上下文和发现系统的规模。
3. **不是「一种协议」**：能力描述、注册发现、管理控制、任务/消息交互、事件/UI 渲染、身份授权分属不同层；A2A、MCP、ACP、Agent Protocol、AG-UI、MCP Apps、OAuth/DID 各覆盖一段。
4. **不是「权限管理」一件事**：需要区分 Capability（能做什么）、Authority（允许做什么）、Trust（是否可靠地做到），并补齐发现可见性、委托衰减、运行时审批、租户隔离、审计与撤销。
5. **「A2A 只是消息协议，不能替代控制/管理面」得到强验证**：A2A 有 Agent Card 和 Task，但没有跨 Agent 的项目/会话目录、标题、运行态、事件订阅语义；A2A 社区自己在补 Agent Registry，ACP v1 已经把 `session/list`、`session/set_title`、`session/options` 写进协议。
6. **「Agent 类型开放、能力驱动」成立**：A2A 用 `skills + tags`，OASF 用 `skills/domains` 分类，Agent Skills 用 `name + description`，MCP 用工具有 schema。但生产上仍需受控词表、版本、健康与评估来支撑匹配和信任。
7. **「像社交网络一样授权」适合做产品隐喻，不适合直接做协议模型**：应实现为有向的发现可见性 + 能力授权 + 委托令牌，而不是全局对称「好友关系」；父子/所有者关系可以作为默认策略来源。
8. **v38 的四个现象是同一个架构问题的不同表现**：把「运行时、UI、会话真相」耦合在本地 iframe/本地 DSH 里。服务端缺少 canonical 会话事件读模型；本地节点没有被当作可调用的能力端，而是被当成了另一个浏览器 UI。

---

## 1. 问题背景：v38 走查现象与架构诊断

| 现象 | 直接原因 | 架构含义 |
|---|---|---|
| 打开本地会话时重新加载 DeepSeek 插件 | 工作台通过 iframe 打开独立的本地 DSH Web 端；每次打开都创建新的 JS realm，加载完整 DSH web app 和全部插件。静态缓存只减少传输，不减少启动 | 把「运行时 UI」当成「工作台渲染器」；一个会话页面绑定了一套本地运行时 |
| 主会话里看到该本地会话 0 轮 | 服务端持有 `sessions` 绑定、Assignment/Report 等元数据；本地用户与本地 DSH 的对话轮次只存在本地 JSONL；服务端 DSH catalog 没有这个本地会话，也没有 canonical transcript/event 读模型 | 「会话真相」不在控制面/事件面；主会话、Web、手机无法读同一份数据 |
| 手机端打开本地会话无数据 | 移动端使用服务端的会话消息/轮次读模型，不走桌面 `LocalSessionPanel` 的 iframe；服务端没有本地对话数据 | 不同端走了两套数据路径；本地会话不是「可被网络访问的 Agent 会话」 |
| 标题一直显示「新会话」 | 标题由本地 DSH 写入本地 JSONL；服务端 `sessions` 没有保存/同步标题，也没有事件通知 | 标题、状态、列表这类信息天然属于管理面/控制面，不属于 UI 私有状态 |

**结论**：这不是「少同步一个字段」的问题。同步标题、轮次、状态可以缓解表面症状，但无法解决：

- 主会话/手机/桌面需要共享的 canonical 会话模型；
- 本地节点作为执行位置，对上层隐藏；
- 工作台作为通用渲染器，不启动第二套运行时；
- 权限、发现、委派和审计需要独立平面。

---

## 2. 原始六个问题与调研结论映射

| 最初的问题 | 调研后的回答 |
|---|---|
| 1. Agent 怎么入网？ | 身份（DID/签名/所有者）+ 能力清单（Manifest）+ 注册/发现（Registry/Index）+ 可见性授权。入网不是「注册一个 URL」，而是「让授权对象发现并解析到可验证的能力卡」。A2A、ANP、NANDA、AGNTCY ADS、MCP Registry 是不同实现路线 |
| 2. 提供什么标准化接口和能力？ | 两类接口：**能力契约**（schema、side effects、constraints、requiredAuthority）和**管理操作**（projects/sessions/status/title/events/tasks）。协议绑定可复用 A2A/MCP/ACP/Agent Protocol；能力描述可复用 A2A Agent Card、Agent Skills、OASF、MCP tool schema |
| 3. Agent 的架构分为哪些？ | 不建议做封闭类型枚举。Agent 由 Identity + Manifest + State + Policy + Runtime 组成；项目 Agent、节点 Agent、主会话 Agent、Worker、外部 Agent 是**角色**，不是协议类型。主/子不能天生决定权限，权限应由授予的 capability 决定 |
| 4. 不同节点怎么发现和控制？ | 发现：注册中心 + 语义/结构化检索 + 可见性过滤；控制：独立管理面（项目/会话/状态/标题/事件/任务/取消/审批）+ 交互面（A2A/MCP/ACP）+ 事件面；执行位置（服务端/本地节点/外部）对调用方透明 |
| 5. Agent 权限怎么管理？ | 发现 ACL + 能力授权（discover/inspect/observe/message/delegate/control/admin）+ 委托令牌单调衰减（scope/resource/TTL/budget/depth）+ 运行时审批 + 网关/工具边界执行 + 租户隔离 + 审计撤销。权限判断必须在模型上下文之外执行 |
| 6. 一个 Agent 如何向多个用户服务？ | 多租户身份 + 每个 Principal 独立授权 + 项目/会话按 Principal 隔离 + 数据隔离（POSIX/租户/沙箱）不因能力授权而取消。A2A 的 `securitySchemes`、OASIS/OpenFGA/Cedar 风格策略、OAuth/DID 都是支撑件；没有全局「加好友即可」的通用模型 |

---

## 3. 对核心命题的逐条校验

| 命题 | 判断 | 证据与修正 |
|---|---|---|
| 「2027 一定是智能体协作的时代」 | 方向对，时间点不应作为科学结论 | 2025–2026 协议、注册中心、Agent Skills、MCP Apps、Agent Gateway、企业 Agent 身份体系快速出现；但很多注册中心仍是原型（NANDA 第三方审计显示声明数远大于可达数），A2A Registry 仍是社区提案，OAuth 委托多为草案。更准确：**2026–2027 是从「能连」走向「可治理地连」的过渡期** |
| 「协作不是简单消息发送」 | 完全正确 | A2A 本身只有任务/消息/Agent Card；Agent Registry 提案、ACP 会话管理、Agent Protocol 的 Task/Step/Artifact、LangGraph 的 checkpointer/interrupt 都在补消息之外的部分 |
| 「Agent 通过某种协议把能力完全暴露出去」 | 方向对，表述需改 | 应改为：**对授权对象分层暴露能力契约**。A2A 是公开卡 + 鉴权扩展卡；Skills 是 L1/L2/L3 渐进披露；mcp-gateway-registry 的发现 fail-closed；A2A Registry 讨论明确「可发现性不应成为意外权限」 |
| 「通过权限管理实现 Agent 协作」 | 核心对，但权限不是全部 | 还需身份与签名、能力真实性与健康、发现可见性、委托衰减、运行时审批、数据隔离、审计撤销。只做权限会选到吹牛或不可达的 Agent |
| 「Agent 类型开放、能力驱动，不按 Moss 分类」 | 正确 | A2A 用 `skills + tags`，OASF 用 `skills/domains` 分类法，Skills 用 `name + description`，MCP 用工具有 schema。都是能力优先，不是封闭 type enum。但发现/匹配需要受控词表、版本、健康和评估 |
| 「A2A 只是消息协议，不能替代控制/管理面」 | 强烈成立 | A2A 没有 project/session 目录、标题、运行态、事件订阅语义；ACP v1 反而有 `session/list`、`session/set_title`、`session/options`、`session/close`；A2A Registry 也在补注册/发现层 |
| 「像社交网络，授权后可见，有操作权限；主会话能指派、子会话不能」 | 作为 UX 隐喻成立，作为协议模型需调整 | 不要做全局对称好友关系；应做**有向能力授权**：谁对哪个 Agent/能力有 `discover/inspect/observe/message/delegate/control`。主/子能否指派是授予的 capability 或 `max_depth`，不是 Agent 类型天然决定。父级/所有者关系可作为默认策略来源 |

一句话：**「能力可发现 + 权限可委托 + 状态可观测 + 信任可验证」才构成智能体网络。**

---

## 4. 学术调研

### 4.1 协议与生态综述

| 工作 | 关键内容 |
|---|---|
| [A Survey of Agent Interoperability Protocols](https://arxiv.org/abs/2505.02279) | 比较 MCP、ACP（IBM）、A2A、ANP：交互模式、发现机制、通信模式、安全模型；提出 MCP → ACP → A2A → ANP 的分阶段路线 |
| [A Survey of AI Agent Protocols](https://arxiv.org/abs/2504.16736) | 梳理 MCP、ANP、A2A 等；指出 MCP 缺少动态协议协商，ANP 强调 DID/JSON-LD 与三层结构 |
| [Agentic Web: Weaving the Next Web with AI Agents](https://arxiv.org/abs/2507.21206) | 把 Agentic Web 拆成 Intelligence / Interaction / Economics；指出 HTTP/RPC 缺少语义、持久任务状态和事件驱动控制流，推动 MCP/A2A；讨论动态能力发现、协议编排与安全治理 |
| [Internet of Agents: Fundamentals, Applications, and Challenges](https://arxiv.org/abs/2505.07176) | 将 IoA 定义为异构虚拟/具身 Agent 的大规模互联、发现与编排基础设施；比较传统互联网分层 |
| [From Multi-Agent Systems and the Semantic Web to Agentic AI: A Unified Narrative of the Web of Agents](https://arxiv.org/abs/2507.10644) | 四个互操作维度；发现机制谱系：FIPA DF → UDDI → SPARQL → A2A Agent Card → DID/P2P；总结 FIPA ACL 复杂性、本体解释分歧、MAS 有状态 vs Web 无状态等历史教训 |
| [Agent-as-a-Service based on Agent Network](https://arxiv.org/abs/2505.08446) | 用 RGPS 标准统一 Agent 生命周期：动态 Agent Network、服务化 Agent（发现、注册、互操作）、Execution Graph 调度；指出 MCP 缺少 Agent 级协作组织能力 |
| [Coral Protocol](https://arxiv.org/abs/2505.00749) | 开放基础设施/协调层；Coral Server 基于 MCP 原语提供注册、线程与消息能力 |

### 4.2 能力发现、广告与匹配

| 工作 | 关键结论 |
|---|---|
| [Agent Discovery in Internet of Agents: Challenges and Solutions](https://arxiv.org/abs/2511.19113) | 提出两阶段框架：自主能力公告（可信发布机器可解释的能力画像）+ 任务驱动的能力发现（语义搜索、排序、组合）；三个挑战：异构、可扩展、长期性能 |
| [Capability Advertisement as a Market for Lemons](https://arxiv.org/abs/2606.03034) | MCP/A2A 注册中心假设「声明能力是真实、静态事实」；实际能力是概率性的、依赖输入、随模型更新漂移，且 LLM 会自信地犯错。提出协议无关 Trust Layer：概率化能力描述、筛选、声誉、委托链可靠性组合界 |
| [Flight to Mediocrity / MATCHMARKET](https://aclanthology.org/2026.realm-1.31/) | 选择器并不擅长识别吹牛；错误选择中 75–89% 走向「安全但平庸」的候选；没有选择器显著优于「相信最高声明」的朴素基线；经过审计的验证记录能挽回部分损失 |
| [Enrich-Retrieve-Rank](https://aclanthology.org/2026.emnlp-industry.132/) | 把能力发现定义为「注册表搜索」而不是 in-context routing；离线 enrichment + 在线 retrieve-then-rank；能力数 10 → 7,278 时 Match@1：in-context 0.85 → 0.12，retrieve-then-rank 0.81 → 0.39；交叉点约 N=500；比 Full-Ctx 便宜约 70 倍 |
| [Federation of Agents](https://arxiv.org/abs/2509.20175) | Versioned Capability Vectors（VCV）声明能力、成本、限制；用语义 embedding + 分片 HNSW 检索与成本偏置路由；在 HealthBench 上比单模型基线提升约 13 倍 |
| [AgentDNS](https://arxiv.org/abs/2505.22368) / [Agent Name Service](https://arxiv.org/abs/2505.10030) / [NANDA](https://arxiv.org/abs/2507.14263) | 命名/解析/目录基础设施：从 DNS-like root、通用目录到三跳 NANDA Index + 可验证 AgentFacts |
| [Pacioni et al.: Toward Intelligent Skill Discovery in A2A](https://publications.hevs.ch/index.php/attachments/single/2007) | 把 FIPA Directory Facilitator 视为历史类比；A2A Agent Card 没有 canonical registry/search layer，提出现代 DF：语义检索 + 微调小模型重排 |

**学术小结**：

- 能力发现已经从「查目录」变成「注册表搜索 + 排序 + 持续更新」；
- 能力自报不可信，需要验证记录、健康、声誉、概率化描述；
- 规模超过几百个能力后，不能把全部能力塞进模型上下文；
- 历史教训仍在：本体/分类法会分歧，注册中心会变成死目录，可发现性必须和权限、健康、版本一起设计。

### 4.3 授权、委托与权限

| 工作 | 关键结论 |
|---|---|
| [Authenticated Delegation and Authorized AI Agents](https://arxiv.org/abs/2501.09674) | 扩展 OAuth 2.0/OIDC 做人类→Agent 委托；自然语言权限转可审计访问控制配置；被广泛视为基线 |
| [MiniScope](https://arxiv.org/abs/2512.11147) | 任务中心的层级权限模型；确认提示减少 43–89%；发现 ChatGPT/Claude 连接器配置的六类过度授权问题 |
| [AGENTCAP](https://arxiv.org/abs/2611.00729) | 运行时授权层，把「是否授权」从模型决策外置；每次工具调用经 MCP wrapper 中介；短时、预算受限的能力令牌；父子会话委托只能衰减；AgentDojo/InjecAgent 上对抗 ASR 0% |
| [CAPMAS](https://arxiv.org/abs/2609.06500) | 语义 scoping + Macaroon 令牌：离线、可验证、单调衰减委托；比 OAuth 2.0 Token Exchange 快 30 倍，不必要权限减少 99.5%，权限包检索 >90% |
| [Crypto-bound identity-verified capability tokens](https://arxiv.org/abs/2609.30824) | OAuth Agent Authorization Profile + W3C DID/VC；令牌绑定 Agent 与签发者身份；验证委托链只衰减；在 LLM 上下文之外执行 |
| [SAGA](https://arxiv.org/abs/2504.21034) | 面向 Agentic 系统的安全架构：密码学访问控制令牌派生 + 中央策略执行，覆盖 Agent 间通信 |
| [CapAgent](https://dl.acm.org/doi/10.1145/3830454.3846604) | 参数绑定能力 + MCP/REST 网关处离线衰减；区分能力、委托链 |
| [Capability-Bound Authorization for AI Agent Tool Calls](https://ieeexplore.ieee.org/document/11795545/) | OAuth scope 粒度不对；用 OAuth 2.1 机制（RFC 8693、DPoP、Transaction Tokens）实现可衰减能力令牌；测量九跳委托链 |
| [Earned Authority under a Fixed Ceiling for Evolving Agents](https://arxiv.org/abs/2607.23586) | 状态绑定的授权：观察控制状态、能力、委托、任务阶段的变化，在固定效应上限内授予「挣得的权限」 |

**IETF 与规范进展**：

- OAuth 2.0 Token Exchange（RFC 8693）与 Resource Indicators（RFC 8707）是基础；
- [`draft-cea-list-vaultys-oauth-agent-deleg-reqs-gaps`](https://datatracker.ietf.org/doc/draft-cea-list-vaultys-oauth-agent-deleg-reqs-gaps-00.html)：Agent 委托的需求与缺口分析；
- [`draft-mcguinness-oauth-actor-profile`](https://datatracker.ietf.org/doc/draft-mcguinness-oauth-actor-profile/)：OAuth Actor Profile，规范 `act` 链、实体分类、深度限制、sender-constraining；
- [Transaction Tokens for Agents](https://datatracker.ietf.org/meeting/127/materials/slides-127-wimse-sessb-transaction-tokens-for-agents-txn-tokens-bcp-00)：短时事务令牌携带 `act`、`sub`、`agentic_ctx`、hop count；替换过程只能衰减；
- [OWASP AISVS C09 Agent Authorization](https://github.com/OWASP/AISVS/blob/20bf3b485255c039ae203bf520f0b52fb117273b/1.0/research/chapters/C09-Orchestration-and-Agents/C09-05-Agent-Authorization-Delegation.md)：Agent 授权/委托控制章节；
- 2026-02 OAuth 邮件列表报告 RFC 8693 的「delegation chain splicing」风险：来自不同上下文的 subject/actor token 被独立校验；推动 per-hop 证明与链绑定。

**学术小结**：

- OAuth scope 是粗粒度的；能力令牌/参数绑定/资源限定更合适；
- 委托必须单调衰减，限制 TTL、预算、深度、资源；
- 授权决策必须在模型上下文之外强制执行，不能靠 prompt/模型自觉；
- 多跳委托的链绑定、撤销传播、链拼接防护仍活跃研究中。

---

## 5. 产业协议与标准版图

### 5.1 分层视图

| 层 | 代表标准/产品 | 解决什么 | 缺口 |
|---|---|---|---|
| 能力描述 | A2A Agent Card、Agent Skills `SKILL.md`、OASF、MCP tool schema | 机器可读地说明身份、能力、输入输出、认证方式 | 能力语义弱；真实性无法自证；版本/健康不统一 |
| 发现与注册 | MCP Registry、Apicurio Agent Registry、AGNTCY ADS、NANDA Index、mcp-gateway-registry | 索引、搜索、解析 Agent/工具/技能 | 跨厂商注册协议未统一；原型多；可见性过滤不一致 |
| 管理/控制面 | ACP v1（`session/list`、`session/set_title`、`session/set_mode`、`session/close`）、A2A tasks、Agent Protocol Task/Step/Artifact | 会话生命周期、任务状态、标题、取消、审批 | A2A 无项目/会话目录语义；ACP 是 editor↔agent；管理面无跨 Agent 标准 |
| 交互/执行 | MCP（工具/资源）、A2A（任务/消息）、Agent Protocol（任务步骤）、ACP（prompt/cancel） | 发起调用、流式输出、取消、产物 | 授权语义、事件语义、错误模型不统一 |
| 事件/UI | AG-UI、MCP Apps（SEP-1865）、A2UI | 状态、工具输入输出、交互界面渲染 | 富 UI 仍可选；不能替代服务端会话读模型 |
| 身份与授权 | OAuth 2.1 + RFC 8693/8707、Transaction Tokens for Agents、OAuth Actor Profile、DID/VC、DPoP/mTLS、OpenFGA/Cedar | 身份、委托、令牌交换、资源限定、策略决策 | 多跳委托、撤销传播、参数级授权不成熟；草案多 RFC 少 |

### 5.2 A2A

证据来自 [a2a.proto](https://github.com/a2aproject/A2A/blob/6d6640c2/specification/a2a.proto)：

- `AgentCard` 必填：`name`、`description`、`supported_interfaces`、`version`、`capabilities`、`default_input_modes`、`default_output_modes`、`skills`；可选：`provider`、`documentation_url`、`security_schemes`、`security_requirements`、`signatures`、`icon_url`。
- `AgentCapabilities`：`streaming`、`push_notifications`、`extensions`、`extended_agent_card`；未声明能力被调用时应返回协议错误。
- `AgentSkill` 必填：`id`、`name`、`description`、`tags`；可选 `examples`、`input_modes`、`output_modes`、`security_requirements`。
- `TaskState`：`SUBMITTED`、`WORKING`、`COMPLETED`、`FAILED`、`CANCELED`、`INPUT_REQUIRED`、`REJECTED`、`AUTH_REQUIRED`。
- RPC：`SendMessage`、`SendStreamingMessage`、`GetTask`、`ListTasks`、`CancelTask`、`SubscribeToTask`、`GetExtendedAgentCard` 及 push notification 配置接口。
- 社区 [Agent Registry 提案 discussion #741](https://github.com/a2aproject/A2A/discussions/741)：讨论 search/list、resolve、snapshot 分离，Agent Card 内容 / 发布记录 / 授权覆盖层分离；提出「discoverability should not be accidental permission」。

### 5.3 Agent Client Protocol（ACP，Zed）

证据来自 [schema/v1/schema.json](https://github.com/agentclientprotocol/agent-client-protocol/blob/main/schema/v1/schema.json)：

- JSON-RPC 2.0；核心方法：`initialize`、`authenticate`、`session/new`、`session/load`、`session/list`、`session/delete`、`session/options`、`session/set_title`、`session/resume`、`session/close`、`session/set_mode`、`session/set_config_option`、`session/prompt`、`session/cancel`、`session/update`。
- 权限请求：`session/request_permission`（agent → client），`PermissionOption` 含 `optionId`、`name`、`kind`；`kind` 为 `allow_once` / `allow_always` / `reject_once` / `reject_always`。
- 能力协商：`fs.readTextFile`、`fs.writeTextFile` 门控 `fs/read_text_file`、`fs/write_text_file`；`terminal: true` 门控 `terminal/create`、`terminal/output`、`terminal/wait_for_exit`、`terminal/kill`、`terminal/release`；`subagents`、`image`、`audio`、`embeddedContext` 等也有能力位。
- 意义：这是 editor↔agent 控制面的成熟样例，证明「会话管理、标题、模式、权限请求、文件/终端能力」应当由协议显式定义并协商，而不是藏在 UI iframe 里。

**命名歧义**：IBM 的 **Agent Communication Protocol（ACP）** 已于 2025 年宣布并入 A2A，仓库归档；与 Zed 的 **Agent Client Protocol（ACP）** 不是同一个东西。

### 5.4 Agent Skills / `SKILL.md`

证据来自 [anthropics/skills](https://github.com/anthropics/skills)、[agentskills.io 规范](https://agentskills.io/specification) 与 [Anthropic 工程文章](https://www.anthropic.com/engineering/equipping-agents-for-the-real-world-with-agent-skills)：

- 技能是目录，核心是 `SKILL.md`（YAML frontmatter + Markdown body）；可选 `scripts/`、`references/`、`assets/`。
- 必填：`name`（1–64，kebab-case，与目录同名）、`description`（1–1024，说明做什么和何时用，是唯一语义触发信号）。
- 可选：`license`、`compatibility`、`metadata`、`allowed-tools`（实验性）。
- 渐进披露：L1 元数据约 100 tokens 常驻；L2 正文按需加载（建议 <5k tokens）；L3 资源按需读取；脚本可执行而不把代码灌入上下文。
- 意义：能力暴露不一定是 API schema；「可读能力说明书 + 可执行脚本」是另一种形式，核心是按需加载。

### 5.5 MCP Apps（SEP-1865）

证据来自 [SEP-1865](https://modelcontextprotocol.io/seps/1865-mcp-apps-interactive-user-interfaces-for-mcp) 与 [ext-apps](https://github.com/modelcontextprotocol/ext-apps)：

- 可选 MCP 扩展 `io.modelcontextprotocol/ui`；UI 资源使用 `ui://` 与 `text/html;profile=mcp-app`；工具通过 `_meta.ui.resourceUri` 关联 UI；`_meta.ui.visibility` 控制工具对模型还是 App 可见。
- 宿主通过 `tools/list` 发现，再 `resources/read` 获取；Web 宿主使用跨域 sandbox proxy 创建内层 iframe；视图与宿主用 postMessage JSON-RPC（`ui/initialize`、`ui/notifications/initialized`、`tools/call`、`ui/open-link`、`ui/message`、`ui/update-model-context` 等）。
- CSP 域名声明；无 UI 时文本回退；可在 inline/fullscreen/pip 显示。
- 意义：富 UI 是可选扩展、沙箱渲染、文本回退；不是主运行时，也不能替代服务端会话读模型。

### 5.6 其他

- **Agent Protocol（AI Engineer Foundation）**：OpenAPI v3 REST；Task / Step / Artifact；`POST /ap/v1/agent/tasks`、steps、artifacts 上传下载；补的是任务/步骤/产物 API，不是能力注册和权限。
- **MCP**：tools/resources/prompts；2026-07-28 版本强调 stateless、`server/discover`、Streamable HTTP/STDIO；官方 MCP Registry 提供命名空间验证与元注册。工具级能力暴露已经很成熟，但不等同于 Agent 级管理面。
- **OpenAI Agents SDK / Claude Agent SDK / LangGraph**：见 GitHub 代码章节；它们展示了 handoff、subagent、permission mode、checkpoint/interrupt 等工程模式，也暴露了权限收窄/状态归属的缺口。

---

## 6. GitHub 代码实勘

### 6.1 能力声明与注册

| 仓库 / 关键代码 | 可验证机制 | 启示 |
|---|---|---|
| [a2aproject/A2A `specification/a2a.proto`](https://github.com/a2aproject/A2A/blob/6d6640c2/specification/a2a.proto) | 见 §5.2；公开卡 + 鉴权扩展卡；能力显式声明；任务状态含 `AUTH_REQUIRED` | 能力卡是发现入口，但 `skills` 仍是粗粒度语义，不是可执行契约 |
| [microsoft/agent-governance-toolkit `capability.py`](https://github.com/microsoft/agent-governance-toolkit/blob/main/agent-governance-python/agent-mesh/src/agentmesh/trust/capability.py) | `CapabilityGrant` 解析 `action:resource[:qualifier]`；`CapabilityScope` deny-first、`has_capability()`、`revoke_all()`；`CapabilityRegistry` 有 `grant()`、`check()`、`revoke_all_from()`；冒号边界前缀匹配；资源 ID、过期、grantor 校验；fail-closed | 能力字符串语法、deny 优先级、资源限定、委托者权限、撤销都要写进语义。代码审读还发现：宽 deny 只做精确匹配、`require_grantor_capability` 默认 false、前缀快捷路径先于解析、`get_agents_with_capability` 忽略 resource_id、超时/时区边界等——**权限匹配必须做对抗测试** |
| [agentic-community/mcp-gateway-registry `docs/scopes-mgmt.md`](https://github.com/agentic-community/mcp-gateway-registry/blob/main/docs/scopes-mgmt.md) | MCP Gateway + MCP Registry + A2A Agent Registry + Skill Registry；`server_access` 混合 server 规则与 agent 规则；agent actions：`list_agents`、`get_agent`、`publish_agent`、`modify_agent`、`delete_agent`、`invoke_agent`；`ui_permissions`；发现 `list_*` fail-closed；修改/删除需 scope + 所有权双门；数据面 nginx，控制面 FastAPI | 接近「Agent 网络控制面」的开源实现：**发现是独立权限，调用是另一权限，所有权是第三维度**；注册中心做控制面，网关做数据面 |
| [Apicurio Registry ADR-0014](https://github.com/Apicurio/apicurio-registry/blob/70d9e415591757c5be2cd480d2b3b3c98f816f06/adr/0014-agent-registry.md) | A2A Agent Card、MCP server/tool 作为一等 artifact；版本/兼容性规则；`GET /.well-known/agents?skill=X&capability=streaming:true&inputMode=text...`；注册时抽取 `agent_card:skill:<id>`、`capability:<name>`；MCP server 暴露 `discover_agents`、`get_agent_card`、`search_mcp_tools` | 注册中心需要结构化索引与兼容性规则；增加 skill/capability 兼容，删除/禁用是破坏性变更 |
| [agntcy/dir](https://github.com/agntcy/dir) + [agntcy/oasf](https://github.com/agntcy/oasf) | OASF 记录含 `skills`、`domains`、`modules`、`locators`；OCI artifact + CID 内容寻址；[IETF draft](https://datatracker.ietf.org/doc/draft-mp-agntcy-ads/)；Directory MCP Server | 能力分类法 + 内容寻址 + 可验证记录；分类法需要治理和版本化 |
| [projnanda/nanda-index-v2](https://github.com/projnanda/nanda-index-v2) + [agentfacts-format](https://github.com/projnanda/agentfacts-format) | Index 不托管 Agent，只解析去向；三跳；AgentFacts 签名/可验证凭证；第三方审计称 13,605 声明 Agent 中约 350 可检索，264 个 `factsUrl` 中 193 个 404 | 发现、可达性、真实性是三个指标；注册中心需要健康检查和信任分层 |

### 6.2 控制、权限与运行时

| 仓库 / 关键代码 | 可验证机制 | 启示 |
|---|---|---|
| [agentclientprotocol/agent-client-protocol](https://github.com/agentclientprotocol/agent-client-protocol) | 见 §5.3；会话生命周期含 `session/list`、`session/set_title`、`session/set_mode`、`session/options`、`session/close`；`session/request_permission`；`fs/*`、`terminal/*` 受能力协商门控 | 宿主/客户端 ↔ Agent 控制面的成熟样例；**标题、状态、权限请求是协议能力，不是 UI 私有状态** |
| [anthropics/skills](https://github.com/anthropics/skills) / [agentskills.io](https://agentskills.io/specification) | 见 §5.4；`SKILL.md` 两必填字段；L1/L2/L3 渐进披露；`allowed-tools` 实验性 | 能力说明书 + 按需加载；不是所有能力都要变成 API schema |
| [modelcontextprotocol/ext-apps](https://github.com/modelcontextprotocol/ext-apps) | 见 §5.5；`ui://`、`_meta.ui.resourceUri`、`_meta.ui.visibility`、sandbox proxy、postMessage JSON-RPC、CSP 与文本回退 | 富 UI 作为可选沙箱扩展；不应承载第二个 Agent 运行时 |
| [openai/openai-agents-python](https://github.com/openai/openai-agents-python) / [Issue #2852](https://github.com/openai/openai-agents-python/issues/2852) | 两种模式：`handoffs`（暴露 `transfer_to_<agent>` 工具，接收方继承完整历史）和 `Agent.as_tool()`（编排方保留控制权）；Issue #2852 指出 handoff 无协议级权限收窄；`is_enabled` 在参数前求值；建议在 `on_handoff` 开头授权；`as_tool` 支持 `needs_approval` | 主流 SDK 的 handoff 是控制权转移，不是受限能力委托；**跨 Agent 委托必须在协议/网关层做 authority narrowing** |
| [anthropics/claude-agent-sdk-python](https://github.com/anthropics/claude-agent-sdk-python) / [权限文档](https://code.claude.com/docs/en/agent-sdk/permissions) | `allowedTools` 只是预批准，不限制未列工具；`tools` 决定工具是否进入上下文；`disallowedTools` 裸名移除、带参数只拒绝匹配；`permissionMode` 有 `default`/`dontAsk`/`acceptEdits`/`plan`/`bypassPermissions` 等；子 Agent 用 `AgentDefinition` 定义 `description`/`prompt`/`tools`/`disallowedTools`/`model`/`permissionMode`；父级权限继承；子 Agent 不能再派生子 Agent | **工具可用性与权限批准是两个维度**；子 Agent 权限继承、禁止无限嵌套应成为协议/权限模型的一部分 |
| [agentgateway/agentgateway](https://github.com/agentgateway/agentgateway) | AAIF/Linux Foundation 的 Rust 代理；MCP/A2A/LLM 统一数据面；MCP multiplex、OpenAPI-to-MCP、A2A Gateway；JWT/OAuth/mTLS/extAuthz；CEL RBAC；文档提醒：请求时 CEL 的 `mcp` 上下文只有身份信息，工具参数/结果仅在请求后日志/tracing 可用 | 网关适合做身份、路由、粗粒度 ACL；**参数级授权需要完整策略上下文**，否则只能事后审计 |
| [kagent-dev/kagent](https://github.com/kagent-dev/kagent) | K8s CRD：`Agent`、`ToolServer`、`RemoteMCPServer`、`ModelConfig` 等；工具来自内置 MCP server、Remote MCP、Agent-as-Tool（嵌套一层）；gRPC/A2A/MCP 接口 | 声明式 Agent/Tool 注册与编排；Agent-as-Tool 深度限制值得借鉴 |
| [Coral Protocol](https://arxiv.org/abs/2505.00749) | Coral Server 基于 MCP runtime；`list_agents`、`create_thread`、`add_participant`、`send_message`、`wait_for_mentions`；公开注册表；thread 作为协作上下文 | 协作面可以建立在 MCP 原语上；但它是协调/通信层，不是完整管理/权限层 |
| [LangGraph HITL / interrupts](https://docs.langchain.com/oss/python/langgraph/interrupts) | `Command(goto=...)` handoff；`thread_id` + checkpointer 保存每步状态；`interrupt()` 暂停等待审批；恢复必须同一 `thread_id`；子图通常由最外层图持有 checkpointer | 会话状态/事件必须有唯一可恢复存储；没有 canonical state/checkpoint 就没有可靠审批、恢复和跨端渲染 |
| [AI-Engineer-Foundation/agent-protocol](https://github.com/AI-Engineer-Foundation/agent-protocol) | OpenAPI v3 REST；Task / Step / Artifact；`POST /ap/v1/agent/tasks`、steps、artifacts | 补的是任务/步骤/产物 API，不是注册/发现/权限 |
| 权限引擎：[OpenFGA](https://openfga.dev/) / [Cedar](https://github.com/cedar-policy/cedar) | OpenFGA（Zanzibar 风格 ReBAC，可做 `can_call`、`temporal_grant`、ListObjects 过滤工具列表）；Cedar（可验证策略、deny-overrides，被 Amazon Bedrock AgentCore、ToolHive 等使用）；`apparitor` 支持 AuthZEN 1.0 与 OpenFGA/Cedar/OPA/Cerbos 后端 | 生产常见组合：OpenFGA 回答「这个 Agent 是否代表这个用户访问该资源」，Cedar/OPA 回答「此刻这个具体动作是否允许」；发现过滤与调用授权分层 |

---

## 7. 综合判断

### 7.1 Capability、Authority、Trust 要分开

- **Capability**：Agent 声明的「我能做什么」，来自 Manifest/Skill/Tool schema/A2A Agent Card。它是**声明**，不是保证。
- **Authority**：调用方在某个资源上「被允许做什么」，来自 ACL/策略/能力授权/委托令牌。它是**许可**，不是能力。
- **Trust**：Agent 实际上「可靠地做到」的概率，来自签名、来源、评估、历史表现、健康检查、声誉。它是**证据**，不是自我声明。

只做 Capability 会选到吹牛的 Agent；只做 Authority 会把权限给到不可靠的 Agent；只做 Trust 不能阻止越权。三者要一起进入发现、调用、审计链路。

### 7.2 「社交网络」隐喻的边界

- 适合：用户能理解「授权后才看见」「主会话可以指派，子会话不行」「可随时撤销」。
- 不适合：全局对称好友图、单一关系类型、把 Agent 类型当权限。
- 实现应为：有向的 `principal/agent → agent/capability` 授权边，带角色（discover/inspect/observe/message/delegate/control）、资源范围、过期、委托来源。
- 「父/子」可以作为默认策略：子会话默认不继承 `delegate`，或 `max_depth=0`；但这是策略，不是协议硬编码。
- 发现可见性与调用授权分开：能看到卡 ≠ 能发消息；能发消息 ≠ 能管理会话；能管理会话 ≠ 能改 Agent 配置。

### 7.3 协议栈结论

**不会有一个「大一统」协议取代全部。** 更可能是：

- 能力卡/技能描述：A2A Agent Card + Agent Skills + OASF/自定义 Manifest；
- 发现/注册：MCP Registry / Agent Registry / NANDA / AGNTCY；
- 管理/控制：ACP 风格 session API + 自定义/扩展的项目、会话、标题、事件订阅；
- 交互：A2A tasks/messages、MCP tools/resources、Agent Protocol；
- 事件/UI：AG-UI、MCP Apps、A2UI；
- 身份/授权：OAuth 2.1 + RFC 8693/8707 + Transaction Tokens + DID/VC + DPoP/mTLS；
- 执行/网关：agentgateway/MCP gateway/Tool Guard/策略引擎。

**Moss 需要补的是其中的管理面、能力注册、权限策略、canonical 事件读模型，而不是另造一套消息协议。**

### 7.4 行业空白

1. **能力真实性/健康/声誉**：注册表的声明能力不等于可达或可靠；需要验证与持续评估。
2. **跨 Agent 的管理面标准**：A2A 有任务/卡；ACP 有会话管理但偏 editor↔agent；Agent Protocol 有任务/步骤/产物；尚无通用「Agent 网络目录 + 项目/会话/状态/标题/事件」标准。
3. **端到端委托衰减与撤销**：OAuth 草案在演进，RFC 8693 有链拼接问题，主流 SDK handoff 缺 authority narrowing。
4. **参数级、跨协议统一授权**：MCP/A2A/ACP 授权语义不同；网关多为身份/工具级，参数级需要额外上下文。
5. **富 UI 安全标准**：MCP Apps 提供了沙箱模式，但仍是可选扩展，不能替代会话读模型。

---

## 8. 参考架构提案（非决定）

> 以下是调研后的综合设计假设，用于后续讨论/ADR，不代表已决定实现。

### 8.1 Agent 定义

```text
Agent =
  Identity（身份、所有者、签名密钥）
  + Manifest（能力契约、接口、版本、健康、可见性）
  + State（项目、会话、任务、事件、记忆）
  + Policy（谁能发现、谁能调用、谁能委托、谁能控制）
  + Runtime（执行位置：服务端 / 本地节点 / 外部，对调用方隐藏）
```

角色而非类型：

- **主会话 Agent**：面向用户的编排 Agent，被授予 `discover/inspect/delegate/observe` 等能力；不是天然「主」。
- **项目 Agent（复合 Agent）**：暴露项目管理能力：`project.list/create`、`session.list/get/title/status`、`session.message`、`session.events.subscribe`。
- **本地节点 Agent**：暴露 `workspace.*`、`runtime.*`、`session.*`、`file.*`、`tool.*` 能力；执行在用户机器，管理面走标准接口。
- **Worker/Bot**：窄能力、通常无 `delegate`，只被调用并回传事件。
- **外部 Agent**：A2A/MCP/ACP/HTTP 接入；凭签名卡、身份与授权建立信任。

### 8.2 Capability Manifest 最小字段

```json
{
  "agent": {
    "id": "agent://moss/project/demo",
    "owner": "principal:alice",
    "version": "1.0.0",
    "description": "管理项目与会话的复合 Agent"
  },
  "interfaces": [
    { "protocol": "a2a", "url": "https://.../.well-known/agent-card.json" },
    { "protocol": "mcp", "url": "https://.../mcp" },
    { "protocol": "acp", "transport": "stdio" }
  ],
  "capabilities": [
    {
      "id": "project.session.list",
      "description": "列出项目下的会话",
      "inputSchema": {},
      "outputSchema": {},
      "sideEffects": "read",
      "requiredAuthority": ["project:read"],
      "visibility": "granted",
      "constraints": { "resource": "project" }
    }
  ],
  "management": {
    "projects": true,
    "sessions": true,
    "sessionStatus": true,
    "sessionTitle": true,
    "events": "subscribe"
  },
  "security": {
    "schemes": ["oauth2"],
    "requiredScopes": ["project:read", "session:list"]
  },
  "trust": {
    "signature": "...",
    "provenance": "...",
    "evals": [],
    "health": "healthy"
  }
}
```

四类字段缺一不可：描述字段（人/模型理解）、契约字段（schema/sideEffects/constraints）、权限字段（requiredAuthority/visibility）、信任字段（签名/provenance/evals/health）。

### 8.3 六个平面

```text
Identity & Trust Plane
  - Agent 身份、用户身份、委托链、签名、声誉、评估
        │
Capability Registry & Discovery Plane
  - 能力清单、目录、语义检索、可见性过滤、健康检查
        │
Control / Management Plane
  - 项目、会话、状态、标题、任务、事件订阅、取消、审批
        │
Interaction Plane
  - A2A task/message、MCP tools/resources、ACP session/prompt、Agent Protocol
        │
Event / Observation & UI Plane
  - 会话事件流、AG-UI、MCP Apps / A2UI、工作台渲染
        │
Runtime Plane
  - 服务端 DSH、本地节点、外部 Agent；执行位置对上层透明
        │
Policy & Audit（横切）
  - 发现 ACL、能力授权、运行时策略、审批、审计、撤销
```

### 8.4 暴露分级

- **L0 可见存在**：授权用户能在目录里知道 Agent 存在；
- **L1 公共摘要卡**：名称、描述、高层 skills、标签、接口类型；
- **L2 契约详情**：完整 schema、约束、所需权限、成本、版本、健康状态（鉴权后）；
- **L3 可调用**：真正发起任务/消息/工具调用；
- **L4 可观测**：订阅会话事件、状态、工具调用、审批、产物。

对应实现：A2A public card / extended card；Skills L1/L2/L3；ACP capability negotiation；MCP Apps `ui.visibility`。

### 8.5 权限模型

1. **发现可见性（Discovery ACL）**：`discover` 作用于 Agent/能力；默认私有；目录查询 fail-closed。
2. **动作授权（Capability Grant）**：`inspect / observe / message / delegate / control / admin`，资源限定，例如 `session:abc:message`、`project:xyz:session:list`；deny 优先、默认拒绝。
3. **委托衰减（Delegation Token）**：`sub`（用户）、`act`（Agent 链）、`aud`、`scope`、`resource_ids`、`ttl`、`budget`、`max_depth`；每次再委托只能收紧；在网关/工具边界验证，不在模型上下文里相信模型。
4. **运行时审批与隔离**：高风险动作触发人工审批（ACP `request_permission`、LangGraph interrupt、OpenAI `needs_approval`）；租户/Principal 数据隔离是独立边界，能力授权不能绕过 POSIX/沙箱隔离。

主会话可指派、子会话不可指派，在模型里就是：主会话被授予 `delegate`，子会话未被授予 `delegate`，或 `max_depth=0`。

### 8.6 工作台渲染

- 输入：Agent 目录、能力卡、项目/会话列表、会话读模型、事件流。
- 事件到组件的映射：`message.delta` → 文本流；`turn.started/ended` → 状态；`tool.call` → 工具卡；`approval.requested` → 审批卡；`session.title.changed` → 标题；`artifact.created` → 产物；未知事件 → 原始事件兜底。
- 富 UI 通过 MCP Apps / A2UI 作为可选扩展，沙箱化，失败时文本回退；不把 iframe 当运行时。
- **本地节点只是执行位置**，隐藏在能力/路由之后；不应因为会话在本地就换一套 UI 或重新加载一套插件。

### 8.7 通用协议会是什么形态

更可能是**既有协议的分层 profile**，而不是单一新协议：

- 能力卡/技能：A2A Agent Card + Agent Skills + OASF/自定义 Manifest；
- 管理/控制：ACP 风格 session API（`session/list`、`session/set_title`、`session/events`、`session.request_permission`）扩展出项目/会话/状态/标题/事件；
- 交互：A2A tasks、MCP tools、Agent Protocol；
- 事件/UI：AG-UI、MCP Apps、A2UI；
- 身份/授权：OAuth 2.1 + RFC 8693/8707 + Transaction Tokens + DID/VC + DPoP/mTLS；
- 策略执行：API Gateway/MCP Gateway/Agent Gateway/Policy Engine（Cedar/OpenFGA/OPA）。

### 8.8 对 Moss 与 v38 的直接含义

1. **会话真相放到服务端 canonical 读模型**：本地节点作为 Runtime Adapter 上报事件；主会话、Web、手机、工作台读同一份。
2. **本地节点/项目 Agent 暴露能力清单 + 管理 API**：项目、会话、状态、标题、事件订阅；主会话作为被授权的 Agent 调用它们，而不是直接读本地文件或渲染本地 UI。
3. **工作台从服务端读模型/事件流渲染**：不再为每个本地会话启动独立 DSH iframe/插件；富 UI 需要时走 MCP Apps 风格沙箱扩展。
4. **权限模型**：区分发现/读取/发送/委派/控制；`delegate` 作为可授予 capability；父/子只是默认策略来源；Principal 数据隔离仍靠 POSIX/租户边界。
5. **架构分区建议**：Client/Workbench；Agent Protocol/Schema；Agent Network Control Plane（身份/目录/策略/路由/存在性/审计/配额）；Session & Event Plane；Agent Runtime Plane（DSH 可替换）；Connector/Transport Plane（服务端 runtime、本地节点 WSS、外部 A2A/MCP）；Tool/Capability Gateway。

---

## 9. 开放问题与下一步

### 9.1 开放问题

- 能力声明如何验证/评估/持续更新？谁签发、谁审计、谁撤销？
- 项目/会话/状态/标题/事件是否有跨 Agent 的通用建模？是否应该向 A2A/ACP 提交 proposal？
- 委托链如何支持多跳、撤销传播、链拼接防护？OAuth 草案成熟前如何落地？
- 参数级授权如何跨 MCP/A2A/ACP 统一？网关之外是否需要工具边界二次校验？
- 发现可见性与调用授权如何避免「可被搜到就默认可见」的泄漏？
- 多租户下同一个 Agent 实例如何为多个 Principal 服务而不串数据/权限？
- 富 UI 的沙箱/可访问性/审计如何标准化？
- 能力网络的信任度/声誉如何避免 Sybil、刷量、注入？

### 9.2 下一步建议

1. 先写 ADR：确定 Agent / Capability Manifest / 管理面 / 权限模型 / 会话事件模型的方向。
2. 再对照 v38：决定是修补现有「服务端元数据 + 本地 iframe」路径，还是按新模型重做本地会话读模型与渲染路径。
3. 若按新模型：优先做「canonical session/event store + local node event adapter + generic workbench」，而不是继续加字段同步。
4. 保持可逆：不要一次性绑定单一协议；能力卡/管理 API 做成协议适配层，底层可映射 A2A/ACP/MCP。

> 本轮只做调研，未修改实现。v38 的本地未提交同步改动和 Draft PR #78 保持原样。

---

## 10. 术语表

| 术语 | 含义 |
|---|---|
| Agent | 具备身份、能力、状态、策略与运行时的可调用主体；不等于会话，也不等于 Bot |
| Capability | Agent 声明能做的事，通常带 schema、side effects、constraints、所需权限 |
| Authority / Permission | 调用方在某个资源上被允许采取的动作；来自 ACL、策略或委托令牌 |
| Trust | Agent 可靠完成能力的证据/概率；来自签名、来源、评估、历史、健康、声誉 |
| Registry / Directory | 存放 Agent/能力/工具/技能记录并支持检索/解析的目录服务 |
| Discovery | 查找/搜索/解析 Agent 与能力的过程；受可见性权限约束 |
| Control Plane / Management Plane | 项目、会话、状态、标题、任务、事件、取消、审批等管理操作面 |
| Interaction Plane | 消息、任务、工具调用、prompt/cancel 等交互执行面 |
| A2A | Agent2Agent 协议；Agent Card、Task、Message、多传输绑定 |
| MCP | Model Context Protocol；Agent↔工具/资源/提示的协议 |
| ACP（Zed） | Agent Client Protocol；客户端/编辑器↔Agent 的 JSON-RPC 会话控制协议 |
| ACP（IBM） | Agent Communication Protocol；已并入 A2A，仓库归档 |
| Agent Protocol | AI Engineer Foundation 的 REST 任务/步骤/产物协议 |
| MCP Apps | SEP-1865，MCP 的可选交互 UI 扩展（`ui://` + sandbox iframe） |
| Agent Skills | 以 `SKILL.md` 为中心的能力说明书规范，支持渐进披露 |
| OASF | Open Agentic Schema Framework；AGNTCY 的 Agent 记录 schema |
| NANDA | 面向 Agent 互联网的索引/AgentFacts 研究项目 |
| AGNTCY ADS | Agent Directory Service；基于 OCI artifact 的目录服务 |
| Delegation / Attenuation | 委托与权限衰减：后续每跳只能缩小权限、预算、生命周期、深度 |
| HITL | Human-in-the-loop；人工审批/确认 |
| Fail-closed | 无法确认时默认拒绝 |

---

## 11. 调研方法与局限

- 方法：学术论文检索（arXiv/ACL/IEEE/ACM）、协议规范与 IETF 草案、GitHub 源码/文档实读、厂商工程文章与第三方审计。
- 已审读源码的代表：A2A proto、ACP v1 schema、microsoft agent-governance-toolkit capability.py、mcp-gateway-registry scopes 文档、Anthropic Skills 规范、MCP Apps 规范、OpenAI Agents handoffs 文档/issue、agentgateway 文档、kagent 文档。
- 局限：
  - 2026 年部分论文/标准仍在快速演进，版本与状态可能变化；引用时应复核最新 revision。
  - 第三方审计（如 NANDA 审计）和方法学需谨慎看待，但可作为「注册≠可达」的警示。
  - 部分厂商/博客来源存在宣传倾向；本文尽量以规范、源码和论文为主。
  - 未对每个开源项目做本地部署/压测；代码结论来自静态审读与官方文档。

---

## 12. 来源

### 学术

- [Agent Discovery in Internet of Agents: Challenges and Solutions](https://arxiv.org/abs/2511.19113)
- [Capability Advertisement as a Market for Lemons](https://arxiv.org/abs/2606.03034)
- [Flight to Mediocrity: Why LLM Agent Selectors Under-Hire Experts](https://aclanthology.org/2026.realm-1.31/)
- [Enrich-Retrieve-Rank: Scaling Capability Discovery Beyond In-Context Routing](https://aclanthology.org/2026.emnlp-industry.132/)
- [Federation of Agents](https://arxiv.org/abs/2509.20175)
- [NANDA: Beyond DNS](https://arxiv.org/abs/2507.14263)
- [AgentDNS](https://arxiv.org/abs/2505.22368)
- [Agent Name Service (ANS)](https://arxiv.org/abs/2505.10030)
- [Agent-as-a-Service based on Agent Network](https://arxiv.org/abs/2505.08446)
- [Agentic Web: Weaving the Next Web with AI Agents](https://arxiv.org/abs/2507.21206)
- [Internet of Agents: Fundamentals, Applications, and Challenges](https://arxiv.org/abs/2505.07176)
- [A Survey of Agent Interoperability Protocols](https://arxiv.org/abs/2505.02279)
- [A Survey of AI Agent Protocols](https://arxiv.org/abs/2504.16736)
- [From Multi-Agent Systems and the Semantic Web to Agentic AI](https://arxiv.org/abs/2507.10644)
- [Authenticated Delegation and Authorized AI Agents](https://arxiv.org/abs/2501.09674)
- [MiniScope](https://arxiv.org/abs/2512.11147)
- [AGENTCAP](https://arxiv.org/abs/2611.00729)
- [CAPMAS](https://arxiv.org/abs/2609.06500)
- [Crypto-bound identity-verified capability tokens](https://arxiv.org/abs/2609.30824)
- [SAGA](https://arxiv.org/abs/2504.21034)
- [CapAgent](https://dl.acm.org/doi/10.1145/3830454.3846604)
- [Earned Authority under a Fixed Ceiling](https://arxiv.org/abs/2607.23586)
- [Coral Protocol](https://arxiv.org/abs/2505.00749)
- [Toward Intelligent Skill Discovery in A2A](https://publications.hevs.ch/index.php/attachments/single/2007)

### 协议与标准

- [A2A specification / a2a.proto](https://github.com/a2aproject/A2A/blob/6d6640c2/specification/a2a.proto)
- [A2A Agent Registry proposal discussion](https://github.com/a2aproject/A2A/discussions/741)
- [Agent Client Protocol](https://github.com/agentclientprotocol/agent-client-protocol) / [schema v1](https://github.com/agentclientprotocol/agent-client-protocol/blob/main/schema/v1/schema.json)
- [Agent Skills specification](https://agentskills.io/specification) / [agentskills/agentskills](https://github.com/agentskills/agentskills)
- [MCP Apps SEP-1865](https://modelcontextprotocol.io/seps/1865-mcp-apps-interactive-user-interfaces-for-mcp) / [ext-apps](https://github.com/modelcontextprotocol/ext-apps)
- [AGNTCY Agent Directory Service draft](https://datatracker.ietf.org/doc/draft-mp-agntcy-ads/)
- [OAuth delegation gap analysis](https://datatracker.ietf.org/doc/draft-cea-list-vaultys-oauth-agent-deleg-reqs-gaps-00.html)
- [OAuth Actor Profile for Delegation](https://datatracker.ietf.org/doc/draft-mcguinness-oauth-actor-profile/)
- [Transaction Tokens for Agents](https://datatracker.ietf.org/meeting/127/materials/slides-127-wimse-sessb-transaction-tokens-for-agents-txn-tokens-bcp-00)
- [OWASP AISVS C09 Agent Authorization](https://github.com/OWASP/AISVS/blob/20bf3b485255c039ae203bf520f0b52fb117273b/1.0/research/chapters/C09-Orchestration-and-Agents/C09-05-Agent-Authorization-Delegation.md)

### GitHub 与工程

- [microsoft/agent-governance-toolkit](https://github.com/microsoft/agent-governance-toolkit)
- [agentic-community/mcp-gateway-registry](https://github.com/agentic-community/mcp-gateway-registry)
- [Apicurio Registry ADR-0014](https://github.com/Apicurio/apicurio-registry/blob/70d9e415591757c5be2cd480d2b3b3c98f816f06/adr/0014-agent-registry.md)
- [agntcy/dir](https://github.com/agntcy/dir) / [agntcy/oasf](https://github.com/agntcy/oasf)
- [projnanda/nanda-index-v2](https://github.com/projnanda/nanda-index-v2) / [agentfacts-format](https://github.com/projnanda/agentfacts-format)
- [openai/openai-agents-python](https://github.com/openai/openai-agents-python) / [issue #2852](https://github.com/openai/openai-agents-python/issues/2852)
- [anthropics/claude-agent-sdk-python](https://github.com/anthropics/claude-agent-sdk-python)
- [agentgateway/agentgateway](https://github.com/agentgateway/agentgateway)
- [kagent-dev/kagent](https://github.com/kagent-dev/kagent)
- [AI-Engineer-Foundation/agent-protocol](https://github.com/AI-Engineer-Foundation/agent-protocol)
- [LangGraph interrupts](https://docs.langchain.com/oss/python/langgraph/interrupts)
- [OpenFGA](https://openfga.dev/) / [Cedar](https://github.com/cedar-policy/cedar)
- [NANDA Index third-party audit](https://llm4agents.com/blog/nanda-index-agentfacts-audit)
- [Anthropic: Equipping agents for the real world with Agent Skills](https://www.anthropic.com/engineering/equipping-agents-for-the-real-world-with-agent-skills)
- [Claude Agent SDK permissions](https://code.claude.com/docs/en/agent-sdk/permissions)
