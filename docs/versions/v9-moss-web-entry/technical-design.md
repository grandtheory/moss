# v9 Moss Web 入口最小切片 · 技术设计

- 状态：技术设计（2026-12-02）；S0 spike 已通过，核心适配方式锁定为 B1（结果见 [evidence/s0.md](evidence/s0.md)）
- 需求：[prd.md](prd.md)
- 界面：[interface.md](interface.md)
- 测试方案：[test-plan.md](test-plan.md)
- 前置：v8 PR #9（DSH Desktop 复用 spike）、v7 工具治理执行面、ADR 0001

## 1. 架构

### 1.1 目标与约束

- 浏览器加载 DSH Web UI，但身份、当前会话、Turn 和 Tool Guard 都由 Moss 决定。
- 不 fork DSH 前端；复用 `dsh-web-frontend` 和 DSH client plugin。
- 首期只做单 Principal、当前会话、新建会话、一轮对话和一次 Tool Guard 审计。
- 只绑回环；公网/TLS/多 Principal 不在本单元。

### 1.2 组件图

```text
浏览器（DSH Web UI）
  │ HTTP + WebSocket（DSH Web 协议）
  ▼
Moss Web Host（Node/TS 进程，DSH profile 组合）
  ├─ @deepseek-ai/dsh-host-webserver        HTTP/WS 路由
  ├─ @deepseek-ai/dsh-host-frontend-static  提供 dsh-web-frontend/dist
  ├─ @deepseek-ai/dsh-host-authentication-token  token→Cookie
  ├─ @deepseek-ai/dsh-api-gateway           Typert Remote 分发
  ├─ DSH client plugin roster               聊天/会话/侧栏 UI
  ├─ moss-session-controller（本单元新增）  Remote session 方法 → Moss
  └─ moss-workspace-controller（S0 新增）  Remote workspace 投影 → Moss 当前会话
        │ 回环 HTTP + service token
        ▼
Moss Web Control（Java，core/adapters/web 或 harness）
  ├─ Web token → Principal（TenancyService）
  ├─ 当前会话 / 新建会话（SessionService / TurnGateway）
  ├─ 一轮（TurnGateway → SessionKernelRegistry → DshRuntimeFactory）
  └─ Tool Guard / 审计（v7）
```

### 1.3 为什么用 DSH profile + 自定义 session controller

DSH Web 客户端的会话层（`@deepseek-ai/dsh-api-session-controller/client`）依赖 `ctx.remote.session.*` 的 Remote 方法；服务端 `SessionController` 是 DSH Host 的 `@Remote` 服务。直接重写 Java Web 协议不现实；fork 客户端会话层也会复制大量状态机。

本设计复用 DSH 的：

- `packages/host/webserver`：HTTP/WS、路由、index injections；
- `packages/host/frontend-static`：`dsh-web-frontend/dist` 与注入渲染；
- `packages/host/authentication-token`：token → Cookie、`/api/remote.mux`；
- `packages/api/gateway`：Typert Remote 分发；
- `packages/api/session-controller/client`：客户端会话状态机；
- `packages/bundle/web-app`：Web profile 的 client roster 与启动胶水。

替换 **Host 侧 `session-controller` 行**：新增 `moss-session-controller` 插件，实现 DSH 客户端实际使用的 `session.*` Remote 方法，底层调用 Moss Web Control。这样 UI 和客户端不变，Moss 仍是会话/Turn 的真相源。

S0 发现还需要替换 **`workspace-controller` 行**：DSH Web 客户端的输入框由“当前会话是否属于某个 workspace”决定（`workspace.items[].sessionIds`），而真实 workspace registry 只认识 DSH 会话服务创建的会话。新增 `moss-workspace-controller`，只实现客户端实际读取的 `workspace.follow`，返回一个 workspace，其 `sessionIds` 就是 Moss 当前会话。若不实现，新建会话页的输入框会锁在“选择一个工作区开始”（[evidence/s0.md](evidence/s0.md) §4.6）。

两行替换都保留 DSH 客户端半边：Loader 行被 `disabled` 后，包的 client half 也会从浏览器 roster 消失；因此客户端 bundle 必须作为 Moss Web Host 的构建产物、以原包名继续提供。S0 用同包名本地包 + 原样拷贝 bundle 验证过这条路径，客户端源码零修改。

### 1.4 身份与认证

- `moss web` 启动时配置一个 Web token 和一个 Moss 身份：
  - `--web-token`（或 `MOSS_WEB_TOKEN`）：进程级 bearer；不写日志；
  - `--account-provider` / `--account`：复用现有 `MossConfig`，作为 Principal 的渠道身份。
- 浏览器用 DSH 的 token URL 进入：`GET /?token=...` → 303 + HttpOnly/SameSite=Strict Cookie；后续 HTTP/WS 用 Cookie。
- `moss-session-controller` 每次调用 Moss Web Control 都带 Web token；Java 端校验并映射到 `TenancyContext`。浏览器不接触 Moss service token。
- 只有单 Principal；多 Principal 选择/登录页不在本单元。

### 1.5 会话与 Turn

- **当前会话**：`TenancyService.enter(...)` 返回 `TenancyContext`，其中 `Session` 是 Moss `s_...`；`SessionStore.findLatestResumable(scope)` 是当前会话来源。
- **新建会话**：调用 `TurnGateway.endSession(context)` 结束当前 Session，再 `TenancyService.enter(...)` 创建新 Session；旧会话不可续跑。
- **一轮**：`TurnGateway.submit(context, text)` 是阻塞实现，返回 `TurnResult`。首期 UI 先显示“进行中”，完成后追加一条 assistant 消息；逐 token 流式不在首期验收。
- **历史**：只返回当前会话的用户/助手消息；完整历史、分页、搜索不做。
- **Turn ID**：Moss `t_...` 用于审计；DSH Web 的 `sessionId` 直接使用 Moss `s_...`。

### 1.6 Tool Guard

- Web Host 不直接调用 Tool Guard；一轮仍走 `MossServer`/`TurnGateway`，因此 `SessionKernelRegistry` 的 v7 token、turn ledger、插件就绪检查全部复用。
- `moss web` 的 `--tool-guard=on` 与 `moss serve` 一致；guard off 时不签发 token、不装插件。
- 审计仍写 `tool_authorizations` / `tool_dispatches`，`sessionId` 为 Moss `s_...`，`turnId` 为 Moss `t_...`。

### 1.7 生命周期

```text
moss web
  → 解析配置、打开 MossAssembly（stores / Tool Guard）
  → 启动 Moss Web Control（回环 HTTP，随机端口 + service token）
  → 启动 Moss Web Host（Node，DSH profile：moss-web）
       → DSH webServer 监听 127.0.0.1:0
       → 加载 frontend + client roster + moss-session-controller
       → 打印 http://127.0.0.1:<port>/?token=...
  → 前台等待；SIGINT/SIGTERM 先停 Host，再停 Control/MossServer
```

关闭顺序：Web Host 停止接受新请求 → 等在途 turn drain（`MossServer.close(grace)`）→ 关闭 Tool Guard → 关 stores。

## 2. 数据模型

### 2.1 不新增表

- 身份/Workspace/Agent/Session 继续用现有 stores（内存或 PG）。
- Tool Guard/审计继续用 v7 的 `tool_authorizations` / `tool_dispatches`。
- Web token 是进程配置，不落库；Cookie 由 DSH `authentication-token` 管理。

### 2.2 Web 身份配置

| 配置 | 作用 | 默认 |
|---|---|---|
| `--web-token` / `MOSS_WEB_TOKEN` | 浏览器入口 bearer；必填或启动时生成并打印一次 | 生成 |
| `--account-provider` | Principal 的 provider | `cli` |
| `--account` | Principal 的 externalId | 必填 |
| `--web-host` | 绑定地址 | `127.0.0.1` |
| `--web-port` | 端口；0 为随机 | `0` |
| `--tool-guard` | 是否启用 v7 guard | `off` |

### 2.3 当前/新建会话状态

```text
(tenantId, principalId, workspaceId, agentId) → SessionScope
  current = SessionStore.findLatestResumable(scope)
  new     = end(current) → TenancyService.enter(...) → new current
```

- 同一 Principal 同时只有一个当前会话；不维护历史列表。
- `SessionService.requireResumable` 在每次 prompt 前确认会话仍可续跑。

### 2.4 审计

- 复用 v7 字段；`sessionId` = Moss `s_...`，`turnId` = Moss `t_...`。
- 不落 Web token、Cookie、消息正文、工具参数原文。

## 3. 接口

### 3.1 `moss web` CLI

```text
moss web --account-provider web --account owner --web-token <secret> \
         [--web-host 127.0.0.1] [--web-port 0] \
         [--tool-guard on|off] [--db-*]
```

- 只允许 `--web-host` 为回环；非回环直接报错。
- `--web-token` 为空时生成 32 字节 base64url，打印一次，不写日志。
- 启动后打印 `moss web: http://127.0.0.1:<port>/?token=<redacted>`；实际 token 只给所有者。

### 3.2 Moss Web Control（Java ↔ Node）

回环 HTTP，`Authorization: Bearer <service-token>`（进程随机，Node 持有）：

```http
POST /moss/web/enter
{"webToken":"..."}
→ 200 {"tenantId":"t_default","principalId":"p_...","sessionId":"s_...",
       "displayName":"..."}
→ 401 invalid web token
→ 403 principal/tenant disabled

GET /moss/web/session
→ 200 {"sessionId":"s_...","title":"...","updatedAt":"..."}

POST /moss/web/session/new
→ 200 {"sessionId":"s_..."}

POST /moss/web/prompt
{"text":"..."}
→ 200 {"status":"FINISHED","finalText":"...","usage":{...}}
→ 200 {"status":"FAILED","error":"E_..."}   // turn 失败也走 200，由 UI 显示
→ 409 已有在途 turn

POST /moss/web/cancel
→ 200 {"cancelled":true}

GET /moss/web/health
→ 200 {"ok":true,"sessionId":"s_..."}
```

- Control 只绑 `127.0.0.1`；service token 不进入浏览器。
- `enter` 是唯一接受 `webToken` 的端点；后续请求按 Node 持有的 context 标识（sessionId）解析，不接受调用方自报 Principal。
- 审计/Tool Guard 失败按 v7 语义映射；不泄露内部堆栈。

### 3.3 Moss Web Host（Node/TS）

- 新增 `web/` 包（名字待定，如 `moss-web-host`），TypeScript + `tsdown` 构建；首期可用 `tsx` 运行。
- 入口 `web/src/host.ts`：
  - 读取 `MOSS_WEB_CONTROL_URL` / `MOSS_WEB_CONTROL_TOKEN` / `MOSS_WEB_TOKEN`；
  - 用 DSH `runProfile` 或 Cordis 组合加载 `moss-web` profile；
  - profile 复用 `dsh-web-app` bundle，覆盖 `session-controller` 行为 `moss-session-controller`；
  - 打印 URL；SIGTERM 时关闭。
- `moss-session-controller` 是 DSH 插件，`extends TypertRemoteService`，用 `@Remote` 暴露 `session.*`；方法实现调用 §3.2。
- 需要 Node 24、DSH 包（`@deepseek-ai/dsh-host-webserver`、`dsh-host-frontend-static`、`dsh-host-authentication-token`、`dsh-api-gateway`、`dsh-web-app`、`dsh-api-session-controller`）与 `tsx`/`tsdown`。

### 3.4 自定义 session controller 方法

首期实现（名称以 DSH `SessionController` 的 `@Remote` 为准）：

| 方法 | 首期行为 |
|---|---|
| `list` | 返回当前会话一条 summary；`running` 来自 prompt 状态 |
| `create` | 调 `/session/new`，返回新 `s_...` |
| `prompt` | 调 `/prompt`；接受后返回 `{accepted:true}`；最终回复通过 follow/control 事件补 |
| `follow` | 返回 snapshot：一条 `user/message` + 一条 `assistant/message`（或空会话）；不实现分页 |
| `control` | 返回 baseline（空 projections）；不推送增量 |
| `state` | `{cursor, active, running, queue:null, pendingInput:[]}` |
| `page` / `projections` | 空页/空 projections；隐藏历史 UI 不使用 |
| `modelCatalog` / `selectModel` / `initializeDefaultModel` | 返回平台唯一模型；选择无操作 |
| `cancel` | 调 `/cancel` |
| 其他（`fork`/`search`/`rename`/`attachment`/`openWorkspacePath` 等） | 返回稳定 `unsupported` 错误；对应 UI 已隐藏 |

S0 验证的契约（P1/P2 必须照此实现，细节见 [evidence/s0.md](evidence/s0.md) §4）：

- `follow` 首帧 `{type:'snapshot', header, cursor, records, hasMore:false, projections, assistantStream:{revision:0}}`；`records` 是 `{type:'event', event}` 形式的 `SessionHistoryRecord`，不是裸事件；客户端传 `assistantStream:true`，缺 baseline 会直接抛错。
- `control` 是永不结束的 stream，首帧 `{type:'baseline', value:{projections:{}}}`。
- `user/message` 的 `data.source` 必须带 `{kind:'user', rpcId: <prompt.requestId>}`，客户端据此替换本地乐观回显。
- UI 上的当前模型来自 `projections.values.modelSelection = {lastUsed, next}`；`modelCatalog` 只提供选项。只实现 catalog 时模型座位一直显示“正在加载模型…”。
- 事件序列：`turn/start` → `user/message` → `step/start` → `assistant/message`（`surfaceOp:'append'`，`data.stream` 为 `block-start`/`text-chunks`/`block-end`/`finish`）→ `step/end` → `turn/end`。
- 首期不逐 token 流式；prompt 完成后发一条 `assistant/message`，UI 显示最终回复。

### 3.5 Moss workspace 投影

`moss-workspace-controller` 只实现客户端读取的 `workspace.follow`：

```text
{type:'baseline', value:{items:[{workspaceId, path, title, sessionIds:[currentSessionId], createdAt, updatedAt}],
                         archivedSessionIds:[], pinnedSessionIds:[]}}
```

- 新建/切换会话后推送 `{type:'upsert', workspace:{...sessionIds:[newSessionId]}}`。
- `sessionIds` 恒为当前 Moss 会话；首期不提供多 workspace、归档、置顶。
- 其余 `workspace.*` 命令可返回稳定 `unsupported`；对应 UI 入口在 P4 隐藏。

### 3.6 DSH Web 认证与 URL

- 复用 `@deepseek-ai/dsh-host-authentication-token`：`GET /?token=<web-token>` → 303 + Cookie；`/api/remote.mux` 用 Cookie。
- Web Host 只绑 `127.0.0.1`；非回环拒绝。
- 401 页面由 Moss Web Host 提供最小 HTML；403（Principal 停用）同样。
- `Moss Web Host` 的 profile 必须隐藏插件管理器/自动化/账号/设置入口（界面第 2 关清单）；通过不注入对应 client plugin 或 profile patch 实现，S0 验证。

### 3.7 错误映射

| 来源 | Web Host 行为 | UI |
|---|---|---|
| 无效/缺失 token | 401 | `访问链接无效或已过期...` |
| Principal 停用 | 403 | `该身份已停用...` |
| 已有在途 turn | 409 | 输入框/发送按钮提示等待 |
| Turn FAILED | `assistant/message` 带错误或 `session/*` 错误 | 对话内错误行，可继续 |
| Tool Guard deny | 工具失败事件 | `工具未授权（E_...）` |
| Control 不可达 | 503/连接错误 | DSH 连接提示，不泄露 token |

## 4. 分期

### 4.1 S0 适配 spike（已完成，2026-12-02，通过）

在外部 DSH clone 里：

执行内容：

1. 建 `moss-web` profile，复用 `dsh-web-app`，替换 `session-controller` 与 `workspace-controller` 两行为桩；
2. 桩返回一条当前会话、一个 `user/message` + 一个 `assistant/message`，`prompt` 返回固定文本；
3. 启动 DSH Web Host，浏览器加载 UI，完成“发送 → 显示回复 → 新建会话 → 刷新恢复”；
4. 记录必须实现的方法、事件形状、client half 的保留方式。

结果：**通过**（证据 [evidence/s0.md](evidence/s0.md)、[s0-chat.png](evidence/s0-chat.png)、[s0-reload.png](evidence/s0-reload.png)）：

- UI 启动、发消息、显示回复、新建会话、刷新恢复当前会话均正常；
- DSH 客户端源码零修改；客户端 bundle 原样复用；
- 已确认必须补齐 `/workspace.follow` 投影，同 §3.5；
- 首期链路实际调用 `modelCatalog`、`workspace.follow`、`list`、`control`、`create`、`follow`、`prompt`；`projections/state/page/selectModel` 暂未触发但保留实现。

### 4.2 P1 身份与 Control（A1/A2/A3）

- `MossConfig` 新增 Web 参数；`MossWebControl` 回环服务；
- Web token → Principal；401/403；单 Principal；
- 浏览器 token URL → Cookie；当前会话摘要；
- `moss-session-controller` + `moss-workspace-controller` 的 Node 插件骨架与 client bundle 交付物。

### 4.3 P2 会话与一轮（A4/A5）

- `list/create/prompt/follow/state` 实现；当前/新建会话；
- `TurnGateway.submit` 阻塞一轮；最终 assistant 消息；
- 会话结束/旧标签页提示。

### 4.4 P3 Tool Guard 与审计（A6）

- `--tool-guard=on` 走 v7；允许/拒绝工具各一次；
- 审计行断言；guard off 对照。

### 4.5 P4 界面收敛与硬化（A7/A8）

- 隐藏插件管理器/自动化/账号/设置；
- 401/403 页面、错误映射、日志脱敏；
- 文档、测试方案、证据。

## 5. 开放问题与风险

1. **Q1：S0 能否在不改 DSH 客户端的情况下跑通？** 已通过（2026-12-02）：只替换 Host 的 session/workspace 两行即可，客户端 bundle 原样复用。B2-lite 不再是当前路径。
2. **Q2：Node/TS 构建进入 CI 的方式**：`tsx` 运行源码，还是 `tsdown` 产出 `dist` 并由 Maven 调用？当前倾向：首期用 `tsx`/独立 `web/package.json`，CI 增加 Node 构建；正式发布再打包。
3. **Q3：是否逐 token 流式？** 首期只保证最终 assistant 消息；流式需要扩展 `TurnObserver`/事件端口，属于共享面，另开单元。
4. **Q4：DSH Web profile 的 client roster 如何最小化？** 通过 profile patch 禁用/不注入插件管理器、自动化、账号、设置。S0 未处理隐藏项（只验证了会话/工作区 seam），留到 P4；注意禁用 Loader 行会同时移除该包的 client half，隐藏 UI 入口时不要误删仍需复用的 client 插件。
5. **Q5：多 Principal 怎么扩展？** Web token 表/登录页/每 Principal Host；本单元不做，但 Control API 的 `enter` 已按 token→Principal 设计，可扩展。
6. **Q6：B2-lite 备选**：S0 已通过，不启用。
