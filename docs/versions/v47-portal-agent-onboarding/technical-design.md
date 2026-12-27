# v47 · Portal 按 Principal 托管 Main Agent 节点与本地 Project Agent 只读接入 · 技术设计

> 状态：**2026-12-27 第 3 关技术设计（C3 已确认）：Q1 允许追加 `PortalEventType` 三个审计枚举值；Q2 保持 Project Agent 默认 5 只读；Q3 接受单活失败降级（30 秒冷却）**。
> 输入：[需求与验收](prd.md)（C1 已确认）、[架构详设](architecture.md)、[界面权威 v3](interface.md)（C2 已确认）、[高保真原型](interface-preview.html)、[ADR 0051](../../decisions/0051-portal-main-agent-nodes-and-local-project-agent-readonly.md)。
> 本设计中的“现有符号”均指当前仓库 `services/portal`、`core`、`web/src` 或已发布的 `cn.grandtheory:lattice-sdk:1.2.0`；新增类/包已按本设计实现（源码见 §1.1 / [code-map](../../architecture/code-map.md)），不改变 [v44 出站契约](../v44-project-agent/outbound-api-contract.md) 与 Lattice 协议。

## 1. 架构

### 1.1 组件、边界与数据流

```mermaid
flowchart LR
  B["浏览器工作台<br/>moss-workbench-client"]
  subgraph P["services/portal（单活）"]
    API["LocalAgentApiController<br/>/portal/local-agents/api"]
    SVC["LocalAgentService<br/>只读聚合/投影"]
    OPS["ReadOnlyOperationService<br/>5 个只读白名单"]
    AUTH["LocalAgentAuthorizer<br/>边+类型+状态校验"]
    NM["MainAgentNodeManager<br/>每 Principal 一个 LatticeNode"]
    SSE["LocalAgentSseService<br/>SSE 代理/复检"]
    AUD["LocalAgentAudit<br/>PortalAuditService"]
    CALLER["LocalAgentCaller<br/>LatticeClient + caller token"]
    ADMIN["LocalAgentAdminClient<br/>Lattice admin HTTP"]
  end
  subgraph L["Lattice（不改）"]
    G["Gateway WSS / 目录 / 关系 / 事件"]
    DB[("agent_instances / agent_credentials / agent_relations / 事件")]
  end
  PA["本地 Project Agent（不改）<br/>moss.project-agent"]
  B -->|"HTTPS + Moss Cookie<br/>只读 BFF / SSE"| API
  API --> SVC
  API --> OPS
  API --> SSE
  SVC --> AUTH
  OPS --> AUTH
  SSE --> AUTH
  SVC --> OPS
  OPS --> NM
  NM -->|"LatticeNode WSS：command.request"| G
  CALLER -->|"HTTPS：relations/describe/help/SSE"| G
  ADMIN -->|"HTTPS：确保实例 / 轮换凭据"| G
  G --- DB
  PA <-->|"WSS 入网"| G
  SVC --> AUD
  OPS --> AUD
  SSE --> AUD
```

- **浏览器**只访问 Portal 同源 BFF，不直连 Lattice/Project Agent；不持久化凭据或本地项目/会话元数据。工作台改动位于 `web/src/moss-workbench-client/client.js` 的现有 `WorkbenchSidebar`、`createStore`、`apply`、`main` 槽注册与 `meta().stylesheets`，不新增侧栏入口。
- **Portal 服务端**新增包 `io.github.grandtheory.moss.portal.localagent`（`services/portal/src/main/java/io/github/grandtheory/moss/portal/localagent/`）与配置类 `io.github.grandtheory.moss.portal.config.LocalAgentProperties`：
  - `LocalAgentApiController`：固定只读路由与 SSE 入口；只从 `@AuthenticationPrincipal MossOidcUser` 读取 `user.identity().principal()` 得到当前 Principal，不接受客户端传入 principal/tenant。
  - `LocalAgentService`：聚合列表/详情/会话/待办/Agent 信息；做响应投影（白名单字段），不保存/不缓存跨请求数据。
  - `ReadOnlyOperationService`：唯一调用 Lattice 的入口；先做 operation 白名单校验，再鉴权、取得节点租约并 `LatticeNode.invoke`，解包 Project Agent 成功/失败信封。
  - `LocalAgentAuthorizer`：每次校验当前 Principal 的 `main@<principalId>` 有效 `PEER` 边、目标 `moss.project-agent`、未撤销与健康状态；对外提供 `visibleTargets` / `requireVisibleTarget` / `requireOnlineTarget` / `lifecycleCheck`（返回 `AVAILABLE`/`OFFLINE`/`FORBIDDEN`/`UNAVAILABLE`，供 SSE 复检）。读取 `relations` 遇到 Lattice 404（`main@` 实例尚未创建）时调用 `MainAgentNodeManager.ensureInstance(principalId)` 再重试一次，仍 404 则按 `E_LOCAL_AGENT_UNAVAILABLE` 降级。
  - `MainAgentNodeManager`：按 `principalId` 维护一个 Main Agent `LatticeNode`（懒建立、复用、空闲回收、致命错误后有限重建）；凭据只存进程内存。
  - `LocalAgentAdminClient`：仅封装两个 admin 动作：`registerMainAgent(agentId, profile)` 注册并校验 2xx descriptor，409 返回 `false` 交调用方核对；`rotateCredential(agentId)` 轮换并只返回内存 token。
  - `LocalAgentCaller` / `SdkLocalAgentCaller`：包装 `LatticeClient` 的 `relations` / `describe` / `help` / `streamEvents`（caller token 只在服务端）；`streamEvents` 返回 Portal 自有 `LocalAgentStream` 句柄（`awaitTermination/errorCode/close`），隔离 SDK 的 `EventSubscription`。
  - `LocalAgentSseService` + `LocalAgentEventNormalizer`：代理 Lattice SSE、事件类型/字段白名单归一化、生命周期复检、心跳与上游关闭。
  - `LocalAgentAudit`：复用现有 `PortalAuditService.record` 写 `portal_events`，不新增存储。
  - `LocalAgentRuntimeConfig`：按 `LocalAgentProperties.usable()` 延迟构建外部客户端；启动时若 `enabled=true` 但配置不可用，记录一条不含敏感值的 `WARN` 说明禁用原因；配置缺失或非法时 bean 不抛错、功能 fail-closed。
- **鉴权链**：`MossSecurityConfig` 的既有 OIDC/Cookie/CSRF 规则覆盖 `/portal/**`（`isDshRequest` 对 `/portal` 前缀返回 false，非 GET 走 CSRF）；新增 `/portal/local-agents/api/**` 在 `MossSecurityConfig` 的 authenticated 范围内。`MossAuthenticationEntryPoint.wantsJson` 增加 `/portal/local-agents/api/` 前缀以返回 401 JSON 而非登录 302。`WorkbenchForwardController.isMossPath` 已包含 `/portal`，无需改动即可让 BFF 请求落到 Controller 而非 `/workbench` 反代；`PortalController.portalFallback` 的 `/portal/**` 兜底之外，由 `LocalAgentApiController` 的精确映射优先命中；未知 `/portal/local-agents/api/**` 由控制器内 GET fallback 返回 JSON 404；非 GET（POST/PUT/PATCH/DELETE）经 CSRF 通过后先校验与 `moss.portal.base-url` 同源（缺失或跨源 Origin → 403 `E_LOCAL_AGENT_FORBIDDEN`），同源时返回 JSON 405（`E_LOCAL_AGENT_METHOD_NOT_ALLOWED`、`Allow: GET`），避免被 `/portal/**` 兜底成 302。
- **Lattice 不改**：服务端 `/api/v1/admin/**`、`/api/v1/agents/**`、`/api/v1/agents/{id}/streams/{streamId}/events`、Gateway WSS 与 SDK 1.2.0 均按现有契约使用；`LatticeNode.builder()` 的生产封装是 `SdkMainAgentNode`，内部直接构造 `LatticeNode`、传 `AgentProfile`、`CredentialProvider`、`invokeTimeout` 与 `reconnect`，不 fork SDK。节点入站 `catalog.request` 返回空列表（`CatalogHandler.empty()` 默认），入站 `command` 因未配置 `CommandHandler` 由 SDK 回 `E_UNSUPPORTED`；本版不新增入站业务 operation。
- **Project Agent 不改**：`services/project-agent` 生产代码/契约不变；部署配置把 owner `main@<principalId>` 加入 `SourceRefPolicy.allowedSourceRefs`，保留默认 5 个只读 `defaultOperations`（见 Q2）。

### 1.2 Main Agent 节点生命周期（`MainAgentNodeManager`）

数据与状态只在进程内存，结构为 `ConcurrentHashMap<String, NodeEntry>`（key=`principalId`），每个 `NodeEntry` 有独立锁、`MainAgentNode node`、`volatile String credentialToken`、`AtomicLong lastUsed`、`AtomicInteger inFlight`、`volatile long builtAt`、`volatile long lastStopAt`、`volatile long cooldownUntil`。**不使用项目/会话/待办任何元数据作缓存**。

1. **身份与资料**：`MainAgentProfileFactory` 用现有 `AgentCatalogService.mainAgentId(principalId)` 生成 `main@<principalId>`（字母 `[A-Za-z0-9_.@-]+` 满足 SDK `AgentProfile` 校验）。`agentType="moss.main-agent"`，`runtimeRef="moss-portal"`，`protocolVersion="v1"`，`catalogVersion="v1"`，内置固定 `displayName="Moss Main Agent"`、非空 `description`、`instructions`（不包含用户敏感数据/凭据）；`listed=false` 注册，避免 Main Agent 出现在公开目录列表。
2. **确保实例**（`LocalAgentAdminClient.registerMainAgent` + `MainAgentNodeManager.verifyExisting`）：`POST {httpUrl}/api/v1/admin/instances`，头 `X-Admin-Token`，body 含上述 profile 与 `listed=false`。
   - 2xx：解析返回 descriptor，校验返回 `agentId` 与请求一致、`agentType=="moss.main-agent"`、`revokedAt` 未生效；否则 `E_LOCAL_AGENT_UNAVAILABLE`。
   - 409：返回 `false`，调用方 `LocalAgentCaller.describe(agentId)` 核对已有实例；若活跃且 `agentType=="moss.main-agent"` 则复用；若已撤销/类型不符/404/传输失败 → 抛 `E_LOCAL_AGENT_UNAVAILABLE`（不自动撤销或覆盖他人实例，需运维处理）。
   - 其它状态/网络错误：映射 `E_LOCAL_AGENT_UNAVAILABLE`；HTTP 非 2xx 异常消息为固定动作名 + HTTP 状态，日志只记动作名与状态码；网络错误（`IOException`）使用固定安全消息 `Lattice admin 暂不可用`，日志只记 HTTP method 与异常类名；解析/中断错误使用固定安全消息（`Lattice admin 响应无法解析`/`Lattice admin 请求被中断`），不记录响应体。均不含远端错误码/请求头/token/响应体。
   - `MainAgentNodeManager.ensureInstance(principalId)` 只做注册/409 后 `describe` 核对，不轮换凭据、不建节点，供 `LocalAgentAuthorizer` 在 `relations` 404 时自动确保主实例。
3. **轮换节点凭据**（`LocalAgentAdminClient.rotateCredential`）：`POST /api/v1/admin/instances/{agentId}/credentials/rotate`，body `{}`，头 `X-Admin-Token`；解析 `token` 字段返回调用方并写入 `NodeEntry.credentialToken`（只存内存；不落库、不写日志、不进审计/响应；异常/响应体不输出）。不传 `expiresAt`，凭据由下次轮换/撤销失效；旧连接由 Lattice rotate 语义关闭。若响应缺 `token` 或非 2xx → `E_LOCAL_AGENT_UNAVAILABLE`，不记录响应体。
4. **建立节点**（`SdkMainAgentNode`）：`LatticeNode.builder().gatewayUrl(...).credential(() -> entry.credentialToken).profile(profile).invokeTimeout(requestTimeout).reconnect(1s, 30s, true).build()`；`CredentialProvider` 只返回内存 token。`SdkMainAgentNode` 实现 `MainAgentNode` 端口（`start/isEstablished/state/invoke/close`），测试可替换为假实现。
5. **获取与复用**（`acquire(principalId)` 返回 `NodeLease`，`try-with-resources` 保证 `inFlight` 递减）：
   - 功能未启用/配置不合法 → `E_LOCAL_AGENT_DISABLED`。
   - 同一 Principal 在 `NodeEntry` 锁内串行处理；已有非 `STOPPED` 节点时 touch `lastUsed`，若未 ESTABLISHED 调 `start()` 并等待到 `connectTimeout`（虚拟线程每 25ms 检查状态），成功返回租约，超时/未连上抛 `E_LOCAL_AGENT_UNAVAILABLE`（节点继续自动重连，不丢弃凭据）。
   - 无节点或节点 `STOPPED`：先关闭并清空旧节点/token；若 entry 仍处冷却窗口（`cooldownUntil`）或距 `lastStopAt` 不足 30 秒，则直接进入/延长 30 秒冷却并返回 `E_LOCAL_AGENT_UNAVAILABLE`（防 4409 双实例抖振）；否则执行“`registerMainAgent`/409 后 `verifyExisting` → `rotateCredential` → `nodeFactory.create` → start → 等待 ESTABLISHED”。等待期间若节点转 `STOPPED`：丢弃旧节点但保留本次 token（不清空，避免额外轮换），最多再建一次节点、复用同一 token；若建节点超时（首次尝试或重建尝试）或第二次仍 `STOPPED`，关闭节点、清空 token、保留 entry 并设置 `lastStopAt`/`cooldownUntil=now+30s`，返回 `E_LOCAL_AGENT_UNAVAILABLE`。任何建节点阶段的最终失败（注册/409 核对/轮换、`nodeFactory.create`/`start` 抛错、建连超时或第二次 `STOPPED`）都关闭节点、清空 token、保留 entry 并设置 `lastStopAt`/`cooldownUntil=now+30s`（配置禁用保留 `DISABLED` 原样返回）、避免持续失败时每请求重复轮换凭据；`node==null` 分支同样检查 `cooldownUntil` 与 `lastStopAt` 30 秒窗口。
6. **空闲回收**：守护定时线程 `moss-local-agent-reaper`（类似现有 `HostManager` 的 `reaper`）按 `nodeReapInterval` 扫描；`now-lastUsed >= nodeIdle` 且 `inFlight==0` 且不在冷却窗口（`cooldownUntil <= now`）时关闭节点、清 token、移除 entry（含 `node==null` 的旧 entry；`acquire` 在锁内确认 entry 仍在 map，避免孤儿 entry 重复建节点）。`@PreDestroy`/`close()` 关闭全部节点与线程池。
7. **失败降级**：admin/caller 缺失或非法配置在启动时由 `LocalAgentRuntimeConfig` 记录不含敏感值的 `WARN`（`moss local agent disabled: <disabledReason>`）并 fail-closed 禁用；外部客户端构造不抛错（超时非正时按不可用配置延迟处理）；Lattice 不可达/凭据错误/建立超时返回 `E_LOCAL_AGENT_UNAVAILABLE`；既有 Moss 功能不依赖这些 bean，不受影响。
8. **单活约束**：不在代码内做跨实例租约；v47 部署保证同一环境只有一个 Portal 实例。若误起第二实例，Lattice 4409 SUPERSEDED 会使节点 `STOPPED`，冷却与有限重建避免持续互踢。

### 1.3 发现与授权（`LocalAgentAuthorizer`、`LocalAgentService`）

- **不建立 Portal 侧关系**：不写 `agent_relations`、不提供登记/绑定 API。发现只读 Lattice：`LocalAgentCaller.relations(mainAgentId, RelationType.PEER)`，只取 `relation.active()`（`ACTIVE`）且 `relation.relationType() == RelationType.PEER`、另一端等于目标 agentId 的边（比较 `fromAgentId`/`toAgentId` 两端）；不读其它 Main Agent 的关系。若 Lattice 因 `main@<principalId>` 实例尚未创建返回 404，先 `nodeManager.ensureInstance(principalId)` 自动确保再重试一次；仍 404 按 `E_LOCAL_AGENT_UNAVAILABLE` 处理。
- **目标过滤**：对每个对端 agentId 调 `describe(targetAgentId)`：
  - `revokedAt != null` 或 `agentType != "moss.project-agent"` 或 `NOT_FOUND` → 不作为本地 Agent 返回（不显示项目/占位）。
  - 其它 describe 失败 → 该对端按 `UNAVAILABLE` 占位（名字回退 `"本地 Agent"`，不暴露 agentId/错误详情），不阻塞其他对端；全局 `relations` 失败则整个 BFF 返回 `E_LOCAL_AGENT_UNAVAILABLE`。
  - 健康状态：`descriptor.health()` 为 `ONLINE` → 可读；`OFFLINE` → `OFFLINE` 占位。
- **`requireVisibleTarget(tenantId, principalId, agentId)`**：依次执行上述关系读取与目标检查；无有效边 → 审计 `LOCAL_AGENT_DENIED` (`reason=NO_EDGE`) 并抛 403 `E_LOCAL_AGENT_FORBIDDEN`；非 Project Agent/已撤销/describe 404 → `TARGET_NOT_PROJECT_AGENT`/`TARGET_REVOKED` + 403；`relations`/`describe` 传输失败 → 503 `E_LOCAL_AGENT_UNAVAILABLE`（不伪造可见）。
- **`requireOnlineTarget(tenantId, principalId, agentId)`**：在可见基础上要求 `health == ONLINE`（大小写不敏感）；`OFFLINE` 抛 `E_LOCAL_AGENT_OFFLINE` (503，retryable，错误体含已知的 `agent` 摘要)。
- **`lifecycleCheck(tenantId, principalId, agentId)`**：供 SSE 生命周期复检使用，返回 `AVAILABLE`/`OFFLINE`/`FORBIDDEN`/`UNAVAILABLE`，不抛给浏览器；无有效边/类型不符/已撤销/404 返回 `FORBIDDEN` 并审计 `LOCAL_AGENT_DENIED` (`reason=EDGE_REVOKED`)，离线返回 `OFFLINE`，其它失败返回 `UNAVAILABLE`。
- **跨 Principal 防护**：当前 Principal 派生自己的 `main@`；bob 请求 alice 的 agentId 在 bob 的边集合中不存在 → `NO_EDGE` 403 + 审计（审计行 principalId=bob）；不查询 alice 的关系，不泄露 alice Agent 名称。

### 1.4 只读调用与 SSE（`ReadOnlyOperationService`、`LocalAgentSseService`）

- **只读白名单**：`Set.of("project.list","project.get","session.list","session.get","todo.list")`（与 `SourceRefPolicy` 默认只读集合一致；Portal 不能依赖 `services/project-agent` 类，因此在本服务独立声明并由测试锁定 5 项）。`ReadOnlyOperationService.invokeReadOnly(tenantId, principalId, agentId, operation, args)` **第一步**检查白名单（先于配置禁用检查），非白名单（包括 8 个写 operation 及 `session.events.subscribe` 等）直接审计 `LOCAL_AGENT_DENIED` (`reason=WRITE_OPERATION` 或 `OPERATION_NOT_ALLOWED`)，抛 403 `E_LOCAL_AGENT_WRITE_FORBIDDEN`，不读取关系、不取得节点、不触达 Lattice；浏览器无通用 operation 路由，POST 等非 GET 请求由 CSRF 拒绝（无 token 403），带有效 CSRF 时再经同源 Origin 校验返回 JSON 403/405。
- **参数校验**：服务按 operation 构造/校验最小参数集（`project.list`: `archived∈{all,hide,only}`、`cursor`、`limit 1..100`；`project.get`: `projectId`；`session.list`: `projectId?`、`cursor`、`limit 1..100`；`session.get`: `sessionId`；`todo.list`: `projectId?`、`sessionId?`、`state∈{OPEN,RESOLVED,EXPIRED,CANCELLED,all}`、`cursor`、`limit 1..100`）；不把浏览器任意字段透传给 Project Agent（Project Agent 也强制 `additionalProperties:false`）。ID 限制为无控制字符的短字符串（≤200）。
- **调用**：取得 `NodeLease` 后 `node.invoke(agentId, operation, args, CommandOptions.builder().deadlineAt(now+requestTimeout).build())`；同步等待（带超时下限保护），中断时恢复中断并映射 `E_LOCAL_AGENT_UNAVAILABLE`。
- **结果解包**：SDK `CommandOutcome` 的 `result` 对应 Project Agent `result.result` 外层信封：成功必须 `succeeded()` 且 `result.accepted == true`，内层 `result.result` 为操作 payload（列表 `{items,nextCursor}` 或对象）；失败从 `errorCode`/`errorMessage` 或 `result.error` 取码。映射规则：`E_PROJECT_NOT_FOUND`/`E_SESSION_NOT_FOUND` → 404 `E_LOCAL_AGENT_NOT_FOUND`；`E_FORBIDDEN` → 403 `E_LOCAL_AGENT_FORBIDDEN`；`E_VALIDATION` → 400 `E_LOCAL_AGENT_VALIDATION`；`E_UNAVAILABLE`/超时/节点未连上 → 503 `E_LOCAL_AGENT_UNAVAILABLE`（retryable）；其它业务/协议错 → 502 `E_LOCAL_AGENT_ERROR`（或 `E_LOCAL_AGENT_PROTOCOL`）；响应不原样回显远端堆栈/内部字段。
- **SSE 代理**：`GET /portal/local-agents/api/agents/{agentId}/streams/{streamId}/events` 只接受 `streamId` 匹配 `session:[A-Za-z0-9_.@-]{1,128}`，`sinceSeq` 非负；解析 `Last-Event-ID` 为序号，取 `max(sinceSeq, lastEventId)`。先 `requireOnlineTarget`（失败由异常处理器返回 JSON 403/503，不建立 SSE）；通过后审计 `LOCAL_AGENT_STREAM_SUBSCRIBED`，创建 `SseEmitter(streamTimeout=30m)`，设置响应头 `Cache-Control: no-cache, no-transform`、`X-Accel-Buffering: no`，并立即发送初始注释 `:connected` 以刷新响应头（避免空闲会话等到首个心跳才 onopen）。在虚拟线程调用 `LocalAgentCaller.streamEvents(agentId, streamId, cursor, listener)`（`LatticeClient.streamEvents`，caller token 只在服务端，返回 `LocalAgentStream`），每个上游 `AgentEvent` 经 `LocalAgentEventNormalizer` 归一化后发 `event: event`、`id: <sequence>`、JSON data；同时每 `heartbeatInterval` 发注释 `:keepalive`；每 `revalidateInterval` 在虚拟线程调 `authorizer.lifecycleCheck`（同一订阅单飞防重入，避免阻塞心跳线程）：`FORBIDDEN` → 发送 `event: portal-error`（`code=E_LOCAL_AGENT_FORBIDDEN`, `retryable=false`）并关闭；`OFFLINE` → `portal-error`（`code=E_LOCAL_AGENT_OFFLINE`, `retryable=true`）并关闭；`UNAVAILABLE` → `portal-error`（`code=E_LOCAL_AGENT_UNAVAILABLE`, `retryable=true`）并关闭；上游流结束/错误 → `portal-error`（`mapUpstreamError(errorCode)`：`E_NOT_FOUND/E_HTTP_404→NOT_FOUND`，`E_FORBIDDEN/E_UNAUTHORIZED/E_HTTP_401/403→FORBIDDEN`，`E_VALIDATION→VALIDATION`，其它/空→`UNAVAILABLE`；`retryable` 取映射后 `LocalAgentErrorCode.retryable()`，即终态错误 `false`、不可用 `true`）并 complete；心跳写出同样投递到虚拟线程（每订阅单飞），避免慢客户端阻塞全局心跳/复检调度线程；客户端断开/超时/异常通过 `onCompletion/onTimeout/onError` 关闭上游 `LocalAgentStream`、取消心跳/复检任务。上游虚拟线程以 `LocalAgentStream.awaitTermination(streamTimeout)` 阻塞等待，与清理回调配合保证无泄漏。
- **事件归一化**：取上游 `AgentEvent.sequence/eventId/streamId` 与 `payload` 内层事件信封 `{type, occurredAt, payload}`；只输出 `{eventId,streamId,sequence,type,occurredAt,payload}`。已知 type 按界面字段白名单投影：`message.appended→{text}`、`turn.started→{}`、`turn.ended→{status,finalText,finalTextTruncated?,error?}`、`tool.called→{toolName}`、`tool.result→{toolName,status}`、`artifact.created→{path}`（仅保留相对路径：拒绝绝对路径/盘符/`..`/控制字符/>500 字符，否则 `{}`）、`session.created→{}`、`session.title.changed→{title}`、`session.read→{}`、`session.ended→{}`、`session.disposed→{}`、`todo.created/resolved/cancelled/expired→{title?}`（来自 `payload.todo` 的标题）、`approval.requested/resolved/cancelled→{title?}`；未知类型 `payload={}`，由前端显示 `事件`；不渲染 HTML/Markdown，不透传绝对路径/凭据/原始大字段。
- **SSE 协议给浏览器**：普通事件名固定 `event`；控制事件名 `portal-error`，data `{code,retryable}`；注释心跳。浏览器使用 `EventSource`，手动按 `sinceSeq` 重连以区分初始失败/自动重连实例在 open 前失败（`onerror` 且 `!connOpened` → `事件流暂不可用。+ 重试` 并停止自动重连）与已连接后的断开（`portal-error retryable` 或已打开后的 onerror → `正在重试…`，指数退避后以最后 `sequence` 重连）；退避计数不在 `onopen` 时清零，仅在收到比已见最大 `sequence` 更新的合法事件后清零，避免已打开却持续失败时固定 1 秒无限重连；离开会话/切换主区域时 `EventSource.close()` 并清定时器。

### 1.5 工作台前端（`web/src/moss-workbench-client/client.js`）

- **不新增插件包/入口**：在现有 `moss-workbench-client` 的 `apply` 内新增本地 Agent 客户端存储与动作，并注册两个 `main` 槽 key：`LOCAL_PROJECT_PANEL='moss-local-project'`、`LOCAL_SESSION_PANEL='moss-local-session'`；不注册新的 `sidebar.panellist` 项。`injected` 增加 `localAgent`（store+actions），`WorkbenchSidebar`、`LocalProjectPage`、`LocalSessionPage` 通过现有 slot `inject: () => injected` 取用。
- **数据获取**：所有请求同源 `fetch('/portal/local-agents/api/...', {credentials:'same-origin', cache:'no-store', signal})`；不写 localStorage/sessionStorage，不发个人 token，不直连 Lattice/Project Agent。侧栏初次加载与定时（30s）及 `focus`/`visibilitychange` 时读取 `GET /projects`；手动重试立即读取；失败保留服务器项目并显示行内错误/重试。本地项目展开时按 `agentId+projectId` 读取 `GET .../projects/{projectId}/sessions`（首屏 20 条，浏览器内存保存当前展开态；刷新由下一次读取覆盖）；不把本地数据写回 Moss 任务/会话。后台 `/projects` 轮询触发状态变化时，清理并中止相关的在途/缓存会话请求（远端仓库也不复用离线上线前的旧数据）：Agent 离线/不可用或轮询失败 → 已打开项目/会话隐藏旧数据并显示离线/不可用状态页；边撤销/Agent 缺失 → 无权页（不显示旧名称）；项目从列表移除 → 项目页 `无法读取项目。`/会话页 `无法读取会话。`；恢复可读后自动重新读取（用户手动刷新正在进行时由刷新请求接管，不重复发请求；刷新进行中用 ref 同步判断，刷新结束后清理由其接管的恢复标记）。离线/不可用占位页在后台或刷新确认 Agent 已在线时，信息块名称与 `已连接` 状态随快照一致，不混用旧 `OFFLINE`/`UNAVAILABLE` 详情。
- **侧栏融合**：在 `WorkbenchSidebar` 的现有 `项目` 树（`view==='all'`、无搜索、`groupBy` 非扁平、归档筛选默认）中把本地项目行插入服务器项目行之间：
  - 服务器项目保持 `orderedTasks` 现有顺序不动；本地项目按 `(updatedAt desc, 缺失 updatedAt 最后, agentId asc, projectId asc)` 排序；合并时对每个本地项目找到服务器列表中第一个 `server.updatedAt < local.updatedAt` 的位置插入（无则追加到服务器项目之后），不重排服务器项目；缺失时间的本地项目排在有时间的本地项目之后。服务器/本地项目都使用同高行样式，不新增分组标题。
  - 本地项目行前置 16px 内联 SVG 设备图标（v38 视觉：已连接绿色无角标 / 离线灰 + `/` / 不可用灰 + `?`），只显示 `title`（空标题保留原样/`未命名`；`archived=true` 行尾次要色 `已归档`），无 `+`/文件/`⋯` 按钮、无右键菜单；`title`/`aria-label` 按界面文案 `本地 Agent：{agentName} · {已连接|离线|不可用} · 项目：{title}`。
  - 点击本地项目行：选中并切换主槽到 `LOCAL_PROJECT_PANEL`（写入 `localAgent.selected`）；已选中且展开时再次点击仅折叠/展开会话，主区域保持详情；展开时缩进 30px 渲染本地会话行（标题空显示 `未命名会话`，仅运行中/已结束状态灯；无右键菜单、无节点名），点击切到 `LOCAL_SESSION_PANEL`。
  - 离线/不可用 Agent：不渲染其项目/会话（不保留旧数据）；在本地项目之后按 BFF `agents` 顺序追加不可展开占位行 `{agentName} · 离线`/`{agentName} · 不可用` + 对应设备图标；点击切到 `LOCAL_PROJECT_PANEL` 的离线/不可用状态页（选中 agentId，不绑定项目）。
  - 加载/错误：初次读取中在服务器项目后显示 `正在读取本地 Agent 项目…`；失败显示 `无法读取本地 Agent 项目。` + `重试`，服务器项目与既有侧栏错误态不受影响；`enabled=false` 或 `agents=[]` 不显示任何本地行；本地项目展开读取失败显示 `无法读取会话。` + `重试`，不阻塞其他项目。
  - 点击主会话/服务器项目/待处理等调用现有 `actions.openMain`/`actions.selectTask`/`actions.openAttention` 时切换 `ctx.layout.selectPanel`（离开本地槽），本地详情组件卸载即关闭 SSE/中止请求；`searchSessions`/活跃视图不接入本地数据。
- **主页面**：
  - `LocalProjectPage`：读取选中项；并行/独立请求 `GET /agents/{agentId}/projects/{projectId}`、`GET /agents/{agentId}`、`GET .../projects/{projectId}/sessions?limit=20`、`GET .../projects/{projectId}/todos?state=OPEN&limit=20`；每区块独立 loading/error/retry 与 generation 防串页（每选中项单一 AbortController，切换/卸载/恢复重建前均取消旧请求；选中项目详情时若快照已不可读则不发请求，直接等待恢复 effect 接管；选中离线占位仍读取 `GET /agents/{agentId}` 以显示/刷新状态）；初次读取区块的 403/离线/不可用/禁用升级整页状态页并隐藏旧数据；`加载更多` 失败留在区块内 `无法加载更多，请重试。`；后台 `/projects` 轮询发现 Agent 缺失/边撤销 → 无权页（不显示旧名称）；Agent 离线/不可用或轮询失败 → 离线/不可用状态页；项目从列表移除 → `无法读取项目。`+重试；并清空旧详情/会话/待办，恢复可读后自动重新读取；头部显示标题/`已归档`/`只读`/`刷新`、描述（缺省 `暂无说明`、最多 3 行）、`本地 Agent` 信息块（`agentName · 状态`、`能力：项目 · 会话 · 待办` / `能力信息暂不可用` + `重试` / `无可用只读操作`）、`会话` 卡片与 `加载更多`、`待办` 分段 `待处理/全部` + 卡片 + `加载更多`；全程只读，不展示 `instructions`/`relativePath`/`nodeId` 等内部字段；显示加载/空/错误/离线/不可用/无权/归档文案按 [interface.md](interface.md) 第 4–7 节。收到 403 `E_LOCAL_AGENT_FORBIDDEN` 清空详情显示无权页；收到 `E_LOCAL_AGENT_OFFLINE`/`E_LOCAL_AGENT_UNAVAILABLE` 清空旧会话/待办显示离线/不可用状态页；收到 404 显示 `无法读取项目。` + 重试。
  - `LocalSessionPage`：读取 `GET /agents/{agentId}/sessions/{sessionId}` + agent 状态；顶部 36px 上下文栏（状态点 + `{agentName} · {状态}` + 右 `只读`），头部标题/角色/状态/`项目：{projectName}`（由当前项目映射，缺省 `项目会话`）/最近活动/刷新，`最近结果`（`lastTurn` 投影，最多 4 行可展开），`事件` 区使用 `EventSource` 连接 Portal SSE（同上重连状态机）；事件按 `sequence` 升序去重追加，滚动位置不因追加跳动；不渲染 HTML/Markdown，不提供发送/取消/已读/写按钮。
  - 样式追加到 `meta().stylesheets['moss-workbench.css'].text()`：定义 v38 柔和状态色变量（浅色默认 `#2E7D5E`/`#75807A`，深色 `body[data-ds-dark-theme]` 下 `#79AD91`/`#7C8580` 及对应胶囊底色），设备图标组件、信息块、36px 上下文栏、本地卡片/事件样式沿用现有 `mw-page`/`mw-button`/`mw-hint` 设计语言；窄屏沿用现有移动断点，触控高度≥40px、无横向滚动。
- **既有流程零改动**：不修改服务器项目行协议/操作/排序/右键菜单，不改 `TaskDetailPage` 的读写逻辑、主会话、`AttentionPage`、通知、设置、聊天/信封渲染；`moss-workbench-client.test.mjs` 既有行为断言保留并通过（仅 `main` 槽 key 期望同步新增两个本地面板 key），新测试放 `web/test/moss-local-agent-workbench.test.mjs`。

### 1.6 构建、配置与部署

- **依赖**：`services/portal/pom.xml` 增加 `<lattice-sdk.version>1.2.0</lattice-sdk.version>`、GitHub Packages 仓库 `https://maven.pkg.github.com/grandtheory/lattice`（id `github`）与 `cn.grandtheory:lattice-sdk:1.2.0`；与 `services/project-agent/pom.xml` 一致，不依赖其它 service。`services/portal/README.md` 移除“不依赖 lattice-sdk”旧描述并补本地 `~/.m2/settings.xml` `read:packages` 说明（不提交真实 token）。
- **CI/构建**：`.github/workflows/ci.yml`、`staging-build.yml` 已配置 `packages: read`、`LATTICE_PACKAGES_TOKEN` 与 `setup-java server-id: github`，无需新增步骤即可解析 SDK；`.github/workflows/online-build.yml` 已补 `permissions: packages: read`、env `LATTICE_PACKAGES_TOKEN: ${{ secrets.LATTICE_PACKAGES_TOKEN || github.token }}` 与 setup-java 的 `server-id/server-username/server-password`。部署 artifact 名/目录/unit 与 `deploy/online/deploy.sh` 不变。
- **配置**：`application.yml` 增加 `moss.portal.local-agent` 段，全部默认关闭/空占位（不含地址与密钥）：
  ```yaml
  local-agent:
    enabled: ${MOSS_PORTAL_LOCAL_AGENT_ENABLED:false}
    lattice:
      http-url: ${MOSS_LATTICE_HTTP_URL:}
      gateway-url: ${MOSS_LATTICE_GATEWAY_URL:}
      caller-token: ${MOSS_LATTICE_CALLER_TOKEN:}
      admin-token: ${MOSS_LATTICE_ADMIN_TOKEN:}
    connect-timeout: ${MOSS_PORTAL_LOCAL_AGENT_CONNECT_TIMEOUT:5s}
    request-timeout: ${MOSS_PORTAL_LOCAL_AGENT_REQUEST_TIMEOUT:10s}
    node-idle: ${MOSS_PORTAL_LOCAL_AGENT_NODE_IDLE:15m}
    node-reap-interval: ${MOSS_PORTAL_LOCAL_AGENT_NODE_REAP:1m}
    stream:
      revalidate-interval: ${MOSS_PORTAL_LOCAL_AGENT_STREAM_REVALIDATE:15s}
      heartbeat-interval: ${MOSS_PORTAL_LOCAL_AGENT_STREAM_HEARTBEAT:15s}
      timeout: ${MOSS_PORTAL_LOCAL_AGENT_STREAM_TIMEOUT:30m}
  ```
  `LocalAgentProperties.usable()` 校验：`enabled=true` 时四个必填值非空、URL 合法（http 非回环必须 https、ws 非回环必须 wss，无 userinfo/query/fragment；`http-url` 仅 scheme/host/port，不允许路径前缀，避免 admin 路径拼接丢前缀）、时间/TTL 为正；不满足时记录不含值的启用失败原因并禁用。`LocalAgentProperties.toString()` 对 token 脱敏；任何日志/异常/审计/响应不输出 `caller-token`/`admin-token`/节点 `token`。
- **私有部署/发布工作流**：实际 Lattice 地址与两类 token 只放在私有部署配置/仓库的 `portal.env`（staging 为 `instance.env`）与 Lattice 服务配置；`online-deploy.yml` 可选渲染 GitHub 变量/密钥 `PROD_LOCAL_AGENT_ENABLED`、`PROD_LATTICE_HTTP_URL`、`PROD_LATTICE_GATEWAY_URL`、`PROD_LATTICE_CALLER_TOKEN`、`PROD_LATTICE_ADMIN_TOKEN`（staging 对应 `STAGING_*`）到 `portal.env`/`instance.env` 的 `MOSS_PORTAL_LOCAL_AGENT_ENABLED`/`MOSS_LATTICE_*`（值为空则不写该行）。公开 `deploy/online/README.md`、`deploy/staging/README.md` 只补变量名/用途/占位说明，不写值与真实地址。

## 2. 数据模型

### 2.1 持久化数据（不新增）

| 数据 | 归属 | 本版改动 |
|---|---|---|
| Moss 用户/主会话/项目会话/任务/待办/通知/Host | 现有 Moss PG + 工作区 | 不变，不读写为本地 Agent 元数据 |
| Main Agent 实例/凭据、Project Agent 实例/凭据、`PEER` 边、命令/事件历史 | Lattice PG（`agent_instances`/`agent_credentials`/`agent_relations`/事件表） | Portal 仅经 admin API 确保 `main@` 实例/轮换凭据；只读关系/目录/事件；不写边 |
| Portal 审计 | 现有 `portal_events` 表（`core/adapters/postgres/.../JdbcPortalEventStore`） | 复用，无迁移；追加事件类型（C3 已批准），detail 只含安全原因码/agentId/operation/streamId |
| 本地项目/会话/待办/事件正文 | 本地 Project Agent（本地 PG/内存/文件） | 不复制、不落 Moss DB、不做 Portal 服务端缓存 |

- 不新增 Flyway 迁移；不新建 Portal 绑定表、可见性表、本地项目/会话镜像表或缓存表。
- 审计 detail 格式：`LOCAL_AGENT_INVOKED` = `agent=<agentId>;op=<operation>;result=OK|FAILED:<portalErrorCode>`；`LOCAL_AGENT_DENIED` = `agent=<sanitized agentId>;reason=<NO_EDGE|TARGET_NOT_PROJECT_AGENT|TARGET_REVOKED|WRITE_OPERATION|OPERATION_NOT_ALLOWED|EDGE_REVOKED>`；`LOCAL_AGENT_STREAM_SUBSCRIBED` = `agent=<agentId>;stream=<streamId>`。agentId/streamId 先按白名单正则校验并截断，控制字符替换；不含凭据、正文、参数、token。

### 2.2 进程内易失状态（不持久化）

| 结构 | 键/内容 | 生命周期 |
|---|---|---|
| `MainAgentNodeManager` map | `principalId -> NodeEntry {principalId, node, credentialToken(私有不暴露), lastUsed, inFlight, builtAt, lastStopAt, cooldownUntil}` | 按需创建；空闲 TTL（默认 15m）且无在途调用回收；`@PreDestroy` 全部关闭清空；不含项目/会话/待办/事件元数据 |
| `LocalAgentSseService` 在途订阅 | 每个浏览器 SSE 一个 `SseEmitter`、上游 `LocalAgentStream`、心跳/复检调度句柄（`StreamSession` 含关闭/单飞复检/单飞心跳标记） | 打开到关闭/断开/超时（默认 30m）；关闭即释放 |
| 浏览器 `localAgent` store | 当前 agents/projects/选中项/已加载会话页/事件与流状态 | 页面内存；不写 localStorage/sessionStorage，刷新即重取；离开页面/会话释放 SSE |

### 2.3 视图映射（只暴露界面所需字段）

| 远端视图（v44 §4.1） | Portal BFF DTO | 丢弃/不返回 |
|---|---|---|
| `ProjectView` | `ProjectDto {projectId,title,description,archived,createdAt,updatedAt,archivedAt}` | `instructions`、`relativePath`、`nodeId`；列表行只取 `projectId,title,archived,updatedAt` + agent 信息 |
| `SessionView` | `SessionDto {sessionId,projectId,role,status,title,running,lastActiveAt,lastTurn}`；`lastTurn` 只投影 `{turnId,status,finalTextPreview,error,endedAt}` | `parentSessionId`、`subagentLabel`、`nodeId`、`resumable`、`unread`、`lastEventSequence`、`lastReadSequence` 等 |
| `TodoView` | `TodoDto {todoId,projectId,sessionId,state,title,body,createdAt}` | `producer/kind/payload/actions/dedupeKey/expiresAt/updatedAt/resolvedAt/resolvedBy/assignmentId` |
| Agent 资料 | `AgentSummary {agentId,agentName,status}`；`status∈{CONNECTED,OFFLINE,UNAVAILABLE}` | 不返回 `displayName/description/instructions/health 原始值/凭据/地址`；`agentId` 仅作不透明请求键存在，界面不显示 |
| Lattice `AgentEvent` | `{eventId,streamId,sequence,type,occurredAt,payload}`，`payload` 按事件类型白名单 | 不透传未知类型原始 payload、token、绝对路径；已知类型字段见 §1.4 |

## 3. 接口

> 以下 BFF 路径/字段/错误码为**权威接口形状**；实现如发现需改形状必须回写本节。`/portal/local-agents/api` 全部为同源 GET（SSE 也是 GET），无写/登记/绑定/凭据端点；响应 JSON 字段 camelCase，时间 ISO-8601；JSON 响应 `Cache-Control: no-store`。

### 3.1 浏览器 BFF 接口

| # | 方法与路径 | 入参 | 成功响应 | 失败/说明 |
|---|---|---|---|---|
| 1 | `GET /portal/local-agents/api/projects` | 无 | `{"enabled":bool,"agents":[{"agentId","agentName","status"}],"projects":[{"agentId","agentName","projectId","title","archived","updatedAt"}]}` | 功能关闭/配置不可用：200 `{"enabled":false,"agents":[],"projects":[]}`（不报错）；关系/全局目录失败：503 `E_LOCAL_AGENT_UNAVAILABLE`；单个在线 Agent 的 `project.list` 失败：该 agent `status=UNAVAILABLE` 且无其 projects，其余不受影响；离线 agent `status=OFFLINE`；`relations` 首次 404 时自动 `ensureInstance` 后重试一次，仍 404 按不可用降级 |
| 2 | `GET /portal/local-agents/api/agents/{agentId}` | 无 | `{"agentId","agentName","status","capabilities":{"available":bool,"items":["project","session","todo"]}}` | 无有效边/非项目 Agent/已撤销：403 `E_LOCAL_AGENT_FORBIDDEN`（不返回名称）；离线：200 `status=OFFLINE, capabilities.available=false`；在线 help 失败：200 `status=CONNECTED, capabilities.available=false`（前端显示 `能力信息暂不可用`+重试）；`items` 按 help 中 5 个只读 operation 映射（`project.*→project`、`session.*→session`、`todo.list→todo`，固定顺序） |
| 3 | `GET /portal/local-agents/api/agents/{agentId}/projects/{projectId}` | 无 | `{"agent":{"agentId","agentName","status"},"project":ProjectDto}` | 无有效边 403；离线/不可用 503 `E_LOCAL_AGENT_OFFLINE`/`E_LOCAL_AGENT_UNAVAILABLE`，错误体额外含 `agent` 摘要（仅已知可见时）；不存在 404 `E_LOCAL_AGENT_NOT_FOUND` |
| 4 | `GET /portal/local-agents/api/agents/{agentId}/projects/{projectId}/sessions` | `cursor?`, `limit?`（默认 20，1..100） | `{"items":[SessionDto],"nextCursor":string|null}` | 校验失败 400 `E_LOCAL_AGENT_VALIDATION`；项目不存在 404；离线/不可用/无权同上 |
| 5 | `GET /portal/local-agents/api/agents/{agentId}/projects/{projectId}/todos` | `state?`（`OPEN` 默认 或 `all`）, `cursor?`, `limit?` | `{"items":[TodoDto],"nextCursor":string|null}` | `state` 仅 `OPEN`/`all`（映射 Project Agent `state=OPEN`/`all`）；其它 400；其余同上 |
| 6 | `GET /portal/local-agents/api/agents/{agentId}/sessions/{sessionId}` | 无 | `{"agent":{"agentId","agentName","status"},"session":SessionDto}` | 不存在 404；无权/离线/不可用同上（离线/不可用错误体含 `agent` 摘要） |
| 7 | `GET /portal/local-agents/api/agents/{agentId}/streams/{streamId}/events` | `streamId=session:<sessionId>`，`sinceSeq?` 非负，请求头 `Last-Event-ID?` | `text/event-stream`：初始注释/`event: event`（id=sequence，data=归一化事件 JSON）/`event: portal-error`（data=`{"code","retryable"}`）/`:keepalive` | 未登录 401 JSON；无效 streamId/序号 400；无有效边/非项目 Agent/撤销 403；离线 503 `E_LOCAL_AGENT_OFFLINE`；不可用 503 `E_LOCAL_AGENT_UNAVAILABLE`；这些预检失败在建立流前返回 JSON 错误，不返回 200 SSE |

统一错误体：`{"error":{"code":"E_LOCAL_AGENT_*","message":"...","retryable":bool}}`；错误码与 HTTP：`E_LOCAL_AGENT_DISABLED`(503，非列表接口)、`E_LOCAL_AGENT_UNAVAILABLE`(503, retryable=true)、`E_LOCAL_AGENT_OFFLINE`(503, retryable=true)、`E_LOCAL_AGENT_FORBIDDEN`(403，含跨源非 GET)、`E_LOCAL_AGENT_WRITE_FORBIDDEN`(403)、`E_LOCAL_AGENT_NOT_FOUND`(404)、`E_LOCAL_AGENT_METHOD_NOT_ALLOWED`(405，同源非 GET)、`E_LOCAL_AGENT_VALIDATION`(400)、`E_LOCAL_AGENT_ERROR`/`E_LOCAL_AGENT_PROTOCOL`(502)、`E_LOCAL_AGENT_INTERNAL`(500，`LocalAgentExceptionHandler` 通用兜底映射未预期异常，不返回堆栈/内部字段；若响应已提交或 Content-Type 为 `text/event-stream`（如 SSE 异步派发阶段客户端断开），通用兜底不再写入 JSON 而返回空处理，避免触发 `HttpMessageNotWritableException` 日志噪声)。未登录由 `MossAuthenticationEntryPoint` 返回 401；非 GET 先由 CSRF 拒绝（无 token → 403），带 CSRF 时由控制器校验 Origin 后返回 JSON 403/405。

### 3.2 BFF 对 Lattice/Project Agent 的调用

| 用途 | 调用（既有 SDK/HTTP） | 鉴权/校验 |
|---|---|---|
| 确保 Main Agent 实例 | `POST {httpUrl}/api/v1/admin/instances`（body：agentId/agentType/runtimeRef/displayName/description/instructions/protocolVersion/catalogVersion/listed=false）；2xx 校验返回 `agentId/agentType/revokedAt`；409 后 `describe` 核对 | `X-Admin-Token`；仅 `main@<principalId>` |
| 轮换节点凭据 | `POST {httpUrl}/api/v1/admin/instances/{agentId}/credentials/rotate`（body `{}`） | `X-Admin-Token`；响应 token 只存内存 |
| 读关系/目录/能力 | `LatticeClient.relations(agentId, RelationType.PEER)`、`describe(agentId)`、`help(agentId)` | caller token；按当前 Main Agent 与边过滤；`help` 结果仅映射只读能力 |
| 只读命令 | `LatticeNode.invoke(agentId, operation, args, CommandOptions(deadlineAt=now+requestTimeout))`（`project.list/project.get/session.list/session.get/todo.list`） | 当前用户 Main Agent 节点 WSS；服务端注入 `sourceRef=main@<principalId>`；Portal 每次先边校验 + 白名单 |
| 事件流 | `LatticeClient.streamEvents(agentId, streamId, cursor, listener)` 包装为 `LocalAgentStream`（最大游标统一传入） | caller token 只服务端；订阅前与生命周期内按当前 Main Agent 边/目标校验 |

### 3.3 与现有代码/配置的接点（不悬空）

| 位置 | 现有符号/文件 | 本版用法 |
|---|---|---|
| 当前 Principal | `MossOidcUser.identity().principal()`（`services/portal/.../security/MossOidcUser.java`） | 每个 BFF/SSE 请求派生 `principal.tenantId()/principalId()`；不读请求体中的身份 |
| Main Agent ID | `AgentCatalogService.mainAgentId(String)`（`core/application/.../AgentCatalogService.java`） | `MainAgentProfileFactory` 复用生成 `main@<principalId>` |
| 审计 | `PortalAuditService.record(tenantId, principalId, provider, subject, PortalEventType, detail)`（`core/application/.../audit/PortalAuditService.java`） | `LocalAgentAudit` 复用；provider `grandtheory`、subject null；新增 3 个枚举值（C3 已批准） |
| 认证入口 | `MossAuthenticationEntryPoint.wantsJson` | 增加 `/portal/local-agents/api/` 前缀返回 401 JSON |
| 路由保留 | `WorkbenchForwardController.isMossPath`（已有 `/portal`） | 无需修改；BFF 不被转入 `/workbench` |
| 路由兜底 | `PortalController.portalFallback` `/portal/**` | 精确 controller 映射优先；未知 BFF GET 子路径由 `LocalAgentApiController` 的 GET fallback 返回 JSON 404；非 GET 由同控制器的非 GET fallback 校验 Origin 后返回 JSON 403（缺失/跨源）或 405（同源，`Allow: GET`），不会被 `/portal/**` 的 `portalFallback` 重定向成 302 |
| 配置绑定 | `MossRuntimeConfig` `@EnableConfigurationProperties` 模式（`services/portal/.../config/MossRuntimeConfig.java`） | 新增 `LocalAgentRuntimeConfig` 绑定 `LocalAgentProperties`；不复用 `MossPortalProperties` 的巨大 record 以免影响既有测试 |
| 生命周期/回收 | `HostManager` 的 `reaper`/`@PreDestroy`（`services/portal/.../host/HostManager.java`） | `MainAgentNodeManager` 采用同模式守护线程与关闭顺序 |
| 工作台槽/样式 | `web/src/moss-workbench-client/client.js`：`TASK_PANEL`、`ATTENTION_PANEL`、`WorkbenchSidebar`、`TaskDetailPage`、`createStore`、`apply`、`ctx.slots.inject('main', ...)`、`ctx.layout.selectPanel`、`meta().stylesheets` | 新增本地 panel key 与 `LocalProjectPage`/`LocalSessionPage`；侧栏融合本地行；样式追加到同一 stylesheet 字符串 |

### 3.4 配置键

见 §1.6。`enabled` 缺省 false；四项凭据/地址缺任一即 fail-closed 禁用。`LocalAgentProperties` 不进入响应/健康详情；`MOSS_LATTICE_*` 只在私有 `portal.env`（staging 为 `instance.env`）/Lattice `application.properties` 配置，公开仓默认值为空。

## 4. 分期

| 期 | 交付 | 验收/测试切片 |
|---|---|---|
| P1 · Portal Lattice 基础 | `services/portal/pom.xml` 引入 SDK 1.2.0；`LocalAgentProperties`、`LocalAgentAdminClient`、`MainAgentProfileFactory`、`LocalAgentCaller`/`SdkLocalAgentCaller`、`MainAgentNode`/`SdkMainAgentNode`/`MainAgentNodeManager`、`LocalAgentException`/错误码映射与配置校验 | T1：两 Principal 独立节点/凭据、admin 确保/轮换、凭据不落盘/不泄漏、未配置/坏配置/停 Lattice 降级；假 admin/caller/节点端口单测 + 真实 SDK WS 本地测试 |
| P2 · 鉴权/只读调用/SSE/BFF | `LocalAgentAuthorizer`、`ReadOnlyOperationService`（白名单+解包+错误映射）、`LocalAgentService`/DTO 投影、`LocalAgentAudit`、`LocalAgentApiController`、`LocalAgentExceptionHandler`、`LocalAgentSseService`/`LocalAgentEventNormalizer`、`MossAuthenticationEntryPoint` 与安全配置接点、CI online-build 凭据与 README | T2 边隔离/过滤/撤销/无缓存；T3 只读调用/`sourceRef`/写拒绝/跨用户/降级；T4 SSE 鉴权/续传/复检/断开；T6 凭据扫描/审计/CSRF/边界；T7 降级回归 |
| P3 · 工作台只读融合 | `web/src/moss-workbench-client/client.js` 本地 store/侧栏混排/占位行/项目与会话页/SSE 客户端/v38 样式变量与设备图标；`web/test/moss-local-agent-workbench.test.mjs` + 既有工作台测试回归 | T5：项目列表融合与排序、本地行无操作/无右键、项目/会话详情只读、待办筛选与加载更多、离线占位/不展示旧数据、事件流/重连/关闭、窄屏、既有服务器流程回归 |
| P4 · 文档与收口 | 更新 `docs/architecture/overview.md`、`code-map.md`、`agent-collaboration/ROADMAP.md`、`README.md`、`docs/README.md`、`services/portal/README.md` 指针；ADR 0051 状态；`.dev-sop` 仅提议；真实 Lattice + PostgreSQL + Project Agent 本地 E2E（T1/T2/T3/T4）与 C4 审计 | T7 文档检查 `check_docs.py`/`next_number.py`；T8 两轮 `code-audit`、PR 五节、CI 绿 |

每期均可独立构建：P1/P2 不改前端行为（功能默认关闭时既有工作台零变化）；P3 只在 BFF 已就绪后启用侧栏本地数据；P4 只补文档/验证/审计。

## 5. 开放问题

1. **Q1（已确认，2026-12-27）**：C3 允许在 `core/application/src/main/java/io/github/grandtheory/moss/application/audit/PortalEventType.java` 追加 `LOCAL_AGENT_INVOKED`、`LOCAL_AGENT_DENIED`、`LOCAL_AGENT_STREAM_SUBSCRIBED` 三个枚举值，用于 A6 的只读调用/SSE/拒绝审计。只加枚举名，`portal_events.event` 已是字符串列，无 Flyway 迁移、无接口变化；`core` 是唯一共享内核，Portal 不另建审计旁路/表。
2. **Q2（已确认，2026-12-27）**：`GET /agents/{agentId}` 的只读能力（`能力：项目 · 会话 · 待办`）通过服务端 caller token 调 Lattice `help` 获取，按 5 个只读 operation 映射；Project Agent 的 `SourceRefPolicy` 对未列入 allowlist 的 caller token 默认给 5 个只读查询。若某部署把 `defaultOperations` 置空，caller token 看不到只读 operation，界面将如实显示 `无可用只读操作`。C3 确认**保持 Project Agent 契约与默认 5 只读不变**，部署说明提示运维不要把 `defaultOperations` 置空；不为此改 Project Agent 或让 Portal 伪造能力。
3. **Q3（已确认，2026-12-27）**：C3 接受单活假设的失败降级——同一 `main@<principalId>` 被第二个 Portal 实例连接时（4409 SUPERSEDED），节点最多用同一 token 重建一次，失败进入 30 秒冷却并保留 entry 以便冷却后重试；不做跨实例选主/分布式锁，多副本高可用不在本版。
