# v47 · Portal 入网 Lattice 与本地 Project Agent 接入（每 Principal 一个 Main Agent 节点 · 只读工作台）· 需求

> 状态：**2026-12-27 第 1 关需求/验收与架构细节已确认（C1，方案 B）；第 2 关界面权威 v3 已确认（C2）；技术设计与测试方案见 [technical-design.md](technical-design.md) + [test-plan.md](test-plan.md)（C3 已确认）。**本单元接管 v45 历史草案（未入库 ADR，无编号文件）中适用于 `main@<principalId>` Main Agent 身份、工作台只读展示与事件流的部分；按所有者确认的模型：**Portal（线上 Moss）托管每个 Principal 的 Main Agent Lattice 节点**（不再采用“整机一个共享 Portal 节点”，也不再只是控制面 HTTP 客户端）；本地 Project Agent 是另一个 Lattice 节点；两者的发现/关系是 Lattice `agent_relations` 中该用户 Main Agent ↔ 本地 Project Agent 的一条 `PEER` 边；Project Agent 鉴权复用 Moss 鉴权（Portal 以用户 Main Agent 节点身份代鉴权）。不承接 v45 的 `core/main-agent` 独立进程/绑定聚合接口。前序：[v46 core/services 归位](../v46-project-agent-sdk/prd.md) · [v44 Project Agent](../v44-project-agent/prd.md) · [v44 出站契约](../v44-project-agent/outbound-api-contract.md) · [ADR 0047](../../decisions/0047-project-agent-instance-boundary.md) · [ADR 0050](../../decisions/0050-core-shared-kernel-and-two-services.md) · [Lattice](https://github.com/grandtheory/lattice)。

## 已对齐的模型（2026-12-27，所有者确认）

| # | 结论 | 含义 |
|---|---|---|
| 1 | **Portal 就是现有线上 Moss**，有主会话，也有项目的会话 | 不拆独立 Main Agent 进程，不迁移/重命名现有主会话与项目会话；Portal 仍承担 OIDC 登录、Host、工作台、通知等既有职责 |
| 2 | **每个 Principal 一个 Main Agent Lattice 节点** | Portal 服务按 Principal 托管独立节点：`agentId=main@<principalId>`、`agentType=moss.main-agent`，各有节点实例凭据与按需出站 WSS 连接；**不使用整机共享的单个 Portal 节点**（会跨 Principal 泄露） |
| 3 | **本地 Project Agent 是另一个 Lattice 节点**（既有 v44/v46） | 保持 `services/project-agent` 独立 jar、出站 WSS、v44 契约不变 |
| 4 | **Agent 发现不做交互，直接在数据库插入一条边** | 在 Lattice 库 `agent_relations` 插入 owner 的 `main@<principalId>` ↔ 本地 Project Agent 的 `PEER` 边；边两端就是归属，不需要 owner 属性；不做登记/绑定/发现向导；Portal 只读当前用户 Main Agent 的边 |
| 5 | **Project Agent 鉴权复用 Moss 鉴权** | 用户登录 Moss；Portal 用该用户自己的 Main Agent 节点身份经 Lattice 调用本地 Project Agent（Lattice 注入 `sourceRef=main@<principalId>`）；Project Agent 既有 `SourceRefPolicy` 只允许 owner 的 Main Agent 调用；不新增第二套用户登录，也不转发用户 token |
| 6 | **调用链** | 浏览器 → Moss 登录态（OIDC）→ Portal BFF → 当前 Principal 的 Main Agent 节点（`LatticeNode.invoke`）→ Lattice → 本地 Project Agent；结果/事件原路返回 |

> **为什么从“整机一个 Portal 节点”改为 B**：单个 Portal 节点加普通节点边无法区分本地 Agent 属于哪个 Principal，会导致所有用户互相可见；若用边属性塞 owner，Lattice 不校验、Project Agent 只看到共享的 `moss-portal`，隔离/审计只能靠 Portal。改为每 Principal 一个 Main Agent 节点后，身份、边、`sourceRef`、可见性和审计天然按用户隔离，并与 v45 `main@<principalId>` 及路线图 `Principal → Main Session → Grant → Agent ID` 一致。

## 用户与场景

| 用户 | 场景 | 现在用什么 | 本版之后 |
|---|---|---|---|
| Moss 用户（Principal） | 登录线上 Moss，在工作台查看自己的本地 Project Agent 的项目、会话、待办与事件流 | 看不到本地 Agent；只能外部用 curl/脚本 | 只看到与**自己的 Main Agent 节点**有有效边的本地 Project Agent，只读查看项目/会话/待办与事件流；看不到其他 Principal 的 Agent；无登记/绑定/发凭据界面，无需二次登录本地 Agent |
| 本地 Project Agent 运行者/运维 | 在自己电脑上运行 `moss-project-agent` jar，让它通过 Lattice 与 Portal 打通 | 用 Lattice 管理面/运维方式登记实例与凭据；手工调用 Lattice | 沿用既有 Lattice 实例登记与凭据；在 Lattice `agent_relations` 插入 owner `main@<principalId>` ↔ 该实例的 `PEER` 边；配置 Project Agent 允许 owner Main Agent 作为 `sourceRef`；不需要 Portal 侧绑定或凭据登记 |
| Moss 平台/部署维护者 | 让 Portal 为每个用户托管 Main Agent 网络节点，并配置 Lattice 访问 | Portal 尚无 Lattice 入网能力 | 私有部署配置提供 Lattice HTTP/WS 地址、caller token、Lattice admin 凭据（仅用于 `main@<principalId>` 实例确保/凭据轮换）、超时/空闲参数；Portal 自动确保每用户节点并入网，凭据只在进程内存；未配置/失效时本地 Agent 功能显式禁用/降级，既有 Portal 行为不受影响 |
| 后续 Main Agent / 调度能力开发者 | 未来让主会话调用本地 Agent、暴露 Main Agent 能力或做跨 Principal 共享 | 无每用户 Main Agent 网络身份与 BFF/事件边界可复用 | 本版交付每 Principal Main Agent 节点身份、按边发现、当前用户只读调用/事件与工作台只读入口；写操作、Main Agent 工具、入站业务 operation、Grant 共享留后续单元 |

## 范围

### 做

1. **Portal 托管每个 Principal 的 Main Agent Lattice 节点（服务端）**
   - `services/portal` 依赖已发布的 `cn.grandtheory:lattice-sdk:1.2.0`。对每个登录 Principal，Portal 派生其 Main Agent 身份：`agentId=main@<principalId>`、`agentType=moss.main-agent`（与现有 Moss Main Agent 身份一致），通过 Lattice admin API **确保实例存在并轮换获取节点实例凭据**；凭据只保存在 Portal 进程内存，不写 Moss PG、日志、审计、响应或前端。
   - 为该用户建立按需/复用的 `LatticeNode` 出站 WSS 连接：完成 `hello`/`hello.ack`、心跳、断线重连、epoch/连接 fencing、目录资料与 catalog 应答；在用户使用本地 Agent 期间复用连接，空闲按 TTL 关闭；Portal 重启或凭据失效时通过 admin API 重新轮换获取。
   - **不是整机一个共享节点**：每个 Principal 的调用只能走他自己的 `main@<principalId>` 节点连接；同一 `main@<principalId>` 同一时刻只应由一个 Portal 实例连接（v47 单活部署假设；多副本/选主不在本版）。
   - Lattice 相关配置（HTTP base URL、Gateway WS URL、caller token、Lattice admin 凭据、超时/重连/空闲 TTL、启用开关）只从私有部署环境/受保护配置注入，不写进仓库、日志、审计、前端资源或 API 响应；admin 凭据在代码中只用于 `main@<principalId>` 实例确保与凭据轮换。
   - 未配置或配置无效时 fail-closed：Portal 既有线上 Moss 功能正常，「本地 Agent」功能显式禁用/不可用；Lattice 暂时不可用/节点断线时自动重连并显示降级状态，不影响登录、Host、主会话、项目会话、通知等既有流程。
   - 首版 Main Agent 节点只做 SDK 要求的最小入站应答（资料/空或最小 catalog），不新增由其他 Agent 调用 Main Agent 的业务 operation；本版节点身份用于按边发现与主动调用本地 Project Agent。

2. **通过 Lattice 关系边发现本地 Project Agent（不做交互）**
   - 不做 Portal 侧「发现/登记/绑定/签发凭据/轮换」向导或 API；本地 Project Agent 的 Lattice 实例登记、实例凭据由 Lattice 管理面/运维按既有方式完成。
   - 关系边由运维/管理员**直接插入 Lattice 数据库 `agent_relations`**（或等价的管理面操作）：在 owner 的 `main@<principalId>` 与本地 Project Agent 之间建立 `PEER` 边（两端 `agent_instances` 需已存在且活跃；`PEER` 按 Lattice 规则 canonical 化）；边不需要 `attributes` 承载 owner，端点本身即归属。撤销/暂停/删除的边不再关联；Portal 不建 Principal 绑定表，不新增 Moss PG 迁移。
   - Portal 从当前 Moss 登录态得到 `principalId` → `main@<principalId>` → 通过 Lattice 目录/关系接口只读**该 Main Agent 自己的有效关系边**，只列出对端为 `agentType=moss.project-agent` 且活跃的实例；不展示未与该 Main Agent 建边的 Agent，也绝不查询/返回其他 Principal 的边或 Agent。每个请求重新校验边与状态，不依赖前端隐藏或缓存伪装在线。
   - 列表/详情以 read-through 返回 Lattice 当前状态与资料（在线/离线/降级）；不把远端 Agent 的项目/会话/待办/事件正文复制或镜像进 Moss PG/Tasks/Sessions。Lattice 不可用时给出明确降级/空态，不把旧数据当在线。

3. **当前用户只读调用、事件流与 Moss 鉴权复用**
   - 所有工作台/BFF 请求复用现有 Moss OIDC 登录态与同源安全边界；未登录或会话失效按现有 Portal 行为拒绝。所有与本地 Agent 相关的 BFF API 统一挂在 Portal 自有前缀 `/portal/local-agents/api/**` 下，不修改既有 `/workbench/**` 反向代理语义。
   - 只读 operation 白名单沿用 v44 的 5 个：`project.list`、`project.get`、`session.list`、`session.get`、`todo.list`（以 v44 catalog 实际为准）；写 operation（`project.create`、`session.create`、`session.message.append`、`session.rename`、`session.markRead`、`session.cancel`、`todo.create`、`todo.update`）由 Portal 直接拒绝、不转发 Lattice。
   - Portal 用**当前 Principal 的 Main Agent 节点身份**调用本地 Project Agent：经该节点的 `LatticeNode.invoke(targetAgentId, operation, args, options)` 发出 `command.request`，由 Lattice 路由并把结果回传当前节点；Lattice 在服务端注入 `sourceRef`/`sourceAgentId=main@<principalId>`，Portal 不伪造来源、不把用户 token 转发给 Project Agent。Lattice 当前不按 relation 校验命令路由，因此 Portal 每次调用前必须校验当前 Main Agent 的有效 `PEER` 边。
   - **Project Agent 鉴权复用 Moss 鉴权**：Moss 登录态确认用户身份；该用户 Main Agent 节点身份向 Lattice/Project Agent 证明调用来自这个用户。Project Agent 沿用既有 `SourceRefPolicy`，部署配置把 owner 的 `main@<principalId>` 加入 allowlist；Project Agent 不新增第二套用户登录/用户令牌校验，也不改变 v44 配置契约。
   - 每次列表、资料/help、只读命令与 SSE 订阅都重新校验当前登录态、当前 Principal 的 Main Agent 节点、该节点到目标的有效 `PEER` 边、目标 `agentType=moss.project-agent` 与 Lattice 当前状态；跨 Principal、无有效边、已撤销、不可见、非 Project Agent、写 operation 一律拒绝并审计。调用超时、离线、Lattice 故障或部分失败按 Agent 隔离降级为明确状态/错误，不阻塞其他 Agent/用户。
   - 事件流：按目标 Agent 的流（如 `session:<id>`，按 v44 契约）提供经 Moss 登录态鉴权的 Portal SSE 代理；经 Lattice 事件/SSE 读取（caller token 仅服务端持有），支持 `sinceSeq`/`Last-Event-ID` 续传；**Lattice 事件 SSE 只认证调用方 token、不按 `sourceRef` 过滤（v44 契约 §7 已知边界）**，因此 Portal 必须在订阅时及生命周期内按当前用户 Main Agent 的边校验，不能把 caller token 或裸 SSE 暴露给浏览器；客户端断开、边撤销、目标不可见或 Lattice 断线时关闭上游；不跨 Agent/跨 Principal 泄露。

4. **工作台只读融合（v38 式项目列表 + 只读详情）**
   - **不新增侧栏「本地 Agent」入口/独立 Agent 列表页**；把当前 Principal 自己的 Main Agent 有效边对应的本地 Agent 项目**直接列进现有工作台「项目」列表**（与服务器项目混排，不新增分区标题；不进入活跃视图/搜索/归档筛选）。本地项目行用 v38 设备状态图标表达状态（`已连接` 绿无角标 / `离线` 灰+`/` / `不可用` 灰+`?`），行内不显示 Agent 名称/状态文字、无新建会话/更多/归档等写操作按钮、不挂右键菜单；`title`/`aria-label` 提供 `本地 Agent：{name} · {status} · 项目：{title}`。
   - 点击本地项目行：主区域打开只读项目详情（项目标题/归档标识/更新时间/描述 + `本地 Agent` 信息块显示名称、状态、只读能力 + `会话` 只读列表 + `待办` 只读列表与 `待处理/全部` 筛选），并展开该项目的本地会话列表（按需读取；加载/空/错误行内显示）；点击本地会话：主区域打开只读会话详情（36px 本地 Agent 上下文栏 + 标题/角色/状态/项目链接 + `最近结果` + `事件` SSE 流），离开会话关闭流。
   - 严格 read-through，Portal 服务端不保存本地项目/会话/待办元数据（不写 Moss PG/Tasks/Sessions，也不做进程内 last-known 缓存）。Agent 离线/不可用时：其项目行从项目列表移除，只按当前 Main Agent 有效边与 Lattice 节点状态显示 `{agentName} · 离线`/`· 不可用` 占位行（非项目、不可展开）；点击进入离线/不可用状态页，已打开详情刷新失败也不展示旧会话/待办；重新上线后再读取恢复项目行。
   - 只读边界：不提供登记/绑定/解绑/凭据展示/轮换/写操作/聊天输入/发送消息/文件面板/iframe；不采用 v38 的内嵌本地 DSH、Node Gateway、配对/撤销、确认卡片、新建项目/会话与默认节点偏好；仅沿用 v38 的设备/状态图标、柔和状态色、本地 Agent 信息块/上下文栏、状态页与文案风格。具体画面/状态/文案/交互以第 2 关 [interface.md](interface.md)（权威；与原型不一致时以 interface.md 为准，原型未覆盖或与 interface.md 不一致的状态（如已上线恢复等）以 interface.md 为准）为权威，[interface-preview.html](interface-preview.html) 作主场景布局参考。
   - 浏览器只访问 Portal BFF（不直连 Lattice 或本地 Agent），不持久化任何 Lattice/实例/admin/caller 凭据。

5. **授权、审计、安全与降级**
   - 复用 Portal 既有 OIDC 会话/Cookie、CSRF/Origin 保护与审计（`PortalAuditService`/`portal_events`，按需新增事件类型）；对只读调用、事件流订阅以及越权/跨 Principal/写 operation/无有效边拒绝写审计。
   - Portal 的 Lattice admin 凭据、caller token、每用户 Main Agent 节点凭据、本地 Project Agent 实例凭据不出现在仓库、日志、审计、健康端点、错误响应或前端资源中；任何 API 响应按既有工作台脱敏口径处理，不泄露本地绝对路径/原始内部错误/token。
   - 不修改 Lattice 服务端/协议/SDK，也不修改 v44/v46 Project Agent 的 operation、事件、错误码、配置或健康契约；如需联调只做测试/部署配置说明。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 整机共享一个 Portal Lattice 节点（含用边 attributes 写 owner 做隔离） | 已确认会跨 Principal 泄露或把隔离全压给 Portal，Project Agent 无法区分用户；所有者选定每 Principal 一个 Main Agent 节点 | 若未来 Portal 本身还需服务级网络身份，可另加独立服务节点；不承载用户归属 |
| Portal 侧登记/发现/绑定/解绑/凭据签发/轮换界面或 API | 已确认发现不做交互、直接在 Lattice `agent_relations` 插边；本地 Agent 的原生登记凭据由 Lattice 管理面/运维负责 | 需要产品化自助接入时另立单元 |
| 在 Moss PG 新增 Principal 绑定表/可见性表或复制 Lattice 关系；新增 Flyway 迁移 | 关系真相在 Lattice `agent_relations`，归属由 `main@<principalId>` 端点表达；正文 read-through；保持 Moss 数据模型不变 | 需要额外元数据时另立设计 |
| 在 Moss 服务端保存/缓存本地项目或会话元数据（PG 或进程内 last-known；为了离线时继续列出项目/会话） | v47 严格 read-through：本地真相在 Project Agent；离线时只按 Lattice 边/节点状态显示 Agent 占位行，不保存/不展示旧项目与会话（与 v38 将本地项目存 Portal DB 的做法不同） | 若需要离线项目列表，另立缓存/同步设计与 ADR |
| 跨 Principal 共享/委托/共享账号/Grant 模型 | v47 只做私有默认：每个 Principal 只能看到自己 Main Agent 的边；Main Agent 节点身份已为后续 Grant 做好基础 | 后续授权/Grant 单元 |
| 本地 Project Agent 写操作/聊天/派发（`project.create`、`session.create`、`session.message.append`、`session.rename`、`session.markRead`、`session.cancel`、`todo.create`、`todo.update`） | 本版先打通节点入网、边发现、只读调用与事件边界；写操作需要确认、幂等、取消与交互设计 | 后续写/交互单元复用本版节点与 BFF 边界 |
| Main Agent 工具调用本地 Agent、主会话聚合/派发、`MossWebControl` `/moss/web/agents/*`、拆 `core/main-agent` 独立进程 | 已确认 Portal 就是线上 Moss；本版把每 Principal 的 Main Agent 作为网络节点身份，但不拆进程、不加主会话工具 | 后续 Main Agent 工具单元 |
| 新建 Main Agent 入站业务 operation / 让其他 Agent 通过 Lattice 写 Portal 数据 | 本版节点只做协议握手/目录应答与作为调用方；入站业务面另有权限/审计设计 | 出现跨 Agent 调用 Main Agent 的需求时另立单元 |
| 多副本 Portal 托管同一 `main@<principalId>` 节点的选主/高可用 | 每用户 Main Agent 节点同一时刻只应有一个连接；v47 单活部署 | 多节点部署单元 |
| 修改 Lattice 服务端/协议/SDK、Project Agent 14 个 operation/事件/`sourceRef` 契约 | 两者已发版且 v46 刚收口；本版只消费现有能力（通过部署配置把 owner `main@<principalId>` 加入 Project Agent allowlist） | 仅在 Lattice 能力缺口时在 Lattice 仓另立版本 |
| 远程会话完整打开/聊天输入/DSH 正文渲染/iframe 嵌入/Runtime 加载 | 超出本版只读元数据范围，且有安全边界考量 | 后续统一会话渲染单元 |
| Android 原生 UI、移动端通知与交互 | 本版先做 Web 工作台（含现有移动端 Web 断点）的本地项目只读融合 | 后续移动端专项 |
| 修改既有 Moss 主会话/项目会话/任务/待办/通知/设置流程 | 保持现有主流程零回归；只在项目列表混排本地只读项目行，不改服务器项目行结构/操作/右键菜单与排序规则 | 有明确产品需求时另立版本 |
| 新增独立侧栏「本地 Agent」入口、独立 Agent 列表页、独立待办页、任务总台或本地项目分区标题 | 已确认采用 v38 式：本地 Agent 项目直接列进现有「项目」列表（界面 v3）；不另造顶层入口或聚合总台 | 需要独立多 Agent 管理页/任务总台时另立单元 |
| 采用 v38 内嵌本地 DSH/iframe、聊天输入、右侧文件面板、节点配对/撤销、主会话确认卡片、新建项目/会话、默认节点偏好 | v38 这些交互依赖 Node Gateway/node-agent/Portal PG `node_id`/写入契约，与 v47 Lattice 只读 Project Agent 架构与只读范围互斥；v47 只借 v38 视觉状态风格（设备图标/柔和色/信息块/上下文栏） | 若要做完整 v38 本地执行体验，另立版本/ADR 回到 v38 架构 |
| 把 Lattice/实例/admin/caller 凭据写入仓库、明文配置、审计或前端存储 | 公开仓不含密钥；凭据只经私有部署注入/进程内存/用户本地使用 | 不做 |
| 修改 `.dev-sop/`、v45 未提交工作区或 v38 PR #78 文件 | `.dev-sop` 仅所有者；v45 由本单元接管模型但原工作区不碰；v38 保持 Draft | 所有者分别处理 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `docs/versions/v47-portal-agent-onboarding/{architecture,interface,prd,technical-design,test-plan}.md`、`interface-preview.html` | 否（本单元文档） | v47 评审与实现 |
| `docs/decisions/0051-*.md`（新增 ADR；编号实现前 `python3 scripts/next_number.py` 核对） | 是（决策权威） | 后续架构与实现 |
| `services/portal/**`（每 Principal Main Agent 节点管理/凭据生命周期/连接池、Lattice 配置、边发现、BFF/只读调用、SSE 代理、审计、安全与模板） | **是（Portal 服务端入口，共享面）** | 现有 Portal 工作台、OIDC、Host 代理、通知 |
| `services/portal/pom.xml`（新增 `lattice-sdk:1.2.0` 依赖与 GitHub Packages 仓库解析；如需） | 是（构建/依赖共享面） | Portal/CI |
| `web/src/**`（工作台项目列表融合本地只读项目行、项目/会话只读主页面与事件流客户端；具体文件技术设计定） | **是（现有工作台前端共享代码）** | 现有 Moss 工作台与移动端 Web 视图 |
| `.github/workflows/ci.yml`、`online-build.yml`、`staging-build.yml`（为 portal 构建提供 Lattice GitHub Packages 读取凭据/测试步骤；凭据只经 secret/环境变量）；`online-deploy.yml`、`staging-deploy.yml`（可选渲染 `MOSS_PORTAL_LOCAL_AGENT_ENABLED`/`MOSS_LATTICE_*` 到 `portal.env`/`instance.env`） | **是（CI/发布共享面）** | 全部构建与发布 |
| `deploy/online/**`、`deploy/staging/**`（仅公开模板/说明占位，不含地址与密钥；实际 Lattice 地址/凭据在私有部署仓） | 是（部署约定） | 部署与运维 |
| `core/application/src/main/java/io/github/grandtheory/moss/application/audit/PortalEventType.java`（仅追加 `LOCAL_AGENT_INVOKED`/`LOCAL_AGENT_DENIED`/`LOCAL_AGENT_STREAM_SUBSCRIBED` 三个枚举值，C3 已批准，无迁移） | **是（共享内核审计枚举）** | Portal 审计、运维查询 |
| `docs/architecture/overview.md`、`code-map.md`、`agent-collaboration/ROADMAP.md`、`README.md`、`docs/README.md`、`services/portal/README.md`（完成后补指针） | 是（架构/路线图权威，只在本单元完成后更新） | 全仓维护者 |
| `.dev-sop/profile.md`、`audit.md`（仅提议，不直接修改） | 是（仅所有者可改） | 所有开发者 |

> 实际共享面：`core/**` 仅按 C3 允许在 `PortalEventType` 追加 3 个审计枚举值（无 Flyway 迁移）；不改 `services/project-agent/**` 生产代码或契约；不新增 Moss PG 迁移；`online-deploy.yml`/`staging-deploy.yml` 只补可选的本地 Agent/Lattice 变量渲染（变量名公开、值只在私有配置）。

## 多面对应

| 操作 | 界面 | API / 其他面 |
|---|---|---|
| 查看当前 Principal 自己的本地 Agent 项目/状态 | 现有工作台「项目」列表直接混排在线本地项目行（v38 设备图标表达状态；无独立入口/列表页）；离线/不可用时为 `{agentName} · 离线/不可用` 占位行 | Portal BFF 本地项目聚合 API（OIDC 登录态 → 当前 `main@<principalId>` → 只读该节点有效边与在线项目列表；不保存/不缓存项目与会话元数据） |
| 查看本地 Agent 名称/状态/help 能力 | 本地项目详情里的「本地 Agent」信息块（名称、状态、只读能力） | Portal BFF describe/help（经 Lattice 目录/help，按当前 Main Agent 边校验） |
| 查看项目、会话、待办（只读） | 本地项目详情主页面（项目信息 + 会话列表 + 待办列表/筛选）；侧栏项目行展开本地会话 | Portal BFF 只读调用代理（当前用户 Main Agent 节点 `LatticeNode.invoke`，5 个只读 operation） |
| 查看流事件/时间线 | 本地会话详情主页面（上下文栏 + 最近结果 + 事件流） | Portal BFF SSE 代理（登录态 + 当前 Main Agent 边校验；`sinceSeq`/`Last-Event-ID`） |
| 查看离线/降级/不可用状态与错误 | 侧栏在线项目行/离线占位行、项目详情信息块、会话上下文栏与状态提示 | 降级状态字段/错误响应；离线只显示 Agent 占位行，不展示旧项目/会话，不伪装在线 |
| 插入/撤销 `main@<principalId>` ↔ 本地 Agent 的边 | 无界面（直接在 Lattice 数据库/管理面操作） | 写入 Lattice `agent_relations`；Portal 读取生效，无 Portal 写接口 |

例外（已写入「不做」）：独立本地 Agent 入口/列表面板、登记/绑定向导弹窗、凭据展示、写操作/聊天、Main Agent 工具、跨 Principal 共享均无对应界面/API。

## 验收与指标

| # | 验收标准 | 怎么判定 | 对应用例 |
|---|---|---|---|
| A1 | **Portal 托管每 Principal 一个 Main Agent 节点且 fail-closed**：每个 Principal 在 Portal 内对应 `main@<principalId>`（`agentType=moss.main-agent`）节点，各有实例凭据与独立 WSS 连接；通过 Lattice admin API 确保实例/轮换凭据；凭据只在进程内存、不写 Moss DB/日志/响应/前端；不存在全局共享 Portal 节点；未配置/缺 admin 凭据/配置无效时功能禁用，既有 Portal 行为不变 | 两个 Principal（alice/bob）集成测试：分别得到 `main@p_alice`/`main@p_bob` 实例与独立连接；跨用户不共用连接；响应/日志/DB 扫描无凭据；未配置/坏配置/停 Lattice 降级；断言使用 `LatticeNode` 出站 WSS；现有 Portal 测试全绿 | T1 |
| A2 | **关系边发现按 Principal 隔离且无交互**：不做登记/绑定/发现 UI 或 API；Portal 只读当前 Principal 的 Main Agent 有效 `PEER` 边，只把对端 `agentType=moss.project-agent` 的活跃实例的项目合并进当前用户工作台「项目」列表；在 Lattice `agent_relations` 直接插入 `main@用户` ↔ 本地 Agent 边即出现、撤销/非 ACTIVE 即消失；alice 看不到 bob 的本地 Agent/项目；无 Moss 绑定表/迁移；Lattice 不可用/离线时项目行移除并显示占位行，不保存/不展示旧项目与会话 | 假/真实 Lattice：alice/bob 各自插边/撤边，项目列表/详情隔离断言；无有效边/非 Project Agent 过滤；跨用户直接请求拒绝；检查无 Portal 登记/绑定 API 与无 Moss 新迁移；离线占位行/旧数据不展示断言 | T2 |
| A3 | **Portal 以当前用户 Main Agent 节点身份只读调用且鉴权复用 Moss**：登录 Moss 后，Portal 经该用户 `main@<principalId>` 节点的 `LatticeNode.invoke` 调用其有效边 Agent 的 5 个只读 operation，结果正确；Lattice 注入 `sourceRef=main@<principalId>`，Project Agent 只按既有 `SourceRefPolicy` 校验（owner allowlist）、无第二套用户登录、不传用户 token；写 operation 由 Portal 拒绝且不触达 Lattice；跨 Principal/无有效边拒绝并审计；离线/超时/错误按 Agent 降级；不把远程数据写入 Moss PG/Tasks/Sessions | 真实 Lattice + 真实/假 Project Agent（配置 owner `main@` allowlist）集成测试：alice/bob 各自只读成功；`sourceRef` 为对应 Main Agent 断言；写 operation 拒绝与上游未调用断言；bob 调 alice 的 Agent 拒绝；多 Agent 单点失败不影响其他；Moss PG 未写入远程数据 | T3 |
| A4 | **SSE 事件流按 Principal 授权、续传与终止正确**：仅 Moss 登录且目标 Agent 与当前 Main Agent 有有效边时可订阅；事件帧顺序正确并支持 `sinceSeq`/`Last-Event-ID`；因为 Lattice SSE 不按 `sourceRef` 过滤，测试必须证明 Portal 按当前 Main Agent 边拦截跨用户/无有效边订阅；边撤销/目标不可见/客户端断开/Lattice 断线时关闭上游并降级；不跨 Agent/跨 Principal 泄漏 | SSE 代理集成测试：alice/bob 同上流隔离；顺序/续传/撤边/未登录/无效边/上游断线/客户端断开；跨用户订阅拒绝与上游未连接断言；真实/假 Lattice SSE 验证 | T4 |
| A5 | **工作台本地项目只读融合可用且边界清晰**：不新增侧栏「本地 Agent」入口/独立面板；本地 Agent 项目直接混排进现有「项目」列表（v38 设备状态图标、在线/离线/不可用/占位/加载/失败且不阻塞服务器项目）；项目详情只读展示项目信息、本地 Agent 信息块（名称/状态/能力）、会话、待办与待处理/全部筛选；展开项目行显示本地会话；会话详情只读展示 36px 上下文栏、最近结果与事件流；本地项目/会话行无任何写操作/右键菜单/聊天输入/iframe/凭据；不修改既有服务器项目、主会话、待处理、通知流程；浏览器只访问 Portal BFF、不持久化凭据 | 前端/后端接口与组件测试（DOM/状态/交互、项目列表融合与排序、本地行无写操作/右键）；alice/bob 登录后界面隔离；离线占位行/旧数据不展示测试；无凭据持久化/无直连断言；既有工作台/移动端 Web 回归测试；关键画面/状态走查与截图（第 2 关 v3 `interface.md` 为界面权威，`interface-preview.html` 作主场景布局参考；不一致或原型未覆盖状态以 `interface.md` 为准） | T5 |
| A6 | **安全、审计与契约边界达标**：Main Agent 节点凭据/Lattice admin 凭据/caller token/本地 Agent 实例凭据不出现在响应/日志/审计/健康/前端资源/Moss DB；非 GET 同源 Origin/CSRF 保护；只读调用、SSE 订阅及跨 Principal/写 operation/无有效边拒绝均审计（可归属到具体 Principal）；不修改 Lattice/Project Agent 契约；不新增 Moss PG 迁移；现有安全回归通过 | 凭据泄漏扫描（API/日志/审计/DB/静态资源）；越权/跨用户/Origin/CSRF 测试；审计断言含 principal；`git diff` 确认 Lattice/Project Agent 契约未改、Moss 迁移未改；架构/安全测试 | T6 |
| A7 | **降级、兼容回归与文档自洽**：Lattice 未配置/admin 凭据缺失/Lattice 不可用/超时时 Portal 既有登录、Host、主会话/项目会话、工作台、通知仍可用且新功能有明确降级状态；v46 的 `core`/`services/portal`/`services/project-agent` 结构不变；ADR 0051、架构/需求/技术设计/测试方案、overview/code-map/ROADMAP 与实现一致；`check_docs.py` 通过 | 停/假 Lattice、缺 admin 凭据降级测试；Portal/core/project-agent 既有测试与 CI；文档检查（`check_docs.py`、`next_number.py`、链接/编号）；现有结构守卫 | T7 |
| A8 | **评审收口**：循环审计无 blocker/high；PR 五节齐全、CI 绿；`.dev-sop` 仅提议；工作区/分支按流程收口 | `skmr skill invoke lijinzhao/code-audit` 至少 2 轮无 blocker/high；PR 检查；CI 绿 | T8 |

每条验收在测试方案中映射到具体用例与结果；未执行不得写成通过。

## 依赖与前置

- **v46 基线**：`main` 已合并 PR #91（`f0088df`）：`core` 为共享内核，Portal 在 `services/portal`，本地 Project Agent 在 `services/project-agent`（依赖 core 制品 + `cn.grandtheory:lattice-sdk:1.2.0`），构建先 `core install`；本单元不改变该结构。
- **所有者对齐（2026-12-27，方案 B）**：每 Principal 一个 Main Agent Lattice 节点（`main@<principalId>`，`moss.main-agent`），Portal 托管；发现边直接插 Lattice `agent_relations`（`main@用户` ↔ 本地 Project Agent 的 `PEER` 边）；Project Agent 鉴权复用 Moss 鉴权（当前用户 Main Agent 节点 `sourceRef`，Project Agent allowlist owner）；Portal 保持现有线上 Moss（主会话 + 项目会话）。详见 [architecture.md](architecture.md)。
- **界面方向（2026-12-27，所有者反馈）**：不新增侧栏「本地 Agent」入口/独立列表页；本地 Agent 的项目**直接列进现有工作台「项目」列表**（v38 方式）；借用 v38 视觉与状态风格（设备状态图标、柔和状态色、信息块/上下文栏），不采用 v38 架构交互（内嵌 DSH/iframe、聊天、文件面板、配对/撤销、确认卡片/写入）。严格 read-through：Portal 服务端不保存/缓存本地项目或会话元数据；离线只显示 Agent 占位行。界面权威 v3：`interface.md` 为界面权威，`interface-preview.html` 作主场景布局参考（不一致或原型未覆盖状态以 `interface.md` 为准），2026-12-27 所有者确认（C2）。
- **Lattice 能力（v1.2.0 已核实，不改 Lattice）**：
  - `LatticeNode`：出站 WSS 入网（hello/心跳/epoch fenced 重连、catalog/command handler、事件发布）；`LatticeNode.invoke(targetAgentId, operation, args, options)` 经当前 WSS 发 `command.request`，服务端用来源会话 agentId 作为 `sourceRef`/`sourceAgentId` 转发并回传结果。每个 `main@<principalId>` 一个节点连接。
  - `LatticeClient`：HTTP caller 客户端，覆盖目录 discover/describe、help、relations/relatedAgents、topology、events/snapshot/streamEvents SSE；caller token 静态映射 `sourceRef`。Portal 用服务端持有的 caller token 读取当前 Main Agent 的关系/资料/事件。
  - Lattice admin API（`/api/v1/admin/**`）：`POST /instances` 注册实例、`POST /instances/{agentId}/credentials` 签发、`POST /instances/{agentId}/credentials/rotate` 轮换（会关闭旧连接）、吊销/`listed` 等；Portal 只用它确保 `main@<principalId>` 实例与轮换节点凭据（需要私有部署 admin 凭据；C1 已确认由 Portal 自动确保/轮换；读取 `relations` 前若实例缺失（Lattice 404）先自动确保再重试）。
  - `agent_relations` 表（`relation_type` 支持 `PARENT_OF`/`PEER`；`status` ACTIVE/SUSPENDED/REVOKED；`attributes jsonb`；live 唯一索引）；`PEER` 按字母序 canonical 化，`relatedAgents` 只沿 ACTIVE `PEER` 展开。**当前 Lattice 命令路由不校验 relation 边，事件 SSE 只认证调用方 token、不按 `sourceRef` 过滤（v44 契约 §7 已知边界）**，因此 Portal 必须按当前 Principal 的 Main Agent 边校验列表/调用/SSE，不能依赖 Lattice 拦截未建边或跨用户调用。
- **Portal Main Agent 节点生命周期与配置**：每用户节点 `main@<principalId>` 实例由 Portal 通过 admin API 确保；节点凭据只放进程内存、重启/失效时轮换；每用户连接按需建立/复用/空闲关闭；单活 Portal 假设（多副本另设计）；Lattice 地址/caller token/admin 凭据只在私有部署配置，不进公开仓与日志。
- **本地 Project Agent**：沿用 v44/v46 可执行 jar、Lattice 实例登记与凭据、`SourceRefPolicy`；部署配置需将 owner 的 `main@<principalId>` 加入 allowlist（或既有 allow-all 配置），使只读 operation 可被该用户 Main Agent 调用；本地持久化需要 PostgreSQL 时按 v44 配置。
- **数据与迁移**：v47 不新增 Moss PG 迁移（最接近的既有迁移为 `V14__session_title_and_read.sql`；v38 Draft 的 `V15__nodes.sql` 与本单元无关）；关系数据在 Lattice 库；Main Agent 节点凭据不落 Moss DB。新增 ADR 使用 `0051`（`scripts/next_number.py` 已确认）。
- **环境**：JDK 25、Maven 3.9+、Node 24、Docker/Colima（PG/Testcontainers）；可用真实 Lattice server jar + PostgreSQL 16 按 v46 方式本地 E2E（复用本地 `<lattice-repo>` 的 server jar 与测试库，不改 Lattice 仓库）；不把 token/密钥写入仓库/输出。
- **文档与 SOP**：`code-dev-sop` v1.3.0；检查点停：需求后、界面后、技术设计与测试方案后、提 PR 前各一次（C1→C2→C3→C4）；`.dev-sop` 仅所有者改（继续建议补充 `core`/`services/portal`/`services/project-agent` 验证命令与 GitHub Packages 凭据说明）。

## 确认

- 技术设计与测试方案已确认（C3，2026-12-27）：Q1 允许在 `core` `PortalEventType` 追加 3 个本地 Agent 审计枚举值（无迁移）；Q2 保持 Project Agent 默认 5 只读；Q3 接受单活失败降级（30 秒冷却）。
- 架构方案 B 已对齐（2026-12-27）：每 Principal 一个 Main Agent 节点（`main@<principalId>`，`moss.main-agent`），Portal 托管；边在 Lattice `agent_relations`（`main@用户` ↔ 本地 Project Agent，`PEER`）；Project Agent 鉴权复用 Moss 鉴权（Portal 以用户 Main Agent 节点身份调用，Project Agent 按 owner `main@` allowlist 校验）；Portal 为现有线上 Moss。
- 第 1 关需求/验收与架构细节已确认（C1，2026-12-27）：`main@<principalId>` / `moss.main-agent` 命名与 `PEER` 边确认；每用户 Main Agent 节点实例与凭据由 Portal 使用私有部署 Lattice admin 凭据自动确保/轮换；只读范围与验收 A1–A8 确认。进入第 2 关界面权威。
- 界面方向（2026-12-27）：按所有者反馈改为 v38 式「本地 Agent 项目直接列进现有项目列表」，不保留独立「本地 Agent」按钮/面板；沿用 v38 设备/状态视觉与上下文栏，不采用 v38 架构交互；离线严格 read-through（服务端不保存项目/会话，仅 Agent 占位行）；界面权威 v3 已确认（C2，2026-12-27）。
