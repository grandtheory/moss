# S1 · 本地节点连通性 Spike

> 风险验证，不是正式版本。本文记录 2026-12-24 在本地 macOS（单机回环）和预发机（staging Portal → 本机 Node，真实公网/WAN）上对「Portal ↔ 本地 Node Agent ↔ stock DSH Host ↔ 浏览器」整条链路的验证结果、证据、边界和后续建议。

## 1. 结论

**通过**：S1 要求的五条主链路都在本机用真实进程、真实 TLS WSS、真实 stock DSH Host 和真实 headless Chrome 跑通，本地自动化脚本 17 项检查全部通过；随后在预发机做了真实网络补充验证（预发 Portal + 本机 Node/DSH/Chrome，16 项检查通过），验证了真实 HTTPS/WSS（nginx 443 → Portal 回环端口）、公网延迟、断线重连、浏览器交互和访问门禁。同时验证了重复命令幂等、断线重连 probe、允许根拒绝、仅回环监听、事件 outbox ack 等关键行为。

**预发网络实测结论**：链路功能和可靠性通过；但预发路径的数据吞吐明显受限——2 MiB HTTP 约 14.5–15.0s（约 140 KB/s），1 MiB WebSocket 约 7.7–8.0s，300 KB WebSocket 约 5.2s；stock DSH 首屏壳约 22.6s（主要是 DSH 前端 JS 资源经隧道传输）。SSE 流式正常（首块约 80–90ms，3 个 150ms tick 总时长约 0.54s），dispatch→report 约 1.1–1.5s，重连 probe 约 0.7s，浏览器内发 Prompt 到回复约 0.95s。v38 需要评估前端资源缓存/压缩、带宽预期和首屏体验（见第 9 节）。

**唯一需要提前决策的产品/架构风险**：stock DSH 前端假设「一个 origin = 一个 Host」。同一 Portal origin 下切换 Host 时，DSH 自己的 `localStorage` 状态不会随之切换（`dsh.sessions.current` 仍指向 Host A 的 session），主面板会落回欢迎/选择工作区。Host B 的会话列表可以正常显示和手动打开，但**不能把同源多 Host 切换当成 stock DSH 原生能力**。进入 v38 前应先定「Portal 工作台壳 + 单 Host 视图」或「每节点独立 origin（子域）」方案，再动调度器/工作台 UI。

| S1 目标 | 结果 | 关键证据 |
|---|---|---|
| 1. 最小 Node Agent 主动出站 WSS：配对/认证、心跳、命令发送与 ack | 通过 | [node-a.jsonl](evidence/node-a.jsonl)、[portal-gateway.jsonl](evidence/portal-gateway.jsonl)、[listening-sockets.txt](evidence/listening-sockets.txt) |
| 2. 本地 stock DSH Host（仅 127.0.0.1）+ 回环 Node Bridge；Portal Prompt 经隧道送入本地会话并收到 turn 事件 | 通过 | [protocol-samples.json](evidence/protocol-samples.json)、[node-a.jsonl](evidence/node-a.jsonl)、[browser-session-a.png](evidence/browser-session-a.png) |
| 3. Portal 反代本地 DSH HTTP/WS/SSE；浏览器打开并交互；验证 stock DSH 多 Host 行为 | 通过（多 Host 行为有受限结论） | [portal-gateway.jsonl](evidence/portal-gateway.jsonl)、[browser-ui-interaction.png](evidence/browser-ui-interaction.png)、[browser-switch-node-b.png](evidence/browser-switch-node-b.png)、[report.json](evidence/report.json) |
| 4. Node SQLite 交付账本；断线重连 probe；重复命令按 assignmentId/commandId 幂等不重复执行 | 通过 | [node-ledgers.json](evidence/node-ledgers.json)、[protocol-samples.json](evidence/protocol-samples.json) |
| 5. 最小控制协议字段与 Envelope v1 形状 | 通过 | 本文第 6 节、[protocol-samples.json](evidence/protocol-samples.json)、`test/spike.test.mjs` |
| 6. 补充：预发 Portal + 本机 Node 的真实网络验证（HTTPS/WSS、WAN、浏览器、重连） | 通过（16/16） | [evidence/staging/report.json](evidence/staging/report.json)、[evidence/staging/portal-gateway.jsonl](evidence/staging/portal-gateway.jsonl)、[evidence/staging/browser-session-staging.png](evidence/staging/browser-session-staging.png) |

## 2. 工作区与产物

- 工作区：`/Users/lijinzhao/Developer/moss-s1-node-spike`
- 分支：`spike/s1-local-node`，基于 `origin/main` `c72a21e`
- 本 Spike 未修改 v37 共享面：`core/domain`、`core/application/port`、`core/adapters/postgres`、`web/src/moss-runtime-plugin.mjs`、`moss-session-tools.mjs`、`moss-main-dispatch.mjs`、`moss-pending-interactions.mjs`、`moss-attention-hooks.mjs`、`moss-attention-approvals.mjs` 均无改动。
- 未 fork/patch DSH 内核；节点只运行缓存中的 stock `@deepseek-ai/dsh@0.2.3-alpha.2`。
- 未引入 Tailscale / SSH / 公网入站端口 / 任意远程 shell；Portal、Node Agent、Bridge、DSH Host 全部只监听 `127.0.0.1`。
- 未提交密钥、token、cookie 或生产配置；e2e 证据均经过脱敏，运行期生成的 TLS 私钥、node token、pairing code 只留在 `.runtime/`（已 gitignore）。

本目录是**独立可运行的最小原型**：

| 文件 | 作用 |
|---|---|
| `portal-gateway.mjs` | 最小 Portal 测试宿主：HTTPS/WSS Node Gateway、一次性配对、node registry、心跳、dispatch/probe、HTTP/SSE/WS 隧道反代、实验用 active-node cookie 切换；支持 `--listen-http`（nginx TLS 终止）和 `--access-token` / `S1_PORTAL_ACCESS_TOKEN` 访问门禁（Bearer/cookie） |
| `node-agent.mjs` | 最小 Node Agent：启动本地 fixture + 回环 Node Bridge + stock DSH Host；出站 WSS 连 Portal；SQLite 交付账本/outbox；处理 dispatch/probe/隧道帧 |
| `s1-node-bridge.mjs` | 只用于本 Spike 的 DSH 临时 profile 插件：用公开 `sessionController` / `session/event` API 轮询回环 Bridge、创建/提示本地会话并把 turn 事件回传；不改 DSH 内核，也不改现有 Moss web 插件 |
| `lib/protocol.mjs` | Envelope v1 / dispatch 校验、`isWithinAnyRoot`、脱敏等协议助手 |
| `lib/ledger.mjs` | Node 24 内置 `node:sqlite` 交付账本（`commands` / `events` / `probes` / `meta`，WAL） |
| `lib/tls.mjs` | 本地自签 CA 与服务器证书生成（仅测试，使用 `openssl`） |
| `lib/common.mjs` / `lib/browser.mjs` | 通用工具 / 无外部依赖的 headless Chrome CDP 助手 |
| `test/spike.test.mjs` | 协议与账本单测（5 项） |
| `e2e.mjs` | 一键端到端脚本，生成 `evidence/` |
| `staging-e2e.mjs` | 预发网络验证脚本：连接预发 Portal（Bearer/access cookie），本机跑 Node Agent/DSH/Chrome，生成 `evidence/staging/` |
| `evidence/` | 脱敏证据：报告、Portal 状态、账本导出、协议样本、日志、监听端口、截图 |
| `evidence/staging/` | 预发网络验证的脱敏证据（报告、Portal 日志、Node 日志/账本、监听端口、进程/nginx、截图） |

> **这是 Spike harness，不是生产 Portal 实现。** 生产 Portal 在 Spring `core/portal`，本原型用 Node.js 快速验证接缝与协议；对应关系见第 4 节。未改动 Spring 代码。

## 3. 环境与版本

- 日期：2026-12-24
- 平台：macOS（Darwin 25.6.0），本机回环测试；补充验证在预发主机（Linux，`moss` 用户，Node `v24.22.3`，nginx 443 + 现有 `*.staging.skillmasterai.com` 通配证书）上运行 Portal harness，本机跑 Node Agent/stock DSH/Chrome
- Node.js：`v24.22.3`（使用内置 `node:sqlite` `DatabaseSync`）
- DSH：缓存中的 stock `@deepseek-ai/dsh@0.2.3-alpha.2`
  - 启动方式：`dsh --profile s1-spike --no-open --host 127.0.0.1 --port 0`
  - 模型：`deepseek-official / deepseek-flash`（DeepSeek-V4.1-Flash）
  - `DEEPSEEK_API_KEY` 由运行者本机环境提供，不写入仓库
- 依赖：`ws@8.23.0`（仅 `npm install` 到 Spike 目录，已 gitignore）
- 浏览器：本机 Google Chrome（headless=new，通过 CDP 驱动）；其他工具：`openssl`、`lsof`、`pgrep`

## 4. 结构与数据流

```text
Chrome / 浏览器
  │  HTTPS + WSS (本地自签证书；测试忽略校验)
  ▼
Portal Harness (127.0.0.1:<port>)
  ├─ /__portal/*          管理 API（配对、dispatch、probe、断开、state、select-node）
  ├─ DSH HTTP/SSE/WS 反代  按 active-node cookie 选 Node
  └─ /node-gateway       Node Gateway WSS (服务端，只接受出站 Node 连接)
        ▲  outbound WSS（node.hello / heartbeat / dispatch / probe / event.ack / proxy.*）
        │
  ┌─────┴──────────────────────────────┐
  │                                    │
Node Agent A (local-a)               Node Agent B (local-b)
  ├─ SQLite 交付账本/outbox            ├─ SQLite 交付账本/outbox
  ├─ fixture 127.0.0.1（仅测试隧道）    ├─ fixture 127.0.0.1（仅测试隧道）
  └─ 回环 Node Bridge 127.0.0.1         └─ 回环 Node Bridge 127.0.0.1
        │ 轮询命令/回传事件（127.0.0.1）        │
        ▼                                     ▼
  stock DSH Host 127.0.0.1:<随机端口>     stock DSH Host 127.0.0.1:<随机端口>
        └─ s1-spike profile 里的          └─ ...
           s1-node-bridge 插件（公开 API）
```

关键点：

- 只有 Node Agent → Portal 的出站 WSS；Node 不开放公网/局域网入站监听。`evidence/listening-sockets.txt` 记录了 Portal、Node Agent、DSH Host 的所有 LISTEN socket，均为 `127.0.0.1:<port>`（最终跑 7 条监听、5 个进程）。
- Portal 把浏览器的 HTTP / SSE / WebSocket 请求拆成同一出站 WSS 上的 `proxy.*` 帧；Node Agent 再在本地回环请求 DSH Host（或测试 fixture），分块/分帧回传，并在 Node/Portal 两侧记录 `bufferedAmount` 与 pause/resume/cancel 路径。
- DSH Host 启动时打印的 launch URL 带一次性 token；Node Agent 立即用 `GET`（manual redirect）换取 `dsh-auth-*` cookie，日志只记录 `token: "[redacted]"`。代理 DSH 时由 Node Agent 注入该 cookie，浏览器不需要知道 DSH 的 launch token。
- DSH 端只通过临时 `DSH_HOME` 下的 `profiles/s1-spike` 注入一个插件副本（`package.json` + `cordis.patch.yml`）；插件使用公开的 `inject = ['sessionController']`、`controller.create({ cwd })`、`controller.prompt({ sessionId, requestId, mode: 'queue', content }, signal)` 和 `ctx.on('session/event')`。不改 DSH 源码/构建产物。
- `s1-node-bridge.mjs` 使用 `AbortController().signal` 调用 `controller.prompt`（stock API 会解引用该 signal）；turn 事件按单条 POST 链顺序回传，避免 `turn/end` 早于 `turn/start`。
- 回环 Bridge 只服务本 Spike 的 Node Agent；生产实现需要再加本地鉴权（见第 9 节）。

### 与生产 Spring Portal 的接缝映射

| 本 Spike harness | 生产 Portal / 架构中的对应面 |
|---|---|
| `portal-gateway.mjs` 的 HTTP/WS/SSE 反代与隧道 | `core/portal` 的 `ProxyService` / `MossWebSocketHandler` 要扩展出的 Node 隧道与按节点路由；`DshCookieJar` 按节点维护 DSH cookie；`DshWebHost` / `DshHostLauncher` 对应本地 Node Agent 侧的 DSH Host 启动与生命周期 |
| `/node-gateway` | 新增 Portal Node Gateway（服务端 WSS；Node Registry、配对/撤销、心跳、probe、outbox ack） |
| `node-agent.mjs` | 新的本地 Node Agent 进程（生产建议独立常驻服务；本 Spike 用 Node.js 验证协议与接缝） |
| `lib/ledger.mjs` | v38 的 Node 本地交付账本/outbox（SQLite）；v37 Control 侧另维护 Assignment/Delivery/Report 事实账本，不要混淆两边职责 |
| `s1-node-bridge.mjs` | 本 Spike 的 loopback 兼容层 → 未来本地 Host 插件/原生能力；v37-C/v38 另行实现，不能直接当生产插件使用 |

## 5. 逐项验证结果

以下数字来自最终一次 `node e2e.mjs`（`evidence/report.json`，17/17 通过；运行时间约 50 秒）。

### 5.1 WSS 配对/认证、心跳、命令与 ack

- 流程：Portal 生成一次性配对码（15 分钟过期、`state.pairings` 一次性使用）→ Node Agent `node.hello` 带 pairingCode → Portal 发放 `nodeId` + `nodeToken`，Portal 只保存 `SHA-256(nodeToken)` 哈希；Node Agent 把凭据写到 runtime 下 `credential.json`（0600）。
- Node 的 hello 上报 `nodeName`、`version`（spike/moss/dsh/node）、`os`、`allowedRoots`、`capabilities`、`hostReady`、`heartbeatMs`；Portal 返回 `node.hello.ack`（含 `reconnected`、`heartbeatMs`）。
- 心跳：1 秒间隔；Portal 记录 `heartbeatCount`；超时（5 倍心跳）标记离线。
- 断线重连：Portal `POST /__portal/api/disconnect-node` 主动断开后，Node 用保存的 `nodeToken` 重连，Portal 记录 `node.reconnected`，并自动对已有 Assignment 发起 probe。
- 证据：`node-a.jsonl` / `node-b.jsonl` 的 `node.paired`、`portal.ws_open`、`portal.reconnect_scheduled`；`portal-gateway.jsonl` 的 `node.online` / `node.reconnected` / `probe.sent`；`portal-state.json` 的节点 `online`、`allowedRoots`、`heartbeatCount`；日志中无明文 token/pairing code。
- 未在 e2e 中覆盖的认证分支：错误 token、过期/重复使用配对码、撤销节点的负路径（代码有分支，但本次只跑了正常配对 + token 重连）。

### 5.2 本地 stock DSH Host + 回环 Node Bridge

- Node Agent 用缓存中的 stock `dsh` 启动：`--profile s1-spike --no-open --host 127.0.0.1 --port 0`；`runtime/dsh-home/profiles/s1-spike` 是临时 profile。
- 启动后校验 launch URL 主机必须是 `127.0.0.1`；换取 `dsh-auth-*` cookie 成功后记录 `host.ready { cookieExchanged: true, token: "[redacted]" }`。
- 插件加载后 POST `/moss/web/bridge/ready`；Node Agent 的 `bridge.host_ready` 日志出现，Portal 侧 heartbeat 的 `stats.hostReady=true`。
- Bridge 监听 `127.0.0.1` 随机端口；`/moss/web/bridge/commands/next` 长轮询（最长 1500ms）给插件取命令；`/moss/web/bridge/events`、`/command-result` 回传；命令先写 SQLite 再投递。
- 证据：`node-a.jsonl` 的 `host.spawning` / `bridge.host_ready` / `host.ready`；`listening-sockets.txt`；`report.json` 中 `node.stock_dsh_loopback`。

### 5.3 Prompt → 本地会话 → turn 事件

- Portal `POST /__portal/api/dispatch` 生成/接收 `commandId`、`assignmentId`、`requestId`、`messageId`、`leaseId`，构造 Envelope v1，经 WSS 发出 `assignment.dispatch`。
- Node Agent 校验顶层字段、Envelope、`nodeId`、`projectRoot` 是否在 `allowedRoots` 内；先写 SQLite `commands`，再回 `assignment.accepted { duplicate: false }`；插件通过回环 Bridge 取到命令后 `controller.create({ cwd })`（首次）→ 返回 `sessionId`，再 `controller.prompt(..., signal)`。
- DSH 产生 `turn/start`、`turn/end`；插件回传后 Node 写入 `assignment.started` + `turn.event` 和 `assignment.report`（`kind=ready`，从 turn/end `reason.kind=completed` 映射；`summary` 取最后一个 assistant 文本）并进入 outbox；Portal 回 `event.ack { eventId }` 后账本 `acked_at` 非空。
- 最终样本：prompt `Reply with exactly: S1_TURN_OK` → `assignment.accepted` → `assignment.started` → `turn/start` → `turn/end` → `assignment.report { kind: "ready", summary: "S1_TURN_OK", reasonKind: "completed", turn: 1 }`。证据：`protocol-samples.json`、`node-a.jsonl`、`portal-state.json`。
- 重复命令（同一 `assignmentId` + `commandId` + 其余 ids 重发）：Node 返回 `assignment.accepted { duplicate: true }`；账本 `commands=1`、`events=4`、`turns=2` 不变，插件只收到一次命令（`promptCalls=1`），没有二次提示。Portal 的 `assignment.accepted` 处理已修正为不在终态后把 `reported` 降级，并保留 `duplicateAccepted` 标志。证据：`report.json` 的 `duplicate.command_idempotent`、`node-ledgers.json`、`portal-state.json`。
- 越界路径：Portal 显式指定 `projectRoot=/etc` → Node 返回 `assignment.rejected { code: "E_OUTSIDE_ALLOWED_ROOT", message: "projectRoot outside allowed roots" }`，Portal 记录 `status=rejected`。`isWithinAnyRoot` 已改为 `path.resolve` 后比较，并有单测覆盖 `/tmp/project-a/../etc`、前缀 `/tmp/project-ab` 等绕过场景。

### 5.4 Portal 反代 DSH HTTP / WS / SSE

全部经同一条出站 Node WSS 隧道；Node 没有入站端口：

| 测试 | 结果 | 证据 |
|---|---|---|
| DSH 根 HTML/JS/CSS、API 请求 | 200；通过 Portal 加载 stock DSH UI，前端发起的 `session/list`、`settings/describe`、`remoteConnection/status` 等均由目标 Node 返回 | `portal-gateway.jsonl`；截图 |
| DSH WebSocket `/api/remote.mux` | Portal 升级浏览器 WS → `proxy.ws.open` → Node 打开本地 DSH WS；`proxy.ws.opened` 记录 | `portal-gateway.jsonl` |
| SSE（fixture `/__s1/sse?count=3&intervalMs=150`） | 3 个 `tick` 事件；首块约 2–7ms 到达，末块约 455–460ms，总时长约等于 3×150ms，证明不是整体缓冲 | `report.json` 的 `tunnel.http.sse_streaming` |
| 大 HTTP 响应（fixture 2 MiB） | 字节数 2,097,152 完全一致，SHA-256 与本地直连相同（`08b60855…`），分 134–148 个 chunk | `report.json` 的 `tunnel.http.large_response` |
| WebSocket 文本+大二进制（300 KB） | 20 字节文本与 300,000 字节二进制原样回显 | `report.json` 的 `tunnel.ws.text_and_large_binary` |
| WebSocket 大二进制 1 MiB（`/__s1/ws-large`） | 收到 1,048,576 字节二进制帧 | `report.json` 的 `tunnel.ws.large_binary` |
| 背压观测 | Portal `maxNodeBufferedAmount` 约 630–882B，Node `maxBufferedAmount` 约 87–175KB；`tunnel.stats_recorded` 记录 `backpressureObserved: true`；实现含 `proxy.http.pause/resume/cancel` 与 `bufferedAmount` 阈值路径，但本机回环延迟低，未做慢客户端/长链路压测 | `report.json`、`portal-gateway.jsonl` |

> 说明：SSE/大响应/WS 大帧测试用的是 Node Agent 内置的本地 fixture，通过同一条 Portal→Node 隧道；真实 DSH UI 的 HTTP、资源、API 和 `/api/remote.mux` WS 也已经 Portal 反代并交互成功。本 Spike 没有发现 DSH 自己的 SSE 端点，不强行伪造 DSH SSE。

### 5.5 浏览器打开本地会话并交互

- headless Chrome（隔离 profile、忽略本地自签证书）打开 Portal 根路径：
  - 页面加载 stock DSH UI；关闭首次「预览版/继续」引导后，侧边栏「未分组」展开可见本地 Node A 的会话；
  - 点击会话行（`role="treeitem" data-row-key="session:..."`）打开内容：显示用户消息 `Reply with exactly: S1_TURN_OK`、`已完成`、模型回复 `S1_TURN_OK`、项目 `project-a`、模型 `DeepSeek-V4.1-Flash`；
  - 通过 CDP 在 composer 输入 `Reply with exactly: S1_UI_OK` 并回车，页面出现第二轮用户消息和回复 `S1_UI_OK`，`2 轮 2 步`，无 console/log error。
- 证据：截图 [browser-session-a.png](evidence/browser-session-a.png)、[browser-ui-interaction.png](evidence/browser-ui-interaction.png)；`report.json` 的 `browser.open_local_session_via_portal`、`browser.ui_interaction`（`consoleErrors=[]`、`logErrors=[]`）。
- 注意：stock DSH 的 session 标题是运行时由模型生成的（多次运行中观察到 `Reply with S1_TURN_OK`、`S1_TURN_OK reply`、`S1 Node B Confirmation`、`Test protocol acknowledgement reply` 等变体），自动化因此按 `role=treeitem` 会话行定位，不依赖标题文本。

### 5.6 多 Host 切换行为（重点结论）

测试方式：启动两个 Node Agent（`local-a`、`local-b`，各自独立 DSH Host/项目根/会话）；Host A 已有 `S1_TURN_OK` 会话且浏览器已打开；再访问 Portal 的 `/__portal/select-node?nodeId=<B>&next=/`（设置 `moss_s1_active_node` cookie 并 302 到 `/`，**同一 origin**）。

观察结果（`report.json` 的 `notes.multiHost` 与截图）：

1. Portal 日志确认切换后所有 HTTP、资源与 `/api/remote.mux` WS 都由 Node B 提供（`nodeId=local-b`），Host B 的 DSH 壳正常加载。
2. 侧边栏渲染出 Host B 的会话列表（一个会话，可点击）；
3. **但 localStorage 是 origin 级共享的**：切换后 `dsh.sessions.current` 仍是 Host A 的 session id（见 `report.json` 的 `localStorageAfterInitialSwitch.current`），主面板没有打开 Host B 的会话，而是落在「探索未至之境 / 选择工作区」欢迎页；
4. 点击 Host B 的会话行后，内容正常打开，localStorage 才更新为 Host B 的 session id；
5. 全程无 console/log error。

结论与备选方案：

- stock DSH 前端没有多 Host 概念，`dsh.sessions.current`、`dsh.workspace.view.v5`、会话级 UI 状态都按 origin 持久化；用同一个 Portal origin + cookie 切换 Host，会让 Host A 的 UI 状态泄漏到 Host B（至少表现为不自动打开 + 欢迎页兜底）。如果只做「单 Host 视图 / 每次切换重载并清理状态」，可以用，但不要依赖 DSH 内部 key 的稳定性。
- 推荐方案：**Portal 工作台壳 + 单 Host 视图**。Portal 自己持有节点/项目/会话导航（来自 Control 聚合），打开某个节点会话时进入明确的单 Host DSH 视图；切换节点时由 Portal 切换上下文并重置 DSH 视图（或使用独立 origin）。
- 如果必须同屏/多标签同时看多个本地 Host 的 stock DSH UI：给每个节点独立 origin（如 `<nodeId>.nodes.example.com`，通配 TLS、按 Host 路由并隔离 localStorage/cookie；或者由 Portal 壳分别嵌入不同 origin 的视图）。注意同源 iframe **不能**隔离 localStorage；路径前缀同样不能。
- Portal 后端长期也不应使用 harness 里的单个 `active-node` cookie 决定所有反代目标；生产应按 `sessionId → nodeId` 或明确的节点视图路由，避免用户切节点后串流。

## 6. 最小控制协议

完整样本见 [protocol-samples.json](evidence/protocol-samples.json)；实现见 `lib/protocol.mjs`、`portal-gateway.mjs`、`node-agent.mjs`。

### 6.1 Envelope v1（A2A 风格最小形状）

```json
{
  "schema": "moss.agent.v1",
  "messageId": "msg_…",
  "kind": "ASSIGNMENT",
  "parts": [{ "type": "text", "text": "Reply with exactly: S1_TURN_OK" }],
  "artifacts": [],
  "metadata": {
    "assignmentId": "asg_…",
    "requestId": "req_…",
    "fromSessionId": "main",
    "toSessionId": "local-worker",
    "nodeId": "node_…",
    "source": "MAIN_ASSIGNMENT"
  }
}
```

校验要求：`schema == moss.agent.v1`、`kind == ASSIGNMENT`、`messageId` 合规、`metadata` 必需 id/source 合规、至少一个非空 text part；`artifacts` 若存在必须是数组；返回拼接后的 prompt 文本。`assignment.dispatch` 顶层 `messageId/assignmentId/requestId/nodeId` 必须与 Envelope 内对应字段一致（防止两处漂移）。

### 6.2 `assignment.dispatch` 帧

```json
{
  "type": "assignment.dispatch",
  "protocol": "moss.node.v1",
  "commandId": "cmd_…",
  "assignmentId": "asg_…",
  "requestId": "req_…",
  "messageId": "msg_…",
  "leaseId": "lease_…",
  "nodeId": "node_…",
  "sessionId": null,
  "projectRoot": "/abs/path/allowed",
  "envelope": { "…": "见上" },
  "createdAt": "2026-12-24T…"
}
```

字段语义：

- `assignmentId`：Control 委托事实的主键；跨重试稳定。
- `commandId`：本次投递/命令的传输幂等键；Node SQLite 唯一约束 `(assignment_id, command_id)`。
- `requestId`：直接传给 DSH `controller.prompt` 的请求 id；同 prompt 重试保持稳定（Spike 用于串联与幂等观测；生产生命周期见建议）。
- `messageId`：Envelope 消息 id；与 Envelope 顶层一致。
- `leaseId`：为 v39 槽位/lease 语义预留；本 Spike 只校验与透传，不做租约超时/抢占。
- `nodeId`：目标节点，必须与当前 Node 连接一致。
- `projectRoot`：必须在 Node `allowedRoots` 内（解析后比较）。
- `sessionId`：可空；为空时插件 `controller.create({ cwd })` 新建会话，非空时投递到已有会话。

### 6.3 控制/事件帧一览

| 方向 | 帧 `type` | 关键字段 | 说明 |
|---|---|---|---|
| Node→Portal | `node.hello` | protocol, nodeName, version, os, allowedRoots, capabilities, lastEventSeq, hostReady, heartbeatMs, pairingCode 或 nodeId+nodeToken | 建链首帧；配对或 token 认证 |
| Portal→Node | `node.hello.ack` / `node.hello.reject` | nodeId, reconnected, heartbeatMs, nodeToken（仅配对时下发）；错误时 code | 认证失败 fail closed |
| Node→Portal | `node.heartbeat` | seq, sentAt, lastEventSeq, stats{hostReady, ledger, bufferedAmount} | 周期心跳 |
| Portal→Node | `node.heartbeat.ack` | nodeId, serverTime | 心跳 ack |
| Portal→Node | `assignment.dispatch` | 见 6.2 | 派发命令 |
| Node→Portal | `assignment.accepted` | commandId, assignmentId, requestId, messageId, nodeId, duplicate, persistedAt | 落账后 ack；duplicate=true 表示已存在且不再执行 |
| Node→Portal | `assignment.started` | commandId/assignmentId/requestId/messageId/nodeId, sessionId, turn, eventId | 收到 turn/start 后产生 |
| Node→Portal | `turn.event` | 上列 ids + sessionId + event{type: turn/start\|turn/end, turn, seq, time, reasonKind} | turn 事件；本 Spike 只转发 turn/start、turn/end |
| Node→Portal | `assignment.report` | 上列 ids + sessionId, turn, kind(ready\|failed\|dropped), summary, reasonKind, eventId | turn/end 或提示失败时产生；字段 `eventId` 用于 ack/去重 |
| Node→Portal | `assignment.rejected` | commandId/assignmentId/requestId/messageId/nodeId, code, message | 校验失败/越界/节点不匹配 |
| Portal→Node | `probe` | probeId, assignments[{assignmentId, requestId, commandId}] | 重连对账或显式探针 |
| Node→Portal | `probe.result` | probeId, nodeId, entries[{assignmentId, known, commandId?, requestId?, sessionId?, state, executed, deliveredAt, startedAt, finishedAt, eventCount, reportKind?}] | 回答 Node 已知事实 |
| Portal→Node | `event.ack` | eventId | outbox 事件确认；Node 收到后才 `acked_at` |
| 双方 | `proxy.http.request` / `response.start` / `response.chunk` / `response.end` / `error` / `pause` / `resume` / `cancel` | reqId, method, path, headers, bodyBase64, status, chunks, stream 控制 | HTTP/SSE 隧道与背压 |
| 双方 | `proxy.ws.open` / `open.ack` / `frame` / `close` | streamId, path, headers, ok, data/base64, binary, code/reason | WebSocket 隧道 |

### 6.4 SQLite 交付账本

- SQLite 文件：`<runtime>/node-ledger.sqlite`（WAL）。
- `commands`：唯一索引 `(assignment_id, command_id)`；状态 `persisted → delivered → dispatched → started → reported | failed | rejected`；保存 Envelope、result JSON、时间戳。**先 `recordCommand` 再通知 Bridge**，因此重复命令不会二次执行。
- `events`：`event_id` 主键 outbox；保存 `frame_json`、`sent_at`、`acked_at`；重连后 `pendingEvents()` 重发所有未 ack 帧；`event.ack` 幂等标记 `acked_at`（`COALESCE`）。
- `probes`：记录 probe 请求与 Node 回答结果，便于审计重连对账。
- `exportForEvidence()` 只导出脱敏字段（不导出 prompt 全文、token；summary 截断 300 字符）。

## 7. 复现方法与证据

### 7.1 自动化复现

前置：macOS/Linux；Node.js ≥ 24（`node:sqlite`）；`openssl`；`lsof`；`pgrep`；Google Chrome（或通过 `CHROME_BIN` 指定）；能访问缓存或网络的 DSH `@deepseek-ai/dsh@0.2.3-alpha.2`；本机环境有 `DEEPSEEK_API_KEY`（不写入仓库）。若 `npm install` 需要代理，请使用本机代理环境变量。

```bash
cd /Users/lijinzhao/Developer/moss-s1-node-spike/docs/spikes/s1-local-node
npm install
npm run test:unit
node e2e.mjs
```

- `npm run test:unit`：5 项协议/账本单测。
- `node e2e.mjs`：一键启动 Portal + Node A + Node B + stock DSH + fixture + headless Chrome，执行 17 项检查并重写 `evidence/`；成功退出码 0，打印 `passed: true`。约 50 秒。
- `e2e.mjs` 仅在本地 Spike 中设置 `NODE_TLS_REJECT_UNAUTHORIZED=0`（Node 客户端侧 self-signed 校验）并让 Chrome 忽略自签证书；Node Agent 连接 Portal 时仍显式用 `--tls-ca` 校验生成的 CA。生产代码不得使用该环境变量或忽略证书。
- DSH 二进制选择顺序：`DSH_CMD_JSON`（JSON 数组）→ `DSH_BIN` → 缓存中最新的 `0.2.3-alpha.2` → `npx -y @deepseek-ai/dsh@0.2.3-alpha.2`。

### 7.2 手工运行（可选）

```bash
# 终端 1：Portal harness（生成 pairing 文件 .runtime/manual/portal/portal-pairing.json）
node portal-gateway.mjs --port 18090 --runtime-dir .runtime/manual/portal \
  --pairing-code PAIR-DEMO-1

# 终端 2：本地 Node Agent（把配对码换成实际值；project-root 必须是绝对路径）
node node-agent.mjs \
  --portal-url wss://127.0.0.1:18090/node-gateway \
  --runtime-dir .runtime/manual/node-a \
  --project-root "$PWD/.runtime/manual/project-a" \
  --pairing-code PAIR-DEMO-1 \
  --tls-ca .runtime/manual/portal/tls/ca-cert.pem

# 终端 3：查看 state / 派发 / probe（配对后 state 中有 nodeId）
curl -sk https://127.0.0.1:18090/__portal/api/state
curl -sk -X POST https://127.0.0.1:18090/__portal/api/dispatch \
  -H 'content-type: application/json' \
  -d '{"nodeId":"<nodeId>","text":"Reply with exactly: S1_TURN_OK"}'
curl -sk -X POST https://127.0.0.1:18090/__portal/api/probe \
  -H 'content-type: application/json' -d '{"nodeId":"<nodeId>"}'
```

浏览器打开 `https://127.0.0.1:18090/`（接受本地自签证书）即可进入当前 active Node 的 DSH UI。`/__portal/select-node?nodeId=<nodeId>&next=/` 可切换 active Node（注意第 5.6 节结论）。

### 7.3 证据文件

| 文件 | 内容 |
|---|---|
| [report.json](evidence/report.json) | 17 项检查、关键数值、多 Host 观察、脱敏说明；`passed: true` |
| [portal-state.json](evidence/portal-state.json) | 最终 Portal 状态：节点、Assignment、turns、probes、events、tunnelStats、activeNodeId |
| [protocol-samples.json](evidence/protocol-samples.json) | Envelope v1、command、outbox events、probe.result 样本 |
| [node-ledgers.json](evidence/node-ledgers.json) | Node A/B SQLite 账本脱敏导出（含重复命令、拒绝命令、probe、事件 ack） |
| [node-a.jsonl](evidence/node-a.jsonl) / [node-b.jsonl](evidence/node-b.jsonl) | Node Agent 结构化事件日志（已脱敏） |
| [portal-gateway.jsonl](evidence/portal-gateway.jsonl) | Portal 事件日志（配对、心跳、派发、probe、代理请求、多 Host 切换） |
| [listening-sockets.txt](evidence/listening-sockets.txt) | 本次运行的 Portal/Node/DSH 监听端口列表，全部为 `127.0.0.1` |
| [browser-session-a.png](evidence/browser-session-a.png) | Chrome 通过 Portal 打开 Node A 本地会话 |
| [browser-ui-interaction.png](evidence/browser-ui-interaction.png) | Chrome 在 DSH composer 输入 Prompt 并收到回复 `S1_UI_OK` |
| [browser-switch-node-b-initial.png](evidence/browser-switch-node-b-initial.png) | 切到 Node B 后、手动打开会话前的状态（欢迎/选择工作区） |
| [browser-switch-node-b.png](evidence/browser-switch-node-b.png) | 手动点击 Host B 会话行后正常打开 |

### 7.4 预发网络验证（2026-12-24）

拓扑：预发机运行 `portal-gateway.mjs --listen-http`（只用 `moss` 用户监听 `127.0.0.1:18600`，加随机 access token 门禁），新增临时 nginx `server_name s1-spike.staging.skillmasterai.com`（复用现有 443 与通配证书）转发到 Portal；本机 Mac 运行 Node Agent + stock DSH Host + headless Chrome，Node 主动出站 `wss://s1-spike.staging.skillmasterai.com/node-gateway`。验证后已停止预发临时进程、移除 nginx include、清理 `/var/tmp/moss-s1-spike`，现有预发实例未改动（`moss-preview.staging.skillmasterai.com` 仍为 302）。

- 本地脚本：`npm run e2e:staging`（需要本机准备 `.runtime/staging/access-token`、`.runtime/staging/pairing-code`；均不入库；`S1_STAGING_RUNTIME_DIR` 可指定独立运行时目录）。
- 访问门禁：未认证访问 `/__portal/api/state` 与 `/` 均返回 401；脚本使用 `Authorization: Bearer`、Chrome 使用 `moss_s1_access` cookie（值为 token 的 SHA-256）；chrome 未带 cookie 的 `/manifest.webmanifest` 请求返回中立 manifest，避免 401 噪声；证据扫描无 token/pairing code 泄漏。
- 16 项检查全部通过，关键实测值（见 `evidence/staging/report.json`）：
  - 预发配对 + 心跳 + 本机 Host ready：约 1.8s（含本机 DSH 启动）；真实 TLS/HTTPS 校验通过（Let's Encrypt 通配证书，无需忽略证书）。
  - Prompt 经预发 Portal 隧道到本机 DSH 并回传 report：约 1.1–1.5s；`S1_STAGING_TURN_OK`；重复命令不重复执行；越界 `/etc` 拒绝。
  - 断线重连 probe：约 0.7s，返回 `reported / executed:true / reportKind:ready`。
  - SSE：3 个 tick，首块 80–90ms，末块 533–540ms，总时长约 0.54s。
  - HTTP 2 MiB：SHA-256 与本地直连一致，约 14.5–15.0s（约 140 KB/s）。
  - WS 20B 文本约 0.24s；300 KB 二进制约 5.2s；1 MiB 二进制约 7.7–8.0s；Node 侧 `maxBufferedAmount` 约 175–262KB（有背压峰值信号）。
  - 浏览器经预发 HTTPS 打开本机会话：shell 约 22.6s（主要耗时是 DSH 前端资源经隧道传输），onboarding 约 5.8s，sidebar 约 1.0s，打开会话约 0.55s；在 composer 发 Prompt 到回复 `S1_STAGING_UI_OK` 约 0.95s；无 console/log error。
  - 监听：本机 Node/DSH 仅 3 条 `127.0.0.1` 监听；预发 Portal 仅 `127.0.0.1:18600`（进程 user `moss`），对外仅复用 nginx 443。

预发证据（均已脱敏）：
- [evidence/staging/report.json](evidence/staging/report.json)
- [evidence/staging/portal-state.json](evidence/staging/portal-state.json)、[evidence/staging/node-ledger.json](evidence/staging/node-ledger.json)
- [evidence/staging/portal-gateway.jsonl](evidence/staging/portal-gateway.jsonl)、[evidence/staging/node-agent.jsonl](evidence/staging/node-agent.jsonl)
- [evidence/staging/listening-sockets-local.txt](evidence/staging/listening-sockets-local.txt)、[evidence/staging/listening-sockets-staging.txt](evidence/staging/listening-sockets-staging.txt)
- [evidence/staging/staging-process-and-nginx.txt](evidence/staging/staging-process-and-nginx.txt)
- [evidence/staging/browser-session-staging.png](evidence/staging/browser-session-staging.png)、[evidence/staging/browser-ui-staging.png](evidence/staging/browser-ui-staging.png)

说明：预发验证使用的是临时 harness subdomain + 访问门禁，不是正式部署；`portal-gateway.mjs` 新增的 `--listen-http` / access-token 只用于这类受控验证。复现时不要把 access token、pairing code 写入仓库或日志；本次使用的临时文件只在 gitignored `.runtime/` 中，预发临时目录/配置已清理。

## 8. 未验证 / 限制 / Blocker

### Blocker（需所有者/产品先决策）

- **stock DSH 同源多 Host 切换不干净**（第 5.6 节）。不是 S1 链路 blocker，但会阻塞「单 Portal origin 直接托管多个本地 DSH Host」的 v38 工作台方案；必须先选 Portal 工作台壳 + 单 Host 视图，或节点独立 origin，不可直接把 harness 的 active-node cookie 方案产品化。

### 未验证或仅部分验证

- **不是生产实现**：本 Spike 是 Node.js harness，没有接入 Spring `core/portal`（`ProxyService`、`MossWebSocketHandler`、`DshCookieJar`、`DshWebHost`）或 Postgres；没有改动 v37 共享面，也没有实现完整 Assignment/Delivery/Report 账本、调度器、槽位、队列、工作台 UI。
- **认证/安全负路径**：未在 e2e 中覆盖错误 token、过期/重复使用配对码、撤销节点、心跳超时离线、TLS 校验失败、hello 协议版本不兼容；`allowedRoots` 只做了 `path.resolve` 前缀检查，未验证 symlink `realpath`、POSIX 权限、Principal UID 隔离、本地 Bridge 鉴权（当前回环无鉴权）、文件能力、审计落盘。单 Principal 测试，无多租户/多 Principal。
- **DSH 失败/复杂 turn**：只验证了 `completed` 的 happy path；`aborted/failed/blocked`、模型错误、工具调用、审批/Attention、取消/停止、同 Session 多笔并发或串行 Assignment、同一 Host 多会话切换、长上下文/压缩均未在 e2e 中验证。插件仅转发 `turn/start`、`turn/end`（S1 范围），没有转发 token 级流式事件或 approval 事件。
- **幂等边界**：e2e 在报告完成后重发重复命令（验证不二次执行）；单测验证了落账后立即重复；未在「turn 正在执行中」时重发验证，也未验证 Node 进程崩溃重启后 outbox/重发/部分执行恢复。
- **隧道与背压**：SSE/大响应/WS 大帧通过本地 fixture 和预发 WAN 路径验证；DSH 自身只用 HTTP/WS `/api/remote.mux` 验证；没有做专门的慢客户端/限速/内存上限/帧大小上限/长期连接/并发连接数压测，WS pause/resume 只观测到 `bufferedAmount` 峰值（未验证端到端停止/恢复），未验证流式上传请求体。
- **浏览器覆盖**：仅 macOS headless Chrome（CDP）；未在 Safari/Firefox/Android WebView/真机验证；未做 DSH 前端更复杂交互（附件、审批、设置、多工作区）；截图是自动生成证据，未做人工视觉评审。DSH 会话标题由模型生成、不稳定，自动化用 `role=treeitem[data-row-key^="session:"]` 定位。预发路径上 DSH 首屏壳约 22.6s（JS 资源经隧道约 140 KB/s 路径），用户体验需要 v38 评估。
- **预发验证边界**：预发 Portal 是临时 harness（`--listen-http` + 单一 access token 门禁 + nginx 临时子域），不是现有预发 Moss Spring Portal 的集成；没有验证多用户/细粒度授权/审计；没有验证多节点并发、长期运行、生产级监控或部署/启动服务；实测吞吐约 140 KB/s 受预发路径/网络影响，不能直接当作生产带宽基线；清理前现有预发实例未被修改。
- **部署/网络**：已在预发→本机路径验证真实 TLS/WSS、nginx 443、WAN 延迟与断线重连；仍未验证其他网络环境/运营商、NAT 极端场景、Node Agent 常驻服务/开机启动/升级、版本不兼容 fail closed、Windows/Linux 节点、生产部署与正式域名。

## 9. 对 v37-B / v37-C 与 v38 的建议

### 协议是否需要调整？

Envelope v1 与核心字段在 Spike 中工作正常，**不需要推翻重来**；建议在 v37-B 冻结语义，再在 v38 扩展：

1. **固定 id 分工**（最重要）：`assignmentId`（Control 委托事实主键）、`commandId`（Node 传输层幂等键）、`requestId`（DSH prompt 请求 id）、`messageId`（Envelope 消息 id）、`nodeId`（目标节点）、`leaseId`（预留租约）、`eventId`（outbox 事实/事件去重）。不要复用 `messageId` 当 `commandId`；本 Spike 的验证逻辑（dispatch 顶层与 Envelope metadata 必须一致）可直接移植。
2. **帧命名对齐**：本 Spike 使用 `assignment.dispatch/accepted/started/report/rejected`、`turn.event`、`probe/probe.result`、`event.ack`。建议 v37-B/v38 直接沿用；若 v37 内部使用其他名字，需在 v38 前统一，避免双份映射。
3. **Report 语义**：`turn/end` 的 `reason.kind=completed → ready`、`aborted → dropped`、其他 → `failed`；`blocked`/等待人工需要 v37-C 定义明确映射（DSH turn 状态与 Attention 的关联）。Report 至少带 `sessionId`、`turn`、`reasonKind`、`eventId`；按 `assignmentId` 幂等保存，不能覆盖同 Session 另一笔委托的 Report。
4. **probe**：保留返回 `{known, state, executed, eventCount, reportKind, 时间戳}` 的最小对账信息；Control 拿它与自己的投递事实比对，缺失/不一致派生 `UNKNOWN`；probe 必须幂等，重连自动触发。Node 侧「先落账再投递」是防止重复执行的根因，不要省。
5. **outbox + ack**：保留 `event.ack {eventId}`；Control 对重复 ack 幂等，Node 重连重发未 ack 事件。v38 如需断点续传/事件游标，可在 `turn.event` 增加连续 `seq`/`cursor` 并在 `node.hello.lastEventSeq` 基础上补 resume 语义（Spike 只用 DSH seq 做 eventId 后缀，没有实现完整游标恢复）。
6. **安全字段**：`node.hello` 里保留 `protocol`、`version`、`allowedRoots`、`capabilities`，v38 加协议版本协商和 fail closed；`allowedRoots` 比较前应 `realpath` 并拒绝符号链接逃逸。

### v37-B（Assignment 地基 / Control 契约）

- 先把本 Spike 已验证的 Envelope v1 形状、id 校验、越界路径校验、重复投递/重复 Report/重复 `event.ack` 行为写成共享契约测试，放进 v37-B；单节点内置 `server` 节点也生成 `nodeId`，避免 v38 再迁移 Envelope。
- 维持 PRD 的「事实 + 读取时派生阶段」；本 Spike 的 Node SQLite `state` 是**本地投递事实**，不要直接变成 Control 的唯一 `status` 写入口。`assignment.accepted` 的 `duplicate: true` 只能记录幂等事实，不能把 `REPORTED` 降级（本 Spike 实际踩到这个 bug 并修了 Portal 侧）。
- `AssignmentStageProjector` 的单测建议覆盖：同 Session 两笔 Assignment 报告互不覆盖、重复 requestId/messageId、取消事实、重启后 delivery/report 对账、迟到事件归因。v37-B 可先不依赖 Node Agent。

### v37-C（派发/Report/取消/Attention 接入）

- 派发工具（`continue/spawn/dispatch`）统一走一个 Envelope builder，在创建 Assignment 前生成 `messageId/requestId`，Envelope metadata 与 dispatch 顶层由同一结构构造；Spike 的 mismatch 校验直接复用。
- DSH 接入经验：`controller.prompt` 必须传 `AbortSignal`；`session/event` 回传要串行化，避免事件乱序；只为已跟踪的 assignment/session 回传事件；`requestId` 透传给 DSH 请求；`turn/end` 才产生终态 Report。不要改 Spike 的临时 profile 插件充当生产插件，也不要触碰现有 `web/src/moss-*.mjs` 共享面（除非 v37-C 自己立项变更）。
- 取消/停止/投递失败/Cancel 事实与 Attention 关联仍需 v37-C 单独实现和测试；Spike 没有覆盖 Attention 链路。建议补一条「取消后晚到 turn 事件」的幂等归因用例。
- 生产兼容层还需要补本地 Bridge 鉴权（回环仍可能被同机其他进程调用）：v38 应使用启动时注入的短期秘密或 Unix domain socket + 权限，不要让本地任意进程能往 DSH 注入 Prompt。

### v38（Node 入网与本地执行）

- **先定前端 Host 隔离方案**（建议 Portal 工作台壳 + 单 Host 视图；需要同时看多 Host 时采用节点独立子域/独立 origin）。不要直接把同源 active-node cookie 切换产品化；Portal 代理按 `sessionId → nodeId`/明确节点上下文路由，`DshCookieJar` 按节点维护 cookie；每个节点本地 DSH_HOME/keys/skills/tools 留在本机。
- **Node Agent 生产化**：把 Spike 的出站 WSS、配对/哈希 token、心跳、SQLite 交付账本/outbox、probe、隧道代理引擎搬进正式模块；补服务管理、升级、版本不兼容 fail closed、撤销/过期、日志脱敏、配额/流控/取消、慢客户端压测。复用或重写均可，但协议行为要以本 Spike 证据为准。
- **安全边界**：正式 TLS 链；禁止 `NODE_TLS_REJECT_UNAUTHORIZED=0`；`allowedRoots` 用 `realpath` 校验；本地 Bridge 加鉴权；Principal × Node workspace binding、POSIX 权限与 UID 隔离、Tool Guard 审计策略按红线 3 落地（Tool Guard 不能替代文件权限，不能拦 `bash`）。
- **预发网络实测带来的要求**：预发路径 2 MiB 约 15s、DSH 首屏壳约 22.6s，说明通过隧道直接搬运完整的 DSH 前端静态资源在受限带宽下体验很差。v38 应评估：静态资源 HTTP 缓存/ETag、压缩（gzip/br）、CDN/反代缓存或本地缓存、首屏预加载/骨架屏，以及是否将 DSH 前端资源与节点隧道解耦；同时验证预发/生产实际带宽基线。access-token 门禁与未授权 manifest 的降级处理可作为受控预发环境的临时参考，生产需用正式认证/授权替代。
- **测试扩展**：负向认证/撤销/过期配对、协议版本不兼容、断网/休眠/重连中途 mid-turn、in-flight 重复命令、outbox 重发与 ack 丢失、DSH 失败/aborted/审批/工具调用、慢客户端 SSE/WS 背压、多节点并发、多会话/多 Principal、真机浏览器；DSH 版本升级时跑同一 e2e 回归。
- **不要先做 v39 调度器**：S1 只证明了单机链路和最小协议；槽位/队列/并行调度应等契约冻结、UI Host 方案确定、v38 的认证/撤销/重连/背压负路径补齐后再做。
