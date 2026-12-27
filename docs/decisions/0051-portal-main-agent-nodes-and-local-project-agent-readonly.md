# 0051 · Portal 按 Principal 托管 Main Agent Lattice 节点，并以用户节点身份只读接入本地 Project Agent

- **状态**：已接受（2026-12-27，所有者 C3 确认；Q1 允许追加 3 个审计枚举值）
- **日期**：2026-12-27
- **相关**：[ADR 0047](0047-project-agent-instance-boundary.md) · [ADR 0050](0050-core-shared-kernel-and-two-services.md) · [ADR 0044](0044-network-routing-vs-endpoint-authorization.md) · [ADR 0046](0046-agent-discovery-protocol.md) · [v47 需求](../versions/v47-portal-agent-onboarding/prd.md) · [v47 架构详设](../versions/v47-portal-agent-onboarding/architecture.md) · [v47 界面](../versions/v47-portal-agent-onboarding/interface.md) · [v47 技术设计](../versions/v47-portal-agent-onboarding/technical-design.md) · [v47 测试方案](../versions/v47-portal-agent-onboarding/test-plan.md)

## 背景

v46 已将共享内核归位到 `core/`，服务端 Moss 为 `services/portal`，本地 Project Agent 为 `services/project-agent`。v47 要让线上 Moss 接入本地 Project Agent：

- 用户只登录 Moss（OIDC），本地 Project Agent 不做第二套用户登录；
- 本地 Project Agent 是独立 Lattice 节点，项目、会话、待办与事件都在本地；
- Agent 发现/关系不做交互，运维直接在 Lattice 库 `agent_relations` 插入一条边；
- 浏览器只读查看本地项目、会话、待办与事件流，不写本地数据、不内嵌本地 DSH/iframe；
- 若整个 Portal 共用一个 Lattice 节点，边与调用无法按 Principal 隔离，所有用户会互相看到本地 Agent；若在边上放 owner 属性，Lattice 不校验，Project Agent 也只看到共享来源，隔离与审计退化为 Portal 单点。

因此需要决定：Portal 以什么 Lattice 身份入网、节点凭据如何管理、关系如何表达、调用与事件如何鉴权、只读边界与工作台数据边界如何落地，以及本版对共享面的影响。

## 决定

1. **每 Principal 一个 Main Agent 节点，由 Portal 托管**。Portal 以当前登录 Principal 派生 `agentId=main@<principalId>`（复用 `AgentCatalogService.mainAgentId`）、`agentType=moss.main-agent`；不存在全局共享 Portal 节点。每个节点独立 `LatticeNode` 出站 WSS 连接；节点按当前用户活动复用，空闲 TTL 关闭并从进程内存移除。v47 假定 Portal 单活部署，同一 `main@<principalId>` 不同时由第二个 Portal 实例连接；多副本/选主另立设计。
2. **Portal 用私有部署的 Lattice admin 凭据自动确保 Main Agent 实例与轮换节点凭据**。admin 凭据只用于 `POST /api/v1/admin/instances` 确保 `main@<principalId>` 实例存在、以及 `POST /api/v1/admin/instances/{agentId}/credentials/rotate` 轮换节点凭据；不用于关系边、撤销或其它管理动作。节点凭据只保存在 Portal 进程内存，不写 Moss PG/日志/审计/响应/前端；Portal 重启、空闲回收后重建、节点进入致命停止态时重新确保/轮换。未配置、配置非法或缺少 admin/caller 凭据时本地 Agent 功能 fail-closed 禁用，既有 Moss 登录/Host/主会话/项目会话/通知不受影响。
3. **关系只放在 Lattice `agent_relations`，类型 `PEER`**。边的一端是 `main@<principalId>`，另一端是本地 Project Agent agentId；两端即归属，不使用边 `attributes` 存 owner。运维直接插/撤边；Portal 不提供登记/绑定/解绑/发凭据界面或 API，也不建 Moss 绑定表、不复制关系进 Moss PG、不新增 Moss Flyway 迁移。
4. **只读调用以当前用户的 Main Agent 节点身份经 `LatticeNode.invoke` 发出**。Lattice 从该节点 WSS 会话注入 `sourceRef`/`sourceAgentId=main@<principalId>`；Project Agent 沿用既有 `SourceRefPolicy`，由部署配置把 owner 的 `main@<principalId>` 加入 allowlist。Portal 不转发用户 token、不伪造来源。Lattice 命令路由不按 relation 拦截、事件 SSE 不按 `sourceRef` 过滤，因此 Portal 必须在每次列表/详情/只读调用/SSE 订阅及 SSE 生命周期中按“当前登录态 → 当前 Main Agent 有效 `PEER` 边 → 目标 `agentType=moss.project-agent` 且活跃 → 目标在线”重新校验，并在拒绝/越权时审计到具体 Principal。
5. **本版只读范围固定为 v44 的 5 个 operation**：`project.list`、`project.get`、`session.list`、`session.get`、`todo.list`。写 operation（`project.create`、`session.create`、`session.message.append`、`session.rename`、`session.markRead`、`session.cancel`、`todo.create`、`todo.update`）以及 `session.events.subscribe` 等其它 operation 在 Portal 调用入口先按白名单拒绝并审计，不触达 Lattice/Project Agent。浏览器无写操作入口；BFF 只暴露固定只读路由，不暴露通用 operation 调用端点。
6. **事件流由 Portal BFF 代理，不暴露 caller token 或 Lattice 裸 SSE**。浏览器以 Moss 登录态连接 Portal SSE（`streamId=session:<sessionId>`，支持 `sinceSeq`/`Last-Event-ID`）；Portal 在服务端用 caller token 连接 Lattice SSE 并转发规范化事件（已知事件类型只保留界面需要的摘要字段），SSE 打开期间周期性重新校验边与目标状态，边撤销/目标不可用/客户端断开/上游断线时关闭上游；下游用普通事件与 `portal-error` 控制事件区分可重试和终止态。
7. **严格 read-through 与工作台只读融合**。Portal 服务端不保存、不缓存本地项目/会话/待办元数据（不写 Moss PG/Tasks/Sessions，不做进程内 last-known）；只在一次请求内读取并返回。浏览器把在线本地项目直接混排进现有工作台「项目」列表（不新增侧栏「本地 Agent」入口/面板/分组标题），沿用 v38 设备状态图标、柔和状态色、Agent 信息块、36px 上下文栏与状态页文案；点击本地项目打开只读项目详情并展开会话，点击本地会话打开只读会话详情与事件流。Agent 离线/不可用时移除项目行，只按当前 Main Agent 有效边与 Lattice 节点状态显示 `{agentName} · 离线/不可用` 占位行；不展示旧项目/会话/待办，不采用 v38 架构交互（内嵌 DSH/iframe、聊天、文件面板、配对/撤销、确认卡片、新建项目/会话、默认节点偏好）。具体画面/文案以 [v47 界面](../versions/v47-portal-agent-onboarding/interface.md) 为权威，[高保真原型](../versions/v47-portal-agent-onboarding/interface-preview.html) 作主场景布局参考（不一致或原型未覆盖状态以 interface.md 为准）。
8. **共享面最小增量**。`services/portal` 新增 `cn.grandtheory:lattice-sdk:1.2.0` 依赖（GitHub Packages）与 `portal.localagent` 包；`services/portal/pom.xml`、CI/构建工作流按需补 GitHub Packages 读取配置；`web/src/moss-workbench-client/client.js` 承载工作台只读融合；`core` 仅在 `PortalEventType` 追加 C3 已批准的审计枚举值，不新增迁移、不改 Project Agent 生产代码、不改 Lattice 服务端/SDK/契约。
9. **配置只在私有部署**。Lattice HTTP/WS 地址、caller token、admin token 与超时/TTL 全部来自私有部署环境变量，公开仓只放空默认值/占位与说明；未配置即关闭本功能。浏览器永远拿不到节点凭据、admin 凭据、caller token 或本地 Project Agent 实例凭据。

## 理由

- 每 Principal 一个 Main Agent 节点使 Lattice 的 `sourceRef`、关系边、Project Agent allowlist 与审计天然按用户隔离；共享 Portal 节点无法表达归属，边 owner 属性又不受 Lattice/Project Agent 强制，安全边界只能靠约定。
- 复用 `main@<principalId>` 与 v45/路线图的主 Agent 身份一致，未来 Main Agent 工具、Grant/委托与跨用户共享可在同一节点上扩展，不需要重建用户网络身份。
- 由 Portal 托管节点实例/凭据并把凭据限制在进程内存，用户无需手工维护每用户节点凭据；admin 凭据虽然权限高，但被封装为两个固定动作且只存在私有部署配置，风险面可控。
- 只读白名单与固定 BFF 路由避免把 Project Agent 写操作提前带入工作台，符合先打通入网/发现/只读/事件边界的交付节奏；Project Agent 的 5 个只读默认 operation 正好支撑项目/会话/待办/事件查看。
- 严格 read-through 避免 Portal 变成第二份本地项目/会话真相，也避免离线时展示过期数据；离线只显示 Agent 占位行与状态页，把本地数据归属留在本地 Project Agent。
- v38 的视觉与状态语言已被验证，借用图标/配色/信息块/上下文栏不引入 v38 的 Node Gateway、Portal DB 本地任务或写入交互，工作台改动集中在现有侧栏与只读主页面。

被否掉的方案：

- **整个 Portal 一个共享 Lattice 节点（方案 A）**：所有用户共享身份，本地 Agent 归属无法在 Lattice/Project Agent 侧隔离，不符合预期；
- **边上 `attributes` 存 owner + 共享 Portal 节点**：Lattice 不校验边属性、Project Agent 只看到共享来源，隔离与审计依赖 Portal 单点，易漏；
- **运维为每个用户预配 Main Agent 实例/凭据（去掉 admin 凭据）**：需要额外的安全凭据供给路径与人工运维，本版不接受（C1 已选 Portal 自动管理）；
- **Portal 只做 HTTP 调用方（不建节点）**：`sourceRef` 只能是静态 caller token，无法表达具体用户，也失去每用户可验证网络身份；
- **把本地项目/会话复制进 Moss PG 或做服务端缓存以支持离线列表**：变成第二份真相，违背严格 read-through；离线只给占位行；
- **直接采用 v38 架构（Node Gateway/Portal 本地任务表/内嵌 DSH/写入）**：依赖 Portal 拥有本地数据与写入契约，与 v47 只读 Project Agent 和 Lattice 归属冲突；
- **在本版暴露写 operation 或通用调用端点**：需要确认、幂等、取消与交互设计，超出只读范围并扩大攻击面。

## 后果

- **数据**：不新增 Moss PG 表/迁移；Lattice 的 `agent_instances`/`agent_credentials`/`agent_relations` 是网络身份、凭据与关系的真相；Moss `portal_events` 复用现有表记录本地 Agent 审计（C3 已同意追加 `PortalEventType` 枚举值，仅字符串值新增，无 Schema 变化）。Portal 进程内存除 Main Agent 节点连接与凭据、SSE 在途订阅外，不保存项目/会话/待办/事件元数据。
- **构建/CI**：`services/portal/pom.xml` 增加 GitHub Packages 仓库与 `lattice-sdk:1.2.0`；`ci.yml`/`staging-build.yml` 已有 packages 读取配置可复用；`online-build.yml` 需补 `packages: read` 与 setup-java 的 GitHub Packages 凭据（只经 secret/环境变量，不写仓库）；本地构建需在 `~/.m2/settings.xml` 配置 `read:packages` 凭据。`services/portal/README.md` 同步更新“portal 不依赖 lattice-sdk”的旧说明。
- **部署/运维**：私有部署需新增 `MOSS_PORTAL_LOCAL_AGENT_ENABLED`、`MOSS_LATTICE_HTTP_URL`、`MOSS_LATTICE_GATEWAY_URL`、`MOSS_LATTICE_CALLER_TOKEN`、`MOSS_LATTICE_ADMIN_TOKEN` 等环境变量（以及可选超时/TTL）；Lattice 服务端需为 Portal 配置 caller token 映射，admin token 与 Portal 配置一致。运维为每个本地 Project Agent 注册实例、发凭据、配 `SourceRefPolicy` allowlist（加入 owner `main@<principalId>`），并在 `agent_relations` 插入/撤销 `PEER` 边。
- **审计**：需记录只读调用、SSE 订阅、越权/跨 Principal/无有效边/写 operation 拒绝到具体 Principal；在 `core/application` 的 `PortalEventType` 追加 `LOCAL_AGENT_INVOKED`、`LOCAL_AGENT_DENIED`、`LOCAL_AGENT_STREAM_SUBSCRIBED` 三个枚举值（已获 C3 批准，无迁移）；detail 只放稳定原因码、目标 agentId、operation/streamId，不放 token、正文或参数。
- **工作台**：现有服务器项目/主会话/待处理/通知/设置/聊天流程保持原样；本地项目行无操作按钮/右键菜单，本地会话无 DSH 原生上下文菜单；浏览器只访问 Portal BFF，不使用 localStorage/sessionStorage 持久化本地数据或凭据。移动端 Web 沿用既有窄屏/抽屉断点。
- **已知边界**：Lattice 当前命令路由不校验 relation（Portal 必须每次校验边）；Lattice 事件 SSE 只认证调用方 token、不按 `sourceRef` 过滤（Portal 必须按当前 Main Agent 边校验并在生命周期内复检）；Portal 单活假设；Portal 重启后旧节点连接由凭据轮换失效并重建；`help` 通过服务端 caller token 读取能力摘要，若 Project Agent 部署把 `defaultOperations` 置空，能力区会如实显示 `无可用只读操作`（C3 已确认保持默认 5 只读，部署说明提示不要置空）。
- **C3 结论（2026-12-27）**：Q1 允许追加 3 个 `PortalEventType` 审计枚举值；Q2 保持 Project Agent 默认 5 只读（部署说明提示运维不要置空 `defaultOperations`）；Q3 接受单活失败降级（30 秒冷却）。其余实现细节以 [v47 技术设计](../versions/v47-portal-agent-onboarding/technical-design.md) 为准。
