# v47 · Portal 按 Principal 托管 Main Agent 节点与本地 Project Agent 只读接入 · 测试方案

> 状态：**2026-12-27 第 4 关测试方案（C3 已确认）；实现后结果见文末“结果”（未执行项如实标注）**。
> 输入：[需求与验收 A1–A8](prd.md)、[技术设计](technical-design.md)、[界面权威 v3](interface.md)、[ADR 0051](../../decisions/0051-portal-main-agent-nodes-and-local-project-agent-readonly.md)。
> 本文件的“结果”节按实际运行如实填写；未执行不写成通过。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 | T1 |
| A2 | T2 |
| A3 | T3 |
| A4 | T4 |
| A5 | T5 |
| A6 | T6 |
| A7 | T7 |
| A8 | T8 |

## 用例

### T1 · 每 Principal 一个 Main Agent 节点、独立凭据与 fail-closed（A1）

- 前置：
  - 本地已有 `services/portal` 新 `localagent` 代码与依赖 `cn.grandtheory:lattice-sdk:1.2.0`；`core` 制品已 install。
  - 测试替身/环境：`LocalAgentTestSupport.FakeAdminServer` 用 JDK `HttpServer` 假 Lattice admin（`LocalAgentAdminClient` 由真实实现直连该 HTTP 服务）；`MainAgentNodeManagerTest` 用真实 `LocalAgentAdminClient` + 假 `LocalAgentCaller`/`FakeNodeFactory`（`FakeNode`）；`SdkMainAgentNodeRealWebSocketTest` 用本地 `RawWsServer` 验证真实 SDK `LatticeNode` 握手；`LocalAgentReadOnlyFlowTest`/`LocalAgentSseTest` 使用模拟 `MossOidcUser`（alice=`p_alice`、bob=`p_bob`），`LocalAgentSecurityTest` 使用独立测试 sub（`prn_v47_disabled`/`prn_v47_csrf`）。
  - 真实 Lattice 子用例（T1.6）需要本地 PostgreSQL 16 与 Lattice server jar（见“环境与数据”）。
- 步骤与期望：
  1. **T1.1 两用户独立节点/凭据**：`MainAgentNodeManager.acquire("p_alice")` 与 `acquire("p_bob")` 在 admin 假服务/本地 WS 记录中分别请求创建 `main@p_alice`、`main@p_bob` 且 `agentType=moss.main-agent`、`listed=false`；分别调用 `POST .../credentials/rotate` 获得不同 token；两个 `MainAgentNode` 实例/连接不同（`acquire` 返回不同 lease.node 身份或两次 `LatticeNode.builder()` 断言）；各自 `LatticeNode` 完成 `hello`/`hello.ack`（真实 SDK WS 测试使用本地 RawWsServer 验握手帧含 `agentId=main@p_alice`/`agentType=moss.main-agent`、凭据只在 Authorization 握手头出现、hello 帧不含 token）。
  2. **T1.2 admin 确保与 409 复用**：假 admin 首次 `POST /api/v1/admin/instances` 返回 200 descriptor；第二次同用户（空闲回收后重建）`POST` 返回 409，`LocalAgentCaller.describe` 返回活跃同类型实例后继续轮换，不重复注册；若已有实例 `revokedAt!=null` 或 `agentType` 不符，返回 `E_LOCAL_AGENT_UNAVAILABLE` 且不调用 rotate。
  3. **T1.3 凭据只在进程内存**：捕获 `System.out/err`、SLF4J 日志、`portal_events` 审计、BFF 响应体、健康端点与打包前端资源，断言不包含测试 token 字面值（admin token、caller token、节点 token 各用唯一随机串）；假 admin 收到的请求头含 admin token，但审计/日志不含；`LocalAgentProperties.toString()` 不打印两个配置 token；idle 回收/关闭后 entry 的 token 清空。
  4. **T1.4 未配置/坏配置 fail-closed**：`enabled=false`；`enabled=true` 但缺 `http-url`/`gateway-url`/`caller-token`/`admin-token` 任一；非回环 `http://`/`ws://`；非正超时。分别启动 `LocalAgentRuntimeConfig`/调用 BFF：不抛启动异常；`GET /projects` 返回 200 `{enabled:false,agents:[],projects:[]}`（非列表接口如项目详情返回 503 `E_LOCAL_AGENT_DISABLED`）；既有 Portal 登录/Host/通知测试不回归。
  5. **T1.5 停 Lattice/建立超时/致命重建**：假 admin/WS 拒绝连接或握手超时：BFF 返回 503 `E_LOCAL_AGENT_UNAVAILABLE`，既有 Moss 接口正常；节点 `STOPPED` 后下一次 `acquire` 触发一次新 rotate + 新节点；30 秒内再次 `STOPPED` 进入冷却返回 `E_LOCAL_AGENT_UNAVAILABLE`；STOPPED 后 admin 失败或工厂创建失败进入 30 秒冷却且不重复 register/rotate；空闲 TTL 后 reaper 关闭节点（跳过冷却中的 entry）并移除 entry，再 acquire 触发重新 ensure/rotate。
  6. **T1.6 真实 Lattice 冒烟**（见环境）：alice/bob 分别触发 Portal 建立 Main 节点；Lattice 管理查询/日志显示两个独立实例与连接（不同 `agentId`、不同 connection/epoch），不存在共享的 `moss-portal` 节点；停 Lattice 后浏览器功能降级且 Moss 登录/主会话可用。
- 通过判据：以上期望全部可观察断言通过；若 T1.6 环境不可用，T1.6 标记“未执行”，不阻塞其余已执行子用例但最终 A1 不宣称完整通过（按结果如实记录）。

### T2 · 关系边发现按 Principal 隔离且无交互（A2）

- 前置：
  - 假/真实 Lattice caller 返回 `agent_relations` 风格的 `AgentRelation` 列表；`ProjectAgent` 目标 descriptors（alice 本地 `local-agent-alice`、bob 本地 `local-agent-bob`、非 Project Agent `other-agent`、已撤销 `revoked-agent`）。
  - `LocalAgentReadOnlyFlowTest`（直接调用 `LocalAgentService`/`ReadOnlyOperationService`）+ `LocalAgentSseTest`（MockMvc）；alice/bob 两个 `MossOidcUser`。
- 步骤与期望：
  1. 给 `main@p_alice` 插 `ACTIVE` `PEER` 边到 `local-agent-alice`，`main@p_bob` 到 `local-agent-bob`。alice 请求 `GET /portal/local-agents/api/projects`：仅返回 `local-agent-alice` 与其 `project.list` 项目；不含 bob 的 agent/项目；bob 同理。验证 Portal 只以 `relations("main@p_alice", PEER)` 查询，未查询 bob 的 main。
  2. **直接撤销边（无交互）**：把 alice 的边置 `REVOKED`/`SUSPENDED` 或返回空，下一次请求立即不返回 alice 的本地 agent/项目；不依赖 Portal 写接口/缓存；重新插入 `ACTIVE` 边后下一次请求重新出现（无重启/无绑定操作）。
  3. **过滤非 Project Agent 与撤销目标**：`ACTIVE` `PEER` 边连到 `agentType="other"` 或 `revokedAt!=null` 或 `describe` 404 的目标：不出现在 `agents`/`projects`；直接请求该 agentId 的详情/会话/todo 返回 403 `E_LOCAL_AGENT_FORBIDDEN` 并写 `LOCAL_AGENT_DENIED` 审计（principal=alice，reason=`TARGET_NOT_PROJECT_AGENT`/`TARGET_REVOKED`）。
  4. **无有效边/跨 Principal 直接请求**：alice 请求 `local-agent-bob`（bob 的边存在但不在 alice Main Agent 下）→ 403 `E_LOCAL_AGENT_FORBIDDEN`（body 不出现 bob 名称/项目/凭据），审计 principal=alice reason=`NO_EDGE`；未调用任何 `project.*` 或节点 invoke。
  5. **无 Portal 绑定/登记 API/无迁移**：检查 `services/portal/src/main/java` 无登记/绑定/解除绑定/发凭据 Controller/映射（只有 `/portal/local-agents/api/projects` 等只读 GET）；`git diff` 无新增 Flyway 迁移（`core/adapters/postgres/src/main/resources/db/migration` 无新增文件）；搜索 Portal/Moss PG schema 无本地项目/会话表或镜像写入（`TaskStore`/`SessionStore` 调用路径不经过 localagent）。
  6. **离线/不可用占位与无缓存**：目标 descriptor health=`OFFLINE` → `agents` 含 `{agentName,status:"OFFLINE"}`、无该项目；`project.list` 失败 → `status="UNAVAILABLE"`、无项目，其他在线 agent 项目仍返回。随后把目标恢复在线，同一 Portal 进程不做 last-known：恢复前请求无旧项目，恢复后重新调用 `project.list` 才出现项目；模拟 `project.get` 在已打开详情后失败/离线：BFF 返回 503 且不返回旧项目/会话/待办；检查 Portal 进程内存无项目/会话元数据缓存字段（代码审查+测试多次请求均调用 caller/invoke 计数增加）。
  7. **Lattice 全局不可用**：caller `relations` 抛 `LatticeException(E_UNAVAILABLE)` → `GET /projects` 返回 503 `E_LOCAL_AGENT_UNAVAILABLE`（不返回旧列表/占位）；浏览器测例覆盖侧栏错误态（见 T5）。
- 通过判据：隔离、即时撤销、过滤、跨用户拒绝、无写 API/无迁移/无缓存、离线占位断言全部通过。

### T3 · 只读调用以当前用户 Main Agent 节点身份、鉴权复用 Moss、写拒绝与降级（A3）

- 前置：
  - `LocalAgentTestSupport.FakeNode` 记录 `invoke(targetAgentId, operation, args, options)` 并返回 Project Agent 信封（成功 `{accepted:true,result:<payload>}` / 失败 `{accepted:false,error:{code,message,retryable}}`）；`SdkMainAgentNodeRealWebSocketTest` 用本地 `RawWsServer` 验证真实 SDK `LatticeNode` 握手（hello/hello.ack 与 Authorization 凭据），实际 `command.request` 帧由真实 Lattice 集成（T3.8）验证。
  - Project Agent `SourceRefPolicy` 测试配置：`allowedSourceRefs=main@p_alice`（或 owner）、`defaultOperations` 默认 5 只读（复用 `services/project-agent` 测试代码/真实 jar）。
  - alice/bob 各自 `MossOidcUser`；边：`main@p_alice ↔ local-agent-alice`、`main@p_bob ↔ local-agent-bob`。
- 步骤与期望：
  1. **5 个只读 operation 映射成功**：alice 经 BFF 分别获得 `project.list`（`GET /projects`）、`project.get`（项目详情）、`session.list`（会话列表）、`session.get`（会话详情）、`todo.list`（待办 OPEN 与 all）；fake node 断言 `targetAgentId=local-agent-alice`、operation 正确、args 符合最小 schema（无多余字段）；BFF 返回投影 DTO（不含 `instructions`/`relativePath`/`nodeId`/payload/actions 等）；bob 只成功访问 `local-agent-bob`。
  2. **真实来源 `sourceRef`**：用真实 Lattice + 假/真实 Project Agent（或本地 RawWsServer 真实 SDK 节点）观察 Project Agent 收到命令帧顶层 `sourceRef=main@p_alice`/`sourceAgentId=main@p_alice`（bob 为 `main@p_bob`）；Project Agent 仅按 `SourceRefPolicy` allowlist 校验，无第二套登录/无用户 token 转发（断言命令 headers/args 无用户 access token/Cookie，BFF 不把 Moss token 传给节点）。
  3. **写操作 Portal 拒绝**：调用 `ReadOnlyOperationService.invokeReadOnly("t_default","p_alice","local-agent-alice","project.create",args)` 及其余 7 个写 operation（共 8 个写 operation）+ `session.events.subscribe` 各一次（共 9 项）：全部抛 403 `E_LOCAL_AGENT_WRITE_FORBIDDEN`；fake node invoke 计数 0、caller relations/describe 计数 0（白名单先于一切 Lattice 访问，配置禁用时也先拒绝写）；审计含 `LOCAL_AGENT_DENIED` reason=`WRITE_OPERATION`/`OPERATION_NOT_ALLOWED`、principal=`p_alice`。HTTP POST 到任意 `/portal/local-agents/api/**` 无 CSRF 被 403 拒绝；带 CSRF 但 Origin 跨源/缺失被 403 `E_LOCAL_AGENT_FORBIDDEN` 拒绝；同源 Origin + CSRF 返回 JSON 405（`E_LOCAL_AGENT_METHOD_NOT_ALLOWED`、`Allow: GET`），且无远程调用。
  4. **跨 Principal/无有效边**：bob 请求 alice 的 `local-agent-alice` 的项目/会话/todo → 403 `E_LOCAL_AGENT_FORBIDDEN`，fake node 对该调用计数 0，审计 principal=bob；撤销 alice 边后 alice 请求同一目标 → 403 + 审计。
  5. **目标 SourceRef 拒绝**：Project Agent 对 alice 返回 `E_FORBIDDEN`（模拟 allowlist 未包含）→ BFF 返回 403 `E_LOCAL_AGENT_FORBIDDEN`，审计失败结果；不把目标错误详情原样透传为其他数据。
  6. **离线/超时/业务错误按 Agent 降级**：目标 health ONLINE 但 invoke 超时/`E_UNAVAILABLE` → 503 `E_LOCAL_AGENT_UNAVAILABLE` 且同页其他 Agent 的侧栏项目仍成功；目标 `E_PROJECT_NOT_FOUND`/`E_SESSION_NOT_FOUND` → 404 `E_LOCAL_AGENT_NOT_FOUND`；`E_VALIDATION` → 400；`accepted!=true` 或缺内层 `result` → 502 `E_LOCAL_AGENT_PROTOCOL`。多 Agent 单点失败不影响其他 Agent 的聚合请求。
  7. **不写 Moss 数据**：测试前后查询 Moss 测试库（或 spy `TaskStore`/`SessionStore`/`AttentionStore`）：本地项目/会话/待办调用未产生 `tasks`/`sessions`/`attention_items` 写入；只有既有 Portal 审计写 `portal_events`。
  8. **真实 Lattice + Project Agent 集成（见环境）**：alice/bob 各只读成功；Project Agent 审计/日志显示来源为对应 `main@p_*`；bob 调 alice 的 Agent 被 Portal 拦截；停 Project Agent 返回离线/不可用状态且不影响 Moss；最终结果如实填写。
- 通过判据：1–7 自动化断言通过；8 真实环境执行则记录证据，未执行则如实标注。

### T4 · SSE 事件流按 Principal 授权、续传与终止（A4）

- 前置：
  - `LocalAgentSseTest` 直接测试 `LocalAgentSseService`（自定义短 `revalidateInterval`/`heartbeatInterval`/`timeout` 配置），假 `LocalAgentCaller` 返回可控 `LocalAgentStream`（`FakeStream`：`awaitTermination/errorCode/close`）与事件回调；MockMvc 验证预检 JSON 错误、初始 `:connected`、`portal-error` 与上游关闭。浏览器 SSE 客户端测试用 T5 的 fake EventSource。
  - 边与 Agent 同 T2/T3；上游事件流 ID 如 `session:s_alice`，事件序列 1..N。
- 步骤与期望：
  1. **授权订阅与转发**：alice 订阅 `local-agent-alice` 的 `session:s_alice`：预检通过，审计 `LOCAL_AGENT_STREAM_SUBSCRIBED`（principal=`p_alice`, agent/stream）；上游订阅打开，按 sequence 升序收到 `event: event`，`id=<sequence>`，JSON 含归一化字段（未知类型 payload 为空）；`todo.*`/`approval.*` 只投影安全字段；不包含原始 token/绝对路径/未知大 payload。
  2. **跨 Principal/无有效边/非项目目标**：bob 订阅 `local-agent-alice`、alice 订阅无有效边/非 Project Agent/撤销目标 → HTTP 403 `E_LOCAL_AGENT_FORBIDDEN`（JSON，不建立 SSE），上游 `streamEvents` 调用计数 0，审计 `LOCAL_AGENT_DENIED` principal=bob/alice reason 正确；未登录 401。
  3. **续传**：先以 `sinceSeq=0` 收 1,2,3；断开后分别以 `sinceSeq=2` 和 `Last-Event-ID: 2` 重连，只收到 3 之后（或 `>2`）事件，不重复/不倒序；两者同时给出取最大值（`sinceSeq=1` + `Last-Event-ID: 2` → 从 3 起）；非法非数字/负数 → 400 `E_LOCAL_AGENT_VALIDATION`；`streamId` 不符合 `session:<id>` → 400。
  4. **边撤销/目标不可见生命周期复检**：订阅建立后把边置 `REVOKED`；在 `revalidateInterval` 内 Portal 主动发送 `event: portal-error` `{code:"E_LOCAL_AGENT_FORBIDDEN",retryable:false}` 并关闭 emitter、关闭上游 `LocalAgentStream`；审计 `LOCAL_AGENT_DENIED` reason=`EDGE_REVOKED`；之后重连预检 403，不再连上游。
  5. **目标离线/不可用**：订阅建立后 descriptor 变 `OFFLINE` 或 `lifecycleCheck` 返回 `UNAVAILABLE` → `portal-error`（`E_LOCAL_AGENT_OFFLINE`/`E_LOCAL_AGENT_UNAVAILABLE`，`retryable:true`）+ 关闭上游；重连预检返回 503 `E_LOCAL_AGENT_OFFLINE`/`E_LOCAL_AGENT_UNAVAILABLE`，不建立 SSE。
  6. **上游断线**：上游流异常结束/`LocalAgentStream.errorCode()` 非空 → Portal 经 `mapUpstreamError` 映射后发 `portal-error`，`retryable` 取映射后 `LocalAgentErrorCode.retryable()`（`NOT_FOUND`/`FORBIDDEN`/`VALIDATION` 为 `false`，`UNAVAILABLE` 为 `true`）并 complete；关闭上游/清理任务；客户端断开（`SseEmitter` complete/error 或心跳写入失败模拟）→ 上游 `LocalAgentStream.close()` 被调用且心跳/复检任务取消，无泄漏。
  7. **超时清理**：把 `stream.timeout` 配短（如 2s）建立流，超时后 emitter 完成、上游关闭、任务取消；随后可重新订阅续传。
  8. **真实/假 Lattice SSE**：适配层测试应确认 `LatticeClient.streamEvents` 的 SSE `event/id/data` 解析与 Portal 转发一致、订阅实际关闭；未执行时如实标注（假 caller 已验证 Portal SSE 代理与关闭）。
- 通过判据：1–7 自动化断言通过；8 在适配层/真实环境可复现通过。

### T5 · 工作台本地项目只读融合与边界（A5）

- 前置：
  - `web/test/moss-local-agent-workbench.test.mjs`：复用 `moss-workbench-client.test.mjs` 的 `window.__ModuleLoader__` 加载方式与 fake React/DSH 上下文；注入假 `fetch` 响应与假 `EventSource`（可控 open/event/portal-error/error/close），构造 `WorkbenchSidebar`、`LocalProjectPage`、`LocalSessionPage` 渲染树/操作回调；同时跑既有 `web/test/moss-workbench-client.test.mjs`。
  - 后端 MockMvc 用例提供 alice/bob 不同响应；可选真实浏览器走查（按 interface-preview v3 场景）。
- 步骤与期望：
  1. **无独立入口/列表**：渲染工作台侧栏，`sidebar.panellist` 仅原有项（待处理/SkillMaster），不存在 `本地 Agent` 按钮/独立列表面板/分组标题；`LOCAL_PROJECT_PANEL`/`LOCAL_SESSION_PANEL` 仅在 `main` 槽注册。
  2. **项目列表融合与排序**：服务器项目 2 个 + 本地在线项目若干（不同 `updatedAt`、含 `archived=true`）；在 `全部` 项目树中本地项目插入服务器项目间（按设计算法：服务器顺序不变，本地按 updatedAt 倒序，缺时间靠后），本地行无 `+`/文件/`⋯` 按钮、无 `onContextMenu`，`title`/`aria-label` 为 `本地 Agent：{agentName} · 已连接 · 项目：{title}`；archived 行有 `已归档`；设备图标状态正确；活跃视图/搜索命中/归档筛选/扁平分组不含本地行。
  3. **点击导航**：点击本地项目 → `selectPanel('moss-local-project')`、项目行选中且展开，按需请求该 agent/project 的 sessions；再点击同项目行只折叠/展开、主页面仍为项目详情；点击本地会话 → `selectPanel('moss-local-session')`，项目保持展开；点击 `项目：{名}` 回项目详情；点击主会话/服务器项目调用现有打开逻辑并离开本地页面。
  4. **项目详情只读**：假 BFF 返回 ProjectDto/AgentInfo/sessions/todos：头部标题/`已归档`/`只读`/`刷新`、`更新于`、描述（空 `暂无说明`、长文本 3 行截断）、`本地 Agent` 信息块（`agentName · 状态`、`能力：项目 · 会话 · 待办`；help 失败 `能力信息暂不可用` + `重试`；无只读能力 `无可用只读操作`）、会话卡片（`最后处理`/`还没有处理记录`/状态）、待办卡片与 `待处理/全部` 切换重新请求（断言 state=OPEN/all）、`加载更多` 追加下一页并传 nextCursor；各区块 loading/空/错误/重试独立；无发送/取消/写按钮、无 `instructions`/`relativePath`/`nodeId` 文本。
  5. **会话详情与事件**：进入会话调用 `GET .../sessions/{id}` 并创建 `EventSource` 指向 `/portal/local-agents/api/agents/.../streams/session%3A.../events?sinceSeq=0`；36px 上下文栏文案/状态点/`只读`；`最近结果` 映射；事件按 sequence 升序追加、重复 sequence 去重；假 EventSource `open` 后显示 `实时`，无事件 `还没有事件。`；`portal-error retryable:false` 或未 open 的 error → `事件流暂不可用。` + `重试`；`portal-error retryable:true` 或已 open 的 error → `连接已断开，正在重试…` + 提示条，退避后用最后 sequence 重建 EventSource；点击重试重新建立；离开会话/切换项目/主会话/页面卸载时 `EventSource.close()` 被调用且清理定时器；事件文本纯文本不渲染 HTML。
  6. **离线/占位/无权/无旧数据**：BFF `agents` 含离线/不可用 Agent → 项目行/会话行不渲染，追加占位行 `{agentName} · 离线`/`· 不可用`（不可展开），点击进入对应状态页文案；已打开项目详情刷新收到 503 后清空旧会话/待办并显示状态页；边撤销（403）显示 `这个本地 Agent 不可用或不属于当前账号。` + `请返回列表刷新后重试。` 且不出现旧项目/agent 名称；`enabled:false`/空 agents 无本地行；侧栏加载中 `正在读取本地 Agent 项目…`、失败 `无法读取本地 Agent 项目。` + `重试` 且服务器项目保留。
  7. **凭据/直连/持久化边界**：检查客户端 fetch URL 全部以 `/portal/local-agents/api/` 开头（无绝对外部 URL、无 Lattice/Project Agent 地址）；无 `localStorage`/`sessionStorage` 写入本地项目/会话/凭据；响应/渲染中不出现 token/agentId 文本（opaque IDs 只在请求 URL/数据结构，不作为可见文案）；既有 `moss-workbench-client.test.mjs` 全绿（服务器项目操作、右键菜单、主会话、待处理、信封渲染不回归）；CSS 断言覆盖 v38 柔和状态色、36px 上下文栏与窄屏/触控规则。
  8. **关键画面走查**：按 interface-preview v3 打开本地项目/会话/离线占位/窄屏场景，对照 interface.md 文案/布局/颜色变量；保存截图/证据位置在测试结果中记录（不把用户数据/凭据截图入库）。
- 通过判据：DOM/交互/请求断言与既有前端测试全绿；后端接口与浏览器状态一致；如果未做真实浏览器走查，相关子项标记未执行而非通过。

### T6 · 安全、审计与契约边界（A6）

- 前置：
  - 自动化测试：`LocalAgentSecurityTest`（401 JSON/禁用空列表/CSRF/未知路由 JSON 404/无存储）、`LocalAgentReadOnlyFlowTest` 与 `LocalAgentSseTest`（审计断言）、`LocalAgentPropertiesTest`（凭据脱敏/非法配置 fail-closed）、`git diff` 检查；运行全部 Portal 既有安全测试。
- 步骤与期望：
  1. **凭据泄漏扫描**：在测试中注入唯一随机串作为 admin token、caller token、节点 token；运行 T1/T2/T3/T4 全部接口与失败路径，捕获日志（`ListAppender`）、审计（`portal_events`）、HTTP 响应（JSON/SSE/错误体）、`/actuator` 或健康输出、`services/portal` 打包静态资源与 `web/src` 构建；断言所有输出均不含这些字面值；同时静态扫描源码/配置模板确认公开仓无真实 token/地址（只允许空默认/env 占位）。
  2. **CSRF/同源/未登录**：未登录访问 BFF/SSE → 401 JSON（不 302 HTML，`wantsJson` 覆盖）；任意非 GET（POST/PUT/PATCH/DELETE）到 `/portal/local-agents/api/...` 无 CSRF token 被 Spring Security 拒绝（403）；带 CSRF 但缺失/跨源 Origin 被 403 `E_LOCAL_AGENT_FORBIDDEN` 拒绝；带 CSRF 且同源 Origin 的非 GET 到未知/已知 BFF 路径返回 JSON 405（`E_LOCAL_AGENT_METHOD_NOT_ALLOWED`、`Allow: GET`，不落到 `/portal/**` 302）；只有 GET 路由；不带用户 Moss cookie 无权限。
  3. **审计可归属**：校验 `portal_events` 行含 `tenant_id`/`principal_id`（alice/bob 各自）、`provider=grandtheory`、事件类型为 `LOCAL_AGENT_INVOKED`/`LOCAL_AGENT_DENIED`/`LOCAL_AGENT_STREAM_SUBSCRIBED`（Q1 已由 C3 确认允许追加）；detail 含 agent/operation/stream/原因码，不含 token/正文/参数/堆栈；覆盖只读成功、写拒绝、无有效边、跨 Principal、非 Project Agent、SSE 订阅/撤边拒绝。
  4. **契约/迁移未改**：`git diff origin/main -- services/project-agent/src/main/java services/project-agent/pom.xml` 为空（或仅不改契约的测试/无生产改动）；`git diff` 确认 `core/adapters/postgres/src/main/resources/db/migration` 无新增/修改，`services/agent-network` 不改；Lattice SDK 依赖版本固定 1.2.0；Q1 已批准，`core/application` 仅 `PortalEventType` 枚举增量；ArchUnit 测试（`core` 的 `ArchitectureTest`、portal 的 `PortalArchitectureTest`、project-agent 的 `ProjectAgentArchitectureTest`）通过且 `core` 不依赖 portal。
  5. **错误最小化**：BFF 错误体不包含远端堆栈、内部路径、token、admin URL；未知 `/portal/local-agents/api/**` 返回 JSON 404 而非 302/HTML；日志只记录稳定原因码/状态码。
- 通过判据：1–5 全部断言通过，审计事件覆盖 A6 要求的全部行为。

### T7 · 降级、兼容回归、构建与文档自洽（A7）

- 前置：
  - 本地可运行 Maven/Node 工具链；CI 配置已更新（online-build 凭据）；私有部署不接入真实环境（只测配置缺省/假服务）。
- 步骤与期望：
  1. **既有回归**：`mvn -B -ntp -f core/pom.xml verify`；`mvn -B -ntp -f core/pom.xml install -DskipTests`；`mvn -B -ntp -f services/portal/pom.xml verify`（含全部既有 Portal 测试与新增测试，surefire reports 无 skipped/failure/error）；`node --test web/test/*.test.mjs`（全部 web 测试）；`services/project-agent` 既有测试仍通过（不被本单元改动影响，可跑 `mvn -B -ntp -f services/project-agent/pom.xml verify`）。
  2. **降级场景**：`MOSS_PORTAL_LOCAL_AGENT_ENABLED=false` 时既有登录、Host 启动/代理、主会话、服务器项目会话、通知 API、页面渲染全正常；配置非法/缺 admin token/停 Lattice/假 Lattice 返回 503 时 BFF 返回明确降级且既有路由不受影响（可用 MockMvc/现有测试证明）。
  3. **构建产物/工作流**：`mvn -B -ntp -f services/portal/pom.xml clean package -DskipTests` 产出 `moss-portal-0.1.0-SNAPSHOT.jar`；jar 内包含 `lattice-sdk-1.2.0` 依赖（`jar tf` 查）且不含配置文件里的真实 token；`ci.yml`/`staging-build.yml`/`online-build.yml` YAML 语法/结构检查通过（`online-build.yml` 有 `packages: read`、`LATTICE_PACKAGES_TOKEN` 与 setup-java GitHub Packages 配置；`online-deploy.yml`/`staging-deploy.yml` 可选渲染 `MOSS_PORTAL_LOCAL_AGENT_ENABLED`/`MOSS_LATTICE_*`）；`deploy/online/test-render-nginx.sh`、`deploy/egress/test-render.sh` 既有测试通过（如改动触及）。
  4. **文档**：`python3 scripts/check_docs.py` 通过；`python3 scripts/next_number.py` 输出为下一有效号 `0052` 且 ADR 0051 存在；核对 `docs/architecture/overview.md`、`code-map.md`、`agent-collaboration/ROADMAP.md`、`README.md`、`docs/README.md`、`services/portal/README.md`、`deploy/{online,staging}/README.md` 已补 v47 指针/构建/配置说明；`.dev-sop/` 未被 agent 修改（仅提议）。
- 通过判据：全部命令实际运行并记录输出摘要；文档检查通过；未运行命令不得写通过。

### T8 · 评审收口（A8）

- 前置：
  - P1–P4 实现与 T1–T7 已完成/如实记录；PR 在分支 `feat/v47-portal-agent-onboarding` 上准备就绪。
- 步骤与期望：
  1. 运行 `skmr skill invoke lijinzhao/code-audit` 至少 2 轮（覆盖 diff 与验收映射），记录每轮结论；无 blocker/high 遗留（或修复后复审关闭）。
  2. PR 描述按仓库模板五节齐全（变更、验收/测试、风险/回滚、部署/配置、文档/ADR 链接），CI 全绿（含文档检查、web 测试、core/portal/project-agent 测试与构建）。
  3. 核对 `.dev-sop/` 无 agent 直接修改（若有建议只记录在 PR/消息中）；工作区/分支按所有者指示收口（本项在所有者确认合并后收口，不提前删除）。
- 通过判据：审计记录、CI 状态、PR 五节与工作区状态真实记录在结果节/PR 中；未满足项如实写未通过。

## 环境与数据

### 工具与构建

- JDK 25、Maven 3.9+、Node 24（`node --test`）、Python 3（文档检查）。
- 本地需能解析 GitHub Packages `cn.grandtheory:lattice-sdk:1.2.0`：在 `~/.m2/settings.xml` 配置 `id=github` 且具备 `read:packages` 的用户名/令牌（不写入仓库/命令历史）；CI 使用 `LATTICE_PACKAGES_TOKEN`（或 `github.token`）。离线环境可先 `mvn dependency:go-offline` 预热。
- 基础命令：
  ```bash
  mvn -B -ntp -f core/pom.xml install -DskipTests
  mvn -B -ntp -f services/portal/pom.xml verify
  mvn -B -ntp -f services/project-agent/pom.xml verify
  node --test web/test/*.test.mjs
  python3 scripts/check_docs.py
  python3 scripts/next_number.py
  ```
- 若 PostgreSQL/Testcontainers 需要 Docker：本机使用 Colima 时给 Docker 配宿主代理并设置 `DOCKER_HOST` 与 `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE`（仅本地开发提示，不写入仓库配置）。

### 测试数据与替身

- **Portal 自动化测试**：`MockMvc`/直接服务调用 + 假 `LocalAgentCaller`（`LocalAgentTestSupport.FakeCaller`）/假 `MainAgentNode`（`FakeNode`）/假节点工厂（`FakeNodeFactory`）；`LocalAgentTestSupport.FakeAdminServer` 用 `com.sun.net.httpserver.HttpServer` 在回环随机端口提供 `/api/v1/admin/instances` 与 `/credentials/rotate`，由真实 `LocalAgentAdminClient`/`MainAgentNodeManager` 调用；`SdkMainAgentNodeRealWebSocketTest` 使用本地 `RawWsServer`（本地回环 WebSocket，验证真实 `LatticeNode` 握手 Authorization/Bearer 与 hello/hello.ack，不发真实凭据到外部）。
- **前端测试**：`web/test/moss-local-agent-workbench.test.mjs` 使用现有 `loadClient` 模式（`window.__ModuleLoader__` + fake React/hooks/DSH context + fake `fetch` 路由表 + fake `EventSource` 记录实例与事件方法）；数据用固定 JSON fixtures（两 Agent、alice/bob、在线/离线/不可用、含归档项目、分页 cursor、各类事件），不连接真实网络、不写浏览器存储。
- **真实 Lattice + PostgreSQL + Project Agent 手工/脚本 E2E（T1.6/T3.8/T4.8，执行后记录证据）**：
  1. 准备 PostgreSQL 16 独立测试库/schema（不要用生产库）；设 `LATTICE_DB_URL`/`LATTICE_DB_USER`/`LATTICE_DB_PASSWORD`/`LATTICE_DB_SCHEMA=agent_network_e2e`、`LATTICE_ADMIN_TOKEN=<随机>`、`SPRING_APPLICATION_JSON='{"lattice":{"caller-tokens":{"<随机caller-token>":"portal"}}}'`，端口用回环高端口；启动本地 `<lattice-repo>/server/target/lattice-server-0.1.0-SNAPSHOT.jar`（或按该仓 README 构建/启动；不改 Lattice 仓）。
  2. 注册测试 Project Agent 实例 + 发凭据（可用 Lattice admin API 或真实 `services/project-agent` jar 配临时目录/临时 PG 与 fake DSH；`SourceRefPolicy.allowedSourceRefs` 设 `main@p_alice`/`main@p_bob`，`defaultOperations` 保持默认 5 只读）；启动本地 Project Agent 连接 `ws://127.0.0.1:<port>/ws/agent-gateway`。
  3. 用 admin API 注册 `local-agent-alice`/`local-agent-bob`（`agentType=moss.project-agent`）并通过测试数据库插入 `PEER` 边：`main@p_alice ↔ local-agent-alice`、`main@p_bob ↔ local-agent-bob`（`status=ACTIVE`）；撤销边由更新/删除测试行模拟，测试结束清理该 schema/临时数据。
  4. 启动 Portal 测试实例（本地回环，`MOSS_PORTAL_LOCAL_AGENT_ENABLED=true`、上述 URL/三 token 配好，`MOSS_PORTAL_HOST_*` 用临时目录/假 DSH 或仅走 BFF Mock 登录测试；若走真实浏览器 OIDC 需测试 OIDC 配置，不把真实账号/密钥写进仓库）；用 MockMvc/本地测试客户端携带模拟 alice/bob 登录态或测试身份令牌调用 BFF。记录实际输出摘要（不记录 token）。
  5. 清理：停止测试进程，删除临时 schema/卷/临时 DSH 目录，确认没有残留临时 token/端口占用。
- **浏览器走查（可选但 A5 关键画面推荐）**：本地静态打开或经 Portal/开发服务器加载工作台客户端与 `interface-preview.html` 场景；截图仅保存在临时验证目录，不提交含个人数据/凭据的截图。

## 结果

> 记录时间：2026-12-27（第 5 轮 code-audit 及预发联调修复后）。以下只写实际运行结果；未执行/未覆盖子项不写成通过。

| 用例 | 结果 | 证据/备注 |
|---|---|---|
| T1 | **部分通过**：自动化通过；T1.3 全路径/日志/健康/静态资源凭据扫描与 T1.6 真实 Lattice 冒烟未执行 | `LocalAgentPropertiesTest` 7/7（默认关闭、必填/URL/回环严格校验、http-url 路径前缀拒绝、非法超时 fail-closed、`toString` 脱敏）、`MainAgentNodeManagerTest` 12/12（两 Principal 独立节点/凭据、409 复用与 revoked fail-closed、STOPPED 重试复用凭据/冷却、建节点超时与 STOPPED 后二次超时冷却且不重复轮换、STOPPED 后 admin 失败/工厂创建失败冷却不重复 admin/轮换、空闲回收、`ensureInstance` 仅注册核对）、`SdkMainAgentNodeRealWebSocketTest` 1/1（真实 SDK 握手 Authorization/Bearer、hello `main@p_alice`/`moss.main-agent`、hello 无 token）、`LocalAgentReadOnlyFlowTest` 的 relations 404 自动 ensure 后重试与 revoked 主实例降级；T1.3 仅做局部脱敏/审计断言，未捕获全部日志/健康端点/打包前端资源；T1.4 非列表禁用 503 已由 `LocalAgentSecurityTest` 断言；T1.6 真实 Lattice + PostgreSQL 冒烟未执行 |
| T2 | **部分通过**：自动化隔离/过滤/无迁移通过；T2.2 撤边后重插恢复、T2.6 离线恢复后重复读取/无 last-known 计数、真实 Lattice 与独立存储 spy 未单独执行 | `LocalAgentReadOnlyFlowTest` 10/10 覆盖 alice/bob 仅查各自 `main@`、非 Project Agent/已撤销/悬挂边过滤、无有效边/跨 Principal 403 + 审计、离线/不可用占位与单 Agent 失败隔离、全局 relations 失败 503；前端后台轮询测试覆盖离线、边撤销缺失、项目移除、轮询失败后的隐藏（项目页；会话页仅离线/轮询失败路径有单独断言，边撤销/项目移除的会话页未单独断言）及离线后恢复读取（项目页；轮询失败后恢复读取未单独断言）；静态 `git diff` 确认无 Flyway 迁移、无 `services/project-agent` 生产改动、无 Portal 绑定/登记 API；真实 Lattice 环境未执行 |
| T3 | **部分通过**：只读调用/写拒绝/错误映射自动化通过；真实 `sourceRef`、独立存储 spy 与真实集成未执行 | `LocalAgentReadOnlyFlowTest` 覆盖 5 个只读 operation、参数最小集、DTO 安全投影、9 个非白名单 operation 先于 Lattice/配置拒绝并审计、无有效边/跨用户 403、`E_PROJECT_NOT_FOUND`/`E_FORBIDDEN`/`E_UNAVAILABLE`/协议错映射、禁用时写仍先拒绝；`SdkMainAgentNodeRealWebSocketTest` 验证节点身份与凭据握手；T3.2 真实 Lattice 注入 `sourceRef`、T3.7 独立 `TaskStore`/`SessionStore` spy、T3.8 真实 Lattice+Project Agent 集成未执行 |
| T4 | **部分通过**：SSE 代理/复检/续传/归一化/错误映射自动化通过；T4.1 `todo.*`/`approval.*` 投影、T4.3 非法/负数序号与单项游标续传、T4.4/T4.5 关闭后重连预检、T4.6 心跳写失败、T4.7 超时清理与 T4.8 真实 Lattice SSE 适配未覆盖/未执行 | `LocalAgentSseTest` 10/10 覆盖初始 `:connected`、按 max 游标续传、事件顺序与字段白名单/相对路径、跨 Principal/无有效边 403 不连上游、非法 stream/离线 JSON 错误、边撤销 `portal-error retryable=false` + `EDGE_REVOKED` 审计、目标离线/lifecycle `UNAVAILABLE` 关闭上游、上游错误码映射（终态 `retryable=false`）与静态分支覆盖、客户端断开关闭上游；前端覆盖重连 open 前失败停止/显示不可用、已打开连接断开后自动重连与离开关闭；上述未覆盖子项不得视为通过 |
| T5 | **部分通过**：前端自动化通过；T5.4 help 失败/无只读能力态、T5.5 重复 sequence 去重与切换关闭、T5.6 `enabled:false`/空 agents/加载中文案、T5.7 真实浏览器走查/URL 前缀/无存储/不显示 agentId 断言未覆盖/未执行 | `node --test web/test/*.test.mjs` 406/406 通过，其中 `moss-local-agent-workbench.test.mjs` 21/21 覆盖侧栏融合/排序/占位/无操作、搜索/归档筛选/扁平分组/活跃视图排他、加载/错误/重试、项目详情只读与能力/会话/待办/筛选/加载更多、加载态与卸载 AbortController、离线刷新/403 无权/会话页隐藏名称与区块 403 升级整页、离线占位页刷新恢复已上线提示及后台快照恢复在线时信息块/提示一致、后台轮询发现离线（项目/会话页）、边撤销/项目移除（项目页）、轮询失败（项目/会话页并关闭 SSE）时隐藏旧数据，恢复在线自动重读且恢复请求可取消（项目页；会话页恢复未单独断言）、手动刷新接管恢复不重复请求（项目页）、会话 `加载更多` 失败留在区块内（待办加载更多失败未单独断言）、SSE 代理/顺序/重连游标/`portal-error retryable:false` 终止与重试/重连 open 前失败停止并显示不可用/已打开后持续断线按退避重连且 `onopen` 不清零退避（2s 后重连）/离开关闭、离线轮询丢弃缓存会话并重取（HTTP 错误路径未单独断言）、v38 柔和状态色/36px 上下文栏/窄屏样式断言；既有 `moss-workbench-client.test.mjs` 全绿；真实浏览器走查与截图未执行 |
| T6 | **部分通过**：安全/审计/边界自动化通过；T6.1 全路径日志/响应凭据字符串扫描未执行 | `LocalAgentSecurityTest` 3/3（未登录 BFF/SSE 401 JSON、禁用空列表 200 无存储且非列表接口 503 `E_LOCAL_AGENT_DISABLED`、POST 无 CSRF 403、跨源/缺失 Origin 403、同源 Origin + CSRF 的 POST/PUT/PATCH/DELETE JSON 405 + `Allow: GET`、未知 GET JSON 404、`properties.toString` 脱敏）；`LocalAgentPropertiesTest` 覆盖非法/非正超时 fail-closed 与 lookalike loopback 拒绝；`MainAgentNodeManagerTest`/`LocalAgentReadOnlyFlowTest`/`LocalAgentSseTest` 断言审计含 Principal/operation/reason 且不含 token，`LocalAgentReadOnlyFlowTest` 断言通用异常兜底返回 500 `E_LOCAL_AGENT_INTERNAL` 且不泄露内部消息、已提交/SSE Content-Type 时返回空处理；`git diff` 静态确认无迁移、无 project-agent 改动、`core` 仅 `PortalEventType` 增量、无 `services/agent-network` 改动；`ArchitectureTest`/`PortalArchitectureTest`/`ProjectAgentArchitectureTest` 通过；未做覆盖所有路径的日志捕获 token 字面值扫描 |
| T7 | **通过（自动化）** | `mvn -B -ntp -f core/pom.xml verify`：core 全 reactor 445 tests，0 失败/0 错误，38 skipped（既有；harness 379/37、domain 23、application 5、adapters/dsh 38/1）；`mvn ... core install -DskipTests` 成功；`mvn -B -ntp -f services/portal/pom.xml verify`：176 tests，0 失败/0 错误/0 skipped；`mvn -B -ntp -f services/project-agent/pom.xml verify`：89 tests，0 失败/0 错误，2 skipped（既有 PostgreSQL 持久化测试）；`node --test web/test/*.test.mjs`：406/406；`python3 scripts/check_docs.py` 通过；`python3 scripts/next_number.py` → 0052；jar 内含 `BOOT-INF/lib/lattice-sdk-1.2.0.jar`；6 个 YAML（3 条改动工作流 + ci/staging-build/application）语法解析通过；`.dev-sop/` 无改动；部署渲染脚本未运行（本单元未改部署脚本，仅 README/工作流可选变量） |
| T8 | **进行中**：第 1–5 轮审计完成（第 1 轮修复 high/medium；第 2–3 轮无 blocker/high、medium/low 已修复；第 4 轮无 blocker/high/medium、low 已处理或记录为已知低差异；第 5 轮无 blocker/high，2 个 medium 已修复；当前无未关闭 blocker/high/medium）；C4 与 PR/CI 待执行 | 第 1 轮修复高/中问题；第 2 轮修复节点超时/重建冷却、Origin、SSE retryable/重连、后台轮询离线隐藏、加载更多内联、缓存竞态、心跳虚拟线程、admin 状态与文档；第 3 轮修复 STOPPED 后 admin/工厂失败冷却、`snapshotAccess`（轮询失败/边撤销/项目移除）、AbortController 归属与 `wasSnapshotDown`、文档/结果标注；第 4 轮无 blocker/high/medium，修复不可用占位被误判已在线、移除无权威依据的 SSE 重试次数上限并清理未用标记、选中不可读快照时不发冗余请求、刷新接管避免重复、补齐内部错误兜底与禁用非列表 503 断言、收窄文档覆盖口径；第 5 轮修复已打开 SSE 连接在 `onopen` 清零退避导致固定 1 秒无限重连（改为收到更新合法事件才清零，补 2s 退避断言）、离线占位页后台快照恢复在线时旧信息块与已在线提示混用（信息块随快照一致，补测试）、刷新进行中用 ref 同步判定并补手动刷新接管请求计数测试；文档补齐 admin 日志口径、`:keepalive`、PRD 原型覆盖描述；预发联调发现 SSE 异步派发异常兜底向 `text/event-stream` 响应写 JSON 触发 `HttpMessageNotWritableException` 日志，已为 `LocalAgentExceptionHandler.unexpected` 增加已提交/SSE Content-Type 守卫并补 Mock 响应断言（portal 仍 176 tests）；low 界面差异与测试缺口见已知问题；预发验收与 C4/PR 合并按所有者决定推进 |

## 已知问题

- 约束（非缺陷）：Lattice 命令路由不校验 relation、事件 SSE 不按 `sourceRef` 过滤，由 Portal 每次请求/SSE 生命周期边校验补偿；Portal 单活假设与 30 秒冷却降级（C3 Q3）；能力展示依赖 Project Agent `defaultOperations` 默认只读集合（C3 Q2）；`core` 审计枚举增量已获 C3 Q1 批准。
- 未执行的验证：真实 Lattice + PostgreSQL + Project Agent 本地 E2E（T1.6/T2/T3.2/T3.8/T4.8）、真实浏览器走查/截图（T5.8）、T4.7 SSE 超时清理、T1.3/T6.1 全路径日志/响应凭据扫描、T2/T4/T5 上述未覆盖子项、C4 与 PR/CI（T8）。未执行项不得视为通过。
- 已知低优先级测试缺口：`MainAgentNodeManager` 的 `start()` 抛错路径未单测（`nodeFactory.create` 抛错与 admin 失败冷却已覆盖）；待办 `加载更多` 失败未单独断言（会话已覆盖）；会话页恢复在线自动重读未单独断言（项目页已覆盖）；上述不改变已通过自动化范围。
- 已知低优先级界面差异（不影响 blocker/high）：事件行当前为时间 + 类型行上下排列，未完全对齐原型的同行布局与类型点语义色；结果/事件 4 行截断以字符数/换行启发式判断，而非实际布局高度；会话首次加载的占位角色/空结果文案未单列加载页；项目加载页头部保留只读/刷新动作；事件自由文本字段按纯文本展示（仅结构字段与 `artifact.created` 相对路径受保护，自由文本不做凭据/路径清洗）。若后续视觉走查要求，按 interface.md 调整。
