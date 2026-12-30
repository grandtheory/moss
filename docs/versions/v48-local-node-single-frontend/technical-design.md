# v48 · 本地节点与单前端本地会话 · 技术设计

> 状态：已确认（第 3 关，2026-12-28）
>
> 关联：[`prd.md`](prd.md) · [`interface.md`](interface.md) · [`test-plan.md`](test-plan.md) · [多节点路线图](../../architecture/multi-node-assignment/ROADMAP.md)
>
> 基线：`main` `f0088df`。只读复用 `feat/v38-local-deployment`（PR #78）已经验证的 Node Registry、账本/outbox、派发/对账与确认提案实现；**不移植**其 iframe/独立节点 origin/前端资源隧道方案。拟新增 ADR `0052`（单 Portal 前端 + Portal BFF 适配本地 DSH 后端）。

## 1. 设计结论与边界

1. **一个控制面、一个数据源**：Task / Session / Assignment / 事件 / 确认方案 / 节点注册表只在 Portal + Control PG。本地节点只持有节点凭据、运行配置、SQLite 交付账本/outbox、项目目录与 DSH JSONL；不是第二控制面。
2. **浏览器只访问 Portal 同源**：本地会话仍由 Portal 现有的 stock DSH Web 前端渲染（`ui-conversation` / `ui-chat` / `ui-sidebar-files` / `ui-sidebar-documentpreview`），**不新增第二套会话或文件 UI**。Moss 浏览器插件只对**本地 sessionId** 把 DSH Remote 命名空间方法路由到 Portal 同源 BFF；服务器 sessionId 原样透传。没有 iframe、独立节点域名、embed ticket、本地 DSH 静态资源代理。
3. **Portal 后端按 `sessionId → nodeId` 路由**：浏览器不持有 node token / DSH cookie。Portal 通过既有出站 `/node-gateway` WSS 连接本地 Node Agent；Node Agent 通过回环 HTTP + 单条持久 `/api/remote.mux` WebSocket 调用本机 stock DSH。
4. **本地 DSH 保持 stock**：不 fork/patch `@deepseek-ai/*`；只通过 stock profile/插件（`dsh-base` + `dsh-web-app` + `moss-node-bridge`）在 `127.0.0.1` 随机端口启动。Bridge 使用每次运行随机 Bearer；本地 DSH `/connect?token=...&interactions=answer` API 凭据只保存在 Node Agent 内存。
5. **v37 权威不变**：Assignment / Delivery / Report / 事件归因、在线定向派发、probe 对账、`UNIQUE` 幂等与 `ResultPack` / `lastTurn` 读面保持 v37 语义；v48 只增加节点执行与本地会话路由。
6. **文件只读**：只开放 `list/stat/read/readBytes/search` 与合成的 `changes ready`；没有写入、上传、删除、重命名、同步或 Portal 持久副本接口。

## 2. 分层与组件

| 层 | 组件（v46 结构） | 职责 |
|---|---|---|
| `core/domain` | 移植 `Node`、`NodeBinding`、`NodePairingCode`、`NodeStatus`、`PrincipalNodePreference`、`Confirmation*`、`MainWakeup*`；新增/扩展 `ProjectDirRules`、`Session.archivedAt`、本地会话/文件相关错误码 | 无 IO 值对象与规则；`nodeId` / `projectDir` 约束；`Session` 兼容旧构造 |
| `core/application` | 移植 `NodeRegistryService`、`NodePreferenceService`、`NodeDirectoryService`、`NodeAssignmentService`、`ConfirmationService`、`MainWakeupService`、`NodePolicy`；新增 `LocalSessionService`、`LocalFileService`（或在 `NodeDirectoryService`/`NodeAssignmentService` 内收口）与端口 | 节点生命周期、目录/会话归属与路由校验、在线派发/对账、确认执行、本地会话管理、文件授权/规范化；不依赖 Spring/Jackson |
| `core/adapters/postgres` | 移植 `JdbcNode*`、`JdbcConfirmation*`、`JdbcMainWakeup*`；`V15__nodes.sql`、`V16__session_title_and_archive.sql`、`V17__unify_session_title.sql` | 节点/绑定/配对码/偏好/确认/唤醒/task.project_dir/session.archived_at；删除 `subagent_label` |
| `core/adapters/worker` | `ServerHostWorkerFlow` / `LocalNodeWorkerFlow`（实现 `core/application.WorkerFlow`） | 共享 Worker 生命周期状态机；节点特有目录/唤醒钩子（ADR 0053） |
| `core/harness` | `MossAssembly` 节点装配；`MossWebControl` 本地会话元数据/标题/已读/待处理/管理；`NodeConnectionHub`（扩展通用帧流） | Control 回环 API；内存 store；测试 |
| `services/portal/node` | 移植 `NodeGatewayHandler/Service`、`NodeJson`；扩展 `NodeConnectionHub` 分发 `local.session.*` / `local.file.*`；删除旧 FrontDoor/ProxyTunnel/Embed/AssetCache | `/node-gateway` 握手、心跳、撤销、帧路由、请求/流关联、审计 |
| `services/portal/web` | 移植 `NodeApiController`（去掉 embed）；新增 `LocalSessionApiController`、`LocalFileApiController`、`ConfirmationApiController`、Origin 校验；更新 `MossSecurityConfig` | 同源 OIDC BFF：catalog、stream、rpc、read/archive/delete、文件、确认、节点设置 |
| `web/src/moss-local-session-client/` | 新浏览器插件：catalog store、`remote.session` / `remote.workspaceFiles` / `remote.workspace` 本地拦截、`RemoteStreamHandle` 适配、节点上下文栏、不可用状态面板、本地文件装饰 | 单前端复用 stock DSH UI；只拦截本地 sessionId；卸载还原 descriptors |
| `web/src/moss-workbench-client/` | 移植 V38 节点设置、新建项目运行节点、项目详情节点信息、确认卡片、默认节点、`createLocalSession`、本地 rename/read/archive/delete；移除 `LocalSessionPanel` iframe 与自研 `moss-local-files` 面板 | 同一项目树/侧栏/工作台入口；本地与服务器并列 |
| `web/src/moss-runtime-plugin.mjs`、`web/src/moss-*.mjs` | 注册新客户端插件、节点状态/确认/本地会话/文件 descriptors；MAIN 创建项目/会话确认工具 | Host 插件与浏览器桥；不改变服务器路径 |
| `node-agent/` | 移植 `bin/moss.mjs`、`config`/`credentials`/`gateway-client`/`ledger`/`bridge-server`/`project-dirs`/`dsh-host`/`plugins/moss-node-bridge.mjs`；重写 `dsh-host` 启动与 API connect/mux；新增 `dsh-rpc.mjs`；重写 `file-rpc.mjs`；删除 embed-client 与通用 `tunnel-proxy` | 本地节点进程：配对/心跳/撤销、SQLite 账本/outbox、DSH Host 生命周期、Bridge、DSH RPC、只读文件、审计日志 |

不改 `core/adapters/dsh`、`@deepseek-ai/*`、`services/project-agent`、`services/agent-network`、Android/TWA、通知客户端。

## 3. 单一 Portal 前端复用方案

### 3.1 适配边界

浏览器插件 `moss-local-session-client` 在 DSH Client 上下文取得 `remote.session`、`remote.workspaceFiles`（以及必要的 `remote.workspace` archive 方法）命名空间对象。DSH `RemoteNamespaceService` 通过可配置 `Object.defineProperty` getter 暴露方法；插件保存原属性的 descriptor，在实例上重定义 getter：

- 方法参数/返回中的 `sessionId` 属于**本地 catalog**（由 Portal catalog 生成、不与服务器 DSH sessionId 冲突）→ 路由到 Portal BFF；
- 其余一律 `Reflect.apply(originalMethod, originalTarget, args)`，不缓存、不改写服务器结果；
- 插件 dispose 时还原所有 descriptor；若目标不可配置，整体放弃安装并告警，绝不半拦截；
- 返回值保持 DSH 形状：`RemoteResult<T> = {ok:true,value}|{ok:false,error}`；错误对象带 `isDSHRemoteError: true`、`code`、`message`、`details`，按 DSH `RemoteError` 结构构造（不伪造栈）；流返回兼容 `RemoteStreamHandle`（`AsyncIterable` + `send`/`end`/`dispose`）的对象。

### 3.2 `remote.session` 本地方法

| DSH 方法 | 本地处理 |
|---|---|
| `list(_request)` | 调用原方法拿服务器列表；`cursor` 为空时合并本地 catalog 中未归档、未删除的 SessionSummary。本地 summary：`sessionId`、`updatedAt`（毫秒）、`running`（Portal 本地运行态）、`blank`（由 catalog `blank` 派生：尚无 `TURN_STARTED` 的空白会话为 true，走 stock 空白 Hero/新会话界面；首次发 Prompt 后翻 false）、`agentAvailable: nodeStatus==='ONLINE'`、`cwd: mossHome + "/" + projectDir`、`projections:{kind:'cached',asOfSeq:0,values:{title: displayTitle}}`。有 cursor 时分页透传服务器结果。 |
| `follow(request)` | 浏览器经 Portal 同源 WebSocket `/portal/api/local-sessions/stream-ws` 发送 `{sessionId, method:'follow', request}`，接收 `{type:'frame',value}` / `{type:'error',error}` / `{type:'end'}` 帧并还原为 `SessionFollowFrame` 流；取消时关闭 WebSocket + Portal 取消节点流。使用 WebSocket 避免 DSH recentViews 保留的多个本地会话长流占满浏览器同源 HTTP/1.1 6 条连接而阻塞 catalog/文件请求。 |
| `page` / `events` / `state` / `wait` / `projections` / `observeEvent` / `observeProjections` / `observeState` | 一元方法对应 BFF `/rpc`；`observe*` 同 `follow` 经 `/portal/api/local-sessions/stream-ws`，原样透传 DSH 请求/响应形状；`wait` timeout 受上限约束。 |
| `prompt` | BFF `/rpc` `prompt`；只接受文本 `content` parts（见 §4.5），带 `requestId` 幂等。 |
| `cancel` | BFF `/rpc` `cancel`；停止当前轮，NodeAgent 调本地 DSH；人类停止使本地 Assignment 以 `dropped` 收口（Bridge 插件负责）。 |
| `rename` | BFF `/rpc` `rename`；NodeAgent 调本地 DSH `session/rename`，Portal 同时更新 PG `Session.title` + `SESSION_TITLE_CHANGED` 事件并返回 `{title, seq}`。 |
| `updateQueue` / `selectModel` / `modelCatalog` | 会话级方法按 sessionId 路由；`modelCatalog` 无参时按当前活动本地会话的 nodeId 路由（无活动本地会话则透传服务器）；本地 DSH 返回的模型目录直接使用，不落 Portal。 |
| `attachment` / `fork` / `create` / `search` / `control` / `initializeDefaultModel` / `canOpenWorkspacePath` / `openWorkspacePath` / `workspacePathApplications` | 对本地 sessionId 返回 `ok:false`、`code:'local-session/unsupported'`（不转服务器、不静默落到服务器 Host）；`create`/`fork`/`control` 仍按服务器 sessionId 正常透传。 |

本地会话不支持附件与 `@` 文件引用：composer 对本地会话隐藏/禁用附件和本地文件引用入口，`attachment` 明确返回不支持错误；避免服务器 DSH 附件凭证与本地 DSH 不匹配。

- **空白 Hero 与工作区归属**：本地项目/会话在客户端投影为 `local:{taskId}` 的合成 Workspace（仅活动本地会话期间附加到 `workspaces.list` 快照），使 stock 空白 Hero 的文件芯片显示项目名、composer 可用并支持本地项目间切换；`uiWorkspace.openWorkspace` 对合成 workspaceId 路由到该项目已有空白/首个本地会话。切到服务器会话时立即 `leaveLocal` 移除节点栏/合成 workspace 并恢复服务器模型目录，避免跨 Host 残留。
- **模型目录**：进入/离开本地会话时刷新 DSH model catalog，使本地会话按本地节点 `modelCatalog` 解析默认/已选模型（避免服务器目录与本地 `modelSelection` 不匹配显示“请选择模型”）。
- **管理菜单**：本地会话右键菜单经独立 target kind `mossLocalSession` 只展示本地支持的管理项（重命名、标为已读、归档/取消归档、复制 Session ID、删除会话），不混入服务器原生的置顶/分叉/在应用中打开等不支持动作；打开本地会话时自动推进已读。结果摘要只取 assistant `text` blocks（排除 `reasoning`），与服务器原生一致。

### 3.3 `remote.workspaceFiles` 本地方法

所有方法以 `sessionId` 定位本地会话，经 BFF `/portal/api/local-files/{sessionId}/*`：

- `list(sessionId, path)` → `WorkspaceDirectoryListing`（`path` 工作区相对，根为 `''`）；
- `stat` / `read` / `readBytes` → `WorkspaceFileStat` / `WorkspaceFileText` / `WorkspaceFileBytes`；BFF 接受相对路径或位于项目目录内的绝对路径并统一归一化为项目相对路径；`readBytes.data` 以 base64 传输，浏览器适配器解码为 `Uint8Array`；
- `search` → `WorkspaceFileSearchResult`（有界扫描，见 §4.7）；
- `changes` → 流首帧 `{kind:'ready'}` 后保持到取消/断开；首版不做文件系统 watcher，手动刷新仍可用。节点不可用时 BFF 返回 DSH 形状错误，前端由会话状态页接管，不显示旧缓存。

本地 `stat.absolutePath` 使用节点真实绝对路径（`mossHome + "/" + projectDir + "/" + rel`）；仅该 Principal 浏览器可见，作为 DSH 资源地址与变更 key；文件内容永不落 Portal。

### 3.4 节点上下文栏、状态页与右侧栏

- **节点上下文栏（在线本地会话）**：注册 `shell.overlay` 组件 `LocalNodeBar`。在活动会话为在线本地会话时，协调器定位中心列（`[data-shell-overlay]` 父 frame 的中心 grid 子元素），设置 `data-moss-local-center` 与 `padding-top: 36px`，并随 `ResizeObserver` 把 36px 栏定位在中心列顶部；顶部安全区沿用 DSH frame clearance 变量。栏按中心列实际 left/width 定位，内容为状态点 + `{节点名} · {状态}`（title 含上次在线/原因），不显示右侧 `本地会话` 文字；切换/卸载时恢复 padding 与属性。这只是 UI 装饰，不参与业务路由。
- **加载/不可用/中断状态页**：注册新的 `main` keyed 面板 `moss-local-session-state`（`ctx.slots.register({name:'main', key:'moss-local-session-state'}, ...)`），内容为 36px 节点上下文栏 + 界面说明 §5.3 的状态文案/按钮。协调器在本地会话发现/加载/离线/不兼容/已撤销/未知/连接中断时先 `ctx.layout.selectPanel('moss-local-session-state')`，同时让 DSH 选中行指向该本地 sessionId；在线且确认 ready 后 `ctx.layout.selectPanel(null)` 回到 stock `conversation`。不可用状态下关闭/隐藏 rightbar，不渲染文件树或旧预览；恢复打开时再按需展开。
- **右侧文件面板**：直接使用 stock `ui-sidebar-files`（`文件` 标签 + 文件树）与 `ui-sidebar-documentpreview`（预览标签 + DSH 渲染器）。本地会话首次打开成功时调用 `ctx.sidebarRight.openTabIn(sessionId, 'files')` 准备文件标签，但默认保持收起（不自动弹出文件面板）；首次点击会话头右上角右侧面板按钮时直接显示 `文件` 标签，窄屏由 DSH 自身抽屉规则处理。Moss 插件向 `sidebar.right.tab.files.actions` 注入 `只读 · 来自本地节点` 与 `项目目录：{projectDir}`，用 scoped CSS 对本地会话隐藏 stock 绝对路径 `[data-files-path]`（真实路径保留在 `title`），并在本地文件页插入可访问的底部提示 `只能查看项目目录内的文件；不会同步到 Moss。`；`sidebar.right.tab.files.actions` 内隐藏原生 `@deepseek-ai/dsh-client-ui-open-in-app` 动作（「用访达/文件夹打开」只对 Portal 主机路径有意义）。不替换 stock 文件/预览组件，不提供写入/上传/删除/重命名。
- **会话切换隔离**：协调器维护 `activeLocalSessionId` 与 `pendingOpen` token；每次打开递增 token，过期请求结果丢弃。切到服务器会话立即移除节点栏/状态面板并让 stock conversation 绑定服务器 sessionId；切到另一本地会话先重置 rightbar/预览状态、关闭旧流（adapter `dispose` 取消 fetch/BFF 取消节点流），状态页加载后才绑定新 sessionId。禁止复用上一会话的 DSH 客户端缓存作为新会话内容。

## 4. Portal 后端与 Node Gateway

### 4.1 Node Gateway（`/node-gateway`，出站 WSS，协议 `moss.node.v1`）

复用 V38 的 `NodeGatewayHandler` / `NodeGatewayService` / `NodeConnectionHub`，并做以下调整：

- **握手/认证**：`node.hello` 支持 `{pairingCode,...}` 首次配对与 `{nodeId,nodeToken,protocolVersion,agentVersion,mossHome,capabilities,...}` 重连；Portal 只存 token 哈希（SHA-256，常量时间比较）；配对码一次性、15 分钟 TTL、哈希存储、单次原子消费；版本/协议不满足 `NodePolicy` 或节点 `revoked_at != null` 时 fail closed 并断开；撤销立即关闭 hub 连接。
- **节点派生状态**：`REVOKED`（已撤销，最高）> `INCOMPATIBLE`（hello/心跳版本不满足）> `ONLINE`（hub 已连接、心跳未超时且 `hostReady` 为真）> `OFFLINE`；NodeAgent 心跳 `stats.hostReady=false`（本地 DSH Host 未就绪）时对外按 `OFFLINE` 处理，`reason=本地 DSH 未就绪`，避免项目树/本地会话继续显示在线；前端无法读取节点/catalog 时显示 `状态未知`，不落库状态列。
- **保留派发帧**：`assignment.dispatch`、`assignment.accepted|rejected|started`、`turn.event`、`assignment.report`、`probe` / `probe.result`、`session.ensure`、`session.rename`、`project.validate` / `project.prepare`、`session.meta`、`session.turn`、`event.ack`。幂等键沿用 V38（`assignmentId`/`deliveryId`/`requestId`/`messageId`/命令幂等键），SQLite 先落账再 ack；重复命令不重复执行/报告。
- **新增本地会话帧**（`NodeConnectionHub` 增加通用帧流 `openFrameStream(nodeId, openFrame, itemType, errorType, endType, cancelFrame, sink)` 与 `cancelFrameStream`）：
  - 一元：Portal→Node `local.session.rpc {requestId, sessionId, method, params}`；Node→Portal `local.session.rpc.result {requestId, result}`（`result` 为 DSH `RemoteResult`）。
  - 流：Portal→Node `local.session.stream.open {streamId, sessionId, method, params}`；Node→Portal `local.session.stream.item {streamId, value}` / `local.session.stream.error {streamId, error}` / `local.session.stream.end {streamId}`；Portal→Node `local.session.stream.cancel {streamId}`。
  - 文件一元：`local.file.rpc {requestId, sessionId, method, params}` ↔ `local.file.result` / `local.file.error`。
  - 文件字节流：`local.file.readBytes.open {streamId, requestId, sessionId, params}` → `local.file.chunk {streamId, seq, dataBase64, offset}` + `local.file.end {streamId, stat?, eof}` / `local.file.error`；Portal→Node `local.file.cancel {streamId}`。
  - 单帧上限 1 MiB；文件 chunk 原始字节上限 256 KiB。一元 RPC 默认超时 15s，`wait` 45s；流不设总超时，连接断开/浏览器断开时统一取消并清理 hub 关联。
- **删除**：`proxy.*`、`file.download.*` 与旧浏览器代理隧道帧不再保留。NodeGateway 对未知/未授权帧类型拒绝并记录（不含 payload 内容）。

### 4.2 Portal 同源 BFF

所有接口在 `/portal/api/**` 下，要求既有 OIDC Principal 会话；写请求加同源 `Origin` 校验（缺失/不匹配拒绝）。不新增浏览器 WebSocket；流使用 `POST` + `application/x-ndjson`（可随 fetch abort/disconnect 取消）。

#### 节点 / 确认（复用 V38 Controller，去掉 embed）

- `GET /portal/api/nodes`：服务器内置节点 + 当前 Principal 节点（`nodeId,name,status,reason,lastSeenAt,agentVersion,protocolVersion,minAgentVersion,dshVersion,mossHome,builtin,defaultForPrincipal`）。
- `POST /portal/api/nodes/pairing-codes`：生成一次性配对码（15 分钟，返回明文一次）。
- `POST /portal/api/nodes/{nodeId}/revoke`：撤销并断开。
- `GET/PUT /portal/api/nodes/preference`：默认新建项目节点；`null` 表示服务器。
- `GET /portal/api/confirmations`、`POST /portal/api/confirmations/{proposalId}/confirm|cancel`：确认提案（见 §5.3）；不新增 embed/文件下载接口。

#### 本地会话（`LocalSessionApiController`）

- `GET /portal/api/local-sessions/catalog`：只返回当前 Principal/Tenant/Workspace 的非删除本地会话与节点状态；响应 `{generatedAt, nodes:[...], sessions:[{sessionId,nodeId,nodeName,nodeStatus,reason,taskId,taskTitle,taskArchived,projectDir,title,displayTitle,lastActiveAt,updatedAt,running,pendingInteraction,completionUnread,archived,lastReadSeq}]}`。`running`/`pendingInteraction` 来自 Portal 本地运行态与 Attention/Assignment；`completionUnread` 由最后事件 seq 与 `lastReadSeq` 派生；`blank` 由是否存在 `TURN_STARTED` 派生（首次发 Prompt 后翻 false）；`updatedAt` 为 epoch 毫秒供 DSH summary。工作台可见时约每 3 秒轮询并在窗口聚焦/手动操作后立即刷新；状态超时/撤销在一个周期内反映。catalog 不访问节点，只读 PG + hub 状态。
- `GET /portal/api/local-sessions/{sessionId}/context`：校验归属后返回节点、任务、`projectDir`、`mossHome`、标题、归档/已读与状态原因；用于加载页/节点栏/错误状态。
- `WS /portal/api/local-sessions/stream-ws`：浏览器本地会话长流入口（跟随/observe*），连上后发送 `{sessionId, method:'follow'|'observeEvent'|'observeProjections'|'observeState', request}`；校验登录/Origin/session 归属/节点在线后开节点流，向 WebSocket 发送 `{type:'frame', value}`、`{type:'error', error:{code,message,details}}`、`{type:'end'}`；浏览器关闭/服务端结束/节点断开时取消节点流并审计。`PortalController` 的 `/portal/**` 兜底排除 `Upgrade` 请求，使握手进入 WebSocket 映射；只允许本登录 Principal。旧 `POST /portal/api/local-sessions/{sessionId}/stream` NDJSON 形式保留为同语义兼容接口。
- `POST /portal/api/local-sessions/{sessionId}/rpc`：body `{method, request}`；方法白名单 `prompt|cancel|rename|page|events|state|wait|projections|updateQueue|selectModel|modelCatalog`；返回 DSH `RemoteResult` JSON。`prompt` 仅接受文本 content parts（拒绝 image/attachment）；`rename` 成功后同步更新 PG 标题与事件；`modelCatalog` 按该 session 的 nodeId 路由。其余本地不支持方法返回 `{ok:false,error:{code:'local-session/unsupported',...}}`。所有返回保持 DSH 错误 code 形状（节点离线/不兼容/已撤销/未知分别映射界面 §5.3/§5.5 文案，BFF 返回结构码，浏览器映射文案）。
- `POST /portal/api/local-sessions/{sessionId}/read`：body `{seq}`；单调推进 `lastReadSeq` 并写 `SESSION_READ_MARKED` 事件（幂等）。
- `POST /portal/api/local-sessions/{sessionId}/archive` / `/unarchive`：写 PG `sessions.archived_at`（离线也可归档，仅本地管理事实，不删除本地 JSONL/文件）；返回更新后的会话摘要。
- `DELETE /portal/api/local-sessions/{sessionId}`：仅在非运行且无未终态本地 Assignment 时允许；置 `Session.status=ENDED`、记录 `SESSION_ENDED` 事件（reason local-deleted）并审计；隐藏于 catalog/DSH list；本地 JSONL 与项目文件不删除（无远程删除文件语义）。服务器 session 不走此接口。
- 本地会话创建仍走 Control `MossWebControl`：`POST /moss/web/tasks/{taskId}/local-sessions`（创建 PG Session、记录 `WORKER_CREATED`、确保目录/本地 DSH session）与工作台 `createLocalSession`；MainSession 创建项目/会话走确认提案（§5.3）。

#### 本地文件（`LocalFileApiController`）

前缀 `/portal/api/local-files/{sessionId}`，全部 `POST`，返回 DSH 形状：

- `/list` `{path}` → `WorkspaceDirectoryListing`；
- `/stat` `{path}` → `WorkspaceFileStat`；
- `/read` `{path, offset?, limit?}` → `WorkspaceFileText`；
- `/readBytes` `{path, range?, baseFile?}` → `WorkspaceFileBytes`（`data` base64；BFF 聚合有界字节流，上限 8 MiB）；
- `/search` `{request}` → `WorkspaceFileSearchResult`；
- `/changes` `{path}` → NDJSON 首帧 `{type:'frame', value:{kind:'ready'}}` 后保持到取消。

每个请求先校验 session 归属/绑定/节点可用与 `projectDir`，归一化路径后再经节点 `local.file.*` 路由；节点不可用时不返回任何缓存内容。审计只记录 sessionId/nodeId、操作、相对路径哈希或脱敏路径、允许/拒绝、字节数、错误码，不记录文件内容。

### 4.3 `LocalSessionService` / `LocalFileService` 校验链

1. PrincipalContext → tenant/principal/workspace 归属（跨 Principal 返回 404/403，不泄露节点）。
2. Session 存在且 `node_id != 'server'`；Task 属于同 workspace/principal；`task.projectDir` 符合 `ProjectDirRules`；Session/Task/Assignment 的 node_id 一致。
3. 节点 binding 属于当前 Principal、未撤销、协议/版本兼容；流/写操作要求 `ONLINE`，纯目录/归档/删除按语义只读 PG 或拒绝离线。
4. 节点侧 `NodeDirectoryService`/`NodeAgent` 再次验证 `sessionId` 已在本地账本与项目目录内（防 Portal 误路由/伪造）；越界/未知 session 返回失败并审计。

状态码到界面状态：`NODE_OFFLINE`→离线文案；`NODE_INCOMPATIBLE`→版本不兼容；`NODE_REVOKED`→已撤销；`NODE_UNKNOWN`→状态未知；`SESSION_UNAVAILABLE`→会话不可用；`STREAM_DISCONNECTED`→连接中断。浏览器适配器统一把非 `ok` 结果转成 DSH 兼容错误，UI 协调器按码切状态页。

## 5. 数据模型与持久化

### 5.1 `V15__nodes.sql`

复用 V38 的 `V15__nodes.sql` 语义与约束：`nodes`（`node_token_hash UNIQUE`、`moss_home LIKE '/%'`、版本/能力/`last_seen_at`/`revoked_at`）、`node_bindings`（`node_id PRIMARY KEY` 保证一节点只绑定一个 Principal/Workspace）、`node_pairing_codes`（`code_hash UNIQUE`、`expires_at`/`used_at`、绑定 Principal/Workspace）、`principal_node_preferences`（`default_node_id`）、`tasks.project_dir` 与 `tasks_project_dir_check`（服务器必须 NULL；本地非空且非 `/` 开头）、`confirmation_proposals`、`main_wakeups`（详细列见 V38 迁移；若与迁移文件有差异以迁移为准）。`node_id` 仍由 V37 V13 的 `tasks`/`sessions` 持有。

### 5.2 `V16__session_title_and_archive.sql`

```sql
ALTER TABLE sessions ADD COLUMN archived_at TIMESTAMPTZ;
UPDATE sessions SET title = NULL WHERE title IS NOT NULL AND btrim(title) = '';
ALTER TABLE sessions
    ADD CONSTRAINT sessions_title_not_blank CHECK (title IS NULL OR title <> '');
```

- `Session` record 末尾增加 `archivedAt`，保留所有旧构造重载（默认 `null`）；新增 `withArchivedAt(Instant)`；`JdbcSessionStore` 读写新列。
- **归档事实归属**：服务器会话归档仍由服务器 DSH workspace registry 持有（既有行为，PG `archived_at` 保持 null）；本地会话不在服务器 DSH workspace 中，其归档事实存 PG `sessions.archived_at`（唯一家）。两者在工作台以同一可见语义/过滤呈现；服务器路径不写新列。
- **删除**：本地会话 `DELETE` 写 `SessionStatus.ENDED` + `SESSION_ENDED` 事件，不物理删除行/事件/账本，不删本地文件；结束后不可恢复。
- 标题：`Session` 构造继续把空白归一化为 null，DB 约束防止直接写入空串。会话显示名唯一使用 `sessions.title`（`Session.displayLabel()`：`title → sessionId`）；`subagent_label` 已删除。V17 幂等迁移把非空 `subagent_label` 回填到 `title` 后删列。新建会话的 label 作为初始 `title`；DSH 自动标题只补齐无标题旧会话，不覆盖显式名称；人工重命名走显式 rename。决策见 ADR 0053。

### 5.3 确认提案与默认节点

- 复用 V38 `confirmation_proposals`（`kind IN ('create_project','new_session')`、`payload JSONB`、`status` PENDING/EXECUTING/CONFIRMED/CANCELLED/EXPIRED、`confirm_token_hash`、租约字段、`UNIQUE(plan_id,target_index)`）。`payload` 存方案字段：新建项目（`name,description,nodeId` 或 `server`）；新建会话（`projectId/taskId,task`，节点随项目派生）；另存 `anchorMessageId` 与 `anchorTurn`（创建时主会话未结束 `TURN_STARTED` payload 的 DSH `turn` 号），终态卡片按 `anchorTurn` 归位，旧提案无该字段时按 `createdAt` 落入的 `TURN_STARTED`/`TURN_ENDED` 区间回填；服务端绑定 `main_session_id`、Principal、Workspace、过期时间（默认 10 分钟，可配置）。
- 生成提案只写提案行，不创建 Task/Session/Assignment、不创建目录、不派发；确认请求携带一次性确认凭证（只存哈希，常量时间比较），原子 claim（PENDING→EXECUTING）防重复/并发；执行前重新校验节点在线/兼容/未撤销、项目名称/描述/任务长度与归属、目录冲突；成功写 `CONFIRMED` + 结果摘要，失败保留方案允许修改或用新方案重试。取消/过期不可执行。
- 新建项目完成只创建 Task 并生成 `projectDir`（`NodeDirectoryService.prepareProject`）；新建会话完成在目标项目创建会话并创建/派发首个 Assignment（本地目标走在线定向派发，失败不排队、不改派服务器）。
- 默认节点优先级：显式节点 > `principal_node_preferences.default_node_id` > `server`；偏好节点不可用时返回明确错误要求重选，不静默回退；已有 Task/Session 的 `node_id` 不因偏好变化。
- 原生提问卡守卫（系统性避免模型误调 `ask_user_question`）：`moss-attention-hooks` 在 `tools/execute` 进入 `ask_user_question` 前查询 Control `GET /moss/web/confirmations?mainSessionId={sessionId}&status=pending`；若该主会话存在未过期 `pending` 确认方案，直接抛 `E_CONFIRMATION_PENDING`，不调用 `next()`、不弹 DSH 原生提问卡也不投递 ASK_QUESTION 待处理，错误文案要求模型直接结束本轮由确认卡片承接。Control 不可用、无 pending 或方案已过期时放行；用户确认/取消后状态离开 `pending` 自动恢复原生提问能力。提示词禁止误调作为第一层，本守卫作为运行时兜底。

### 5.4 项目目录与本地会话

- `ProjectDirRules`（Java）与 `node-agent/src/project-dirs.mjs`（Node）实现同一套规则：来自项目名称的 slug（保留中文/字母/数字，空白/标点转 `-`、连续合并、去首尾 `-`、最长 40 字符、空则 `project`），默认 `projects/<slug>`，同节点冲突追加 `-2`、`-3`…；拒绝绝对路径、`.`/`..` 段、反斜杠/NUL/控制字符；Node 端 `realpath`/`lstat` 验证最终路径在 `mossHome` 内并拒绝符号链接逃逸，再原子 `mkdir` 创建缺失目录。`tasks.project_dir` 保存相对路径（如 `projects/notes`）。
- 本地会话创建：Control `NodeAssignmentService.createLocalSession` 生成 `s_` id（与服务器 id 空间不冲突的本地 catalog 识别）、校验 Task 为本地，调用共享 `WorkerFlow.createWorker`（`LocalNodeWorkerFlow` 钩子确保节点目录 `session.ensure`），统一写初始 `title` 与 `WORKER_CREATED`；NodeAgent 账本记录 `(sessionId, taskId, projectDir)` 并在本地 DSH 确保 session（cwd 为项目目录）。失败回滚不留下 PG 会话/目录孤儿（或记录失败事件供清理）。
- 下一版本继续收口的 3 项（唤醒投递、报告正文与重复事件 POST、节点派发审计）见 [`next-version-todo.md`](next-version-todo.md)。
- Worker 生命周期写入统一收口到 `WorkerFlow`（ADR 0053）：服务器与本地均写 `WORKER_CREATED`；新会话 Assignment 统一 `mode=spawn`，续派写 `SESSION_CONTINUED`；Worker turn 统一写同结构 TURN 事件并落 `web_turns`；报告写统一 `SESSION_REPORTED` payload（`evt_report_<session>_<turn>`、`msg_report_<session>_<turn>`）；主会话回执轮统一 `CHILD_REPORT` 归因（本地 `main_wakeups` 唤醒也登记 `reportMessages`）。唤醒传输方式（本地持久队列 / 服务器常驻 Host 直推）是节点实现差异。
- 同一 Session 多笔 Assignment / Report 互不覆盖沿用 v37；本地人类停止由 `moss-node-bridge` 监听 active assignment turn 结束（`aborted/user`）写入 `assignment.report(kind=dropped)`，不能把普通完成误报为 dropped。`moss-node-bridge` 提取 `lastAssistantMessage` 时只拼接 `type:'text'` blocks，忽略 `reasoning` 等内部块，避免结果摘要混入思考文本。

## 6. Node Agent 与本地 stock DSH

### 6.1 启动与凭据

- `moss node`（`node-agent/bin/moss.mjs`）：配置/凭据位于本机 runtime dir（`config.json`/`credentials.json` 0600，启动校验拒绝放宽）；`Moss 主目录`（`mossHome`，默认 `~/Moss`）仅在本机配置：首次配对时终端提示输入（回车默认）或 `--moss-home` 指定，支持 `~` 展开；Node 端校验绝对路径、空目录或已有 `projects/` 的 Moss 主目录，拒绝系统目录、用户 home 本身/上级、与 runtime dir 重叠及符号链接逃逸（按 realpath 校验并保存规范路径）；加入后固定，已配对节点若 `mossHome` 缺失直接报错不自动重建，显式改路径被拒绝（需撤销后重新配对）；Portal 不配置该路径，仅通过 hello/心跳接收规范路径作只读展示与本地会话/文件 RPC 根目录计算。首次输入配对码或读取已保存 `nodeId+nodeToken`，出站 WSS 连接 `/node-gateway`；断开指数退避重连；心跳携带版本/能力/`mossHome`/`lastSeen`。
- SQLite 账本/outbox（V38 `ledger.mjs`）：收到派发/命令先写账本再 ack；事件/报告写 outbox，收到 `event.ack` 后才标记完成；重连补传未 ack；重启保留凭据/账本/outbox；重复 `requestId`/`messageId`/命令幂等命中直接返回已有结果。
- 启动 stock DSH Host：profile 为 `dsh-base` + `dsh-web-app` + 本地 `moss-node-bridge` Host 插件；仅监听 `127.0.0.1` 随机端口；不包含任何 embed/iframe 客户端插件。Bridge 为本地回环随机端口、每次运行随机 Bearer，未鉴权请求 401/403；不监听公网接口。NodeAgent 监督 DSH 进程，退出后重启并恢复连接（不自动重放已进入终态的命令）。

### 6.2 本地 DSH 传输（`dsh-rpc.mjs`）

1. 从 DSH 启动输出取得 launch token；`GET /connect?token=<launchToken>&interactions=answer` **不跟随重定向**，捕获 API peer 的 `Set-Cookie`。该 peer 只允许一条 `/api/remote.mux` WebSocket；重复 attach 会 409，关闭该 socket 会撤销 cookie（后续 401）。
2. NodeAgent 为每个本地 DSH Host 维护**唯一一条持久 `/api/remote.mux` WebSocket**（`127.0.0.1`，带 API cookie），所有会话/文件流复用它；一元请求走 `POST /api/session/<method>` / `POST /api/workspaceFiles/<method>`，body `{type:'client-request', rpcId, method:'session/<method>', payload:{args:{request}}}`（`modelCatalog` 无参时 args 为 `{}`），读 `server-response.result`。
3. WebSocket 收到关闭/401/异常时：把该连接上所有活动流以错误结束给 Portal，清空 map；用同一 launch token 重新 `/connect` 取新 cookie，重连 mux（指数退避）；一元请求遇到 401 先重新 `/connect` 再重试一次（仅在确认请求未被处理时；`prompt` 有 `requestId` 幂等）。流不自动透明重开，由浏览器重试/重连（连接中断状态）。
4. 流打开：分配 NodeAgent 本地 dsh streamId，发送 `{type:'open', streamId, endpoint:'session/<method>', payload:{args:{request}}}`；`item`→`local.session.stream.item`，`error`→`error`，`end`→`end`；Portal cancel→发送 `{type:'cancel', streamId}` 并清理。允许流方法：`follow`、`observeEvent`、`observeProjections`、`observeState`。
5. 方法白名单：`prompt`、`cancel`、`rename`、`page`、`events`、`state`、`wait`、`projections`、`updateQueue`、`selectModel`、`modelCatalog`；其余拒绝。每个 session 请求要求 `sessionId` 在本地账本且与 `projectDir` 绑定，禁止任意路径/任意 session/任意 shell/任意 HTTP 目标。日志不含 prompt、文件内容、cookie、token。

### 6.3 本地文件（`file-rpc.mjs` 重写）

- 基于会话 `projectDir` 解析项目根；路径必须先通过相对化/拒绝绝对越界/`..`/空段/NUL/反斜杠检查；每级 `lstat` 拒绝符号链接，打开前 `realpath` 校验仍在项目根内，读取使用不跟随符号链接的 fd/open（或读后二次校验）；目录列表把符号链接标为 `other` 且不跟入。错误映射 DSH code：`workspace-file/outside-workspace`、`workspace-file/not-found`、`workspace-file/not-regular-file`、`workspace-file/not-directory`、`workspace-file/not-text`、`workspace-file/too-large`。
- 支持 `list`（默认上限 1000 项 + `truncated`）、`stat`（version 由 `size:mtimeMs` 生成 opaque token）、`read`（1-based 行窗口，默认/上限 2000 行，单页 UTF-8 字节上限 512 KiB，非法 UTF-8/NUL → `not-text`）、`readBytes`（0-based 字节窗口，默认/上限 8 MiB，按 256 KiB chunk 回传，支持取消）、`search`（大小写不敏感子串，仅项目内，跳过 `.git` 与排除路径，最多扫描 10,000 文件/返回 500 项，超限置 `truncated`/`incomplete`；不启动外部 shell 命令）。
- 不实现写入/删除/重命名；`changes` 在 Portal 合成 ready-only，不创建本地 watcher。
- 本地允许/拒绝日志只记方法、相对路径摘要/长度、结果码与字节数，不记内容。

## 7. 与既有 Portal 代理、安全配置和旧 V38 的关系

- 服务器会话继续走现有 `WorkbenchForwardController` / `ProxyController` / `ProxyService` / `/api/remote.mux`（服务器 DSH Host）；本地会话永远不走该代理。浏览器只新增一条 Portal 同源 WebSocket 数据面 `/portal/api/local-sessions/stream-ws` 承载本地会话长流，不存在浏览器到节点或节点域名的 WebSocket。`MossSecurityConfig` 对 `/portal/api/nodes/**`、`/portal/api/confirmations/**`、`/portal/api/local-sessions/**`、`/portal/api/local-files/**` 要求认证并忽略 CSRF 表单令牌，但由 Origin 校验器拒绝跨源 unsafe 请求。
- `WebSocketConfig` 仅新增 Portal 自有的 `/portal/api/local-sessions/stream-ws`（`LocalSessionStreamHandler`，`MossHandshakeInterceptor` 鉴权 + `setAllowedOrigins(baseUrl)`）；不移植 `NodeFrontDoor*`、`NodeAwareHandshakeInterceptor`、`NodeOriginResolver`、`NodeEmbedTicketService`、`NodeAssetCache`、`NodeProxyTunnel` 与旧 `/nodes/{id}/embed`。
- 旧 V38 可移植：domain/application/PG 节点与确认实现、`NodeGateway` 认证与派发/probe/outbox、`node-agent` 账本/凭据/Bridge/project-dirs/Bridge Host 插件、工作台节点设置/新建项目节点选择/项目详情节点信息/确认卡片/默认节点、`MossWebControl` 本地会话元数据/标题/已读/待处理接入与 `MainWakeup`。必须重写或删除：iframe/embed/独立 origin/front-door/asset cache/local-session iframe 面板、`moss-local-files` 自研面板、`tunnel-proxy`、旧 DSH launch URL/cookie 交换与任何浏览器到节点/隧道的按流 WS 做法。

## 8. 审计、安全与可观测

- 结构化审计/日志事件（`PortalAuditService` / `PortalEventType` 与 NodeAgent 日志）：配对成功/失败、在线/离线、撤销、派发接受/拒绝、重复命令命中、outbox 待补传数、probe 结果、本地会话路由请求数/字节/错误、文件 RPC 允许/拒绝与字节数、鉴权失败；不记录 prompt 正文、文件内容、模型密钥、node token、DSH cookie、确认凭证。
- 密钥与边界：Portal PG 仅存 node token 哈希、配对码哈希、确认凭证哈希；Node 本地凭据 0600；DSH 模型密钥、skills/tools、浏览器状态、JSONL、项目文件不出本机、不上传 Portal、不进日志。
- 文件与节点越权一律 fail closed 并审计；审计不暴露其他 Principal 的节点名/路径。
- 前端状态更新：catalog 轮询 + 事件触发 refresh；`ctx.sessions.refresh()` 把本地 summary 的 `running/blank/title` 同步回 DSH 客户端；状态读取失败显示 `状态未知` 且不隐藏项目。

## 9. 分期实施与文件落点

1. **P1 节点基础（A1–A3）**：移植 domain/application/PG `V15`/`V16`、`NodeRegistryService`/`NodePolicy`/`NodePreferenceService`、`NodeApiController`（无 embed）、`NodeGateway` 握手/心跳/撤销/状态、`NodeAgent` 配置/凭据/网关客户端/基础 Bridge/`project-dirs`、`ProjectDirRules`；测试 T1–T12 的节点与目录部分。
2. **P2 本地 DSH 与派发（A2、A4–A5）**：`DshHostLauncher`/`dsh-host.mjs` stock profile、`dsh-rpc.mjs` 单 mux `/connect`、`NodeDirectoryService`、`NodeAssignmentService`（在线派发、账本、probe、outbox、MainWakeup）、`ConfirmationService`、Bridge 插件本地 session ensure/turn/dropped；测试 T6–T8、T13–T22。
3. **P3 单前端会话与文件（A6–A9）**：Portal `LocalSessionService`/`LocalFileService`/Controllers、`NodeConnectionHub` 帧流、`moss-local-session-client` 适配器/节点栏/状态页/文件装饰、workbench 节点设置/新建项目/确认卡片/管理动作、移除旧 embed 面；测试 T23–T42。
4. **P4 收口（A10–A11）**：旧路径删除确认、架构/文档/ADR 0052、回归与审计；测试 T40–T45、全量 CI。

实现按阶段垂直切片提交说明性提交（不混入无关改动）；每阶段保持服务器路径可绿、可单独回滚，但最终以一个版本 PR 交付。

## 10. 开放问题与实现阶段验证项

技术方案已定案，以下是实现阶段必须用真实 DSH/浏览器验证并记录证据的验证项（不改变第 1/2 关范围）：

1. stock DSH Host 启动参数/profile 与 `/connect?token=...&interactions=answer` 单 API peer 行为（重复 attach/关 socket/401/重取 cookie），用真实 DSH 版本冒烟；不满足时只调整 NodeAgent 传输，不改 DSH。
2. stock `SessionManager` 在 `session/list` 刷新后对本地 summary 的 `running`/`title`/`blank` 传播是否足够（不使用 `session/control` 全局流覆盖本地）；若不足，只通过 adapter `refresh()` 补丁/local summary 投影修正，不改 DSH。
3. stock composer 对本地会话的附件/文件引用/模型选择入口；按 §3.2 禁用/路由后确认无服务器副作用。
4. 节点上下文栏/状态面板 slot 与 DOM 锚点在 Portal 构建的 DSH 版本上的表现（`main` keyed 状态面板 + overlay 栏）；用真实浏览器确认无布局回归后锁定。
5. `NodePolicy` 最低 `moss node`/protocol 版本取值按实际发布包版本配置；不兼容双端均 fail closed。
6. 真实模型走查依赖所有者提供本机 `XIAOMI_API_KEY` 等条件；缺失时按测试方案记录未执行，不冒充通过。
