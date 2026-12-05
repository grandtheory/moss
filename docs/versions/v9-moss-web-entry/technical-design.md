# v9 Moss Web 入口最小切片 · 技术设计（v2：标准 DSH Host + Moss 插件）

- 状态：技术设计 v2.5（2026-12-02）；P0–P3 已实测并通过自动化 UAT 与循环审计修复；P4/P5 待实现；§15 已定案，见 [ADR 0008](../../decisions/0008-dsh-web-host.md)
- 需求：[prd.md](prd.md)
- 界面：[interface.md](interface.md)
- 测试方案：[test-plan.md](test-plan.md)
- 前置：v8 PR #9（DSH Desktop 复用 spike）、v7 工具治理执行面、ADR 0001
- 依据：2026-12-02 只读验证（见 §14）

> v1（替换 Host 的 session/workspace controller）已废弃。v1 的结论与证据仍保留在
> [evidence/s0.md](evidence/s0.md) 与 git 历史中；本文件取而代之。

## 1. 结论

1. **一个 Principal 对应一个 DSH Host（Agent Runtime）**，Host 使用 DSH 标准的
   `web` 组合（`dsh-base` + `dsh-web-app`）；Web / App / Mobile / 飞书 / CLI
   都是这个 Host 的客户端。
2. **不再替换 `session-controller` / `workspace-controller`**。浏览器协议、事件投影、
   历史分页、`seq` / `cursor` / `rpcId` 全部由 DSH 标准实现负责。
3. **Moss 在 Host 内以插件形式接入**：身份在启动时固定；Turn 用 `agent/pre-step`
   授权；工具用 `tools/execute` 治理；生命周期与审计用 `session/*`、`agent/*` 事件。
4. Turn **由 DSH 执行**，Moss 是策略与审计方。`TurnGateway` 退化为渠道入口 /
   路由层，不再是 Web 的执行器；飞书/CLI 在迁到同一个 Host 之前仍走现有执行链路。
5. 多端（Web / App / Mobile / 飞书 / CLI）连同一个 Host，共享当前会话；默认所有
   客户端是同一个 Principal（Host 的 owner Peer）。
6. **目标统一，分阶段接入**：v9 先接 Web；飞书/CLI 适配器随后接入同一个 Host，
   不再保留独立的执行链（见 §3.1）。
7. **先跑标准，再叠 Moss**：P0 先用 stock `web` profile（`dsh-base` + `dsh-web-app`）
   跑通标准 UI / Agent / 工具链路，确认 DSH 逻辑不变；之后再装
   `moss-runtime-plugin` 和 `moss-tool-guard`。

## 2. v1 为什么废弃

v1 的链路是：

```text
浏览器 → DSH Web Host（替换 controller）→ Moss Control（Java）→ DSH SDK Agent（另一个进程）
```

标准 `session-controller` 在 Web Host 进程里，但 Agent 的 session log 在另一个 SDK
进程里；为了让 UI 看到工具/思考/历史，v1 只能在 Node 插件里重写 DSH 的事件协议
（seq 连续性、`sourceEventSeqs`、`throughSeq` 游标、`rpcId` 去重）。这些正是标准
controller 已经解决的问题。

只读验证还发现：标准 `web` 组合本来就是 `dsh-base` + `dsh-web-app`，**Agent 一直在
Web Host 进程里**；v1 的 `moss-web` profile 也声明了同样的 bundle，只是把标准
controller 换掉后没有使用进程内 Agent，另外又拉了一个 SDK Agent。也就是说，v1 的
“两个 DSH 进程”是实现选择，不是 DSH 的要求。

## 3. 目标模型

可视化架构图：[architecture-v2.html](architecture-v2.html)（本地打开；v1/v2 接缝对比也在同一页）。

```text
Web / App / Mobile ──┐
飞书适配器 ──────────┼── DSH Remote ──▶  DSH Host（每个 Principal 一个）
CLI 适配器 ──────────┘                    ├─ 标准 session-controller / workspace / history
                                           ├─ Agent + session log + tools
                                           ├─ moss-runtime-plugin（agent/pre-step、生命周期）
                                           └─ moss-tool-guard（tools/execute）
                                                    │ 回环 HTTP + service token
                                                    ▼
                                           Moss Control（Java）
                                           ├─ Tenancy / Workspace / Agent
                                           ├─ Session ledger（采纳 Runtime session id）
                                           ├─ Turn 授权 / 审计
                                           └─ Tool Guard / 审计
```

### 3.1 渠道接入（目标统一，分阶段）

飞书/CLI 目前是服务端适配器，走 `TurnGateway` + SDK Runtime，是现有已验证的链路。
目标模型里，所有渠道都是同一个 per-Principal Host 的客户端：

- 渠道适配器只做收发：Feishu 收 webhook、CLI 收命令行输入，解析 Principal 后把
  prompt 提交给同一个 Host，并订阅这一轮事件取回复；适配器不跑 Agent、不持有 session。
- Host 由 `moss serve` 按 Principal 长驻管理，而不是只由 `moss web` 拉起；渠道适配器
  通过 DSH Remote、Host 插件路由或 Moss channel API 进入同一个 Agent Runtime。
- `TurnGateway` 退化为渠道入口/路由：身份解析、Session 查找、把 prompt 送到对应
  Runtime；不再是唯一的执行入口。
- 需要明确会话语义：各渠道共享当前会话，还是每渠道独立会话。
- 渠道统一后，现有 per-session SDK Runtime 退役（或只作为 fallback）。

v9 先接 Web；飞书/CLI 适配器随后接入同一个 Host。如果现在就要一起接，v9 的范围
需要扩大，另开单元更稳。

约束：

- 一个 Host 进程只服务一个 Principal；**生产目标**是 Host 以该 Principal 的 POSIX
  UID 启动，文件隔离由 UID + 权限负责（ADR 0001）。v9 尚未实现 Host 降权：默认
  `required` fail-closed，macOS UAT 用显式 `--file-isolation off`；per-Principal
  UID / `DSH_HOME` 由部署单元补齐。
- Host 只绑回环；入口 token 由 DSH `authentication-token` 管理。
- 不 fork DSH 前端与 Host 协议；Moss 只提供 Host 内插件和 Java Control。

## 4. 一条 Web 消息的完整路径

```text
1. 浏览器发送 prompt
   → 标准 session-controller → agent.followup(message)

2. Agent 进入本轮第一步
   → agent/pre-step waterfall（每个 step 触发一次）
   → moss-runtime-plugin 对 root session 的每个 step 调
       POST /moss/web/turn/authorize {sessionId, turn}
     → allow: 返回 next()
     → deny:  返回 { kind: 'reject' }，并写审计
   → 子 agent 的 step 不再调 Control，直接继承 root turn 的授权

3. 模型/工具循环
   → 模型调用工具时，tools/execute around middleware
   → moss-tool-guard 调 Control 做 allow/deny 与审计（v7 语义）

4. 事件投影
   → DSH 标准 session-controller 把 turn/start、step/*、assistant/message
     （含 reasoning / tool-call）、tool/call、tool/result、turn/end 直接推给浏览器

5. Turn 结束
   → root session 的 turn/end / session/event 由插件上报 Control
   → 关闭本轮 turnId、写终态；子会话的 turn/end 不上报
```

`agent/pre-step` 是 waterfall，`PreStepDecision` 只有 `reject` 或 `enter`。插件对
root session 的每个 step 都调授权；Control 用 `(sessionId, turn)` 幂等收敛，并返回
确定性的 `t_...`（由 `sessionId + turn` 派生），不依赖进程内随机 id。拒绝的 UI
文案由 P4 统一。

## 5. 身份、认证与多客户端

### 5.1 启动时固定身份

- `moss web --account-provider cli --account owner` 解析出 `Tenant → Principal →
  Workspace → Agent`；Workspace 由现有 `WorkspaceService` provision。
- Java 启动 DSH Host（**目标**是以该 Principal 的 UID；v9 尚未实现，默认 required
  fail-closed，macOS UAT 用 `--file-isolation off`），传入：
  - `MOSS_WEB_CONTROL_URL` / `MOSS_WEB_CONTROL_TOKEN`（回环 Control）；
  - `MOSS_TENANT_ID` / `MOSS_PRINCIPAL_ID`（诊断用，不作为授权依据）；
  - DSH 自己的 `DSH_HOME` 与 profile。
- Control 在启动时固定 `PrincipalContext`（v1 `/enter` 的 `TenancyContext` 已废弃）；插件调 Control 时不带 Principal，Control
  不接受调用方自报身份。
- 浏览器入口 token 仍由 DSH `authentication-token` 生成；`GET /?token=...` → 303 +
  Cookie。Moss 不再额外签发 Web token（v1 的 `--web-token` 取消）。

### 5.2 多客户端

- 多个浏览器客户端共享 Host 的 owner Peer（`authentication-token` 的 shared Peer），
  可以同时 `follow` 同一个 session；每个客户端有自己的 Remote 连接与事件流。
- 默认语义：**多端共享当前会话**，像 ChatGPT 多设备。会话列表/历史由 DSH 标准
  controller 提供。
- 并发 prompt 进入 Agent inbox，由 DSH 的 queue/steer 语义处理；本单元只验证
  “两端看到同一轮结果”，不实现跨端互斥 UI。
- 多 Principal：一个 Principal 一个 Host 进程；不在一个 Host 内混多个 Principal。
  未来若要在同一 Host 支持非 owner Principal，使用 DSH `remote-access` 的
  non-owner policy + 自定义 authentication provider，另开单元。

### 5.3 多 Principal 演进边界（本期不做，架构必须保留）

本期只跑一个 Principal，但下面这些不变量让未来可以按“多实例”扩展，而不是重写协议：

1. **一个 Host 只服务一个 Principal**。Host 内只有一份 `PrincipalContext`；
   不允许把多个 Principal 塞进一个 Host 来省进程。
2. **身份只来自启动/认证，不来自 Host 或浏览器自报**。Control 的
   `tenant/provider/account` 在 `moss web` 启动时固定；`runtime/ready`、
   `session/created`、`turn/authorize` 都不接受调用方自报 Principal。
3. **Session scope 从 PrincipalContext 派生**。`SessionService.adopt` 校验
   `(tenant, principal, workspace, agent)`，同一 session id 不能换 Principal。
4. **Workspace / UID / DSH_HOME 按 Principal 隔离**。共享的只有代码、镜像和
   Control/DB；Principal 之间不共享可写目录或 Runtime 进程。**v9 状态**：目录按
   Principal 隔离已实现；Host 的 per-Principal UID / `DSH_HOME` 启动尚未实现，
   默认 `required` 下 `moss web` fail-closed，macOS UAT 用显式 `off`。
5. **所有查询/审计带 `tenantId + principalId`**，不引入“当前用户”全局单例。

未来多 Principal 需要新增的是**控制面**，不是 DSH 协议或 Host 插件：

- Principal → Host 的注册表/路由：浏览器 token 先解析到 Principal，再路由到该
  Principal 的 Host；token 签发与 Host 启动/回收由控制面负责；
- Host 生命周期/配额/健康聚合；每个 Host 仍只绑回环，入口不暴露给公网；
- 共享 ledger 用 PG（多进程共享），每个 Principal 的 runtime 目录仍独立。

当前实现里与多 Principal 相关的单例点（`MossWeb` 的单个 `--account`、
`MossWebControl` 的单份 `identity`、`MossAssembly` 的单租户配置）都属于“一个
Principal 一份实例”的正常形态；多 Principal 时开多个实例，而不是把这些单例
改成跨 Principal 的共享 map。

## 6. 会话

### 6.1 谁创建 Session

Web 的 Session 由 DSH 标准 controller 创建，id 为 `session-${uuid}`（见
`packages/api/session-controller/src/agent.ts`）。插件监听 `session/created`，把
`sessionId` 上报 Control；Control 以该 id 在 Moss 侧建立 Session ledger 行：

- id = DSH session id；
- scope = 启动时固定的 Tenant/Principal/Workspace/Agent；
- status = active；`session/disposed` 时置 ended；
- 不重复生成 Moss `s_...`，不做 id 映射。

过渡期飞书/CLI 仍由 Moss 生成 `s_...`，并把该 id 传给 SDK runtime；接入同一个
Host 后也改为采纳 Runtime session id。两种来源的 id 格式不同，但每个会话只有一个
id；id 格式不是语义。

### 6.2 新建会话与历史

- UI 的“新会话”走 DSH 标准 `session/create`；旧会话保留在 DSH 历史里，不强制结束。
- 这改变了 v1/界面文档中“新建会话结束旧会话、只显示当前会话”的简化语义；
  已定案保留 DSH 历史列表（[interface.md](interface.md) §1），旧会话不强制结束。
- Moss 的 Session ledger 记录所有 Web 会话，供审计/治理查询；当前会话以 DSH
  `list/create` 为准。

### 6.3 需要核心新增的能力

Control 通过应用层“采纳一个已存在的 session id”登记（P2 已实现）：

- `SessionService.adopt(scope, sessionId, at)`：外部已创建的会话登记到 Moss，幂等；
  同一 id 已存在时必须属于同一 scope，否则按越权拒绝；
- `TenancyService.adoptSession` / `requireAdoptedSession` / `endAdoptedSession`：
  用启动时固定的 PrincipalContext 生成 scope，不经过 `TenancyService.enter` 的
  “创建 Session”路径，避免先造一个用不上的 Moss session。

这是 `core/application` 的共享面变更（所有者已确认，2026-12-02）；不新增表，
Session 正文仍由 DSH 保存。端口/默认方法增量见 §8.1.1。

## 7. Turn 与 Tool Guard

### 7.1 Turn 授权

`POST /moss/web/turn/authorize`

```json
{"sessionId":"session-...","turn":1}
→ {"allow":true,"turnId":"t_..."}
→ {"allow":false,"reason":"E_SESSION_ENDED","turnId":"t_..."}
```

Control 校验：

- session 属于启动时固定的 Principal/Workspace/Agent；
- Principal/Workspace/Agent 仍可路由；
- Session ledger 为 active；
- 同一 `(sessionId, turn)` 幂等，重复请求返回同一个 `t_...`。

拒绝时插件返回 `{kind:'reject'}`；本轮不会进入模型。Turn 审计写入 `web_turns`
（V4），状态见 §10。

**根会话与子 agent**：DSH 的 `session.header.origin === 'subagent'` 才是子 agent；
side/fork 会话可能带 `parentSession` 但仍是可正常授权的 root。插件只沿
`origin === 'subagent'` 的 parent 链上溯；只有 root session 的 step 调 Control
授权，子 agent 的 step 继承 root turn 的授权，不单独申请。`session/created` 也只
采纳非 subagent 会话。

### 7.2 Tool Guard

v7 的 `moss-tool-guard.mjs` 不能原样复用：它从 `MOSS_TOOL_GUARD_SESSION_ID` 读取
root session，假设一个 Runtime 只有一个 session。P3 已实现 Web 适配（`web/src/moss-tool-guard.mjs`）：

- 插件从 `exec.agent` 沿 `session.header.origin === 'subagent'` 的 parent 链找
  root session，用 root session 调 Control；子 agent 的 `toolCallId` 用
  `actorSessionId + ':' + callId`（保留 v7 的防撞语义）。side/fork 按 root 处理。
- Control 的工具授权端点按 **Principal** 服务（`moss web` 一个进程一个 Principal），
  校验 session 已采纳；不再是 v7 的“一进程一 session” token。
- 授权时用该 session 的 active turn（`turn/authorize` 时 `TurnLedger.begin`）；
  allow/deny、`argsDigest`、`/dispatched` 语义保留。
- Control 把工具授权/派发写 v7 的 `tool_authorizations` / `tool_dispatches`；
  Turn 自己的 `web_turns` 写授权/终态审计。
- `--tool-guard=off` 时插件 inert，不拦截工具；开启时用
  `--web-tool-guard-allow` 显式授予 UAT/运维工具（当前只给 READ 风险上限）。

### 7.3 TurnGateway 的角色

- Web：DSH Host 执行，Moss 只授权/审计；`TurnGateway` 不参与。
- 飞书/CLI：目标上改为同一个 Host 的渠道适配器；迁移前仍走现有链路，
  `TurnGateway` 仍是执行入口。
- 长期角色：`TurnGateway` 退化为渠道入口/路由——身份解析、Session 查找、把
  prompt 送到对应 Runtime；它不是唯一的执行器。
- 这是本方案的核心取舍：用 DSH 的标准协议换取 Web 端零重写；Moss 的“唯一内核”
  在 Web 上体现为“唯一策略/审计源”，渠道统一后所有渠道一致。

## 8. 组件与接口

### 8.1 Java（`core/harness`）

- `MossWeb`：解析配置、解析身份、provision Workspace、安装 profile、启动 DSH
  Host（v9 为网关 UID，required 下 fail-closed）、打印 URL、生命周期管理。
- `MossWebControl`：回环 HTTP + service token；端点：
  - `POST /moss/web/runtime/ready`、`POST /moss/web/runtime/stopped`（P1）
  - `POST /moss/web/turn/authorize`
  - `POST /moss/web/session/created`
  - `POST /moss/web/session/disposed`
  - `POST /moss/web/turn/ended`（终态/时间；不含用量）
  - `POST /moss/web/tool/authorize`、`POST /moss/web/tool/dispatched`（P3）
  - `GET /moss/web/health`
- Web 的 prompt 由 DSH 直接执行。v1 的 `/moss/web/enter`、`/session`、
  `/session/new`、`/prompt`、`/cancel` 仍保留在代码里，属于**废弃兼容面**，
  Web Host 不调用；清理归 v1 清理单元，不在 v9 删。
- `MossWeb` / `MossWebControl` 是 Web 入口的 Java 包装名；渠道统一后可以改为
  `MossHost*`，不影响 Host 内插件命名。

### 8.1.1 共享面增量（2026-12-02）

- 新增端口 `application/port/TurnEvent.java`（DSH turn 事件 DTO）与
  `application/port/WebTurnStore.java`（`web_turns` 读写）。
- `SessionStore` 新增 default `adopt` / `revive`；`findLatestMossResumable` 改为
  抽象方法，强制各实现排除 `source='DSH'` 的 Web 会话。
- `TurnObserver` 新增 default `onEvent`；`WebTurnStore` 新增 default
  `endedBySessionTurn`（用于 Control/Host 重启后补收口）。
- `ToolPermissionStore` 新增 default `grantRole` / `grantTool`。
- `TenancyService` 新增 `adoptSession` / `requireAdoptedSession` /
  `endAdoptedSession` / `ownsSession` / `ownedSessionStatus`。
- 新增 `PrincipalContext`、`SessionService.find`。
- `core/domain` 未改；既有端口方法签名未改。

### 8.2 DSH Host profile（Node/TS）

- `moss-web` profile：`dsh-base` + `dsh-web-app`，叠加：
  - `moss-runtime-plugin`（本单元新增）：`agent/pre-step`、`session/created`、
    `session/disposed`、`turn/end`、`agent/status` 事件；调 Control；启动时把 Moss
    provision 的 Principal 工作区登记进标准 `workspaceRegistry`；
  - `moss-tool-guard`（v7 适配版，多 session，见 §7.2）；
  - MiMo provider / `agent-default-model`（从 `moss-poc` 移入 Web profile）；
  - 显式 `disabled: true` stock `llm-deepseek` / `llm-deepseek-account`，保证模型
    目录只有平台配置的 MiMo。
- 不覆盖 `session-controller` / `workspace-controller`。
- client roster 仍按界面文档收敛（P4），不 fork 客户端。

### 8.3 配置

| 配置 | 作用 | 默认 |
|---|---|---|
| `--account-provider` | Principal 的 provider | `cli` |
| `--account` | Principal 的 externalId | 必填 |
| `--web-host` / `--web-port` | DSH Host 绑定 | `127.0.0.1` / `0` |
| `--tool-guard` | 是否启用 v7 guard | `off` |
| `--web-tool-guard-allow` | UAT/运维给固定 Principal 的只读工具 allowlist | 空（全部拒绝） |
| `--dsh-home` / `--dsh-version` | Host 的 DSH 安装与 home（`--dsh-version` 只作用于 SDK runtime） | 现有默认 |
| `--db-*` | Moss Session ledger / 审计 | 无 PG 时内存 |
| `--web-module-root` | Moss 仓库根；用于找 `web/src/install-profile.mjs` 与两个插件 | 当前目录 |
| `--web-dsh-command` / `--web-dsh-cwd` / `--web-dsh-root` | 启动 Host 的命令、工作目录、DSH 根 | `dsh` / 当前目录 / 同 cwd |
| `--web-profile` | DSH profile 名 | `moss-web` |
| `--file-isolation` | 文件隔离模式；v9 Web Host 只支持显式 `off` | `required`（Web 下 fail-closed） |

`--web-token` 取消；浏览器只使用 DSH 的 launch token。

## 9. 生命周期

```text
moss web
  → 解析配置 / 打开 MossAssembly（stores、Tool Guard）
  → 解析 Principal，provision Workspace
  → 启动 Moss Web Control（回环，随机端口 + service token）
  → 安装 moss-web profile（含 moss-runtime-plugin / tool guard / MiMo provider）
  → 以网关 UID 启动 DSH Host（profile=moss-web，host=127.0.0.1，port=0）
       → DSH webServer 监听；标准 controller 就绪
       → moss-runtime-plugin 注册，上报 host ready
       → 打印 http://127.0.0.1:<port>/?token=...
  → 前台等待；SIGTERM 先停 Host，再关 Control/Assembly
```

v9 的 Web Host 还没有 per-Principal UID / `DSH_HOME` 启动：默认 `required` 时
`moss web` fail-closed 拒绝启动；本地 UAT 必须显式 `--file-isolation off`。生产
隔离由部署单元补齐。

关闭顺序：Host 停止接受请求 → 插件上报 session disposed / turn ended → Control 关闭
→ stores 关闭。Host 退出时在途 turn 由 DSH 自己收口。Host 重启后 DSH resume 的
会话会在 `session/created` 时被 ledger 幂等复活（`ENDED` → `ACTIVE`）。

## 10. 数据模型

- Tool Guard 复用 v7 的 `tool_authorizations` / `tool_approvals` /
  `tool_dispatches`；Web turn 新增 `web_turns`（`V4`）。
- Session ledger 使用现有 `SessionStore`，新增“adopt 外部 id”的写入路径（幂等）。
  `sessions.source` 区分 `MOSS` / `DSH`：DSH 采纳的会话允许多个 ACTIVE，
  Moss 自己创建的会话仍保持一个 scope 一个当前会话（`V5` 部分唯一索引）。
- Turn 审计：Control 从 `(sessionId, dshTurn)` 确定性派生 `t_...`；`web_turns`
  初始为 `AUTHORIZED`（授权成功）或 `DENIED`（拒绝），结束时写入 DSH
  `reason.kind` 的原样大写值（`0.2.3-alpha.3` 可能是 `COMPLETED` / `BLOCKED` /
  `ABORTED` / `ERROR` / `MAX-TOKENS` / `INTERRUPTED` / `FORKED`，未知写
  `UNKNOWN`）；Control 直接取消可写 `CANCELLED`，会话 dispose 写 `ENDED`。
  `AUTHORIZED`/`DENIED` 是中间态；查询“在途轮”用未 `ended_at` 的行，不要用固定
  status 统计。V4 的 CHECK 只保证非空，状态集由应用层写入。
- 不落 token、Cookie、消息正文、工具参数原文；`args_digest` 只存摘要。
  `tool_authorizations.path` 只存 workspace 内的相对路径；越界绝对路径或 `..`
  逃逸落 `null`，不把 host 路径写进审计。

## 11. UI 收敛与品牌

- 隐藏插件管理器/自动化/账号/设置入口：继续用 profile patch / client plugin 配置，
  不删除仍需复用的 client half；
- 产品名显示 `Moss`；401/403 使用 Moss 最小页面（若 DSH 的页面无法替换，P4 用
  `authentication-token` 的入口路由承接）；
- 工具/思考/步骤的展示由 DSH 客户端原生负责，不再由 Moss 投影。

## 12. 错误映射

| 来源 | 行为 | UI |
|---|---|---|
| 无效/缺失 launch token | DSH 401 | 界面文档文案（P4） |
| Principal 启动前停用 | `moss web` 解析身份失败，Host 不启动 | 入口层 403 页面（P4；当前是命令失败） |
| Principal 运行中停用 | 下一次 turn/tool 授权重新加载归属链并拒绝 | 对话内稳定错误（P4 映射 reason） |
| Turn 授权拒绝 | `agent/pre-step` `reject` | 对话内稳定错误（P4 映射 reason；`reject` 本身不携带文案） |
| Tool Guard deny | `tools/execute` 返回失败 | `工具未授权（E_...）`（P4 固定行） |
| Host/Control 不可达 | DSH 连接提示 | 不泄露 token/堆栈 |

## 13. 分期

| 阶段 | 内容 |
|---|---|
| S1（已完成） | 只读验证：web 组合、多客户端、插件接缝、session id |
| P0（已完成 2026-12-02） | **基线**：stock web profile（base + web-app）+ MiMo + Principal workspace；标准 UI/Agent/工具跑通，不装 Moss 插件 |
| P1（已完成 2026-12-02） | `moss-runtime-plugin` 骨架 + 固定身份；Host 启动/健康/关闭 |
| P2（已完成 2026-12-02） | `session/created` 采纳 + Session ledger；`agent/pre-step` 授权 + turn 审计 |
| P3（已完成 2026-12-02） | Tool Guard 适配（root session）+ allow/deny/审计；PG `web_turns`/`tool_*` 已实测 |
| P4 | 多客户端验证、UI 收敛、401/403、错误映射、日志脱敏 |
| P5 | 测试方案、证据、回归、第 6 关审计 |

> 渠道统一（飞书/CLI 适配器接入同一个 per-Principal Host）是后续单元；v9 先接 Web。

## 14. 只读验证证据（2026-12-02）

DSH 基线：版本 `0.2.3-alpha.3-841f76d`（npm 后缀 7 位）/ 提交 `841f76d3`（8 位）。

- 组合：`packages/util/official-bundles/src/bundles.ts` 的 `web` = `dsh-base` +
  `dsh-web-app`；`packages/bundle/base/cordis.patch.yml` 含 `agent`/`session`/`llm`/
  `tool-*`；`packages/bundle/web-app/cordis.patch.yml` 含 `session-controller`/
  `webserver`/`authentication-token`。
- 我们的 profile：`web/src/install-profile.mjs` 写入的 bundle 列表同样是
  `dsh-base` + `dsh-web-app`。
- 多客户端：`packages/host/authentication-token/README.md` 的 shared browser Peer、
  每个 API Peer 一个 `/api/remote.mux` Socket；`session-controller/src/web/controller.ts`
  的每调用 `follow` 流。
- 插件接缝：`packages/core/agent/src/runtime-types.ts` 的 `PreStepDecision` 与
  `agent/pre-step`；`tools/execute` 的 around middleware；`session-controller/src/index.ts`
  的 `session/created`、`agent/created`、`agent/status`、`session/event` 事件。
- Session id：`packages/api/session-controller/src/agent.ts` 的
  `session-${randomUUID()}`；`commands.ts` 的子会话同理。

**P0 基线实测（2026-12-02）**：stock `moss-web-baseline` profile 启动成功，浏览器打开标准 UI，
选择工作区后跑了两轮 `read` 工具调用；对话页展开“已完成”后可见上下文注入、思考正文、工具调用与
最终回复，轨迹页可见工具入参与结果原文；刷新恢复同一会话，新建会话保留旧会话。会话 id 为
`session-...`。无头浏览器调不起系统目录选择器，P0 用 profile 内 10 行脚手架插件
`plugins/p0-workspace/index.mjs` 调标准 `workspaceRegistry.create` 预注册工作区；它不是 Moss
插件，P1 由 Moss 的 workspace provision 取代。证据见
[test-plan.md](test-plan.md) T0 与 `evidence/t0-baseline*`。

**P1 骨架实测（2026-12-02）**：`moss web` 在 Host 启动前解析固定 Principal
（`tenant=t_default principal=p_... workspace=ws_p_...`），用 `PosixWorkspaceFiles` provision
Principal 工作区，并把路径通过 `MOSS_WORKSPACE_PATH` 交给 Host；`moss-runtime-plugin` 调
Control `/moss/web/runtime/ready`，再把工作区登记进标准 `workspaceRegistry`。Control health
返回 `runtimeReady=true`；浏览器 401（无 token）、Host 只绑回环；浏览器直接选中 Moss 工作区，
`read` 工具与 MiMo 回复正常；SIGTERM 后插件上报 `/runtime/stopped` 再关闭。
本阶段新增 `PrincipalContext` 与 `TenancyService.resolve`（不建 Session），以及
`MossAssembly.provisionWorkspace`；`MossWeb` 仍用共享 `--dsh-home` 与
`--file-isolation off` 做 macOS 验收，per-Principal home/setpriv 留给部署单元。
证据见 [test-plan.md](test-plan.md) T1 与 `evidence/t1-start*`。

**P2 Session/Turn 实测（2026-12-02）**：`moss-runtime-plugin` 在 `session/created` 调
`/moss/web/session/created`，Control 用固定 PrincipalContext 采纳 DSH `session-...`
（不建 Moss `s_...`）；`agent/pre-step` 先等采纳完成，再调 `/moss/web/turn/authorize`，
`(sessionId, dshTurn)` 幂等返回 `t_...`；Control 不可达或拒绝时插件 fail-closed 返回
`{kind:'reject'}`；`turn/end` 调 `/moss/web/turn/ended` 收审计。实测允许轮 completed、
dispose 后同一会话下一轮 blocked、新会话重新采纳后 completed；刷新恢复历史。
共享面新增 `SessionService.adopt` 与 `TenancyService.adoptSession` 等（所有者已确认）。
证据见 [test-plan.md](test-plan.md) T2/T3 与 `evidence/t2-ledger.png`、`t3-deny.png`、
`t2-t3-session.txt`。

**P3 Tool Guard + PG 审计实测（2026-12-02）**：`moss-tool-guard` 以 Web 模式挂
`tools/execute`，沿 `origin === 'subagent'` 的 parent 链归 root session；Control 用 active turn 调 v7
`ToolGuardService`。本地 PG16 上跑通：`read` 授权 ALLOW 并写 `tool_dispatches`，
`bash` 因未授予返回 `E_TOOL_NOT_GRANTED` 且不 dispatch；`web_turns` 两条
COMPLETED；`sessions` 两条 DSH ACTIVE（`source='DSH'`），`sessions_one_open_moss`
只约束 Moss 自有会话。自动化 UAT 复跑后又补了一处审计缺口：会话结束后再发消息时，
`turn/authorize` 原先在建 turnId 之前就拒绝，导致该轮不进 `web_turns`；现在拒绝路径也
生成 turnId 并写 `DENIED`，`turn/end` 收口为 `BLOCKED`。证据见 [test-plan.md](test-plan.md)
T4 与 `evidence/t4-tool-guard.png`、`t4-tool-guard.txt`、`evidence/uat-auto-verify.txt`。

**循环审计修复（2026-12-02）**：代码侧补齐了子会话不采纳/不单独授权、tool guard
注入 `sessions`、turn/tool 授权前重新校验 Principal/Workspace/Agent、session dispose
的 scope 校验、`(sessionId, dshTurn)` 确定性 turnId、DSH 会话重采纳复活、Moss 会话
查询排除 `source='DSH'`、Host 最小环境（剥离网关 DB/云凭据）、默认 `required`
fail-closed、DeepSeek provider 禁用等。文档侧同步了 PRD v2、interface v2、ADR 0008、
测试方案与本节。修复后自动化 UAT 与 PG 审计复跑通过，证据见
`evidence/uat-postfix.png`、`evidence/uat-auto-verify.txt`。

## 15. 已定案（2026-12-02）

1. **Turn 所有权**：Web 由 DSH 执行、Moss 授权/审计；`TurnGateway` 不参与 Web。
   见 [ADR 0008](../../decisions/0008-dsh-web-host.md)。
2. **Session id**：采纳 DSH `session-...`；Moss 不生成 `s_...`。
3. **多端语义**：同一个 Host 的客户端共享 DSH 会话；本期只做 Web。
4. **旧会话**：新建会话保留 DSH 历史；Host 重启后幂等复活 ledger。
5. **v1 代码**：v1 的替换 controller 与 Control 端点另开清理单元；v9 只标记废弃。
6. **渠道接入节奏**：v9 先接 Web，飞书/CLI 随后接入同一 Host。

## 16. 风险

- `agent/pre-step` 是每个 step 触发；插件每个 root step 都请求授权，Control 用
  `(sessionId, turn)` 幂等收敛。子 agent 的 step 必须跳过，否则会用子 turn 号
  污染 root 的授权/审计。
- 拒绝的 UI 文案取决于 DSH 对 `PreStepDecision.reject` 的呈现，P4 需实测。
- Host 每 Principal 一个进程，资源占用与开机成本高于共享 Host；换来的是身份固定，
  UID 隔离需部署单元补齐（v9 尚未实现，required 下 fail-closed）。
- DSH 版本升级可能改 `agent/pre-step` / `tools/execute` 契约；锁版本并加契约测试。
- Web 的 Turn 不再经过 `TurnGateway`：core 是策略/审计源，DSH 是 Web 执行器。
  该取舍已由 [ADR 0008](../../decisions/0008-dsh-web-host.md) 定案。
- 过渡期：一个 Principal 可能同时有 Web Host 和 SDK Runtime 两条执行链；这是分阶段
  接入的代价，需在渠道统一后消除，期间会话/审计要对齐。
