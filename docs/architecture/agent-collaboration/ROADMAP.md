# Moss · Agent 协作架构重构 · 工作清单

> 状态：草案（2026-12-25）。第 0 步设计进行中；**版本划分已确认：v41–v45 架构优先；v38 Draft 保留、v39 暂停；原 v41 M4 后移 v46+**。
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
| **v43** | 主会话与统一 UI（P1c） | Main Agent 建模/过渡、主会话绑定与 `GET /moss/view` 聚合、read-through、事件流、桌面/手机一致、移除本地 iframe fallback |
| **v44** | 跨 Principal 授权与共享（P2a） | 目标 Agent/共享 SDK 侧实现 Grant/委托/共享与撤销审计；网络层只保留 `listed` 目录公开性与连接认证，不做 per-subject 过滤 |
| **v45** | 外部协议适配（P2b） | A2A Agent Card/Task、MCP、ACP 边界适配、外部 Agent 身份/信任/健康 |
| **v46+** | 多节点调度与可靠性（原 M3/M4） | 基于新会话模型重排队列、槽位、并行调度、故障恢复；v39 暂停、原 v41 M4 后移 |

依赖：**v41 → v42 → v43 → v44/v45；v46+ 在 v43 后**。v38 保持 Draft；v42 核心服务与 Gateway 契约已落地，v38 资产复用、参考实例 Adapter 与真实 DSH 接入留待后续，不复用 iframe/本地 JSONL 真相假设。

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
- [ ] 主目录迁移后置：v41 不改 `core/portal`/现有构建与部署；`services/agent-network` 为独立 Maven 工程，v41 契约/Fake/测试全部放该目录（不动 core），上线验证后再迁移主目录

**完成判据**：契约文档与 schema 评审通过；现有功能映射表完整；无外部协议依赖。

### v42 · 多实例接入（P1b）

- [x] 新增 `services/agent-network` 独立目录，落地 Agent Network Service 进程与 Agent Gateway WSS（自有 `agent_network` schema/Flyway；现有 `core/portal` 暂不迁移）
- [x] 薄网络边界：AgentInstance 唯一拓扑节点、Gateway 接入基础设施/适配器、网络只做连接认证/目录/拓扑/路由/传输审计；无 owner/Grant/Delegation/审批
- [x] 实例注册/凭据/WSS hello/心跳/epoch/fencing/异步命令/聚合 result/事件回放/SSE/审计（按 v42 ADR 0042–0045）
- [ ] 服务端/本地参考实例 Adapter（独立模块/进程，按 WSS + OperationCatalog 契约接入；本地实例数据留在实例侧）
- [ ] 节点离线/重连/迟到事件对账；实例侧 durable inbox/outbox；不引入离线队列/调度器

**完成判据**：服务端与本地节点各有一个可见 Project Agent 实例；主会话能创建项目/会话/追加消息并收到事件；断线可恢复。

### v43 · Main Agent 与 UI 聚合（P1c）

- [ ] Main Agent 通过 Directory 发现可见实例（按 capability / project binding / node）
- [ ] UI 保存固定绑定列表，经 Control/Gateway fan-out 聚合项目/会话/状态
- [ ] UI 从事件流渲染 turn、工具卡、审批卡、产物、标题
- [ ] 本地会话不再依赖 iframe；旧 iframe 保留 feature flag fallback
- [ ] 桌面、Web、手机看到一致数据

**完成判据**：打开本地会话不启动 DSH UI/插件；主会话/手机/桌面一致；旧路径可一键回退。

### v44 · 可见性与跨 Principal 授权（P2a）

- [ ] 目标 Agent/共享 SDK 侧实现跨 Principal 授权（Grant/委托/审批属于目标侧策略，不回写网络层目录表；见 ADR 0044）
- [ ] 网络层只提供 `listed` 目录公开性、连接认证与传输审计；不做 per-subject 目录过滤
- [ ] 本地实例数据与业务授权留在实例侧；共享/撤销策略由目标 Agent 落库与审计

**完成判据**：Bob 的主会话默认看不到 Alice 的本地/服务器实例；显式 Grant 后可见/可调；撤销后立即失效。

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
| 11 | 版本划分 | v41–v45 架构优先；原 v41 M4 后移 v46+；v38 Draft 保留；v39 暂停 |
| 12 | 部署形态 | Agent Network 按独立可部署服务设计；v41 锁定边界/契约，v42 独立进程 + WSS；不拥有业务真相/内容/DSH/UI/Tool Guard；`core` 仍是唯一内核 |
| 13 | 仓库形态 | 先保持现有目录不动；`services/agent-network` 独立目录/部署，上线验证后再迁移主目录（`core/portal` → `services/portal`、根聚合构建、CI/deploy）；不拆 repo |

## 仍待拍板

| # | 问题 | 建议 |
|---|---|---|
| A | 操作确认/审批写在哪 | operation schema 的 `requiresConfirmation` + Control policy；继承 v38 用户确认方案 |
| B | Main Agent 首版身份 | 建模为 `moss.main-agent` 实例；若保留现有 Main Session，明确过渡例外 |
| C | v44/v45 是否合并 | 先分开；v44 可见性与共享、v45 外部协议 |

## 不在本工作清单内

- 持久化队列/槽位/调度器（v46+，v39 暂停）；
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
