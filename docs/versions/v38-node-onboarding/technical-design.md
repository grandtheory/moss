# v38 · Node 入网与本地执行（M2）· 技术设计

> 状态：第 3 关已确认（2026-12-24 所有者确认）；第 5 关实现已按本文落地，决策摘要见 [ADR 0039](../../decisions/0039-node-onboarding-and-local-execution.md)。
>
> 关联：[`prd.md`](prd.md)（第 1 关已锁定）· [`interface.md`](interface.md)（第 2 关已定稿）· [多节点路线图](../../architecture/multi-node-assignment/ROADMAP.md)
>
> 前置基线：v37（PR #73，已合并 main `9c0e3ef` 并上线生产）提供 `V13__assignments.sql`、`AssignmentService` / `AssignmentStageProjector` / `AssignmentStore`、`MossWebControl` Assignment API、`MossAssembly` 的 `assignmentService`、`web/src/moss-envelope.mjs` / `moss-assignment-client.mjs` 及派发工具接入。S1（PR #74）提供协议与链路证据，不直接作为生产实现。v38 基于包含 v37 的 main 实现。
>
> 本文描述 v38 实现设计；第 5 关实现已按本文落地，未实现/差异项在正文与测试方案中显式标注。

## 1. 设计目标与边界

本版把 S1 验证过的「Portal ↔ 本地 Node Agent ↔ stock DSH Host ↔ 浏览器」链路生产化，并把节点、项目目录、会话、派发、文件与确认纳入唯一控制面。

- **Control 是唯一控制事实源**：PG 存 Node Registry、绑定、偏好、确认方案、Assignment/Delivery/Report、主会话唤醒、任务/会话元数据；节点只存本地交付账本、DSH JSONL、项目文件与模型密钥。
- **节点主动出站**：Node Agent 只连出站 WSS（`/node-gateway`）；不开放公网/局域网入站端口，不用 Tailscale/SSH/任意远程 shell；本地 Bridge 只绑 `127.0.0.1` 且有每次运行独立鉴权。
- **stock DSH 零 fork**：本地仍跑 stock DSH Host，只通过公开插件 API/客户端槽位接入；不修改 `@deepseek-ai/*`。
- **单 Host 视图与隔离 origin**：本地会话在工作台主区域内嵌，由独立节点 origin 承载 stock DSH UI；工作台母体与各节点 origin 之间只通过 postMessage 与 Portal 签发票据协作，不共享 `localStorage`。
- **节点本地 Moss 主目录**：每个节点本地配置单一 `Moss 主目录`（默认 `~/Moss`），Control 只存项目相对路径 `projectDir`；目录校验、自动创建与逃逸拒绝由 Node 在本机执行。
- **创建项目/会话强制用户确认**：MAIN 只能生成服务端待确认方案（`confirmation_proposals`）；用户在主会话卡片里点击确认并提交服务端一次性凭证后才执行；模型没有确认工具，无法自行确认。确认前不创建项目、会话、Assignment，不在节点上创建目录。
- **在线定向、不排队**：本地派发只在节点在线且兼容时发生；离线/不兼容/已撤销/状态未知直接失败，不创建等待执行的 Assignment、不自动改派；已派发后断线用 outbox + probe + 迟到 Report 对账。
- **v39 不做**：不建持久化队列/槽位/预算/调度器，不做离线排队、自动重试/改派、跨节点 stop/clearQueue/Attention 流转、完整任务总台、外部 A2A Gateway。

## 2. 架构

### 2.1 组件与归属

| 层 / 组件 | 位置（新增标 `+`） | 职责 |
|---|---|---|
| `domain` | `core/domain`：`+ Node`、`+ NodeStatus`、`+ NodePairingCode`、`+ NodeBinding`、`+ PrincipalNodePreference`、`+ ProjectDirRules`、`+ ConfirmationProposal`、`+ ConfirmationStatus`、`+ MainWakeup`；v37 `Assignment*`、`Task`、`Session` 增量 | 无 IO 的节点/绑定/目录/确认/唤醒模型与校验；目录相对路径规则（§3.2） |
| `application` | `core/application`：`+ NodeRegistryService`、`+ NodePreferenceService`、`+ NodeDirectoryService`、`NodeRegistryService.statusOf`（状态派生）、`+ LocalFileService`、`+ ConfirmationService`、`+ MainWakeupService`、`+ NodeAssignmentService`；v37 `AssignmentService` 增量；端口 `+ NodeStore`、`+ NodePairingStore`、`+ NodeBindingStore`、`+ NodePreferenceStore`、`+ ConfirmationStore`、`+ MainWakeupStore`、`+ NodeConnectionPort`、`+ NodeTransport`（原始帧传输端口，由 Portal WebSocket 适配） | 配对/鉴权/心跳/版本/撤销/状态派生；目录校验与创建编排；本地派发/事件接入/对账；确认方案状态机；本地文件授权；唤醒队列 |
| `adapters/postgres` | `+ JdbcNodeStore`、`+ JdbcNodePairingStore`、`+ JdbcNodeBindingStore`、`+ JdbcNodePreferenceStore`、`+ JdbcConfirmationStore`、`+ JdbcMainWakeupStore`、`V15__nodes.sql`；v37 `JdbcAssignmentStore` 等 | PG 持久化与迁移；唯一约束/幂等 |
| `harness` | `MossAssembly` 增量装配；`+ NodeConnectionHub`（实现 `NodeConnectionPort`，承载运行中的节点传输与请求/流复用）；`MossWebControl` 增量端点；`+ memory/InMemoryNode*Store`、`+ InMemoryConfirmationStore`、`+ InMemoryMainWakeupStore`；v37 `MossWebControl` / `MossAssembly` 增量 | 组合根、回环 Control API、节点连接注册表/请求关联、内存实现、无 PG 模式 |
| `services/portal` | `+ node/NodeGatewayHandler`、`+ node/NodeGatewayService`（WebSocket 传输适配并调用 `NodeRegistryService`/`NodeConnectionHub`）、`+ node/NodeFrontDoorFilter`、`+ node/NodeFrontDoorService`、`+ node/NodeFrontDoorWebSocketHandler`、`+ node/NodeProxyTunnel`、`+ node/NodeEmbedTicketService`、`+ node/NodeOriginResolver`、`+ node/NodeAwareHandshakeInterceptor`、`+ node/NodeAssetCache`、`+ web/NodeApiController`（指标走结构化日志与 `NodeAssetCache.stats()`，无独立指标类）；`MossPortalProperties`/`application.yml` 增量；`MossSecurityConfig`/`WorkbenchForwardController` 增量 | Node Gateway WSS 与命令/流复用；节点独立 origin 的票据/鉴权/Front Door 代理；静态资源压缩/缓存；浏览器节点设置 API；审计与指标 |
| 本地 Node Agent | `+ node-agent/`（Node.js 24，独立 npm 包；`bin: {"moss": "./bin/moss.mjs"}`） | `moss node` 入口、本地配置/凭据（0600）、SQLite 交付账本/outbox、出站 WSS 客户端、stock DSH Host 生命周期、回环 Bridge 与鉴权、Moss 主目录/项目目录创建、只读文件 RPC、HTTP/WS/SSE 隧道代理、客户端/宿主插件安装 |
| 本地 DSH 插件 | `+ node-agent/plugins/moss-node-bridge.mjs`（Host 插件）、`+ node-agent/plugins/moss-node-embed-client/`（client-capable 包） | Bridge：通过公开 `sessionController` / `workspaceRegistry` / `session/event` API 执行本地命令并回传事件；embed client：内嵌模式隐藏 DSH 侧栏、打开指定会话、通过公开 `sidebarRightTabs.register` + `sidebar.right.pane.tab` 注册只读文件面板 |
| `web/src`（服务端工作台） | `moss-runtime-plugin.mjs`（新增节点/确认 remote 与主会话唤醒循环）、`moss-workbench-client/client.js`（项目节点状态图标、设置节点分区、新建项目节点字段（项目目录自动生成）、项目详情节点信息、内嵌本地会话面板、确认卡片、默认节点偏好）、`moss-task-tools.mjs` / `moss-session-tools.mjs` / `moss-main-dispatch.mjs` / `moss-session-prompt.mjs` / `moss-role-tools.mjs`（本地派发分支、确认提案、提示词与工具目录） | 浏览器交互与模型工具接入；不直接持有节点密钥/令牌 |
| 文档/ADR | `docs/versions/v38-node-onboarding/*`、`docs/architecture/{overview,code-map}.md`、`docs/architecture/multi-node-assignment/ROADMAP.md`、`README.md`、新 ADR `0039`（`python3 scripts/next_number.py` 确认） | 架构、决策与交付记录 |

**依赖方向**：`domain ← application ← adapters ← harness/portal`，`node-agent` 与 `web/` 通过 HTTP/WSS 调 Portal/Control，不 in-process 依赖 Java；`ArchitectureTest`/`PortalArchitectureTest` 继续守门。

### 2.2 数据流

```text
浏览器（母体：Portal + 服务端 DSH 工作台）
  ├─ 设置→节点 / 新建项目节点字段 / 默认节点偏好
  │    └─ fetch /portal/api/nodes/**（OIDC session + 同源 Origin）──> NodeApiController
  │         └─ NodeRegistryService / NodePreferenceService / NodeDirectoryService
  │              └─ NodeConnectionHub ──> NodeGatewayService ──WSS──> 本地 Node Agent
  ├─ 新建/打开本地会话（工作台主区域，不跳页）
  │    └─ POST /portal/api/nodes/{id}/embed ──> NodeEmbedTicketService
  │    └─ iframe: https://<node-origin>/__moss/auth?ticket=...（独立 origin）
  │         └─ NodeFrontDoorService ── NodeGatewayService ──WSS──> Node Agent ──> stock DSH 127.0.0.1
  │              └─ 静态资源：Node Agent 压缩 ──> Portal NodeAssetCache（按 nodeId+dshVersion）
  │              └─/__moss/sessions/{id}/files ──> LocalFileService ──> Node file RPC
  ├─ 本地会话右侧文件面板（本地 DSH 内嵌 client 插件 sidebarRightTabs）
  │    └─ 同源 GET /__moss/sessions/{id}/files?path= / .../files/download
  └─ 主会话确认卡片（conversation.chat.turnTail）
       └─ GET /portal/api/confirmations?mainSessionId= → 显示 + 领一次性凭证
       └─ POST /portal/api/confirmations/{id}/confirm（OIDC + 同源 + 凭证 + 修改节点/目录）
            └─ ConfirmationService：PENDING → EXECUTING
                 └─ 服务端 Host 插件 moss-confirmations 轮询认领并执行
                      ├─ server 目标：workspaceRegistry.create + controller.create/prompt + Control Assignment
                      └─ local 目标：Control 本地目录 prepare/task/session/local-dispatch → Node Gateway

服务端 MAIN（服务端 Host 插件）
  ├─ session_dispatch / session_spawn / task_create → Control 确认方案（不创建）
  ├─ session_continue / continue_session（server）→ v37 原链路
  ├─ session_continue / continue_session（local）→ POST /moss/web/assignments/local-dispatch
  │    └─ AssignmentService + delivery(dispatched) → Node Gateway assignment.dispatch ──WSS──> Node Agent
  │         └─ Node 先 SQLite 落账再 accepted；Bridge 执行 stock sessionController.prompt
  │         └─ turn/start|end → outbox → assignment.report/turn.event ──WSS──> Portal
  │              └─ Control 写 v37 Report / session_events（幂等）→ event.ack
  │              └─ 终态 Report 入 main_wakeups → 服务端 Host 插件轮询并唤醒 MAIN（REPORT 信封）
  └─ 本地节点断线重连 → Portal 发 probe → Node 回答账本状态 → 对账（UNKNOWN/迟到 Report）

Node Agent（本机 127.0.0.1）
  ├─ 本地配置/凭据 ~/.moss/node/（0600）；ledger.sqlite（commands/events/probes/meta）
  ├─ 回环 Bridge 127.0.0.1:<随机> + 每次运行 Bearer（0600 持久化/环境注入，仅插件可见）
  └─ stock DSH Host 127.0.0.1:<随机>（独立 DSH_HOME/profiles/moss-node + 两个插件副本）
```

### 2.3 隔离 origin、内嵌与 Host 切换

- **节点 origin 模板**：Portal 配置 `moss.portal.nodes.node-origin-template`（默认生产 `https://node-{nodeKey}.{baseHost}`；本地开发可用 `http://127.0.0.1:{nodeOriginPort}` 或 `*.localhost` 形式）。`nodeKey` 由不可变 `nodeId` 派生（小写字母数字连字符），不把显示名放主机名。nginx 把该通配 Host 路由到同一 Portal 进程（复用 443；不新增节点入站端口）；DNS/TLS 通配配置属私有部署仓。
- **嵌入流程**：
  1. 工作台父页面（Portal 主 origin）打开本地会话时，调 `POST /portal/api/nodes/{nodeId}/embed {sessionId}`（OIDC 会话 + 同源检查）。Portal 校验 Principal 拥有该节点、节点在线、Session 属于当前 Principal 且 `nodeId` 匹配、任务属于该节点，签发一次性、短 TTL（60s）的 `embedTicket`，返回 `{url}`。
  2. 工作台在主区域（节点上下文栏下方）挂载 `<iframe src="{url}" />`；`url` 指向 `https://<node-origin>/__moss/auth?ticket=...&session={sessionId}`。iframe 使用 `sandbox="allow-scripts allow-same-origin allow-forms allow-popups allow-downloads"`（`allow-same-origin` 保持节点 origin 自身存储独立，源仍是节点子域/端口而非母体；禁止 `allow-top-navigation`）。
  3. `NodeFrontDoorFilter`/`NodeFrontDoorService` 校验 ticket（一次性、未过期、绑定 principal/node/session），设置 host-only、HttpOnly、SameSite=Lax、Secure（生产）的 `MOSS_NODE_VIEW` 会话 cookie（服务端随机 id，TTL 8h，绑定 principalId/nodeId），302 到 `/?moss_embed=1&moss_session={sessionId}`（不带 ticket/cookie 值到日志）。后续所有节点 origin 请求只认该 cookie；过期返回 401，embed client 通过 postMessage 请求父页面刷新 ticket。
  4. 节点 origin 上除 `/__moss/*` 外，全部请求（HTTP/SSE/`/api/remote.mux` WS）由 NodeFrontDoorFilter/NodeFrontDoorService 校验 cookie → 检查节点状态 online → 经 NodeGateway 隧道到本地 DSH；省略节点 token/DSH cookie 对浏览器不可见。
- **iframe 与 DSH**：本地 `moss-node-embed-client` 读取 `moss_session`，通过公开 `ctx.uiWorkspace.openSession(sessionId)` 打开目标会话（与现有 `moss-workbench-client` 使用同一公开入口）；内嵌模式注入作用域样式隐藏 DSH 自身侧栏；注册 `sidebarRightTabs` 文件面板（§4.4）。父页面 postMessage 仅接受 `window.location.origin === 节点 origin` 且 `event.source === iframe.contentWindow`，消息只含 `sessionId`/状态/文件面板开关；节点子页面仅接受母体 origin。
- **Host 隔离与切换**：每个节点是独立 origin，`localStorage`、`sessionStorage`、cookie 天然按节点/母体隔离，不依赖 DSH 内部 key；打开本地会话时先展示加载态，再挂载 iframe；从节点 A 切到节点 B 或回服务器会话时卸载旧 iframe（或切换前销毁其 DOM），不复用前一个 Host 的 DSH 状态。打开前和轮询中检查节点状态：离线/不兼容/已撤销/状态未知时**不挂载 iframe**，主区域展示 `interface.md` §2.4 状态页；节点变为不可用或连接中断时卸载 iframe，避免残留页面继续交互。
- **工作台预览/测试**：无真实节点时，前端用自身 store 渲染本地会话面板与状态页（与 preview 一致）；真实环境才请求 embed。Portal/工作台对 `embed` 的 404/409（节点离线/不兼容/撤销/状态未知/不可用统一 409）映射到 interface §5.3 文案。

### 2.4 信任边界与安全红线

- **单 Principal 本地节点**：一个本地 Node 只绑定一个 Principal/Workspace；Node Gateway 拒绝跨 Principal 绑定/派发/文件请求；`server` 节点继续每 Principal UID + POSIX 隔离。
- **本地文件隔离**：本地 Node 以本机用户身份运行 stock DSH；项目目录/Moss 主目录受本机 OS 用户权限保护，不是服务端 Principal UID 隔离。Node Gateway 只接受白名单命令（配对/心跳/派发/探针/session.ensure/project.prepare|validate/文件 RPC/代理帧），不开放任意 shell；文件 RPC 只读项目目录内文件；`bash` 等本地工具仍由本机用户权限约束（Tool Guard 不能替代文件权限，见 ADR 0001）。
- **Token/凭证**：node token 32 字节随机、只存 SHA-256 哈希、恒定时间比较；配对码规范化后哈希存储、一次性、短 TTL、每 Principal 只保留最新有效码（v38 不做配对/连接频率限流，列入非目标，由部署层网关约束）；本地凭据/配置/Bridge 秘密文件 0600、目录 0700；日志/审计/响应不记录 token、配对码、DSH cookie、Prompt/文件内容；Node 侧只经 `wss://` 校验真实证书，禁止 `NODE_TLS_REJECT_UNAUTHORIZED=0`。
- **本地 Bridge**：只绑 `127.0.0.1` 随机端口，每次节点运行生成随机 256-bit token，写入 `dsh-home/profiles/moss-node/bridge.json`（0600）并通过环境变量 `MOSS_NODE_BRIDGE_CONFIG` 传路径，同时从 Host 进程环境移除 URL/TOKEN（插件优先读配置文件，环境变量仅回退）；注意本地 DSH 与插件同 UID，0600 文件对该用户下的 bash 仍可读，token 隔离依赖 OS 用户边界而非进程内隔离；只接受带 token 的 loopback 请求；Host 插件 ready 后才接受命令。
- **浏览器边界**：母体页面只通过 Portal OIDC session 调 `/portal/api/**`，对修改请求校验同源 `Origin`（沿用 `NotificationApiController` 的 cookie+Origin 模式）；`/node-gateway` 不接受浏览器 OIDC、不列入母体可代理路径；节点 origin cookie 仅 host-only，不能读取母体 cookie；iframe 限制权限；不把 node token / DSH cookie 下发浏览器。
- **确认不可绕过**：模型工具只能创建/查看 `confirmation_proposals` 的展示字段；一次性确认凭证只发给 OIDC 浏览器卡片并经 Portal 校验；Control 对带 `actorSessionId`（MAIN 模型路径）且无有效 `confirmationClaim` 的项目/会话创建返回 `E_CONFIRMATION_REQUIRED`；不带 `actorSessionId` 的人工工作台路径不要求 claim（用户点击创建即确认）；模型没有调用 Portal API 的通道。

## 3. 数据模型

### 3.1 `V15__nodes.sql`

> V13 由 v37 引入（`tasks.node_id`、`sessions.node_id`、`assignments`/`deliveries`/`reports`、`session_events` 归因列）；V14 由 v44 引入（`sessions.title`、`sessions.last_read_seq`）；V15 仅增量；`sessions.title` 非空白约束落在 `V16__session_title_not_blank.sql`。Schema 以迁移文件为准。

```sql
-- Node Registry（全局），一个节点只属于一个 Principal × Workspace 绑定
CREATE TABLE nodes (
    node_id          TEXT PRIMARY KEY CHECK (node_id <> ''),
    node_name        TEXT NOT NULL CHECK (node_name <> ''),
    node_token_hash  TEXT NOT NULL UNIQUE CHECK (node_token_hash <> ''),
    agent_version    TEXT NOT NULL CHECK (agent_version <> ''),
    protocol_version TEXT NOT NULL CHECK (protocol_version <> ''),
    dsh_version      TEXT NOT NULL CHECK (dsh_version <> ''),
    moss_home        TEXT NOT NULL CHECK (moss_home LIKE '/%'),
    capabilities     JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at     TIMESTAMPTZ,
    revoked_at       TIMESTAMPTZ
);

CREATE TABLE node_bindings (
    node_id      TEXT PRIMARY KEY REFERENCES nodes (node_id),
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    workspace_id TEXT NOT NULL,
    bound_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id)
);
CREATE INDEX node_bindings_principal_idx ON node_bindings (tenant_id, principal_id, bound_at DESC);

CREATE TABLE node_pairing_codes (
    pairing_id   TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    workspace_id TEXT NOT NULL,
    code_hash    TEXT NOT NULL UNIQUE CHECK (code_hash <> ''),
    expires_at   TIMESTAMPTZ NOT NULL,
    used_at      TIMESTAMPTZ,
    used_node_id TEXT REFERENCES nodes (node_id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id)
);
CREATE INDEX node_pairing_codes_principal_idx ON node_pairing_codes (tenant_id, principal_id, created_at DESC);

CREATE TABLE principal_node_preferences (
    tenant_id       TEXT NOT NULL,
    principal_id    TEXT NOT NULL,
    default_node_id TEXT NOT NULL CHECK (default_node_id <> ''), -- 'server' 或本地 node_id
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, principal_id),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principals (tenant_id, principal_id)
);

ALTER TABLE tasks
    ADD COLUMN project_dir TEXT;
ALTER TABLE tasks
    ADD CONSTRAINT tasks_project_dir_check CHECK (
        (node_id = 'server' AND project_dir IS NULL)
        OR (node_id <> 'server' AND project_dir IS NOT NULL AND project_dir <> '' AND project_dir NOT LIKE '/%')
    );

CREATE TABLE confirmation_proposals (
    proposal_id         TEXT PRIMARY KEY,
    plan_id             TEXT,
    batch_id            TEXT,
    target_index        INTEGER NOT NULL DEFAULT 0,
    tenant_id           TEXT NOT NULL,
    principal_id        TEXT NOT NULL,
    workspace_id        TEXT NOT NULL,
    main_session_id     TEXT NOT NULL REFERENCES sessions (session_id),
    kind                TEXT NOT NULL CHECK (kind IN ('create_project', 'new_session')),
    status              TEXT NOT NULL CHECK (status IN ('PENDING', 'EXECUTING', 'CONFIRMED', 'CANCELLED', 'EXPIRED')),
    payload             JSONB NOT NULL,          -- 规范化目标（title/description/brief/label/taskId/taskRef/nodeId/projectDir/autoDir/proposedTaskId/proposedSessionId/anchorMessageId）
    confirm_token_hash  TEXT,
    expires_at          TIMESTAMPTZ NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    confirmed_at        TIMESTAMPTZ,
    completed_at        TIMESTAMPTZ,
    claim_id            TEXT,
    claimed_by          TEXT,
    lease_until         TIMESTAMPTZ,
    error_code          TEXT,
    error_message       TEXT,
    result              JSONB,
    UNIQUE (plan_id, target_index)
);
CREATE INDEX confirmation_proposals_session_idx
    ON confirmation_proposals (tenant_id, principal_id, main_session_id, status, created_at);
CREATE INDEX confirmation_proposals_lease_idx
    ON confirmation_proposals (status, lease_until);

CREATE TABLE main_wakeups (
    wakeup_id       TEXT PRIMARY KEY,
    tenant_id       TEXT NOT NULL,
    principal_id    TEXT NOT NULL,
    main_session_id TEXT NOT NULL REFERENCES sessions (session_id),
    assignment_id   TEXT NOT NULL REFERENCES assignments (assignment_id),
    report_id       TEXT NOT NULL REFERENCES assignment_reports (report_id),
    status          TEXT NOT NULL CHECK (status IN ('PENDING', 'CLAIMED', 'DELIVERED')),
    attempts        INTEGER NOT NULL DEFAULT 0,
    claimed_by      TEXT,
    claimed_at      TIMESTAMPTZ,
    lease_until     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    delivered_at    TIMESTAMPTZ,
    UNIQUE (assignment_id, report_id)
);
CREATE INDEX main_wakeups_pending_idx
    ON main_wakeups (tenant_id, principal_id, main_session_id, status, created_at);
```

- **字段语义**：
  - `nodes` 不落 `status`；`online/offline/incompatible/revoked` 由 `NodeRegistryService.statusOf`根据 `revoked_at`、连接注册表、`last_seen_at`、版本策略派生；`last_seen_at` 在 hello/heartbeat/断开时更新（断开不立即改 online 派生：以连接注册表为准；heartbeat 同时用帧内字段刷新 `agentVersion`/`dshVersion`/`mossHome`/`capabilities`，缺失字段保留旧值）。
  - `moss_home` 由节点上报、Portal 只读展示/只读参与路径提示；Portal 不据此访问节点磁盘。
  - `tasks.project_dir` 只存相对路径（`/` 分隔、无前导 `/`、无 `.`/`..` 段）；`server` 任务为 `NULL`；`relativePath` 字段保留（`tasks/<taskId>` 仅作 Control 内部/审计兼容，本地任务不创建服务端任务目录）。
  - `confirmation_proposals.payload` 存展示和校验所需最小字段，不含确认凭证明文；`confirm_token_hash` 仅在 PENDING 有待确认凭证时存在；确认转 EXECUTING 时清空、失败回 PENDING 时也清空（须重新调 `/token` 签发），终态清空。`result` 只存结果引用/文案所需事实（taskId/sessionId/assignmentId/projectDir/nodeId），不存 Prompt/Report 全文。
  - `main_wakeups` 是「本地 Report 唤醒主会话」的持久投递事实，不是 v39 任务队列；只由终态 Report 插入，Host 插件认领并 ack，MAIN 不在线时保持 PENDING（不丢唤醒）。
- **索引/约束意图**：`nodes.node_token_hash` 唯一用于认证；`node_bindings.node_id` 主键保证一个节点只能绑定一个 Principal×Workspace；`confirmation_proposals (status, lease_until)` 支持 Host 重启恢复过期执行租约；`main_wakeups` 唯一 `(assignment_id, report_id)` 保证同一 Report 只唤醒一次语义。

### 3.2 领域规则

- **`Node`**：`nodeId` 生成 `nd-<12位小写十六进制>`（DNS 安全，同时作为节点 origin 的 `nodeKey`）；`nodeName` 1–100 code point；版本字符串非空；`mossHome` 绝对路径且以 `/` 开头（Mac/Linux；v38 不做 Windows）。`NodeStatus`：`ONLINE`、`OFFLINE`、`INCOMPATIBLE`、`REVOKED`、`UNKNOWN`（读取失败/无数据时前端兜底，不落库）。
- **`ProjectDirRules`**（domain 纯函数，Control 与 Node Agent 的规则投影必须一致；Node 为最终裁决）：
  - 输入：`projectName`（非空）、`requestedDir`（可空白）、`auto`（空白即 true）。
  - 规范化：trim；统一 `/`；拒绝 NUL、绝对路径（前导 `/` 或盘符 `X:`）、`~` 开头、任何 `.`/`..` 段、空段（`a//b`）；总长 ≤ 255 code point、段数 ≤ 8。**保留**中文/字母/数字/连字符/下划线/点（非 `..`）等普通文件名字符；不自行改写用户显式填写的内部字符。
  - 自动目录（`auto` / 空白）：`slug(projectName)`：保留中文/字母/数字，其余所有字符（空白、ASCII/非 ASCII 标点、符号）按连续段转 `-`，合并连续 `-`，去首尾 `-`；总长度（含 `-`）截断 40 code point；空则 `project`；结果 `projects/<slug>`。Control 可在展示中预测；Node 创建时先确保 `projects/` 存在（非目录/符号链接拒绝，新建 0700），再对 `projects/<slug>` 原子 `mkdir`（不 `recursive:true`）；已存在目录则依次 `-2`、`-3`…（最多 `-1000`，由 Node 决定实际后缀并返回）；同名非目录文件或符号链接拒绝 `E_PROJECT_DIR_NOT_DIRECTORY`/`E_PROJECT_DIR_SYMLINK`。
  - 显式目录：若最终真实路径不存在则 `mkdir -p`（仍逐段检查无符号链接组件）；若已存在目录则复用；若已存在同名文件则拒绝；Control 另按 `(task.node_id, project_dir)` 查重，已被同节点其他项目占用时拒绝 `E_PROJECT_DIR_IN_USE`（显式重复路径不默认共享）。
  - 包含性检查：`mossHome` 必须存在且 `toRealPath()` 可解析；目标父链与目标本身（存在时）`toRealPath()` 必须在真实 `mossHome` 之内，拒绝任意符号链接组件导致逃逸；创建后的目录 `realpath` 必须以真实 `mossHome` + `/` 为前缀。
  - 错误码：`E_PROJECT_DIR_INVALID`、`E_PROJECT_DIR_ABSOLUTE`、`E_PROJECT_DIR_TRAVERSAL`、`E_PROJECT_DIR_OUTSIDE_HOME`、`E_PROJECT_DIR_SYMLINK`、`E_PROJECT_DIR_NOT_DIRECTORY`、`E_PROJECT_DIR_IN_USE`、`E_PROJECT_DIR_CREATE_FAILED`。
- **`PrincipalNodePreference`**：可选行；`defaultNodeId = 'server'` 表示显式服务器，缺失表示未设置（默认服务器）。保存时仅允许 `ONLINE` 本地节点（或 `server`），其余状态不可保存。已保存偏好之后变不可用：保留行，读取时返回 `unavailable` 原因，不自动改写/回退。
- **新建项目节点解析**（`NodePreferenceService.resolveForNewProject(principal, explicitNode)`）：
  1. 显式指定（`nodeId` 或匹配节点名）→ 校验归属与可用状态；不可用/找不到直接报对应 `E_NODE_*`，不降级。
  2. 否则读取偏好；有偏好 → 校验可用；不可用返回 `E_DEFAULT_NODE_UNAVAILABLE`（含原因），不静默回退服务器。
  3. 否则返回 `server`。
- **`Task` / `Session` 增量**：v37 `Task` 末尾 `nodeId` 保留；v38 再加末尾 `projectDir`（local 必填、server null）并保留旧构造重载；`Session` 的 `nodeId` 必须等于其任务 `nodeId`（`SessionService` 校验，不等抛 `E_SESSION_NODE_MISMATCH`）；MAIN 仍为 `server`（本版 MAIN 固定服务器）。`AssignmentService.create` 允许 `nodeId == 'server'` 或已注册且绑定当前 Principal/Workspace 的节点，并要求 `nodeId == targetSession.nodeId`；不匹配抛 `E_ASSIGNMENT_NODE_MISMATCH`，未注册/未绑定 `E_NODE_NOT_FOUND`/`E_ACCESS_DENIED`。
- **`ConfirmationProposal` 状态机**（`ConfirmationService`）：
  - `PENDING`：创建后可被用户确认/取消；过期读取/执行时转 `EXPIRED`。模型工具只能创建和读取展示字段。
  - `EXECUTING`：浏览器确认通过校验后原子进入（记录 `confirmed_at`、`claim_id`、`lease_until = now + 60s`）；Host 插件认领并续租；过期租约可由同一 MAIN 的新 Host 认领恢复（幂等）。
  - `CONFIRMED` / `CANCELLED` / `EXPIRED` 终态；终态清空 `confirm_token_hash`。
  - 执行中可恢复失败（节点离线/目录非法/瞬时错误）：Host 插件调用失败收口，状态回 `PENDING`，写 `error_code/message`，清 claim 与 token 哈希；浏览器轮询发现仍 PENDING 后重新调 `POST /portal/api/confirmations/{id}/token`，用户修改后重试。已创建的 Task/Session ID（`proposedTaskId`/`proposedSessionId`）与结果引用保留在 `payload`/`result`，重试复用，不重复创建；`new_session` 仅在确定失败（节点明确拒绝/离线/目录/任务等错误）时换新 `requestId`/`messageId`（保留 `proposedSessionId`）；结果未知（`E_NODE_TIMEOUT`/`E_NODE_DISPATCH_TIMEOUT`/`E_NODE_CONNECTION`/`E_INTERNAL`/`E_UNAVAILABLE`/`E_CONFIRMATION_TIMEOUT`/`E_CONFIRMATION_UNKNOWN`/`E_CONTROL`）保留原 ID 幂等重试（Host 执行器完成资源清理后以 `E_ASSIGNMENT_CANCELLED` 回报，不在此列）；改选项目、失败码为 `E_SPAWN_ID_MISMATCH`/`E_ASSIGNMENT_CANCELLED` 时轮换 session/request/message ID；确定失败重试仅轮换 request/message ID（保留 proposedSessionId）；结果未知保留全部 ID；执行器 Control 请求默认超时 60s（覆盖 10s dispatch/30s session.ensure 等待）。
- **`MainWakeup`**：只对本地节点终态 Report（`ready/blocked/failed/dropped`）创建；`progress/waiting` 不唤醒。状态 `PENDING → CLAIMED → DELIVERED`；租约 60s；失败释放回 PENDING 并递增 attempts（上限/退避由实现常量，超过上限记日志不再阻塞其他）。唤醒消息只含 Report 摘要/信封，不复制全文。

### 3.3 Node 本地状态与文件

Node Agent 运行时目录 `~/.moss/node/`（目录 0700）：

| 文件/目录 | 内容 | 权限/约束 |
|---|---|---|
| `config.json` | `{mossHome, portalUrl?, dshBinary?}`；`mossHome` 默认 `~/Moss`，可本地改 | 0600；启动校验可解析、无逃逸；Portal 只读上报 |
| `credentials.json` | `{nodeId, nodeToken, portalUrl, pairedAt}` | 0600；拒绝 group/other 可读；不入日志 |
| `ledger.sqlite` | 表：`commands(command_id PK, assignment_id, request_id, message_id, session_id, frame_json, state, persisted_at, delivered_at, started_at, finished_at, error_code)`、`events(event_id PK, frame_json, created_at, sent_at, acked_at)`、`probes(probe_id PK, frame_json, result_json, created_at)`、`meta(key, value)` | WAL；0600；`UNIQUE(assignment_id, command_id)`；命令先落账再交给 Bridge；事件 `acked_at` 收到 `event.ack` 才写；重连重发未 ack |
| `dsh-home/` | 独立 `DSH_HOME`，`profiles/moss-node` 含 `moss-node-bridge` + `moss-node-embed-client` | 0700；不改用户默认 DSH profile；模型 key 仅本地环境 |
| `dsh-home/profiles/moss-node/bridge.json` | 回环 Bridge 每次运行随机 token 与 URL（经 `MOSS_NODE_BRIDGE_CONFIG` 传路径；Host 环境移除 URL/TOKEN） | 0600；同 UID DSH bash 可读取（共享本机用户边界）；不写日志 |
| `run/node.lock` | 单实例锁（PID + 启动时间） | 0600；第二实例拒绝启动 |

- **本地 SQLite 语义**：`commands.state`：`PERSISTED → DELIVERED → STARTED → REPORTED | FAILED | REJECTED`；`assignment.dispatch` 先 `INSERT OR IGNORE` 再返回 `accepted`；重复 `(assignment_id, command_id)` 返回 `duplicate:true`，不二次交付 Bridge；`probe.result` 从 `commands`/`events` 导出 `known/state/executed/startedAt/finishedAt/reportKind`。
- **Node 侧目录规则**与 `ProjectDirRules` 同步实现（Node 端 `node-agent/src/project-dirs.mjs` 为实际创建者；Control 端 `ProjectDirRules` 用于预校验/展示；两端共享用例表在测试方案中固定）。

## 4. 接口

> 主契约优先：Node Gateway 协议与 Portal/Control API 是权威；Host 插件、Node Agent、前端按此实现，改形状先回写本文。

### 4.1 Node Gateway WebSocket 协议（`/node-gateway`，`moss.node.v1`）

- **传输**：Portal Spring WebSocket 端点 `/node-gateway`（不要求 OIDC 会话；握手不信任浏览器 Origin；首帧 5s 内必须是 `node.hello`，否则 4003 关闭；要求 `wss://`，仅本地开发允许回环 `ws://`）。单连接单节点；同一 `nodeId` 新连接替换旧连接（旧连接关闭 4004，审计记录）。帧为 JSON 文本；大二进制代理/文件块用 base64（v38 沿用 S1；预留 binary 分帧）。帧大小上限 `moss.portal.nodes.max-frame-bytes`（默认 1 MiB），超出拒绝/关闭。
- **`node.hello`（Node→Portal，建链首帧）**：

```json
{
  "type": "node.hello",
  "protocol": "moss.node.v1",
  "pairingCode": "MOSS-7F2K3Q9X2A",
  "nodeName": "我的 Mac",
  "agentVersion": "0.1.0",
  "dshVersion": "0.2.3-alpha.2",
  "os": "darwin",
  "mossHome": "/Users/me/Moss",
  "capabilities": { "maxSlots": 1 },
  "lastEventSeq": 42
}
```
  重连时改为 `nodeId` + `nodeToken`（不带 pairingCode）。一次连接只能二选一；两者都给/都给空 → `E_HELLO_INVALID`。
  - 瞬时内部错误（如 Portal 数据库短时不可用）：Portal 发送 `node.hello.reject E_INTERNAL` 并以 4001 关闭；Node 侧仅对永久码（`E_PAIRING_INVALID`/`E_TOKEN_INVALID`/`E_NODE_REVOKED`/`E_VERSION_INCOMPATIBLE`/`E_PROTOCOL_UNSUPPORTED`/`E_NODE_BINDING_CONFLICT`/`E_HELLO_INVALID`）停止重连，`E_INTERNAL` 按退避继续重连。
- **响应**：
  - 成功 `node.hello.ack`：`{nodeId, nodeToken?（仅配对时）, reconnected, heartbeatIntervalMs, offlineAfterMs, portalTime, minAgentVersion, minDshVersion}`。
  - 拒绝 `node.hello.reject`：`{code, message?, minAgentVersion?, minDshVersion?}` 后关闭（4001）。码：`E_HELLO_INVALID`（首帧非 `node.hello`、身份字段二选一不满足或字段非法）、`E_PAIRING_INVALID`（不存在/已用/过期/不匹配）、`E_TOKEN_INVALID`、`E_NODE_REVOKED`、`E_VERSION_INCOMPATIBLE`、`E_PROTOCOL_UNSUPPORTED`、`E_NODE_BINDING_CONFLICT`。
  - 版本检查：协议必须精确等于配置允许集合（`NodePolicy.defaults()` 默认仅 `{"moss.node.v1"}`；可用系统属性/环境变量 `moss.node.protocols`/`MOSS_NODE_PROTOCOLS`、`moss.node.min-agent-version`/`MOSS_NODE_MIN_AGENT_VERSION`、`moss.node.min-dsh-version`/`MOSS_NODE_MIN_DSH_VERSION`、`moss.node.heartbeat-seconds`/`MOSS_NODE_HEARTBEAT_SECONDS`、`moss.node.offline-seconds`/`MOSS_NODE_OFFLINE_SECONDS` 等覆盖，不按前后缀或版本区间兼容）；`agentVersion ≥ minAgentVersion` 且 `dshVersion ≥ minDshVersion`（SemVer 比较）；不满足时仍记录节点版本/lastSeen 并返回 `E_VERSION_INCOMPATIBLE`（不进入可派发状态，节点行显示 `版本不兼容`）。
- **心跳（双向）**：`node.heartbeat {seq, sentAt, lastEventSeq, agentVersion, dshVersion, mossHome, capabilities, stats:{hostReady, ledger:{commands, pendingEvents}, bufferedAmount}}`；Portal 回 `node.heartbeat.ack {serverTime, revoked?}`；Portal 记录 `last_seen_at`、更新内存连接状态；超过 `offlineAfterMs`（默认 `5 × heartbeatIntervalMs`，间隔默认 10s）未收到心跳/断开 → offline。撤销时 Portal 主动关闭连接（4002）并拒绝重连。
- **派发**：

```json
{
  "type": "assignment.dispatch",
  "protocol": "moss.node.v1",
  "commandId": "cmd_...",
  "assignmentId": "asg_...",
  "requestId": "req_...",
  "messageId": "msg_...",
  "leaseId": "lease_...",
  "nodeId": "nd-...",
  "sessionId": "s_...",
  "createSession": true,
  "projectId": "t_...",
  "projectTitle": "周报整理",
  "projectDir": "projects/周报整理",
  "envelope": { "schema": "moss.agent.v1", "...": "同 v37 Envelope v1" },
  "createdAt": "2026-12-24T..."
}
```

  - 必填/一致性：`protocol` 精确匹配；`nodeId` 与当前连接一致；顶层 `assignmentId/requestId/messageId/nodeId` 与 `envelope.metadata` 对应字段一致；`envelope.schema == 'moss.agent.v1'`、`kind == 'ASSIGNMENT'`、≥1 非空 text part；`projectDir` 为相对路径且通过 Node `ProjectDirRules`（本地目录不存在时由 Node 在 `mossHome` 内自动创建；`E_PROJECT_DIR_*` 拒绝；`hostReady=false` → `E_NODE_HOST_NOT_READY`）；`sessionId` 必填（Control 预分配），`createSession=true` 时 Node 确保本地会话/工作区存在并绑定到解析后的项目目录；`createSession=false` 时本地会话不存在 → `E_SESSION_NOT_FOUND`。`projectDir` 不再使用 S1 的绝对 `projectRoot`/`allowedRoots`。
  - Node 校验+先落账后回 `assignment.accepted {commandId, assignmentId, requestId, messageId, nodeId, duplicate, persistedAt}`；校验失败回 `assignment.rejected {commandId, assignmentId, nodeId, code, message}`（码：`E_SESSION_NOT_FOUND`、`E_NODE_ID_MISMATCH`、`E_PROJECT_DIR_*`、`E_ENVELOPE_INVALID`、`E_SESSION_CREATE_FAILED`）。`duplicate:true` 时不重新交付 Bridge、不重复执行。
  - 继续会话（human/MAIN）走 `session.ensure` 单独命令，不复用 dispatch。
- **事件/Report/outbox（Node→Portal，逐条持久化后发送；Portal ack 幂等）**：
  - `assignment.started {commandId, assignmentId, requestId, messageId, nodeId, sessionId, turn, eventId}`（Bridge 收到 turn/start）。
  - `turn.event {commandId, assignmentId, requestId, messageId, nodeId, sessionId, eventId, event:{type:'turn/start'|'turn/end', turn, seq, time, reasonKind}}`；只转发 turn 边界，不转发 token/工具正文；`eventId` Node 生成全局唯一（`evt_node_<uuid>`）。
  - `assignment.report {commandId, assignmentId, requestId, nodeId, sessionId, turn, reportMessageId, kind, summary, artifactRefs?: string[], reasonKind, eventId}`；`kind` 映射：`turn/end reason.kind=completed → ready`、`aborted` 或 `user` → `dropped`、其他/失败 → `failed`；（v38 本地节点差异说明：用户在本地 DSH 界面直接停止当前轮时，Control 不经 `session_stop`，因此本地 `aborted`/`user` 以终态 `dropped` Report 收口 Assignment；v37 服务端 `aborted/user` 仍只写 cancel 事实、不产生正常 Report，此差异为 v38 明确选择。）`summary` 取最后 assistant 文本并截断 ≤2000 code point；`artifactRefs` 只保留项目内相对路径字符串（不读取/上传内容）；`reportMessageId` 确定性生成（`msgrep_<eventId>`）；`eventId` 唯一，用于 `event.ack`。
  - `event.ack {eventId}`（Portal→Node）：Portal 完成幂等写入后发送；Node 写 `acked_at`；重复 ack 无害。
  - `assignment.rejected`（校验/目录/创建失败，不产生 Report；Control 收后把 delivery 标记 failed 或拒绝前置）。
- **Probe（Portal→Node / Node→Portal）**：重连后 Portal 自动发 `probe {probeId, assignments:[{assignmentId, requestId, commandId}]}`；Node 回 `probe.result {probeId, nodeId, entries:[{assignmentId, known, commandId?, requestId?, sessionId?, state, executed, deliveredAt, startedAt, finishedAt, eventCount, reportKind?}]}`。Control `NodeAssignmentService.handleProbe` 对已知/缺失/不一致只写对账事实（`reconciled_at`），不重发命令、不改派；未 ack outbox 由 Node 重连后自行重发，重复幂等。
- **`session.ensure`（Portal/Control→Node，Human 新建本地会话/打开前）**：`{type:'session.ensure', requestId, nodeId, sessionId, projectId, projectTitle, projectDir}` → Node 校验 `mossHome`/`projectDir`，通过 Bridge 幂等确保 workspace + `controller.create({workspaceId, sessionId})`；返回 `{type:'session.ensure.result', requestId, ok:true, sessionId, created}` 或 error `E_PROJECT_DIR_*`/`E_SESSION_CREATE_FAILED`（不覆盖已存在会话）。
- **`project.validate` / `project.prepare`（Control→Node）**：
  - `project.validate {requestId, nodeId, projectName, auto:true}`：只读检查，返回 `{type:'project.validate.result', requestId, ok, normalizedDir?, predictedDir?, errorCode?, message?}`；不创建目录，不接受用户自定义路径。
  - `project.prepare {requestId, nodeId, projectId, projectName, auto:true}`：用户确认/人工创建时真正落盘；返回 `{type:'project.prepare.result', requestId, ok, projectDir, created, errorCode?, message?}`；`projectDir` 为 Node 按项目名称自动生成并采用的相对路径（自动冲突后缀在此产生）。
- **`file.*`（Portal→Node，只读文件 RPC）**：
  - `file.list {requestId, nodeId, projectId, projectDir, path}` → `{type:'file.list.result', requestId, ok, path, entries:[{name, kind:'dir'|'file', size?, mtime?}]}`；`path` 为项目内相对路径（空串=根）；单目录最多返回 1000 项（超出 `E_FILE_TOO_MANY`）。
  - `file.download.open {requestId, nodeId, projectId, projectDir, path}` → 成功开始流（Portal 首块等待 20s 超时 503 `E_NODE_OFFLINE`、后续块 60s 无数据取消截断；LocalFileService 流等待 30 分钟）：`file.download.chunk {requestId, seq, dataBase64, last}` … `file.download.end {requestId, size}`；错误 `file.download.error {requestId, code, message}`；Portal 可发 `file.download.cancel {requestId}`；v38 不做应用层 pause/resume/credit 流控（Portal 侧消费队列有 128 块上限，溢出即取消流；响应已提交后遇流错误/超时/溢出会抛 `IOException` 中止连接而非返回完整 200；其余依赖 WebSocket 发送缓冲/帧上限与取消）。拒绝目录、不存在、越界/符号链接（`E_FILE_NOT_FOUND`、`E_PATH_ESCAPE`、`E_FILE_NOT_REGULAR`、`E_PERMISSION`）。
- **`proxy.*`（本地 DSH HTTP/WS/SSE 隧道）**：沿用 S1 帧形状并按 `NodeConnectionHub`/`NodeProxyTunnel` 统一 `requestId`/`streamId` 关联：
  - HTTP/SSE：`proxy.http.request {reqId, method, path, query?, headers(allowlist), bodyBase64? | bodyChunks?}`（>384 KiB 请求体用 `proxy.http.request.chunk {reqId, seq, final, dataBase64}` 分片）→ `proxy.http.response.start {reqId, status, headers}` → `proxy.http.response.chunk {reqId, seq, dataBase64}`*（每片 ≤384 KiB 原始字节，保证 JSON+base64 帧 < 1 MiB）→ `proxy.http.response.end {reqId}`；错误 `proxy.http.error`；取消 `proxy.http.cancel`。
  - WS：`proxy.ws.open {streamId, path, query, headers, subprotocols?}` → `proxy.ws.open.ack {streamId, ok, status?, headers?}` → `proxy.ws.frame {streamId, text?|dataBase64?, binary?}` 双向；大于 384 KiB 的 WS 消息用 `proxy.ws.frame {streamId, opcode, chunkIndex, final, dataBase64}` 分片，由对端重组；`proxy.ws.close {streamId, code, reason}`；错误/取消。
  - 规则：Node Agent 只把请求转发到本地 DSH `127.0.0.1` 的同源 path；注入本次 DSH cookie；过滤浏览器 `Cookie`/`Authorization`/hop-by-hop；响应剥离 `set-cookie`、`location` 按节点 origin 重写；不代理任意 URL/命令；流数量/缓冲区上限；Node 侧对静态资源做 gzip/br 压缩。
- **`kind`/错误码总表**：握手拒绝 `E_HELLO_INVALID`、`E_PAIRING_INVALID`、`E_TOKEN_INVALID`、`E_NODE_REVOKED`、`E_VERSION_INCOMPATIBLE`、`E_PROTOCOL_UNSUPPORTED`、`E_NODE_BINDING_CONFLICT`；派发/命令 `E_NODE_OFFLINE`、`E_NODE_NOT_FOUND`、`E_NODE_HOST_NOT_READY`、`E_NODE_ID_MISMATCH`、`E_ENVELOPE_INVALID`、`E_COMMAND_INVALID`、`E_SESSION_NOT_FOUND`、`E_SESSION_CREATE_FAILED`、`E_PROJECT_DIR_*`；浏览器/Portal 读面 `E_NODE_INCOMPATIBLE`（握手版本不兼容的读面投影）、`E_NODE_UNKNOWN_STATUS`、`E_NODE_CONNECTION`、`E_NODE_UNAVAILABLE`、`E_DEFAULT_NODE_UNAVAILABLE`（已保存偏好不可用；保存偏好用 `E_NODE_UNAVAILABLE`）、`E_NODE_BUILTIN`、`E_CONFIRMATION_REQUIRED`/`E_CONFIRMATION_BUSY`/`E_CONFIRMATION_USED`/`E_CONFIRMATION_EXPIRED`/`E_CONFIRMATION_FAILED`/`E_CONFIRMATION_NODE_FIXED`/`E_BRIEF_REQUIRED`/`E_BRIEF_TOO_LONG`/`E_SESSION_NODE_MISMATCH`/`E_ASSIGNMENT_NODE_MISMATCH`/`E_PROJECT_DIR_IN_USE`/`E_PATH_ESCAPE`/`E_FILE_*`/`E_EMBED_TICKET_EXPIRED`（embed client 上报）/`E_PROXY_INVALID`/`E_INTERNAL`。错误帧不回显 Prompt/文件内容/密钥。

### 4.2 Portal 浏览器 API 与节点 Front Door

Portal 控制器新增 `web/NodeApiController`（母体 origin，全部要求 OIDC 会话；写方法校验 `Origin == moss.portal.base-url`，沿用 `NotificationApiController` 的 cookie+Origin 模式；CSRF 规则在 `MossSecurityConfig` 中为 `/portal/api/nodes/**`、`/portal/api/confirmations/**` 放行并手工验 Origin）：

| 方法与路径 | 请求 | 响应 / 行为 |
|---|---|---|
| `GET /portal/api/nodes` | — | `{nodes:[{nodeId,name,status,reason?,lastSeenAt?,version?,agentVersion?,dshVersion?,protocolVersion?,mossHome?,builtin:boolean,revokedAt?}], defaults:{minAgentVersion,minDshVersion}, pairing:{active,expiresAt?}, preference:{defaultNodeId|null, unavailable?:{nodeName,status,reason}}}`
`server` 内置项 `{nodeId:'server',name:'服务器（内置）',status:'online',builtin:true}` 始终存在。`status` 取派生状态；读取节点 registry 失败时前端按 `interface.md` 显示未知/重试，不伪造在线。 |
| `POST /portal/api/nodes/pairing-codes` | `{}` | 生成一次性配对码：`{code, expiresAt}`；旧的有效配对码立即失效；单 Principal 只保留一个有效码；不落明文。 |
| `POST /portal/api/nodes/{nodeId}/revoke` | `{}` | 撤销本地节点（已撤销幂等 200；server 节点 400 `E_NODE_BUILTIN`）；标记 `revoked_at`、断开网关连接、审计、返回 node view。 |
| `GET /portal/api/nodes/preference` | — | `{defaultNodeId: 'server'\|nodeId\|null, unavailable?:{...}}` |
| `PUT /portal/api/nodes/preference` | `{defaultNodeId: 'server'\|nodeId\|null}` | 校验节点归属/可用后保存或清除（null=未设置）；不可用返回 400 `E_NODE_UNAVAILABLE`；返回保存后的 preference。 |
| `POST /portal/api/nodes/{nodeId}/embed` | `{sessionId}` | 校验 Principal/节点在线/Session 归属/node 匹配/项目目录 → `{url, expiresAt}`；离线/不兼容/撤销/状态未知/不可用返回 409 对应 `E_NODE_*`（`NodeApiExceptionHandler`），会话不可用 404 `E_SESSION_NOT_FOUND`；写审计。 |
| `GET /portal/api/confirmations?mainSessionId=...` | — | 当前 Principal 的 MAIN 会话的确认方案（PENDING/EXECUTING/最近终态），按创建序：`{proposals:[proposalView]}`；**不返回 token**；供卡片轮询，每 2s 调一次。 |
| `POST /portal/api/confirmations/{proposalId}/token` | `{}` | 卡片挂载/可重试时单独调用：Portal 校验 OIDC/归属后调 `ConfirmationService.issueBrowserToken`，为 PENDING 方案生成/轮换一次性 `confirmToken`（只存 SHA-256），返回 `{confirmToken, expiresAt}`；仅 OIDC 浏览器响应返回，绝不进入 Control 工具响应或日志。 |
| `POST /portal/api/confirmations/{proposalId}/confirm` | `{confirmToken, nodeId?, title?, description?, taskId?, brief?}` | Portal 直接调 `ConfirmationService.confirm`：校验 token/归属/过期/状态；`create_project` 可修改 `title`（项目名称，trim 后非空，沿用现有项目名称校验）、`description`（可留空，≤8000 字符，沿用现有项目描述校验）与节点（项目目录由服务端按确认后的 `title` 自动生成，不接受用户修改；项目提示词不在此创建流程设置，创建后可在项目详情编辑）；`new_session` 可修改目标项目（`taskId`，必须属于当前 Principal 且其绑定节点可用）与 `brief`（去首尾空白，1..4000 字），运行节点随所选项目、不可单独修改；`create_project` 不接受/不携带 `brief`，不创建会话或派发任务；校验归属/节点状态/项目属性/任务内容后原子 `PENDING→EXECUTING`，返回 `{proposal: proposalView}`（202）；实际执行由服务端 Host 插件认领。校验失败 400/409 带 `error` + `fieldError?`，方案保持 PENDING（不消耗/不锁）。 |
| `POST /portal/api/confirmations/{proposalId}/cancel` | `{confirmToken?}` | Portal 直接调 `ConfirmationService.cancel`：PENDING→CANCELLED；EXECUTING 返回 409 `E_CONFIRMATION_BUSY`；终态幂等返回当前 view。写审计（不记 token）。 |

- **节点 Front Door（节点 origin）**：`NodeOriginResolver` + `NodeFrontDoorFilter`（按 Host 直连，非母体路径）与 `NodeEmbedTicketService`：
  - `GET /__moss/auth?ticket=&session=`：消费一次性 ticket（60s，单次），设置 `MOSS_NODE_VIEW` cookie，302 到 `/?moss_embed=1&moss_session=<id>`；失败 401/403 文本页（不泄露内部细节）。
  - `GET /__moss/embed/context`：返回 `{node:{nodeId,name,status,mossHome}, sessionId, principal:{displayName}}`（仅 host cookie 认证；用于 embed client 展示/状态）。
  - `GET /__moss/sessions/{sessionId}/files?path=` 与 `GET /__moss/sessions/{sessionId}/files/download?path=`：host cookie 认证 → 校验 session 属于当前 Principal、`session.nodeId == 本节点`、任务 `project_dir`、节点 online → `LocalFileService` → Node `file.list` / `file.download` 流式响应。列表 JSON、下载 `Content-Disposition: attachment; filename*=UTF-8''...`、`Cache-Control: no-store`、`X-Content-Type-Options: nosniff`；错误映射 `interface.md` §5.4（`E_PATH_ESCAPE` 显示越界/无权限文案并审计）。
  - `GET/HEAD /__moss/assets/...` 不需要额外路由：静态资源照常走 DSH 代理，仅经过 `NodeAssetCache`。
  - 其余所有路径（含 `/api/remote.mux` WS）：host cookie → 节点 online → `NodeFrontDoorService` 通过 `NodeConnectionHub`/`NodeProxyTunnel` 隧道转发到本地 DSH；不转发母体 cookie；响应 `Location`/`Set-Cookie` 过滤/按节点 origin 重写。
- **静态资源缓存/压缩**：`NodeAssetCache` 键 = `(nodeId, dshVersion, path, query, acceptEncoding)`；仅缓存 `GET`/`HEAD` 且 200、`Content-Type` 为 JS/CSS/字体/图片等静态类型（不缓存 HTML/API/SSE/WS/文件下载）；Node Agent 在代理层对未压缩的静态响应做 gzip/br（按 `Accept-Encoding`，≥1 KiB），Portal 缓存最终字节+响应头（含 `ETag` 为压缩后内容 SHA-256 前 32 hex 字符，保留/生成 `Cache-Control`、`Vary: Accept-Encoding`）；命中缓存直接返回，`If-None-Match` 匹配返回 304；`dshVersion` 变化使键失效、节点撤销/离线时 Front Door 在读取缓存前拒绝请求、缓存超限按字节 LRU 淘汰；总字节上限 `moss.portal.nodes.asset-cache-max-bytes`（默认 64 MiB）；节点离线时 Front Door 先拒绝，不提供缓存页面。指标现状仅 `NodeAssetCache.stats()`（entries/bytes/hits/misses，无压缩比/隧道字节计数）；其余观测走结构化日志。

### 4.3 Control API 增量（`/moss/web/**`，回环 Bearer，沿用 `MossWebControl`）

v37 的 `/moss/web/assignments...`、`/moss/web/events`、`/moss/web/session/...` 保持；增量字段与端点：

| 方法与路径 | 请求（最小） | 行为 / 响应 |
|---|---|---|
| `GET /moss/web/nodes` | `?actorSessionId=`（必须 MAIN） | 模型 `node_list` 用：`{nodes:[nodeView], preference:{defaultNodeId|null, unavailable?}}`；不含 node token/内部哈希；`server` 含 always online。 |
| `POST /moss/web/tasks` | 现有字段 + `nodeId?`、`confirmationClaim?: {proposalId, claimToken}`；`actorSessionId?` | **模型路径**：带 `actorSessionId`（MAIN）且无有效 `confirmationClaim` 时返回 403/400 `E_CONFIRMATION_REQUIRED`（创建项目必须走确认卡片）；**确认执行器**带 `confirmationClaim`（校验方案 EXECUTING/claim 匹配/未过期）时允许创建提案关联项目；**人工工作台路径**不带 `actorSessionId`：`nodeId` 缺省按偏好解析；`server` 走现有 `TaskService.create`；本地节点校验归属/在线 → 服务端按项目名称生成默认 `projectDir` → `NodeDirectoryService.prepare`（`auto=true`，用户点击「创建项目」即确认，无需卡片）→ `TaskService.createLocal(..., nodeId, returnedProjectDir)`；不接受用户自定义 `projectDir`；返回 `taskView`（含 `nodeId/projectDir/node`）。 |
| `GET /moss/web/tasks/{taskId}` | 现有 | 增量返回 `nodeId`、`projectDir`、`node:{nodeId,name,status,reason?,lastSeenAt?,version?,mossHome?}`；本地任务 `cwd` 为 `null`（不暴露服务端相对路径给本地工作区）；`relativePath` 保留。 |
| `GET /moss/web/overview` | 现有 | 项目/会话摘要增量 `nodeId`、`nodeStatus`、`nodeName`、`nodeReason?`（侧栏前置图标状态）；状态来自 `NodeRegistryService` 当前视图。 |
| `GET /moss/web/session/{id}/dispatch-context` | 现有 | 增量 `nodeId`、`projectDir?`、`nodeStatus`、`canDispatch:boolean`；本地节点离线/不兼容/撤销时 `canDispatch:false` + `nodeError`；状态未知/节点注册表不可用时 `nodeStatus:unknown`、`canDispatch:false` + 状态未知文案。 |
| `POST /moss/web/tasks/{taskId}/local-sessions` | `{sessionId?}`（Human 新建会话或确认执行器复用；无 actorSessionId） | 校验 task 本地节点 online/兼容；生成/复用 `proposedSessionId`（新 id）；`NodeDirectoryService.ensureSession(nodeId, sessionId, task.projectId, task.relativeTitle, projectDir)`（`session.ensure`）；`SessionService.createLocalWorker(...)` 写入 Session 行（nodeId=task.nodeId，parent=当前 MAIN，`WORKER_CREATED` 事件）；返回 `sessionView`（含 `sessionId` 等字段）。失败无 Session 行；Node 侧 ensure 幂等。 |
| `POST /moss/web/assignments/local-dispatch` | `{actorSessionId, targetSessionId, requestId, messageId, mode:'continue'|'spawn', title?, brief, envelope, createSession?, projectDir?, commandId?}` | 仅 MAIN；校验目标 task/session 归属与节点一致、本地节点 online/兼容未撤销、`envelope` 与顶层 ids 一致；按 `(tenant,principal,requestId)` 幂等创建 Assignment；创建 delivery（dispatched + lease `now+5min`）；通过 `NodeConnectionHub`/`NodeProxyTunnel` 发送 `assignment.dispatch` 并等待 `accepted`（默认 10s，超时留 DISPATCHING/UNKNOWN，不重发）；更新 delivery（accepted→`acked_at`、rejected/发送失败→failed+cancel，按 v37）；返回 `{assignment, delivery, stage, accepted:boolean, nodeError?}`。node 离线/不兼容/撤销或状态未知/不可确认在创建 Assignment 之前直接拒绝（409/400 `E_NODE_*`），**不创建 Assignment**。 |
| `POST /moss/web/confirmations` | `{mainSessionId, kind:'create_project'|'new_session', target:{...}, planId?, batchId?, targetIndex?}` | 仅 MAIN（actor 校验）；规范化目标；解析节点（显式>偏好>server；显式 provider name/id 匹配）；本地节点必须可用（离线/不兼容/撤销直接 `E_NODE_*`，状态未知/不可确认同样拒绝，不出方案）；校验项目属性长度（title/description）或 new_session 的 taskId/label/brief；生成 `proposalId` 及 `proposedTaskId`/`proposedSessionId`/`requestId`/`messageId`（存在 payload）；写 `PENDING` 行 + `DISPATCH_PROPOSED`（或 `SPAWN_PROPOSED`）事件；响应只返回展示 `proposalView`（**不含** token）；不创建项目/会话/目录/Assignment。 |
| `GET /moss/web/confirmations?mainSessionId=&status?=` | MAIN | 返回 `proposalView[]`（展示字段 + 状态 + result/error；不含 token）；供 Host 插件/确认执行器使用。 |
| —（确认/取消/签发 token 只在 Portal 浏览器 API，不在 `/moss/web`） | — | 浏览器确认/取消走 §4.2 的 Portal 控制器通过共享 `MossAssembly` 直接调用 `ConfirmationService`；Control HTTP 没有 `confirm/token/cancel` 端点，模型工具/service token 无法确认方案。 |
| `GET /moss/web/confirmations/executions/next?mainSessionId=&runtimeId=&waitMs=25000` | Host 插件执行器长轮询 | 认领一个可执行方案：仅 `EXECUTING` 且 `lease_until` 为空/过期；返回 `{proposal, claimId, claimToken, target（已编辑）}`；设置 `claimed_by/lease_until=now+60s`；无任务长轮询等待或 204。仅 MAIN session 绑定即可；工具不暴露 claimToken。 |
| `POST /moss/web/confirmations/{id}/execution-renew` | `{claimToken}` | 续租（长执行前）；返回新 `lease_until`。 |
| `POST /moss/web/confirmations/{id}/execution-result` | `{claimToken, status:'CONFIRMED'|'FAILED', result?, errorCode?, errorMessage?}` | `CONFIRMED`：写结果事实（taskId/sessionId/assignmentId/projectDir/nodeId）与完成事件；`FAILED`（含确定/不可恢复错误，均非终态）→回 PENDING（保留已建 ID/`error`，清 claim/lease/token 哈希）供重试/取消；`CONFIRMED` 清 claim/lease/token 哈希；写 `DISPATCH_EXECUTED`/`SPAWN_APPROVED`/`SPAWN_REJECTED` 审计事件。 |
| `GET /moss/web/main-wakeups/next?mainSessionId=&runtimeId=&waitMs=25000` | Host 插件唤醒循环 | 认领该 MAIN 的 PENDING wakeup（lease 60s），返回 `{wakeupId, claimToken, assignmentId, reportId, summary, reportKind, targetSessionId, title, nodeId, …}`；无则长轮询/204。 |
| `POST /moss/web/main-wakeups/{id}/ack` | `{claimToken, delivered:boolean, error?}` | delivered→DELIVERED；失败释放回 PENDING（attempts+1，退避）；幂等。 |

- **确认执行（Host 插件 `moss-confirmations.mjs`）**：
  1. `moss-runtime-plugin`/`moss-confirmations` 在服务端 Host 启动后启动长轮询/认领循环（仅当前 MAIN 的 `mainSessionId`）；另在前台工具/remote 路径可立即触发一次 drain。
  2. 认领 `create_project`（只创建项目，不创建会话、不派发任务）：
     - **local 目标**：调用 Control `POST /moss/web/tasks`（携带 `confirmationClaim: {proposalId, claimToken}`；Control 校验后允许创建，使用 `title/description`，项目提示词留空待项目详情后续编辑，执行 `project.prepare`（Node 创建/复用目录，返回规范 `projectDir`）→ `TaskService.createLocal` 生成 Task（复用 `proposedTaskId`）；事件 `TASK_CREATED`）；`execution-result CONFIRMED`（含 taskId/projectDir）。
     - **server 目标**：插件调用 Control `POST /moss/web/tasks`（携带 `confirmationClaim`，使用 `title/description`，项目提示词留空）；`execution-result CONFIRMED`（含 taskId）。失败按既有任务创建失败回报，`execution-result FAILED`。
  3. 认领 `new_session`：目标 Task 必须存在，且可因用户在确认卡片选择其他项目而改为确认时提交的 `taskId`；运行节点继承所选任务 `nodeId`（不可在卡片单独选择）。local 目标调用 Control local-session + local-dispatch（创建 `proposedSessionId`、Assignment+Node command，`nodeId` 取所选项目，`brief=payload.brief`）；server 目标复用 v34 `session_dispatch new_session` 步骤（无 DSH approval，目标项目取确认时 `taskId`，使用 `payload.brief`）。失败按项回报。
  4. 可恢复失败（节点离线/不兼容/目录创建失败/瞬时不可用）→ `FAILED` 回 PENDING 写 `errorCode/fieldError`；已创建的 `taskId/sessionId` 保留在 payload 供重试复用；不可重试（如 Task 已归档）保持 PENDING 但提示重新生成方案/取消。重试时用户修改后的 `title/description/nodeId`（create_project）或 `taskId/brief`（new_session）覆盖 payload；`new_session` 在确定失败时生成新的 `requestId`/`messageId`（保留 `proposedSessionId`），使本地派发创建新 Assignment/新 `commandId`，避免复用已失败 delivery 永久短路；改选项目或失败码为 `E_SPAWN_ID_MISMATCH`/`E_ASSIGNMENT_CANCELLED` 时同时生成新的 `proposedSessionId`/`requestId`/`messageId`；结果未知（超时/连接/内部错误）保留原 ID 幂等重试，防止重复执行（Host 执行器完成资源清理后以 `E_ASSIGNMENT_CANCELLED` 回报，下一次确认按失败清理轮换 ID）；server 目标在执行前先按 `requestId` 查已有 Assignment：已有 Assignment 说明上次 `ctrl.create` 已成功，跳过 `ctrl.create` 直接进入恢复分支（DSH 对已有 turn 的会话再次 create 会 mint 新会话）；仅有新 Assignment 时才调用 `ctrl.create` 并把 already-exists/已存在视为成功（不依赖 `task.sessions` 台账行推断 DSH 会话存在）；`task/reserve` 之后到 prompt 成功的所有步骤纳入统一清理，但仅限本次尝试新建的资源：已确认此前无 Assignment 的新尝试失败（`ctrl.create`/`beginAssignment` 失败）会 `task/spawn-failed` 结束预留会话；本次新建的 Assignment 在 prompt 前失败会 `failAssignment` 并 `task/spawn-failed`；清理后以 `E_ASSIGNMENT_CANCELLED` 回报（保留 `E_SPAWN_ID_MISMATCH`）使重试轮换 `requestId`/`messageId`/`proposedSessionId`；prompt 超时保留 Assignment 与 session（不取消）供同 requestId 幂等重试；查询已有 Assignment/detail 自身失败视为结果未知，不清理上一轮 Assignment/Session。已有 Assignment 时跳过 `ctrl.create` 与 `beginAssignment`，查询 assignment/delivery：`CANCELLED` 抛 `E_ASSIGNMENT_CANCELLED`；delivery 已 `ackedAt` 幂等返回；未 ack 时若缺少 dispatched 先补 delivery，再以同 `requestId` 重发 prompt 并 ack（恢复崩溃窗口，依赖 DSH requestId/队列语义）。执行器把 fetch/Abort 超时映射为 `E_CONFIRMATION_TIMEOUT`、网络错误映射为 `E_CONFIRMATION_UNKNOWN`，`finish` 始终回写字符串错误码供 `definitiveFailure` 保留原 requestId。
  5. 执行租约过期（Host 崩溃/重启）：新 Host 的 `executions/next` 可重新认领过期 EXECUTING；同一 `proposalId` 的已创建 Task/Session/Assignment 按 `proposed*`/`requestId` 幂等复用，不重复创建。
- **事件接入（`NodeAssignmentService`，由 `NodeGatewayService` 调用）**：
  - `accepted`：更新 delivery（`acked_at`）并记录节点接受；若 delivery 已终态则忽略，不降级。
  - `assignment.started`：网关只做幂等校验并回 `event.ack`，不额外写业务事实列（启动事实由 `turn.event`/delivery 状态派生承载）；重复事件无害。
  - `turn.event`：写 `session_events`（`TURN_STARTED`/`TURN_ENDED`），带 `assignmentId`、`source=MAIN_ASSIGNMENT`（本地会话被派发的轮次）、`messageId`（事件对应）；`eventId` 映射为确定性 `evt_node_<nodeId>_<eventId>` 去重；不写正文/工具内容。
  - `assignment.report`：v37 `AssignmentService.appendReport`（`messageId=reportMessageId`，`kind`、`summary`、`artifactRefs`、`sourceSessionId=sessionId`）幂等；写 `SESSION_REPORTED`（target session，`source=CHILD_REPORT`，`assignmentId`、`messageId`）；终态插入 `main_wakeups`（唯一键）；完成后 `event.ack`。
  - `probe.result`：对账更新 `delivery.reconciled_at`（只写事实，不重发/不改派）；记录指标/日志；重复幂等。
  - 节点断线/撤销：对应连接状态变化；不改变已有 Assignment/Report 事实；读模型按 v37 派生 `UNKNOWN`/`DISPATCHING`。
- **主会话唤醒（`moss-runtime-plugin` 唤醒循环）**：Host 启动后循环 `GET /moss/web/main-wakeups/next`（长轮询 25s/重试间隔 2s）；对每条构造 v37 `reportEnvelope(...)`（from = 本地 target session，to = MAIN，`nodeId`），调用 `controller.prompt({sessionId: mainSessionId, requestId: 'wake_'+wakeupId, mode: 'queue', content: promptContent(text, envelope)})`；成功 `ack delivered:true`，失败 `ack delivered:false`（释放重试）；不阻塞 Host 其他事件；唤醒消息只包含摘要/结果引用，不含完整 JSONL。
- **`MossWebControl` 模型工具/读取增量**：
  - `sessionView`/`session_detail`/`overview`：附 `nodeId`、`nodeStatus`（本地会话也可读，内容来自 Control 事实；不可用时返回状态不报错）。
  - `dispatchContext`：已含 `nodeId`/`canDispatch`；`session_continue`/`session_stop` 工具根据 nodeId 分支。
  - `task_create`（MAIN 工具）：返回 `E_CONFIRMATION_REQUIRED`（提示用 `session_dispatch plan` 创建项目目标（不含 brief））；`session_spawn`（MAIN）：改为调用 `POST /moss/web/confirmations` 创建 `new_session` 方案，返回 `{status:'PENDING_CONFIRMATION', proposalId, expiresAt}`；不再走 DSH `approval.request`/旧 Attention；`session_dispatch`：
    - `action:'plan'`：目标 `create_project` 使用 `title/description`（可选 `node`；不接受 `brief`/`instructions`；确认卡片允许用户修改项目名称、描述与节点；项目目录由服务端按确认后的项目名称自动生成，不接受 `projectDir`），`new_session` 指定初始 `taskId` 与 `label/brief`（其节点绑定，节点固定不可改；确认卡片允许用户改选其他已有项目，运行节点随项目只读；确认卡片允许用户修改/补充 brief），`node` 不作为 new_session 可编辑字段；对 `create_project`/`new_session` 逐目标调用 `POST /moss/web/confirmations`（保存 `planId/batchId/index`），返回 `{planId, requiresConfirmation:true, proposals:[...展示字段无 token], limits}`；不创建任何内容。混合目标含 create/new_session 时 `execute` 返回 `E_CONFIRMATION_REQUIRED`；纯 `continue_session` 保持 v34/v37 plan/execute（server 走原链路、local 走 local-dispatch）。
    - `continue_session`（server）保持 v37 beginAssignment/controller.prompt/ack；local 改为 `POST /moss/web/assignments/local-dispatch`（不调用本地 `controller.prompt`，该会话在本地节点 Host 上）；预检 `canDispatch=false` 返回界面§5.5 文案错误，不创建 Assignment。
    - `session_stop`：目标 `nodeId != server` 返回 `E_CROSS_NODE_UNSUPPORTED`（v38 不做跨节点 stop/clearQueue；用户可在本地会话界面停止）。
  - `POST /moss/web/events` 已支持 `assignmentId`/`source`/`messageId`（v37）；本地事件只由 Portal/NodeGateway 写，不信任浏览器。
- **确认卡片的 Model 可见面**：`session_dispatch plan`/`session_spawn`/`POST /moss/web/confirmations` 的响应只含 `proposalId`、kind、显示字段（title/description/label/nodeName/nodeStatus/brief/expiresAt/status）；不含 `confirmToken`、claimToken、内部 nodeToken/cookie。提示词要求 MAIN 不得宣称已创建，只能请用户确认卡片。

### 4.4 工作台前端远程方法、DSH 公共槽位与本地插件

- **`moss-runtime-plugin.mjs` 新增 remote `mossWorkbench` 方法**（`DESCRIPTORS` 与 `web/src/moss-workbench-client/client.js` 同步）：
  - `listConfirmations({mainSessionId})` → Control `GET /moss/web/confirmations`（不含 token；token 由浏览器直接向 `/portal/api/confirmations` 取）。
  - `createLocalSession({taskId})` → Control `POST /moss/web/tasks/{taskId}/local-sessions`。
  - 其余节点列表/设置/偏好走浏览器直连 `/portal/api/nodes/**`（OIDC cookie + 同源 fetch，不走 DSH remote）。
  - 既有 `getWorkbench`/`getTask`/`createTask`/`updateTask`/`linkTaskSession` 等保持；`createTask` 请求增加 `nodeId?`（`projectDir` 由服务端按项目名称自动生成，不接受用户输入），由 Host remote 转 Control（无 `actorSessionId`，人工路径）。
- **工作台客户端 `web/src/moss-workbench-client/client.js`**：
  - 侧栏项目行复用的项目前置节点图标：`ProjectFolderIcon` 按 `nodeId/nodeStatus` 渲染：`server` 用绿色文件夹无角标，本地项目用设备（笔记本）图标 + 状态角标（在线无角标、离线斜杠、不兼容 !、已撤销 ×、未知 ?，颜色按 interface §2.1 定稿柔和语义色定义深浅 CSS 变量，随 DSH 主题切换）；不新增行内徽标；tooltip/aria-label 输出完整节点名/状态/原因；`status` 来自 `getWorkbench` overview 增量。
  - 设置新增 `settings.section` id `moss-nodes`（order 30，位于通知后账户前）：加载 `/portal/api/nodes`，渲染节点卡片（Moss 主目录、版本、状态）、配对卡片（POST pairing-codes）、撤销内联确认（POST revoke）、默认节点偏好（GET/PUT preference）；打开时 5s 轮询 + 手动刷新（页面隐藏停止）。错误/空态按 interface 文案。
  - 新建项目弹窗 `TaskCreateDialog`（`web/src/moss-workbench-client/client.js`）：加载 `/portal/api/nodes`；新增运行节点下拉（默认按偏好/服务器；不可用展示警告）；不显示项目目录输入/提示，项目目录由服务端按项目名称自动生成；`createTask` 仅提交现有项目名称/描述与 `nodeId`（不提交项目提示词/目录字段）；提交中禁用；错误映射 interface §5.2。
  - 项目详情 `TaskDetailPage`：读取 `getTask` 的 node 信息展示运行节点/版本/Moss 主目录/项目目录；不变更节点；无文件区。
  - **本地会话面板**：新增 `main` keyed panel `moss-local-session`（类似 `moss-task-detail`/`moss-attention`）；工作台 `actions.openSession(sessionId)` 先根据 store 中 session/task 的 `nodeId` 判断：`server` 走现有 `ctx.uiWorkspace.openSession`；本地则 `ctx.layout.selectPanel(null)` + 设置 activeLocalSession + `ctx.layout.selectPanel('moss-local-session')`（保持 Moss 侧栏）。面板自渲染节点上下文栏 + 加载态/不可用状态页 + iframe（`postMessage` 生命周期）；关闭/回主会话重置 panel 并卸载 iframe；轮询 `getWorkbench` 检查节点状态（2.5s 既有刷新 + 打开时 2s 状态刷新）。打开前 `POST /portal/api/nodes/{id}/embed`。
  - **文件面板入口**：只在本机会话的 DSH 右侧栏（`sidebarRightTabs` 注册）+ `sidebar.right.pane.tab` 槽位挂载只读文件视图，等价于 stock 会话右侧文件按钮；不在项目/会话其它位置另加入口。
  - **确认卡片**：注册 `conversation.chat.turnTail`（list, scope session）entry `id: 'moss-confirmations'`（priority 100；DSH list 槽位必须传 `id` 而非 `key`；卡片渲染在 turn 尾部的块级列，不塞进 28px 的 `assistant-actions` 图标行；owner 含 `turn`（TurnLocation，取其中的数字 `turn.turn`）、`seq`、`openFile`；通过注入的 `latestTurnOf(sessionId)` 从 chat snapshot `timeline.turnOrder` 取最新 turn（含 open turn；open turn 无 turn-tail，旧 tail 不得抢认领），仅当 `turn === latestTurn` 时由该 tail 认领无锚点待确认提案并写入 localStorage 锚点映射（按 session:proposalId 持久化，刷新后仍保留；未持久化的历史终态提案不堆到最新轮）；完成态保留）；组件读取 `mossWorkbench.listConfirmations`（展示字段，无 token）+ 浏览器 `GET /portal/api/confirmations`（无 token）轮询状态；对 PENDING 卡片挂载/重试前单独调 `POST /portal/api/confirmations/{id}/token` 取一次性 `confirmToken`，只存组件本地 state，不写入 localStorage/日志；仅显示当前会话；对 PENDING/EXECUTING 每 2s 轮询状态（不带 token）；渲染 create_project/new_session 卡片：create_project 渲染可编辑 `项目名称` 单行输入（预填 title，校验非空，无独立静态标题）+ 节点下拉（不显示项目目录输入/提示）+ 可编辑 `项目描述` 多行文本域（预填 description，可留空，≤8000 字符；不渲染项目提示词/本次任务，项目提示词创建后在项目详情编辑）；new_session 项目下拉（选项展示 `{项目}` + `{节点} · {状态}`，节点不可用的项目禁用并标注「不可选」），所选项目与运行节点合并展示在同一项目行（只读，`title`/`aria-label` 含「随项目绑定，不可更换」，不单独显示运行节点行）+ 可编辑 `本次任务` 多行文本域（预填 brief，校验非空且 ≤4000 字）；取消/确认按钮；确认提交 `{confirmToken,title,description,nodeId}`（create_project）或 `{confirmToken,taskId,brief}`（new_session）→ 显示 `确认中…` → 轮询终态；取消 POST cancel；错误显示在卡片内并保留编辑；完成/取消/过期展示结果文案。不依赖 `assistant-actions` 的 `useChat`/`messageId`，也不使用 `conversation.input.dock` 回退；锚定规则见 §9 Q2。
  - 窄屏样式按 interface §6；除 interface §2.1 定稿节点状态色变量（`--moss-node-*`）外，其余新样式复用现有 `--dsw-alias-*`/`--mw-*` 变量，不引入新设计系统。
- **本地 embed client（`node-agent/plugins/moss-node-embed-client/`，随本地 DSH profile 安装）**：
  - `package.json` 声明 `dsh.client`；`index.mjs` Host 侧空实现；`client.js` 通过公开 client 服务注入 `['slots','sessions','uiSession','uiWorkspace','sidebarRight','sidebarRightTabs','sidebarRightTabs'?]`（以目标 DSH 版本公开包为准；不 import 内部实现），读取 URL `moss_embed/moss_session`，调用 `ctx.uiWorkspace.openSession(sessionId)`；监听 `message`（仅接受母体 origin）打开会话/刷新状态；注入 `<style>` 隐藏本地 DSH 侧栏（`data-moss-embed="1"` 作用域选择器，仅内嵌模式）。
  - 注册右侧文件面板：`ctx.sidebarRightTabs.register({id:'@moss/node-local-files', kind:'moss-local-files', title:()=> '文件', guide:[...]})` + `ctx.slots.inject('sidebar.right.pane.tab', () => ctx.slots.register({name:'sidebar.right.pane.tab', key:'@moss/node-local-files'}, FilePaneComponent))`（模式同 DSH 自带 `session-inspector` 的公开用法）；桌面加载后调用公开 `ctx.sidebarRight.openTab('moss-local-files', {sessionId})` 默认展开；DSH 会话头原生右侧面板按钮负责开合（不修改 DSH）；面板数据走同源 `/__moss/sessions/{id}/files`、下载走 `/download`；只读、面包屑、返回上一级、空/加载/错误文案按 interface §5.4；窄屏抽屉样式沿用 DSH 响应式。
  - 不修改 DSH 源码，不调用私有 store/DOM 内部类名；仅使用公开服务与作用域 CSS。
- **DSH 公共面确认**：`uiWorkspace.openSession(sessionId)` 已由现有 `moss-workbench-client` 使用（`LocalSessionPanel`/现有工作台打开会话路径）；`sidebarRightTabs.register`（含 `keepMounted: true`）+ slot `sidebar.right.pane.tab` 是 DSH 公开插件扩展方式（现有 upstream `session-inspector` 同样使用）；embed 自动打开用成功即停的 latch（检测 active tab 为 `moss-local-files` 后不再重试，窄屏仅对自动打开执行一次 hide）；`conversation.chat.turnTail` 是公开 list slot（scope session，owner `{turn, seq, openFile}`，需 `id`）；`conversation.chat.assistant-actions` 是 28px 图标动作行，不适合承载表单卡片。Q2 已按 0.2.3-alpha.3 源码关闭；Q1（右侧面板 API 版本）仍待真实目标 DSH 环境最终确认。

### 4.5 Node Agent CLI 与本地配置

- **`moss node` 命令**（`node-agent/bin/moss.mjs`，package bin `moss`）：
  - `moss node [--portal-url <url>] [--moss-home <path>] [--runtime-dir <path>] [--dsh-bin <path>] [--profile moss-node] [--pairing-code <code>] [--foreground]`
  - 首次运行：解析/创建运行时目录（`--runtime-dir` 或 `MOSS_NODE_HOME`，默认 `~/.moss/node`）0700；加载/写 `config.json`（mossHome 默认 `~/Moss`，创建并校验 realpath）；若 `--portal-url` 给出则连接 `/node-gateway` 并提示输入配对码（TTY 不回显/不写 shell history；`--pairing-code` 仅测试/脚本可用）；收到 `node.hello.ack` 后写 `credentials.json` 0600；启动 DSH Host/Bridge/心跳。
  - 已配对：读 `credentials.json`（权限校验 0600）；`moss node` 连接并断线重连（指数退避 + 抖动，上限 30s）；收到 `E_NODE_REVOKED`/`E_TOKEN_INVALID` 停止自动重试并记录 `node_rejected` 结构化日志（无交互式提示；不自动删除凭据）。
  - `moss node status`：输出 JSON `{runtimeDir, config, pairing, credentialsFile, running}`（不含 token；不查询 DSH Host 运行状态）。
  - 信号：SIGINT/SIGTERM 优雅关闭 Bridge/DSH child 后退出；单实例锁冲突退出码非 0。
- **stock DSH Host 启动**：`moss node` 建立独立 `DSH_HOME=~/.moss/node/dsh-home`，生成 `profiles/moss-node`（最小 profile：stock dsh base + dsh-web-app + 复制 `moss-node-bridge.mjs` 与 `moss-node-embed-client/`）；调用 stock `dsh --profile moss-node --no-open --host 127.0.0.1 --port 0`（可配置 `--dsh-bin`/`DSH_BIN`；启动前用 `dsh --version` 探测版本并上报，探测失败回退 `0.0.0`；版本不兼容由 Portal hello 校验 fail closed，本地不做启动前最低版本拦截）；解析 launch URL 校验 `127.0.0.1`，交换 DSH cookie 保存在 Node Agent 内存（不落日志/不传浏览器）；崩溃退避重启并更新 hostReady（hello 时 `hostReady:false` 可连接但派发拒绝 `E_NODE_HOST_NOT_READY`，heartbeat 更新）。
- **本地模型密钥/技能/工具**：沿用本机 DSH 环境/配置/用户目录（`DEEPSEEK_API_KEY` 或其他 provider key 由本地环境提供）；Node Agent 不上传密钥、不读取/复制到 Control；本地 profile 不安装服务端 Moss 插件（`moss-runtime-plugin` 等），仅装 Bridge/embed client；本地 skills 来自 SkillMaster 用户配置/本机 DSH；不接服务端 Principal 提示词/项目提示词写入本地（项目 instructions 仅在派发 brief 中由 MAIN 生成；本地人工会话 UI 不注入服务端项目提示词——v38 明确边界，见开放问题 Q4）。
- **Node Agent 本地日志**：结构化 JSON 行仅写 stderr（无本地日志文件/轮转），仅记录类型/计数/错误码/耗时/节点名；对 token/cookie/pairingCode/prompt/文件路径内容做脱敏（文件路径只记相对/哈希或仅项目 ID；必要时记相对路径用于审计，不记文件内容）。

### 4.6 只读文件接口（LocalFileService）

- `LocalFileService`（application）：
  - `list(principal, nodeId, sessionId, relPath)`：校验 Principal 拥有 session；session.nodeId==nodeId；session.taskId 的 task.nodeId==nodeId 且 `project_dir` 非空；节点 online/兼容；递归/单级列出通过 `NodeConnectionHub.request('file.list', ...)`；返回 `{path, entries}`（大小/修改时间供 UI）。
  - `download(tenantId, principalId, nodeId, sessionId, rawPath, NodeStreamSink sink)`：同上校验后发起 `file.download.open` 流，经 sink 回调 `onChunk/onEnd/onError`，返回请求标识；`NodeFrontDoorService` 直接写 Servlet 响应流（不使用 `StreamingResponseBody`），浏览器断开触发 cancel；下载不落 Portal 持久存储（仅内存小缓冲）；记录字节数/耗时/结果。
  - 路径输入校验：端口层拒绝控制字符/NUL；`path` 以 `/` 归一为相对，拒绝绝对/`.`/`..`；Node 是最终 realpath/O_NOFOLLOW 裁决。审计只记 `projectId/sessionId/relPath/reason/bytes`，不记内容。
  - 错误码映射：`E_PATH_ESCAPE`/`E_FILE_NOT_FOUND`/`E_PERMISSION`/`E_NODE_OFFLINE`/`E_NODE_INCOMPATIBLE`/`E_NODE_REVOKED`/`E_NODE_UNKNOWN_STATUS`/`E_NODE_UNAVAILABLE`/`E_ACCESS_DENIED`；Portal 响应 400/403/404/409/503，按 interface §5.4 文案展示；不泄露绝对路径。

## 5. 关键流程与状态规则

### 5.1 配对、心跳、版本、撤销

1. 浏览器 `POST /portal/api/nodes/pairing-codes` → `NodeRegistryService.createPairingCode(principal, workspace)`：过期旧有效码、生成 `MOSS-` + 10 位 Crockford Base32（50 bit，避开易混字符）、存 SHA-256(code)、TTL 15 分钟；响应一次返回明文 code；审计 `NODE_PAIRING_CREATED`。
2. `moss node` 输入 code → `node.hello` 带 pairingCode + 元数据；Portal 按 code hash 查未过期/未使用/未撤销码（不存在/已用/过期→`E_PAIRING_INVALID`；v38 无应用层限流）；原子占用配对码并创建 `nodes` 行（token 哈希、版本、mossHome、capabilities）+ `node_bindings` 行（唯一 node_id）；随后做协议/版本兼容校验——首次配对即不兼容（含不支持的 protocol）时节点/绑定已落库（码已消费，状态派生 `incompatible`；旧节点需另行撤销清理，可重新生成配对码），返回 `E_PROTOCOL_UNSUPPORTED`/`E_VERSION_INCOMPATIBLE`；兼容时返回 `nodeId/nodeToken` 并写审计 `NODE_PAIRED`（重连不再重复写该审计）；`NodeConnectionHub.attach` 注册在线传输（状态由 `NodeRegistryService.statusOf` 派生）；Node 保存 credentials 0600。
3. `node.hello`（已有 token）：按 `nodeId` 查节点 + token hash 恒定时间比较；撤销→`E_NODE_REVOKED`；不兼容→`E_VERSION_INCOMPATIBLE`/`E_PROTOCOL_UNSUPPORTED`（先更新节点版本/lastSeen/protocol 再校验，不注册为可连接）；成功注册 online，写 `last_seen_at`；若存在旧连接，关闭旧连接（4004）。**版本不兼容状态**：`NodeRegistryService` 记录节点已知版本与 `incompatibleReason`（内存/从 nodes 的版本字段派生）；即使 hello 被拒，节点行显示 `版本不兼容` + 当前/最低版本；不派发、不代理、不文件 RPC。`node.hello.reject` 后：永久码（配对/令牌/撤销/版本/协议/绑定/hello 格式）停止重连并记录错误，仅 `E_INTERNAL` 瞬时错误按退避重连（不视为撤销）；Node 仅写结构化日志，无交互式提示。
4. 心跳/超时：Portal 更新 lastSeen；`NodeRegistryService.statusOf` 派生 status：`revoked_at != null → REVOKED`；连接存在且版本满足→`ONLINE`；版本不满足→`INCOMPATIBLE`；否则 `OFFLINE`（lastSeen null → 尚未连接）；无数据/读失败 UI 未知。工作台/设置轮询（2.5s/5s）获得新状态；节点状态变化不主动改派任何 Assignment。
5. 撤销：`POST /portal/api/nodes/{id}/revoke` → `revoked_at=now`；`NodeConnectionHub.disconnect(4002)`（Portal `NodeGatewayService.disconnectNode` 调用）；拒绝后续 hello；节点入口/项目/会话读面显示 `已撤销`；节点 origin cookie 继续请求返回 403；本地文件保留在 Mac；审计 `NODE_REVOKED`。撤销幂等。

### 5.2 项目目录与本地项目创建

- **Control 侧 vs Node 侧**：所有创建项目路径（人工弹窗/新建项目确认/MAIN 提案执行）都由服务端按最终项目名称（确认卡片编辑后的 `title` 或弹窗输入）生成默认 `projectDir`（`auto=true`），最终调用 `NodeDirectoryService.prepare(nodeId, projectId, projectName, auto:true)` → `NodeConnectionHub.request('project.prepare')`；Node 按 §3.2 在本机创建/复用目录并返回实际相对 `projectDir`；Control 将返回 `projectDir` 存入 `tasks.project_dir`，`node_id` 存节点。**确认前不调用 prepare**（不落盘；不接受用户自定义目录）。
- **人工新建项目**：弹窗加载 `/portal/api/nodes` → 选择运行节点（不填写项目目录，系统按项目名称自动生成）→ 提交 `remote.createTask`（Host 插件 → `POST /moss/web/tasks` 无 actorSessionId）→ Control 解析节点（显式/偏好/服务器；偏好不可用→`E_DEFAULT_NODE_UNAVAILABLE`）、校验、prepare、`TaskService.createLocal`（不建服务端任务目录）、`TASK_CREATED`、返回 task view；失败映射 interface §5.2；成功后侧栏出现新项目，节点状态由 overview 返回。
- **MAIN 创建项目**：提案创建时只解析节点/预测目录/校验语法（不 prepare），不创建任何内容；用户卡片确认（可改项目名称/描述/节点，目录按最终名称自动生成；项目提示词不在创建卡片填写，创建后在项目详情编辑）→ 校验 → `ConfirmationService` EXECUTING → Host 执行器调用 Control 创建 Task（只创建项目）；不创建会话、不派发任务；失败回 PENDING/错误。
- **节点不可用**：创建前/确认时/Node prepare 时节点离线/不兼容/撤销/状态未知分别拒绝（离线/不兼容/撤销返回 `E_NODE_OFFLINE`/`E_NODE_INCOMPATIBLE`/`E_NODE_REVOKED`；状态未知/不可确认按实现返回对应 `E_NODE_*`，不降级服务器）；不创建 Task（若在 prepare 之前失败）；若 Node 执行失败，无 Control 写入；若 prepare 已成功而后续 DB 失败，目录残留可被下次重试复用（同一 projectId/路径）：Node Agent 在 SQLite `meta` 持久化 `projectDir:<projectId>`，同一 `projectId` 再次 `project.prepare` 直接返回既有相对目录，不重复创建/追加后缀。

### 5.3 本地会话创建、打开与状态页

- **MAIN 确认新建会话（local）**：执行器调用 Control `POST /moss/web/tasks/{id}/local-sessions` 或 confirm 执行内步骤：生成 `proposedSessionId` → `session.ensure`（Node 创建/复用本地 DSH session）→ 写 Session row（taskId、nodeId=task.nodeId、parent=MAIN、role WORKER）→ `assignment.local-dispatch`（实际执行顺序：`local-sessions` 先 `session.ensure` 写 Session row，再 `local-dispatch` 且 `createSession:false`；若 ensure 失败不写 Session/Assignment）。Prompt 经 Assignment dispatch 携带 brief/Envelope；Node Bridge 对已存在本地 session 调 `controller.prompt`。
- **MAIN 确认新建项目（local）**：prepare → Task（记录 title/description/nodeId/projectDir，项目提示词留空待项目详情编辑）→ 完成；不创建 local session，不创建 Assignment（启动任务/会话走新建会话确认）。
- **Human 新建本地会话**：侧栏/项目详情新建会话按钮 → `remote.createLocalSession(taskId)` → Control `/local-sessions`：节点在线校验、proposedSessionId、`session.ensure`、Session row、`WORKER_CREATED`；返回 session；工作台打开本地会话面板（无初始 prompt，用户可在内嵌 composer 输入）。
- **打开本地会话**：`openSession` 识别 nodeId → 设置 `moss-local-session` panel → 以 `POST /portal/api/nodes/{id}/embed` 获取 iframe URL；打开前若 node 不可用直接渲染状态页，不请求 embed；iframe 加载后 embed client 打开 session 并展开文件面板。节点状态轮询发现 offline/incompat/revoked/unknown → 卸载 iframe，状态页；连接中断错误由 iframe onerror/Portal 503 或 postMessage 上报 → 显示 `与本地节点的连接中断。` + 重新连接（重新走 embed/open）；`回到主会话` 关闭 panel 并 `uiWorkspace.openSession(mainSessionId)`/selectPanel(null)。
- **切换**：从本地 A 到本地 B 或服务器：先卸载/置 loading，再按目标（服务器会话→selectPanel(null)+openSession；本地→重建/替换 iframe）；同一节点不同会话也重新加载 iframe 或 postMessage 打开新 session；不保留旧 iframe DOM/状态。状态页只替换主区域内容，Moss 侧栏与节点上下文栏保留。

### 5.4 本地 Assignment 生命周期、Report、outbox 与唤醒

1. **发起（continue/local）**：`session_continue` / `session_dispatch continue_session` 先取 `dispatch-context`：`canDispatch=false` → 工具返回界面 §5.5 文案错误，不建 Assignment；否则生成 `requestId`/`messageId`、`assignmentEnvelope`（nodeId=local）；调用 Control `POST /moss/web/assignments/local-dispatch`（`actorSessionId`, target, mode, title, brief/envelope）。Control 再次校验在线/归属；创建/复用 Assignment（`requestId` 幂等）；创建 delivery dispatched + lease；发送 `assignment.dispatch`；等待 Node `accepted`（成功更新 delivery acked，返回 stage RUNNING/DISPATCHING；rejected/超时按规则）。**没有任何本地离线等待 Assignment**：在线检查在 Assignment 创建前；创建后瞬时断线则保留事实（DISPATCHING/UNKNOWN），不重发/不改派。
2. **Node 执行**：Gateway 收帧 → 校验（§4.1）→ 写入 SQLite（`INSERT OR IGNORE` commands；若已存在返回 `accepted duplicate:true`）→ 返回 `accepted` → 投递 Bridge 命令（长轮询/推送）→ 插件确保 workspace/session（`workspaceRegistry.create(projectDir, projectTitle)` + `controller.create({workspaceId, sessionId})` 若 createSession）→ `controller.prompt({sessionId, requestId, mode:'queue', content: readableTextParts})`（AbortSignal 必传）→ turn/start → `assignment.started`/`turn.event` → outbox；turn/end → 映射 Report/`assignment.report`/`turn.event` → outbox；失败（prompt/session 创建）→ `assignment.rejected`/`failed` Report（按可恢复性）与本地 `commands.state=FAILED`。
3. **回传**：Node outbox 事件逐条 WSS 发送（顺序保持每 assignment；portal ack 后才 `acked_at`）；Portal `NodeAssignmentService` 幂等写入 v37 Report/事件/唤醒；`event.ack`；重复事件按 `eventId`/`reportMessageId` 幂等；断线期间事件留在 SQLite，重连后按创建顺序重发（`hello.lastEventSeq` 仅观测/去重提示，不做游标丢弃）。Control 对重复 `accepted` 不降级 stage。
4. **probe 对账**：重连后 Portal 查询该节点 DISPATCHING/UNKNOWN 的 Assignment，发 probe；Node 回账本状态；Control 只写 `reconciled_at`/日志/指标；Node outbox 继续补传未 ack 的终态 Report；迟到 Report 写入后 stage 自动 `REPORTED`。
5. **唤醒 MAIN**：Report 写入并产生终态时（`ready/blocked/failed/dropped`）在同一事务/幂等写 `main_wakeups`（唯一键）；服务端 Host 唤醒循环长轮询认领、构造 `reportEnvelope` 并向 MAIN prompt（`requestId=wake_<wakeupId>` 幂等）；成功后 ack DELIVERED；失败释放重试；不复制 Report 全文；主会话 UI 按 v37 信封卡片展示。若 MAIN 不在线/Host 未启动，wakeup 保持 PENDING，启动后补投（不是任务队列）。
6. **撤销/离线**：节点断开 → 连接离线；进行中 Assignment 不自动失败/改派，读面按 v37 派生 UNKNOWN；撤销后 Node 不能重连，已有事实保留；不创建新派发/文件/代理请求（明确错误）。
7. **停止/清队**：本地会话内 stock DSH UI 的停止直接经节点 origin 代理到本地 DSH；MAIN `session_stop` 对本地节点返回 `E_CROSS_NODE_UNSUPPORTED`（v39 做跨节点控制语义）；不写假 cancel 事实。

### 5.5 确认方案状态机与执行

```text
创建（工具：session_dispatch plan / session_spawn）
  → PENDING（persist payload；不创建任何实体；expires_at = now + 15min）
      ├─ 用户取消 → CANCELLED（终态；无副作用）
      ├─ 过期（读取/执行时）→ EXPIRED（终态；无副作用）
      └─ 浏览器 POST /portal/api/confirmations/{id}/token（签发/轮换 token）
           └─ POST confirm(token, edits) 只读校验（存在/归属/状态 PENDING/未过期 + token + 编辑与节点/任务合法性）
                ├─ 校验失败 → 保持 PENDING（不改状态、不消耗 token；若已过期先转 EXPIRED 返回 E_CONFIRMATION_EXPIRED）
                └─ 校验通过 → 原子 PENDING→EXECUTING（清 token 哈希，claim_id=claimToken 种子，lease 60s）
                     ├─ Host 执行成功 → CONFIRMED（终态；清 claim/lease/token 哈希）
                     ├─ 可恢复失败 → PENDING（errorCode，清 claim/lease 与 token 哈希，保留已建 ID；浏览器需重新调 POST token 获取新 token）
                     └─ 不可恢复失败 → 仍回 PENDING + error（用户可修改后重新取 token 重试，或取消），超时自动 EXPIRED；用户取消仅 PENDING→CANCELLED，EXECUTING 取消返回 E_CONFIRMATION_BUSY
```

- **确认凭证**：`ConfirmationService.issueBrowserToken(principal, proposalId)` 只在 Portal OIDC 控制器路径调用；生成/轮换随机 256-bit token，存 SHA-256，返回明文一次；卡片组件挂载或重试前调用 `POST /portal/api/confirmations/{id}/token` 获取并仅保存在组件内存，不写 localStorage/事件/日志；`confirm` 时 Portal 控制器校验当前 Principal 归属后调用 `ConfirmationService.confirm`（服务层再验 token 哈希），Control HTTP 与模型工具均无确认/签发端点。
- **确认校验顺序**（`ConfirmationService.confirm`）：
  1. 只读校验方案：存在、属于当前 Principal/MAIN、状态 PENDING、未过期（已过期则先转 `EXPIRED` 并返回 `E_CONFIRMATION_EXPIRED`）；token 哈希恒定时间匹配。此步不改变状态、不消耗 token；非 PENDING 按状态区分 409 `E_CONFIRMATION_BUSY`/`E_CONFIRMATION_USED`/`E_CONFIRMATION_EXPIRED`。
  2. 合并 edits 并纯校验（仍不改变状态、不消耗 token）：`create_project` 可改 `title`（项目名称，trim 后非空、沿用现有项目名称校验，空返回字段错误 `项目名称不能为空`）、`description`（可留空，≤8000 字符，沿用现有项目描述校验）与 `nodeId`（节点名/id）；项目目录不接受用户/卡片修改，由服务端按确认后的 `title` 生成默认 `projects/<slug>`；`new_session` 可改 `taskId` 为目标项目（必须属于当前 Principal、未归档，且其绑定节点可用；节点随所选任务继承）与 `brief`（trim 后 1..4000 字，空/超长返回字段错误 `E_BRIEF_REQUIRED`/`E_BRIEF_TOO_LONG`），不可单独改 `nodeId`（传不同值返回 `E_CONFIRMATION_NODE_FIXED`），项目名称/`projectDir` 取自所选任务不可改；`create_project` 不接受/不携带 `brief`/`instructions`，项目提示词留空待项目详情后续编辑；新建会话标题不可编辑。节点必须属于当前 Principal 且状态可用（`online`）；离线/不兼容/撤销/未知返回相应 `E_NODE_*` 字段错误。校验失败保持 PENDING，可修改后重试（token 仍有效）。
  3. 通过后原子 `UPDATE ... WHERE status='PENDING'` 转 EXECUTING：写入合并后的 payload、清 token 哈希（token 一次性）、写入 claim 种子（`claim_id`）与 lease；并发竞争者按当前状态返回 409/相应错误。
  4. 目录检查（仅内部自动生成路径）：Control 按项目名称生成默认相对目录（`ProjectDirRules` 规范化/冲突后缀）+ 同节点其他项目占用检查；Node 文件系统真实确认/创建在 Host 执行阶段（`project.prepare`，拒绝逃逸/符号链接/同名文件）。
- **执行恢复**：Host 启动/循环中 `executions/next` 返回 EXECUTING 且租约过期的方案；执行前 revalidation（节点是否仍 online；任务未归档等）；幂等复用 `proposedTaskId`/`proposedSessionId`/`requestId`；若 Task/Session 已存在，跳过创建，只补后续步骤；结果写回；重复 `execution-result` 以 claimToken 幂等拒绝/返回当前 proposal。server `new_session` 重试时先按 `requestId` 查已有 Assignment：命中则跳过 `ctrl.create`/`beginAssignment`，再查 delivery 是否已 ack，已 ack 直接成功，否则补 dispatched 后幂等重发 prompt；查询已有 Assignment 或 detail 自身失败时视为结果未知，不做 `failAssignment`/`spawn-failed` 清理，保留上一轮 Assignment/Session；只有本次新建且由本次调用负责的 Assignment 在 prompt 前失败才清理，清理后以 `E_ASSIGNMENT_CANCELLED` 回报，使下一次确认轮换 `requestId`/`messageId`/`proposedSessionId`；prompt 超时保持 Assignment/Session 并保留原 ID 供幂等重试。
- **执行认领约定（claimToken 语义）**：`claimToken` 即认领时生成的 `claimId`（`clm_` 前缀），两个响应字段值相同；`confirmation_proposals.claim_id` 存储当前认领的 `claimId`，没有单独 claimToken 列。`executions/next` 只认领 `EXECUTING` 且 `lease_until` 为空/已过期的方案，覆盖 `claim_id` 与 lease；旧 claim 随即失效（renew/result 校验 `claim_id` 相等）。`CONFIRMED` 与 `FAILED` 均清空 `claim_id`/`claimed_by`/`lease_until`，并清 token 哈希；`FAILED` 回 PENDING 后须重新调 `POST /portal/api/confirmations/{id}/token` 取新 token 才能再次确认。`main_wakeups` 同理：认领返回 `claimId`/`claimToken` 同值，租约过期可被新认领覆盖，旧 claim 的 ack 被拒绝。
- **审计**：`DISPATCH_PROPOSED`/`SPAWN_PROPOSED`（创建方案，v37 `session_events` 保留）；Portal `portal_events` 记 `NODE_CONFIRMATION_CONFIRMED`/`NODE_CONFIRMATION_CANCELLED`/`NODE_CONFIRMATION_EXPIRED`/`NODE_CONFIRMATION_EXECUTED`/`NODE_CONFIRMATION_FAILED`（`ConfirmationService` 写入，不含 token）；不把 token 明文写入日志/事件/payload。

### 5.6 节点 Gateway 连接与代理细节

- **连接注册表**：`harness/NodeConnectionHub`（实现 `NodeConnectionPort`）维护 `ConcurrentHashMap<nodeId, NodeConnectionHub.Connection>`，由 `MossAssembly` 注入各 application service；Portal `NodeGatewayService` 通过适配 `NodeTransport` 把 WebSocket 会话 `attach/detach` 到 Hub（避免 MossAssembly 反向依赖 Spring/Portal）；`NodeConnectionHub` 封装 transport、`ConcurrentHashMap<requestId, CompletableFuture<Map<String,Object>>>` 与流关联；`NodeProxyTunnel` 负责 HTTP/WS 关联与分片重组；发送使用 `ConcurrentWebSocketSessionDecorator(session, sendTimeLimit=10s, bufferSizeLimit=1MiB)`（Portal 现有 WS 装饰模式 `MossWebSocketHandler` 可复用），写阻塞按会话串行；v38 不做应用层单节点并发流上限或逐流未确认字节上限（仅保留传输层帧/缓冲上限与取消）；关闭时取消所有 pending future、关闭本地浏览器流、清理缓存引用。
- **HTTP/SSE 隧道**：`NodeFrontDoorService` 或 `NodeFrontDoorWebSocketHandler` 解析请求生成 `reqId`/`streamId`；转发请求头白名单（与 `ProxyHeaders.copyRequest` 类似，不转发母体 Cookie/Authorization）；Node 端注入本地 DSH cookie、提交到 `127.0.0.1` DSH base；`proxy.http.response.chunk` 到达写 Servlet 响应并 flush（SSE 加 `Cache-Control:no-cache`/`X-Accel-Buffering:no`）；浏览器断开/取消 → 向 Node 发 `proxy.http.cancel`，Node 取消本地请求；Node 端响应按帧分片（≤384 KiB 原始字节/片）避免超过网关 1 MiB 帧上限；首事件无响应 60s 返回 504、非 SSE 事件间隔 30s / SSE 事件间隔 60s 无数据即取消流（无可配置 30 分钟总超时；`file.download` 流等待 30 分钟来自 `LocalFileService`）；响应 `OutputStream` 延迟到首块 chunk 才获取：Start 后、首块前收到上游错误先 `reset()` 清除上游头再返回 502 JSON，等待超时/线程中断先取消上游并 `reset()` 后返回 504 JSON；HEAD 响应在写回头后取消上游流，避免无人消费的流泄漏；HTTP 事件队列有界 1024 条，溢出转 `E_NODE_OVERLOAD`；WS 消息有 64 MiB 上限与分片，不做应用层背压；错误映射 502/503/504 JSON/HTML按页面类型。
- **节点 origin 的路由与安全**：`NodeFrontDoorFilter`/`NodeFrontDoorService` 只接受配置模板匹配 Host；若 Host 不属于节点模板 → 走现有母体逻辑；`MossSecurityConfig` 对节点 origin 请求不做母体 OIDC 认证（由 host cookie 校验），但 `/__moss/auth` 必须无 cookie 可访问；`/__moss/**` 不转发到 DSH；禁止节点 origin 访问母体 `/portal/api/**`（Host 路由隔离）；CSRF 对 `/node-gateway` 不适用 WebSocket；WebSocket 握手 `/api/remote.mux` 在节点 origin 由 `NodeFrontDoorWebSocketHandler` 校验 cookie 并接管，与母体 `MossWebSocketHandler` 分离。
- **静态缓存**：见 §2.3/4.2；`NodeAssetCache` 在 Front Door 与隧道之间，按 `nodeId+dshVersion` 隔离；缓存条目包含 status/headers/body（byte[]），LRU/按字节淘汰；访问计数用于指标；不缓存含 `Set-Cookie` 或 `Cache-Control:no-store` 响应；`dshVersion` 改变时换键失效；节点撤销/离线时先拒绝不读取缓存。

## 6. 文件与代码影响面

| 文件 / 目录 | 变更 |
|---|---|
| `core/domain/.../Node*`、`PrincipalNodePreference.java`、`ProjectDirRules.java`、`ConfirmationProposal.java`、`ConfirmationStatus.java`、`MainWakeup.java`、`Task.java`、`Session.java`、`Assignment*`（v37 已存在） | 新增领域记录/枚举/纯函数；`Task.projectDir` 末尾字段+旧构造；`Session`/`Task`/`Assignment` node 一致性校验 |
| `core/application/.../NodeRegistryService.java`、`NodePreferenceService.java`、`NodeDirectoryService.java`、`LocalFileService.java`、`ConfirmationService.java`、`MainWakeupService.java`、`NodeAssignmentService.java`、`AssignmentService.java`、`TaskService.java`、`SessionService.java`；`port/Node*`、`ConfirmationStore`、`MainWakeupStore`、`NodeConnectionPort` | 新增服务/端口；`AssignmentService.create` 支持本地节点+node 一致性；`TaskService` 本地创建；`SessionService` 本地 worker/node 校验、`link`/reserve 增量 |
| `core/adapters/postgres/.../JdbcNode*Store.java`、`JdbcConfirmationStore.java`、`JdbcMainWakeupStore.java`、`JdbcTaskStore.java`、`JdbcSessionStore.java`、`JdbcAssignmentStore.java`、`V15__nodes.sql` | 迁移与存储实现；契约测试 |
| `core/harness/.../MossAssembly.java`、`+ NodeConnectionHub.java`、`MossWebControl.java`、`memory/InMemoryNode*Store.java`、`InMemoryConfirmationStore.java`、`InMemoryMainWakeupStore.java`、`DshWebHost.java`（如环境/插件） | 装配、Control 端点、内存实现；`MossWebControl` 新路由/视图字段/确认门禁 |
| `services/portal/.../node/*`（`NodeGatewayHandler`、`NodeGatewayService`、`NodeProxyTunnel`、`NodeFrontDoorFilter`、`NodeFrontDoorService`、`NodeFrontDoorWebSocketHandler`、`NodeOriginResolver`、`NodeAwareHandshakeInterceptor`、`NodeEmbedTicketService`、`NodeAssetCache`）、`web/NodeApiController.java`、`config/MossPortalProperties.java`、`application.yml`、`security/MossSecurityConfig.java`、`web/WebSocketConfig.java`、`web/WorkbenchForwardController.java`、`web/NotificationApiController.java`（模式参考） | Node Gateway/Front Door/浏览器节点 API/配置/安全规则；不改现有母体代理默认路由（Server 路径行为不变） |
| `node-agent/`（新目录）：`bin/moss.mjs`、`src/node-agent.mjs`、`src/config.mjs`、`src/credentials.mjs`、`src/ledger.mjs`、`src/gateway-client.mjs`、`src/dsh-host.mjs`、`src/bridge-server.mjs`、`src/project-dirs.mjs`、`src/file-rpc.mjs`、`src/tunnel-proxy.mjs`、`plugins/moss-node-bridge.mjs`、`plugins/moss-node-embed-client/`、`test/*.test.mjs`、`package.json` | 新的本地 Node Agent 包；无 Java 依赖；测试用 fake DSH + Bridge/账本/代理/目录脚本化测试（未提交真实 stock DSH 冒烟脚本） |
| `web/src/moss-workbench-client/client.js`、`web/src/moss-runtime-plugin.mjs`、`moss-confirmations.mjs`（新独立插件或 runtime 内模块，建议独立）、`web/src/moss-main-dispatch.mjs`、`moss-session-tools.mjs`、`moss-task-tools.mjs`、`moss-session-prompt.mjs`、`moss-role-tools.mjs`、`install-profile.mjs`、`core/harness/src/main/resources/tool-catalog.json`（工具目录基线） | 工作台 UI、remote、确认执行器、本地派发分支、工具门禁/提示词、插件安装；不修改 `web/src/moss-tool-guard.mjs`（服务端工具目录基线需更新并测试） |
| `services/portal/src/test/**`、`core/harness/src/test/**`、`core/**/src/test/**`、`web/test/*.test.mjs`、`node-agent/test/*` | 新增/更新测试：Node registry/契约/迁移、网关协议、代理/缓存/Front Door、确认状态机、工作台/插件契约、Node Agent SQLite/Bridge/目录/文件；保留 v27/v33/v34/v35/v37 回归 |
| 文档：`docs/architecture/{overview,code-map}.md`、`docs/architecture/multi-node-assignment/ROADMAP.md`、`README.md`、ADR `0039`、`docs/versions/v38-node-onboarding/{prd,interface,technical-design,test-plan}.md` | 同步实现与决策；`V15` 仅在实现阶段建；ADR 编号定稿前 `next_number.py --claim` |

**不做/不动**：不修改 `core/adapters/dsh` 的 DSH 内核/包；不修改 `@deepseek-ai/*`；不改 Android/TWA/通知客户端；不新增 v39 调度器/队列/槽位/任务总台；不实现外部 A2A Gateway；不建共享挂载/自动同步。

## 7. 分期

每一期独立可测；验收编号对应 PRD A1–A16，详见测试方案（第 4 关）。

| 期 | 交付 | 验收 |
|---|---|---|
| **v38-A 数据与领域** | V15 迁移 + `Node*`/`ProjectDirRules`/`Confirmation*`/`MainWakeup` 领域与 PG/内存 store、`Task.projectDir`、`AssignmentService`/`TaskService`/`SessionService` 增量、契约/迁移测试 | A1 部分、A4、A10 基础；迁移幂等/约束；内存与 PG 契约一致 |
| **v38-B Node Gateway 与 Registry** | `NodeRegistryService`、配对码/token 哈希、hello/心跳/版本/撤销/状态派生、`NodeGatewayHandler`/`NodeConnectionHub`/`NodeProxyTunnel`、Portal 节点 API（列表/配对/撤销/偏好/项目目录预校验）、审计/指标骨架、fake Node/协议单测 | A1、A2（认证/撤销/版本/配对负路径）、A14（状态源）；T1–T6、T39–T41 基础 |
| **v38-C Node Agent 本地运行时** | `node-agent/` CLI/config/credentials/ledger、stock DSH Host 生命周期、回环 Bridge 鉴权、Bridge/embed 插件、`project-dirs`/`file-rpc`、目录/文件/账本单测、监听仅 127.0.0.1 检查（真实 stock DSH 冒烟需人工在具备 DSH/模型 key 环境执行，当前未提交自动化脚本） | A3、A4 目录自动创建/拒绝/逃逸、A10 Node 侧、A11 白名单命令；录音/脱敏扫描 |
| **v38-D Portal Front Door、代理与文件** | 节点 origin 模板、embed ticket/cookie、NodeFrontDoor HTTP/WS/SSE 代理、`NodeAssetCache` 压缩/缓存、`LocalFileService`、`/__moss` 文件 API、`NodeAssetCache`/代理/鉴权测试 | A7、A8 后端、A9、A10 Portal/文件、A11 代理/文件审计；T21–T32 基础 |
| **v38-E 本地派发、Report、probe 与唤醒** | `local-dispatch`、`NodeAssignmentService` 事件接入（accepted/turn/report/probe）、outbox ack、`MainWakeupService` + Host 唤醒循环、`moss-session-tools`/`moss-main-dispatch`/`moss-runtime-plugin` 本地分支、`session_stop` 跨节点 guard | A5、A6、A10/A11 事件审计、A12 回归（v37 server 行为）；T13–T20 |
| **v38-F 确认方案与默认节点偏好（服务端）** | `ConfirmationService` + 端点、token 签发/校验/取消/过期/租约恢复、`moss-confirmations.mjs` 执行器、工具门禁（`task_create`/`session_spawn`/`session_dispatch`）、`moss-session-prompt`/工具目录、默认节点偏好 API/规则与回归 | A15、A16、A14 偏好/状态、A1 偏好跨 Principal；T42–T46 |
| **v38-G 工作台与本地会话 UI** | 侧栏项目前置节点状态、设置节点分区+默认偏好、新建项目节点/目录字段+校验、项目详情节点信息、本地会话 panel + iframe/状态页/切换、本地 embed client + 右侧文件面板、确认卡片（turnTail，id=moss-confirmations）+ 轮询/编辑/错误文案、窄屏 | A8 真实浏览器、A14 UI、A15 卡片交互、A16 设置、界面 §2–§6 文案/状态/窄屏走查 |
| **v38-H 收口** | 全量 `mvn -B -f core/pom.xml verify`、`python3 scripts/check_docs.py`、真实本地双节点/断线/撤销/缓存验证、ADR 0039、`overview.md`/`code-map.md`/`ROADMAP.md`/`README.md` 同步、PR 五节与关卡清单 | A12、A13、全量审计；无 blocker/high；PR 只含本交付单元 |

## 8. 安全、审计、可观测与指标

- **审计**：扩展 `PortalEventType`（`core/application/.../audit/PortalEventType.java`）并写 `portal_events`：`NODE_PAIRING_CREATED`、`NODE_PAIRED`、`NODE_PAIRING_DENIED`、`NODE_AUTH_DENIED`、`NODE_REVOKED`、`NODE_PROXY_DENIED`、`NODE_FILE_ALLOWED`（detail 含 nodeId/projectId/sessionId/relPath/bytes? 仅必要）、`NODE_FILE_DENIED`（reason）、`NODE_DISPATCH_ACCEPTED/DENIED`、`NODE_CONFIRMATION_CONFIRMED/CANCELLED/EXPIRED/EXECUTED/FAILED`；detail 为稳定 JSON/键值摘要，不含 token/配对码/cookie/Prompt/文件内容/完整绝对路径（文件路径只相对项目内或哈希；节点上报并授权只读展示的 `mossHome` 配置本身不在此限）。v37 `session_events` 继续承担 Assignment/Turn/Report 归因与 `DISPATCH_*`/`SPAWN_*` 审计。
- **脱敏**：日志/响应/错误消息统一不输出 node token、pairing code、confirm token、claimToken、DSH launch token/cookie；Node Agent 日志对路径/命令字段做白名单；Control 请求体/响应不记录完整 prompt；Node outbox/ledger `summary` 截断；本轮未提交自动化 secret 扫描；脱敏依赖代码审查，T9/T35 扫描需人工或后续补齐。
- **指标/可观测（v38 实际实现范围）**：`NodeAssetCache.stats()` 提供 entries/bytes/hits/misses；心跳 stats 上报 `hostReady`/`ledger.commands`/`ledger.pendingEvents`/`bufferedAmount`（当前固定 0）；其余通过结构化日志与 `portal_events`/`session_events` 审计记录（配对/认证/派发接受拒绝/probe/文件/确认等）。未实现独立指标类，也未实现心跳延迟、代理字节、压缩比、逐流计数等指标；T38 相关检查未自动化，属后续可观测补齐项。
- **性能/资源**：帧上限/缓存上限可配置（无单节点并发流上限）；Node Agent SQLite 账本/outbox 无应用层积压上限或告警日志（心跳 stats 暴露 pending 数）；DSH 前端首屏缓存命中后不重复隧道传输（A9 指标）；应用层心跳/超时。

## 9. 开放问题

1. **Q1（DSH 公开右侧面板 API 版本）**：目标 stock DSH（`0.2.3-alpha.2`/`0.2.3-alpha.3`）是否都提供 `sidebarRightTabs.register` + `sidebar.right.pane.tab` + `sidebarRight.openTab`，以及 `uiWorkspace.openSession(sessionId)`？当前倾向：以 v38 支持的最低 stock DSH 版本为准，在 v38-C 用真实 DSH 版本验证；若只有 alpha.3 支持，则把 `minDshVersion` 提到 alpha.3；若均不满足，则 Portal 外层 overlay 仅复用 DSH 右侧按钮的 DOM 事件（最后手段，不改 DSH 源码，先请所有者确认）。
2. **Q2（确认卡片在聊天流的锚定槽位）**：已按 DSH 0.2.3-alpha.3 上游源码确认：`conversation.chat.assistant-actions` 是每条 finalized assistant 消息的 28px 图标动作行（hover 才显示），不适合整张表单卡片；改用块级 `conversation.chat.turnTail`（list、scope session、owner `{turn, seq, openFile}`，注册必须传 `id`）。现行实现：`turn` 归一化为 `props.turn.turn` 数字；注入 `latestTurnOf(sessionId)` 取 `timeline.turnOrder` 最后一项（包含 open turn），仅 `turn === latestTurn` 的 tail 认领无锚点待确认提案并持久化锚点到 localStorage，保留完成态；不依赖 `assistant-actions` 的 `useChat`/`messageId`。
3. **Q3（节点独立 origin 的部署前提）**：私有部署是否已具备/同意配置通配子域 `node-*.<portal-base-domain>`（DNS + 通配 TLS、nginx 仍复用 443 转发同 Portal）？当前倾向：生产使用通配子域 + 现有 443；本地/预发无通配时用独立端口 origin（`127.0.0.1:<nodeOriginPort>`）。若所有者不接受新增通配 DNS/TLS，需要选定等价隔离 origin 方案（不能在母体同源 iframe 中共享 localStorage）。
4. **Q4（本地节点 Tool Guard 与项目提示词边界）**：v38 本地 DSH 是否只依赖本机 OS 权限 + Node Gateway 白名单，不接服务端 Tool Guard 策略/审计，也不把服务端项目提示词/个人偏好注入本地人工会话？当前倾向上：v38 明确不做本地 Tool Guard/服务端提示词本地注入（单 Principal，无第二控制面；MAIN 派发 brief 已含任务说明）；本地工具审批沿用 stock DSH 默认。若需要本地工具授权审计，应作为 v39/v40 单独范围。
5. **Q5（Node Agent 分发方式与最低 DSH 版本）**：`moss node` 作为仓库内 `node-agent/` npm 包（本机 `npm install -g` 或启动脚本）即可，还是 v38 要提供打包制品/安装器？当前倾向：v38 交付可安装的 Node 24 包（`bin: moss`）+ 文档；DSH 由用户本机已安装/缓存提供（`--dsh-bin`/`DSH_BIN`，版本门槛配置化，初始验证基线 `0.2.3-alpha.2`），不自动下载/升级；安装器/服务常驻打包留后续。
6. **Q6（本地节点是否缓存/上传项目外产物）**：确认 v38 的 `artifactRefs` 只传项目内相对路径，不读取/上传文件内容；下载仅在用户点击文件面板时按需流式取回（不落 Portal 持久存储）？当前倾向：是；若后续要跨节点产物预览，另立版本。

## 10. 已知残余风险（第 6 关定向复核未修 Medium）

1. **结果未知后取消不联动派发**：prompt 超时等结果未知场景 proposal 回 PENDING，但已派发 Assignment/Session 保留；此时点取消只改 proposal，卡片显示“已取消，没有创建或派发任何内容”，实际旧任务可能仍在运行；后续需服务端联动取消或按 priorAttempt 展示真实状态。
2. **结果未知后修改 brief 重试可能被幂等忽略**：非确定性失败保留 `requestId`/`messageId`，若用户修改本次任务后重试，DSH prompt 幂等或 Control 已 ack delivery 会忽略新内容；当前建议结果未知时先查看目标会话或重新生成方案。
3. **`ctrl.create` 超时不取消底层创建**：60s `withTimeout` 后底层 create 可能仍完成；重试再次 create 同一 `proposedSessionId` 可能返回 `E_SPAWN_ID_MISMATCH`（会触发下一次轮换），需真实 DSH 走查确认不会残留孤儿会话。
4. **确认卡片锚点的不可用边界**：`latestTurnOf` 返回 null（DSH binding 暂不可用）时旧 turn 可能认领待确认提案；锚定 turn 被历史分页/重建移除后无锚点的 pending 卡片可能不可见；真实 DSH 走查待验证。
5. **GatewayClient 瞬态 hello.reject 退避**：每次 `open` 重置 attempt，服务端持续 `E_INTERNAL` 时重连约 500ms 一次而非指数退避；永久拒绝已停止重连，瞬态退避后续可改为 hello.ack 才重置。
6. **本地用户停止的 lastTurn 展示**：Bridge 上报 `reason.kind=aborted`（嵌套 cause `user`），Report 正确为 `dropped`，但服务端 `lastTurnView` 期望嵌套 reason 还原 `STOPPED/user`，当前可能显示 `CANCELLED/aborted`。
7. **`NODE_PROXY_DENIED` 审计边角**：审计 detail 直接拼接错误码未 JSON 转义（当前仅静态错误码经抛出路径进入；上游 error 已改为内联 502 不进入该审计）；`openHttp` 竞态离线无审计；`E_REQUEST_TOO_LARGE` 可能被记为代理拒绝。
8. **未执行的实测**：真实浏览器 + stock DSH + 真实节点隧道/模型 key 的走查仍未执行（见 `test-plan.md` §6）。
