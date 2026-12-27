# v47 · Portal 入网 Lattice 与本地 Project Agent 接入 · 架构详设（对齐稿 v2）

> 状态：**2026-12-27 架构对齐稿 v2；所有者已确认方案 B（每 Principal 一个 Main Agent 节点）并通过 C1、C2（界面 v3）、C3（技术设计/测试方案；Q1 允许追加 `PortalEventType` 三个审计枚举值，Q2 保持 Project Agent 默认 5 只读，Q3 接受 30 秒冷却失败降级）**。配套：[v47 需求](prd.md)。前序：[v46 core/services 归位](../v46-project-agent-sdk/prd.md) · [v44 Project Agent](../v44-project-agent/prd.md) · v45 Main Agent 身份历史草案（未入库 ADR，无编号文件） · [Lattice](https://github.com/grandtheory/lattice)。

## 1. 一句话

线上 Moss（Portal）托管每个 Principal 的 Main Agent Lattice 节点（`main@<principalId>`，`agentType=moss.main-agent`）；本地 Project Agent 是另一个 Lattice 节点；运维在 Lattice `agent_relations` 直接插入一条 `PEER` 边，把某个用户的 Main Agent 与他的本地 Project Agent 连起来；用户登录 Moss 后，Portal 用该用户自己的 Main Agent 节点身份经 Lattice 调用本地 Project Agent 的只读操作，Project Agent 用既有 `SourceRefPolicy` 只接受该用户的 Main Agent 来源，不再做第二套用户登录。

**为什么不是“整个 Portal 一个节点”**：单个 Portal 节点 + 普通节点边无法区分本地 Agent 属于哪个 Principal，会导致所有用户互相看到；若在边 `attributes` 里塞 owner，Lattice 不校验、Project Agent 只看到共享的 `moss-portal`，隔离和审计都只能靠 Portal。改为每 Principal 一个 Main Agent 节点后，身份、边、可见性、`sourceRef` 与审计天然按用户隔离，且与 v45 的 `main@<principalId>` 及路线图 `Principal → Main Session → Grant → Agent ID` 对齐。

## 2. 分层与职责

| 层 | 组件 | 职责 | 不负责 |
|---|---|---|---|
| 浏览器 | Moss 工作台（现有前端 + 本地 Agent 项目只读融合） | 把当前用户的本地项目直接混排进现有「项目」列表，展示只读项目/会话/待办/事件流与离线/不可用状态；只访问 Portal BFF | 不直连 Lattice/本地 Agent；不持有节点/admin/caller 凭据；不做发现/绑定/发凭据；不内嵌 DSH/iframe 或聊天 |
| 线上 Moss | `services/portal`：现有 OIDC/Host/主会话/项目会话/通知 + **Main Agent 节点管理 + Portal BFF/SSE** | 登录鉴权并得出当前 Principal；为每个 Principal 维护一个 Main Agent Lattice 节点（实例/凭据/按需 WSS 连接）；只读取当前用户 Main Agent 的有效边；以该用户 Main Agent 节点身份代理只读调用与事件流；审计/降级 | 不把本地 Agent 内容复制进 Moss PG；不建 Principal 绑定表/不改 Moss Schema；不把节点凭据或 admin 凭据暴露给浏览器；不做 Main Agent 拆分 |
| 网络层 | Lattice 服务端（独立部署） | 节点注册与目录、实例凭据、`agent_relations` 边、Gateway WSS、命令路由/结果回传、事件存储/SSE、审计 | 不拥有 Moss 用户/会话/内容；命令路由不按 relation 边拦截（Portal 按边校验）；事件 SSE 不按 `sourceRef` 过滤（v44 已知边界，Portal 按边校验） |
| 本地 | `services/project-agent`（既有 v44/v46） | 以独立 Lattice 节点入网；提供既有 14 个 operation；本地项目/会话/待办/文件都在本地；`SourceRefPolicy` 只允许 owner 的 `main@<principalId>` 调用 | 不做第二套用户登录/令牌校验；不直连 Moss；不上传本地数据到 Moss |
| 运维/管理员 | Lattice 管理面 / Lattice 数据库 | 创建本地 Project Agent 节点实例与凭据；**直接往 `agent_relations` 插/撤 `main@<principalId>` ↔ 本地 Project Agent 的 `PEER` 边**；准备 Lattice admin 凭据给 Portal（见 §11） | 不通过 Portal 工作台做上述操作 |

## 3. 网络拓扑

```mermaid
flowchart LR
  subgraph BROWSER["用户浏览器（alice / bob 各自登录 Moss）"]
    B1["alice 浏览器"]
    B2["bob 浏览器"]
  end
  subgraph ONLINE["线上 Moss：Portal / services/portal（单活部署）"]
    MOSS["现有 Moss<br/>OIDC / Host / 主会话 / 项目会话 / BFF"]
    MGR["Main Agent 节点管理<br/>每个 Principal 一个节点<br/>实例/凭据生命周期 + 连接池"]
    NA["Main Agent 节点<br/>main@p_alice<br/>LatticeNode WSS"]
    NB["Main Agent 节点<br/>main@p_bob<br/>LatticeNode WSS"]
    LC["LatticeClient<br/>caller token：读 relations/help/events"]
    MOSS --- MGR
    MGR --- NA
    MGR --- NB
    MOSS --- LC
  end
  subgraph NET["Agent 网络服务：Lattice Server"]
    L["目录 / 关系 / 命令路由 / 事件"]
    DB[("Lattice PG<br/>agent_instances / agent_relations / ...<br/>main@p_alice ↔ local-agent-alice<br/>main@p_bob ↔ local-agent-bob")]
    L --- DB
  end
  subgraph LOCAL["用户本地"]
    A["alice 本地 Project Agent<br/>agentId: local-agent-alice<br/>moss.project-agent"]
    B["bob 本地 Project Agent<br/>agentId: local-agent-bob"]
  end
  B1 -->|"HTTPS + Moss Cookie"| MOSS
  B2 -->|"HTTPS + Moss Cookie"| MOSS
  NA <-->|"WSS：command.request/result"| L
  NB <-->|"WSS：command.request/result"| L
  LC -->|"HTTPS：relations / agents / help / SSE"| L
  A <-->|"WSS 入网"| L
  B <-->|"WSS 入网"| L
  MGR -.->|"Lattice admin API：确保 main@ 实例 / 轮换凭据"| L
  OPS["运维/管理员"] -->|"直接插入 PEER 边"| DB
```

关键点：

- **Portal 服务是一个部署，但网络身份按 Principal 分开**：alice 的 Lattice 节点是 `main@p_alice`，bob 的是 `main@p_bob`；没有全局共享的 `moss-portal` 节点（未来若 Portal 本身需作为服务器 Agent 被调用，再另加服务节点，不影响本模型）。
- **主会话/项目会话仍是 Moss 内部业务**，不是 Lattice 节点；Main Agent 节点是每个 Principal 在 Lattice 的网络身份，agentId 与现有 Moss `main@<principalId>` 对齐。
- **边只插在 Lattice `agent_relations`**：alice 的 Main Agent 只连 alice 的本地 Agent；bob 看不到 alice 的边和 Agent。没有边 attributes 的 owner 约定、没有 Moss 绑定表。

## 4. 身份与鉴权

| 链路 | 谁证明什么 | 怎么证明 | 备注 |
|---|---|---|---|
| 用户 → Portal | 当前用户是哪个 Principal | 现有 Moss OIDC 登录态/Cookie | 所有 BFF/SSE 复用现有安全与 CSRF/Origin 边界 |
| Portal → Lattice admin API（Main Agent 生命周期） | Portal 服务有权管理 Main Agent 节点实例/凭据 | 私有部署配置的 Lattice admin 凭据 | 只用于 `main@<principalId>` 实例确保与凭据轮换；不出现在浏览器/日志；不用于本地 Project Agent/关系边管理 |
| Portal → Lattice（用户 Main Agent 节点 WSS） | 该 `main@<principalId>` 节点是谁 | 该节点实例凭据（`LatticeNode` WSS 握手） | 每个 Principal 一个节点/凭据；凭据只在 Portal 进程内存，不落 Moss DB/日志；Portal 重启时重新轮换 |
| Portal → Lattice（读关系/资料/事件 SSE） | Portal 调用方是谁 | Lattice caller token（服务端持有） | 仅用于读；Portal 按当前 Principal 的 Main Agent 做边校验 |
| Portal → 本地 Project Agent（命令） | 调用来自哪个用户的 Main Agent | Lattice 从来源 WSS 会话的 agentId 注入 `sourceRef`/`sourceAgentId` = `main@<principalId>` | Portal 不伪造来源、不转发用户 token |
| 本地 Project Agent → 调用方校验 | 是否允许这个来源调用 | 既有 `SourceRefPolicy`：部署配置把 owner 的 `main@<principalId>` 加入 allowlist | Project Agent 不新增第二套用户登录/令牌校验 |

**安全不变量**：

1. 浏览器永远拿不到 Main Agent 节点凭据、Lattice admin 凭据、caller token 或本地 Project Agent 实例凭据。
2. 每个用户的调用只走该用户自己的 Main Agent 节点连接；Portal 不从 alice 的节点替 bob 调用，也不让 alice 查询 bob 的 Main Agent 关系。
3. Lattice 证明命令来源（WSS 会话 agentId）；Project Agent 只信 Lattice 注入的 `sourceRef`，忽略客户端自报身份。
4. Portal 每次列表/详情/只读调用/SSE 都按**当前 Principal 的 Main Agent** 重新检查：Moss 登录态 + 该 Main Agent 的有效 `PEER` 边 + 目标 `agentType=moss.project-agent` + 目标状态；因为 Lattice 路由不校验 relation、事件 SSE 不按 `sourceRef` 过滤，边校验必须留在 Portal。
5. 写 operation 在 Portal 入口直接拒绝，不触达 Lattice/Project Agent。
6. 审计归属：Lattice 与 Project Agent 看到的来源是具体用户 `main@<principalId>`，不再退化为共享 Portal。

## 5. Main Agent 节点生命周期（Portal 托管）

- **身份**：每个 Principal 一个节点，`agentId = main@<principalId>`（与现有 Moss Main Agent 身份一致），`agentType = moss.main-agent`，`listed=false`；内置固定 `displayName="Moss Main Agent"`、非空 `description` 与 `instructions`（不含用户敏感数据/凭据），由 `MainAgentProfileFactory` 提供。
- **按需/活跃连接**：Portal 在用户首次需要本地 Agent 功能（调用 BFF/关系读取）时懒建立：通过 Lattice admin API 确保/核对 `main@<principalId>` 实例并轮换节点凭据，建立 `LatticeNode` 出站 WSS（hello/心跳/重连/catalog 应答）；若读取 Lattice `relations` 时因主实例尚未创建返回 404，先 `ensureInstance`（仅注册/409 后 describe 核对，不轮换）再重试一次。连接在用户有本地 Agent 活动期间复用，空闲按 TTL 关闭；再次使用重新连接。
- **凭据处理**：节点凭据只保存在 Portal 进程内存；不写 Moss PG、不写日志/审计/响应；Portal 重启或连接失效时通过 Lattice admin API 轮换重新获取；旧凭据由 Lattice rotate 语义失效。admin 凭据只在私有部署配置，代码中只封装 Main Agent 实例确保/凭据轮换两个动作。
- **单活假设**：同一 `main@<principalId>` 同一时刻只应由一个 Portal 实例连接；v47 假定 Portal 单活部署，多副本/主备选主不在本版（未来另设计）。
- **入站最小面**：Main Agent 节点完成 SDK 要求的 hello/心跳/目录应答与空/最小 catalog；本版不新增由其他 Agent 调用 Main Agent 的业务 operation。节点存在的主要用途是：作为每个用户可验证的网络身份，被目录/关系查询（发现边）并以该身份调用本地 Project Agent。后续 Main Agent 工具/入站能力在同一个 `main@<principalId>` 节点上扩展。
- **失败**：缺少/无效 admin 凭据或 Lattice admin 不可用 → 该功能降级/禁用并提示，既有 Moss 功能不受影响；WSS 断线自动重连；目标节点被吊销/rotated 后重新获取凭据。

## 6. 发现：Lattice 里 `main@<principalId>` ↔ 本地 Agent 的边

- **不做** Portal 侧发现/登记/绑定/签发凭据界面或 API；本地 Project Agent 的 Lattice 实例登记、实例凭据由 Lattice 管理面/运维按既有 v44 方式完成。
- **边的位置**：Lattice 库 `agent_relations`。关系类型 `PEER`；端点一端是 owner 的 `main@<principalId>`，另一端是本地 Project Agent 的 agentId。`PEER` 按 Lattice 规则按字母序 canonical 化，live 唯一索引防重复有效边。
- **示例 SQL（语义示意，实际由运维在私有环境执行；两端 `agent_instances` 必须已存在且活跃）**：

```sql
INSERT INTO agent_relations
  (relation_id, relation_type, from_agent_id, to_agent_id, status, attributes, created_at, updated_at)
VALUES
  ('rel-alice-local-001', 'PEER', 'local-agent-alice', 'main@p_alice', 'ACTIVE', '{}'::jsonb, now(), now());
```

> 写入时按 `PEER` canonical 顺序处理两端；`attributes` 本版不使用（不需要写 owner）。

- **前置条件**：运维插边前，本地 Project Agent 实例已注册且活跃；owner 的 `main@<principalId>` 实例可由用户活动/Portal 自动确保（`relations` 遇 404 时会自动 ensure 后重试一次），也可由运维预先注册；两端实例存在后边才生效。
- **Portal 如何发现**：Portal 从当前 Moss 登录态得到 `principalId` → 取 `main@<principalId>` → 用 caller token 调 `GET /api/v1/agents/{mainAgentId}/relations`（`LatticeClient.relations(mainAgentId, RelationType.PEER)`；遇主实例 404 自动 ensure 后重试一次）→ 只取 ACTIVE `PEER` 边另一端 agentId → 查 descriptor/health → 只保留 `agentType=moss.project-agent` 且活跃的实例。
- **隔离**：alice 的请求只查询 `main@p_alice` 的关系，不可能列出 bob 的边；未与 alice Main Agent 建边的本地 Agent 不可见。
- **撤销**：把边置为 `REVOKED`/`SUSPENDED` 或删除后，Portal 下一次请求即拒绝并在列表移除；本地 Project Agent 的 Lattice 凭据是否吊销由运维决定。
- **不变式**：Portal 不建 Principal 绑定表/不复制关系进 Moss PG/不新增 Moss Flyway 迁移；`agent_relations` 是唯一关系真相。

## 7. 核心流程

### 7.1 准备：Portal 为 Principal 提供 Main Agent 节点

1. 用户 alice 登录 Moss（OIDC）；Portal 得到 `principalId=p_alice`。
2. alice 首次使用本地 Agent 功能时，Portal 通过 Lattice admin API 确保/核对实例 `main@p_alice`（`agentType=moss.main-agent`）存在，并轮换获取节点凭据（只留在内存）；若先读关系遇实例缺失 404，则先只确保实例再重试。
3. Portal 为该 Main Agent 建立 `LatticeNode` 出站 WSS，完成 hello/心跳；节点以 `listed=false` 注册，不进入公开目录，仅可按已知 agentId/关系查询。

### 7.2 接入本地 Agent（运维）

1. 运维按既有 v44/v46 方式创建本地 Project Agent 实例 `local-agent-alice`（`agentType=moss.project-agent`）和实例凭据；本地启动时配置 `SourceRefPolicy` 允许 `main@p_alice`（owner）调用只读 operation。
2. 运维直接在 Lattice `agent_relations` 插入 `PEER` 边：`main@p_alice` ↔ `local-agent-alice`。
3. alice 登录 Moss 后，Portal 读取自己的 Main Agent 关系，列表出现 `local-agent-alice`；bob 登录看不到它。

### 7.3 列表/详情（只读发现）

1. 浏览器带 Moss 登录态请求 Portal BFF（如 `GET /portal/local-agents/api/projects`；完整路径以 [interface.md](interface.md)/技术设计 §3.1 为准）。
2. Portal 由登录态得到 `main@<principalId>`；用 caller token 读该 Main Agent 的有效 `PEER` 边。
3. 对每条边取对端 agentId → 查 descriptor/health → 只保留活跃的 `moss.project-agent`。
4. 返回归一化列表/详情（在线/离线/降级）；不写本地项目/会话/待办元数据到 Moss PG（仅复用既有 `portal_events` 审计）、不缓存伪装在线；边撤销后下次查询立即消失。

### 7.4 只读调用（当前用户的 Main Agent 节点代鉴权）

以 `project.list` 为例：

1. 浏览器请求 Portal BFF（如 `GET /portal/local-agents/api/projects`、项目详情/会话/待办等固定只读路由；带 Moss 登录态）。
2. Portal 校验登录态 → 得到当前 `main@<principalId>` → 重新校验该 Main Agent 的有效 `PEER` 边 + `agentType=moss.project-agent` + operation 属于 5 个只读白名单。
3. Portal 取得当前用户 Main Agent 节点的 WSS 连接（按需建立/复用），调用 `LatticeNode.invoke(agentId, "project.list", args, options)` 发 `command.request`。
4. Lattice 从该 Main Agent 的 WSS 会话取 `sourceAgentId=main@<principalId>`（`sourceRef` 同值），路由到本地 Project Agent；目标离线/超时返回明确错误。
5. 本地 Project Agent 用 `SourceRefPolicy` 校验来源（owner 的 `main@<principalId>`）+ operation 允许，执行本地读取，返回 `command.result`。
6. Lattice 把结果回传给该 Main Agent 节点；Portal 归一化后返回浏览器。
7. 全程不向 Project Agent 传用户 token；Project Agent 不查 Moss 登录态。写 operation 在第 2 步被 Portal 拒绝，不进入 Lattice。

### 7.5 事件流（SSE）

1. 浏览器打开 Portal BFF SSE（`GET /portal/local-agents/api/agents/{agentId}/streams/{streamId}/events`，带 Moss Cookie）。
2. Portal 校验登录态 + 当前 Main Agent 的有效 `PEER` 边 + 目标 `moss.project-agent` + 在线状态，并立即发送初始注释刷新响应头；用服务端 caller token 连接 Lattice `GET /api/v1/agents/{agentId}/streams/{streamId}/events`（支持 `sinceSeq`/`Last-Event-ID`），订阅期间周期复检（`lifecycleCheck`）。
3. Portal 把事件规范化为 Portal SSE 帧转发给浏览器。
4. **已知边界**：Lattice 事件 SSE 只认证调用方 token、不按 `sourceRef` 过滤（v44 契约 §7）；因此 Portal 必须在订阅时和生命周期内按当前用户 Main Agent 的到目标边校验（边撤销/目标不可见返回 `portal-error retryable=false`，离线/不可用返回 `retryable=true`），不能把 caller token 或裸 SSE 暴露给浏览器。
5. 浏览器断开、边被撤销、目标不可见、Lattice 断线时 Portal 关闭上游连接并降级；不阻塞其他 Agent。

## 8. 数据边界：什么存在哪里

| 数据 | 唯一存放处 | Portal 侧行为 |
|---|---|---|
| Moss 用户、主会话、项目会话、任务、通知、Host | 现有 Moss PG / Host 工作区（不变） | 照旧读写；本版不迁移、不合并本地 Agent 会话 |
| Lattice 节点实例（含 `main@<principalId>`、本地 Agent）、节点凭据、`agent_relations` 边、命令/事件历史 | Lattice PG | 通过 admin API 只维护 `main@` 实例/凭据；只读关系/目录/事件；不复制边到 Moss 库 |
| Main Agent 节点凭据（运行时） | 仅 Portal 进程内存 | 不落 Moss DB；重启时通过 admin API 轮换重新获取 |
| 本地 Project Agent 的项目、会话、待办、事件正文、文件 | 本地 Project Agent（本地 PG/内存 + 本地文件） | read-through 读取展示；不写入 Moss PG/Tasks/Sessions，也不在 Portal 内存缓存项目/会话元数据；离线仅显示 Agent 占位行 |
| Portal 审计（只读调用、SSE 订阅、拒绝、越权） | 现有 Portal 审计存储 `portal_events`（C3 已批准在 `PortalEventType` 追加 3 个枚举值） | 复用现有表，不新增迁移 |
| Lattice admin 凭据、caller token、本地 Project Agent 凭据 | 仅私有部署配置/环境变量（本地 Agent 凭据在本地） | 不落库、不进日志/响应/前端 |

## 9. 失败与降级

| 情况 | Portal 行为 | 既有 Moss 行为 |
|---|---|---|
| Lattice 配置缺失/非法（含 admin 凭据不可用） | 「本地 Agent」功能显式禁用或降级提示；不尝试静默绕过 | 登录、Host、主会话、项目会话、通知正常 |
| Main Agent 节点未连上/断线 | 自动重连；连接失败返回降级状态 | 正常 |
| Main Agent 凭据被轮换/吊销 | 通过 admin API 重新轮换获取；失败则降级 | 正常 |
| Lattice 不可用 | 列表/详情/调用/SSE 返回明确降级错误；不把旧数据当在线 | 正常 |
| 本地 Project Agent 离线 | 该 Agent 显示离线/调用超时降级；不影响其他 Agent/用户 | 正常 |
| 边不存在/已撤销/被暂停 | 当前用户列表看不到；直接请求返回拒绝并审计 | 正常 |
| 跨用户访问（alice 请求 bob 的 Agent） | 按当前 alice Main Agent 边检查直接拒绝并审计 | 正常 |
| 目标不是 `moss.project-agent` | 不列出；直接请求拒绝并审计 | 正常 |
| 本地 Project Agent 拒绝 sourceRef | 调用返回该 Agent 的错误；Portal 展示失败/降级 | 正常 |
| 写 operation 请求 | Portal 直接拒绝，不转发 Lattice | 正常 |

## 10. 明确不做与后续扩展点

| 不做（v47） | 后续扩展点 |
|---|---|
| 单个共享 Portal 节点 + 边 owner 属性（方案 A） | 如未来需要服务级 Portal 节点，可另加独立节点，但不承载用户归属 |
| Portal 侧登记/绑定/发凭据/轮换界面或 API | 产品化自助接入单元 |
| Moss PG 绑定表/关系复制/新迁移 | 保持 Lattice 为唯一关系真相 |
| 按 Principal 的跨用户共享/委托（Grant） | 后续 Grant 单元：Main Agent 节点身份与边已就绪 |
| 写 operation / 聊天 / 派发 / 主会话工具 | 写/交互单元（复用本版节点与 BFF 边界） |
| Portal Main Agent 入站业务 operation | 其他 Agent 调 Portal 时另立权限/审计设计 |
| 复制本地 Agent 内容进 Moss PG 或合并会话模型 | 统一缓存/检索另行设计，优先不复制正文 |
| 多副本 Portal 的 Main Agent 节点高可用/选主 | 多节点部署单元 |

## 11. 部署与运行约束

- **Portal 配置项（示意，最终名在技术设计定）**：`enabled`、Lattice HTTP base URL、Gateway WS URL、**Portal caller token**（`LatticeClient` 调用方，服务端持有；节点凭据另行轮换）、**Lattice admin 凭据**（仅用于 `main@<principalId>` 实例确保/凭据轮换）、连接/调用超时、节点空闲 TTL。全部来自私有部署配置/环境变量，不写进仓库；未配置即关闭本地 Agent 功能。
- **admin 凭据说明**：B 方案由 Portal 使用 Lattice admin 凭据自动确保/轮换每用户 Main Agent 实例（C1/C3 已确认）；它比 A 方案多一个高权限部署凭据，必须只存在私有部署配置、只在服务端封装的两个动作（`POST /api/v1/admin/instances` 与 `POST /api/v1/admin/instances/{agentId}/credentials/rotate`）中使用、不写日志/响应。
- **单活部署**：同一 `main@<principalId>` 节点不能同时由两个 Portal 实例连接；v47 假定单活 Portal，多副本另设计。
- **本地 Project Agent**：不改 v44/v46 契约与代码；部署配置 `SourceRefPolicy` 允许 owner 的 `main@<principalId>` 调用只读 operation。
- **Lattice**：不改服务端/SDK；`agent_relations` 直接插库（或运维用等价管理面）；命令路由不校验 relation、事件 SSE 不按 sourceRef 过滤（v44 已知边界），Portal 必须做边校验。
- **Moss**：主会话/项目会话/UI 现有流程不变；不新增 Moss PG 迁移；工作台只把本地 Agent 项目直接混排进现有「项目」列表并提供只读项目/会话详情（不新增独立「本地 Agent」入口/面板；严格 read-through：Portal 服务端不保存/缓存本地项目或会话元数据，离线时移除项目行、仅按 Lattice 边与节点状态显示 Agent 占位行）。

## 12. 已确认（C1，2026-12-27）

1. Main Agent 节点命名与身份复用：`agentId=main@<principalId>`、`agentType=moss.main-agent`（与现有 Moss Main Agent 身份一致）——已确认。
2. Portal 使用私有部署配置中的 Lattice admin 凭据自动确保/轮换每用户 Main Agent 实例与凭据（凭据只存进程内存）——已确认。
3. 关系边使用 `PEER`（`main@<principalId>` ↔ 本地 Project Agent，直接插 Lattice `agent_relations`）——已确认。
