# v41 · Agent 网络地基（P1a）· PRD

> 状态：已锁定（2026-12-25，随技术设计锁定）。
>
> 唯一事实源：[Agent 网络调研与技术架构](../../architecture/agent-collaboration/agent-network-architecture.html)
> 工作清单：[Agent 协作架构重构](../../architecture/agent-collaboration/ROADMAP.md)
> 版本队列：v41 → v42 → v43 → v44/v45 → v46+

## 1. 背景与目标

v37 已上线、v38 的本地节点方案作为 Draft 保留；v41 是 Agent 协作架构的第一个重构版本，先做**网络地基**，不接真实 DSH、不改现有 UI/用户流程或运行时行为。现有目录与代码先不动；Agent Network 先在独立目录 `services/agent-network` 做好、部署测试通过后，再迁移主目录。

目标：把 Agent 网络的核心契约先固化，后续 v42 实例接入、v43 UI 聚合、v44 跨 Principal、v45 外部协议都建立在这套契约上：

- 一套 Project Agent 代码、多实例的实例模型；
- 同级 Agent 网络：Main Agent 与 Project Agent 同级；
- Principal → Main Session → Grant → Agent ID 的可见性与授权；
- Grant 底账 + 委托令牌（`sub/act/aud/scope/exp/depth`）；
- Project Agent operation catalog 与渐进暴露；
- message / command / ack / result / event 协议语义；
- Agent Network 作为独立可部署服务的边界与契约：v41 锁定服务归属、端口和数据边界，v42 落地独立进程与 WSS；
- Fake Adapter + 契约测试，证明网络层不依赖 DSH。

## 2. 范围

### 做

- 领域/应用契约：`AgentInstance`、`AgentDescriptor`、`Capability`、`OperationDescriptor`、`AgentGrant`、`DelegationToken` / `AuthContext`、`AgentEvent`、`CommandEnvelope`、`Ack/Result`、`AgentError`。
- 代码位置：v41 契约与 Fake 全部在独立目录 `services/agent-network`（独立 Maven 工程：`network.domain` / `network.application` / `network.harness` 测试）；现有 `core/`、`core/portal`、CI/deploy/构建路径保持原样；v42 在同一目录落真实服务进程，主目录迁移后置。
- `AgentDirectory` 查询模型与可见性过滤（Principal / Main Session 上下文）。
- 权限动作：`discover / inspect / observe / message / delegate / control`；默认拒绝；deny 优先。
- 委托令牌签发/校验参考实现：`sub`、`act` 链、`aud`、`scope`、`resourceScope`、`exp`、`depth`、`delegationId`；校验单调衰减、受众、过期、撤销/拒绝语义。
- Operation catalog：`agent.describe`、`agent.help`、`project.*`、`session.*`、`todo.*`；L0–L3 渐进暴露规则；返回/错误/分页约定。
- 通信包络与语义：message / command / ack / result / event / error；`correlationId`、`idempotencyKey`、`sequence`、`snapshot/cursor` 的最小契约。
- 内存参考实现 + Fake Project Agent Adapter + 进程内 Fake Transport；用于契约测试。
- Agent Network 服务边界：拥有目录/Grant/委托/路由/网络审计的契约；不拥有 Principal/Session/Task 业务真相、项目/会话内容、DSH、UI、Tool Guard；v41 只做边界与契约，不启动独立生产进程。
- 现有模型映射说明：`project` ≈ Task、`todo` ≈ Task/Attention；不重载现有 `Agent`。
- 安全语义：tenant/principal 从认证上下文派生；不信任帧内 `from`；不泄漏存在性；不传递用户 token。

### 不做

- 不接真实 DSH Host / 不实现 DSH Plugin / Adapter 映射（v42）；
- 不启动独立 Agent Network 进程 / 不实现 Agent Gateway WSS / 实例凭据 / 重连 / outbox 持久化（v42）；
- 不迁移主目录：`core/portal`、`core/pom.xml`、现有 CI/deploy/SOP 构建命令保持不变；主目录迁移等 `services/agent-network` 上线验证后单独进行；
- 不改现有客户端 UI / 不切主会话 / 不移除 iframe（v43）；
- 不做跨 Principal 显式共享/共享服务器加固（v44）；
- 不做 A2A/MCP/ACP 外部协议适配（v45）；
- 不做持久化队列/槽位/调度器（v46+）；
- 不重载现有 `Agent` 实体、不修改 Principal/Workspace/POSIX/Tool Guard 安全边界；
- 不实现 v38 的 iframe 渲染路线。

## 3. 角色与关键场景

- **Principal / Main Session**：可见性与授权的调用方上下文；tenant/principal 不由帧字段决定。
- **Control / 工作台**：用户触发操作以“用户主体 + Control actor”代理调用（`sub=用户 Principal`，`act=Control/Portal`），权限仍来自用户 Grant；后台自动化任务使用独立 service/agent 身份；Control 没有网络层特权类型。
- **Main Agent**：同级 Agent；不是网络层特殊实体，作为普通 `AgentInstance` / `agentType`（Moss Adapter 可用 `moss.main-agent`）通过同一协议接入；v41 仅作为测试实例/角色出现，真实运行形态在 v43 定。
- **Project Agent 实例**：Project Agent 业务代码的部署实例；v41 使用 Fake Adapter 模拟；实例独立 `agentId`、`agentType`、owner、dataScope、visibility、capabilities。
- **Agent Directory / Authorizer**：按 Principal 过滤目录；校验 Grant 与委托令牌；返回过滤后的能力/help。
- **Fake Adapter + Fake Transport**：证明协议、权限、幂等、可见性与返回语义，不依赖 DSH。

关键场景：

1. 注册/查询 Project Agent 实例：Alice 能看到自己的实例；Bob 默认看不到 Alice 的本地 private 实例。
2. `agent.describe` / `agent.help`：返回按权限过滤的能力与 operation schema。
3. 调用 `project.create` / `session.create` / `session.message.append`：校验 `requiredActions`、资源范围、委托令牌；返回 ack/result/event。
4. 重复 `idempotencyKey`：返回首个结果或 `duplicate:true`；不重复执行。
5. 越权/跨 Principal/不存在的资源：统一返回不泄漏存在性的错误；写审计。
6. 委托令牌 scope 放大、audience 错误、过期：拒绝；委托链只能衰减。
7. Fake Adapter 证明网络层不依赖 DSH 类型。

## 4. 验收

- 契约测试覆盖实例模型、目录过滤、Grant/委托令牌、operation catalog、渐进暴露、帧语义、幂等、事件顺序/快照、错误语义。
- 同一 operation 返回 schema 一致；未知/未授权 operation 不泄漏存在性。
- 本地 private 实例只对 owner 可见；跨 Principal 默认拒绝。
- 委托令牌不能放大 scope/资源/深度；过期/audience 错误拒绝。
- 现有代码行为不变；v41 不启用生产 UI 路径；`mvn verify` 全绿；`python3 scripts/check_docs.py` 通过。
- 文档/ADR：v41 技术设计、测试方案、架构 ADR（编号待定）可评审。

## 5. 兼容与红线

- 现有 Principal / Workspace / Session / Task / Attention / SessionEvent 语义保留；
- **Agent Network 层是通用 Agent 网络协议/拓扑/传输层**：不绑定 Moss 工作台、Main Session/Project/Session/Task 模型、Portal/UI 或 DSH；Moss 与 DSH 通过 Adapter 映射到通用 `subject/contextId`、Operation、Event；通用层不得 import Moss 业务实体或 DSH/Portal；
- 每 Principal UID + POSIX 隔离、Tool Guard 不被替代；
- 不 fork/patch DSH；v41 不触碰 DSH；
- 新实体不重载现有 `Agent`；通用网络契约/端口放 `services/agent-network`，不放进 `core/domain` / `core/application`；
- v38 PR #78 保持 Draft；v39 暂停；原 v41 M4 后移 v46+；
- 技术设计已锁定；操作确认/审批归业务/实例或 Moss Control，不归网络层；Main Agent 作为普通 AgentInstance 接入；完整锁定决策见技术设计 §13。

## 6. 工作清单

- [ ] 领域模型与端口定义
- [ ] Directory / Grant / Delegation 参考实现
- [ ] Operation catalog + 渐进暴露
- [ ] 通信包络 / 幂等 / 事件 / 错误语义
- [ ] Fake Adapter / Fake Transport / 契约测试
- [ ] 现有模型映射表（Task/Session/Attention）
- [ ] 安全测试与文档检查
- [ ] ADR 草案与评审
