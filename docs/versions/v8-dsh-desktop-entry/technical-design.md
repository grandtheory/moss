# v8 DSH Desktop 复用 spike · 技术设计

- 状态：技术设计已定（2026-12-02），待测试方案与 spike 证据
- 需求：[prd.md](prd.md)
- 前置：[v7 工具治理执行面](../v7-tool-guard-execution/technical-design.md)、[ADR 0005 远程访问边界](../../decisions/0005-remote-access-boundary.md)、[ADR 0006 DSH 复用边界](../../decisions/0006-dsh-reuse-boundary.md)
- 上游代码：外部 clone `deepseek-ai/deepseek-harness`，提交 `841f76d3`；桌面包版本 `0.2.3-alpha.3`（MIT）

## 1. 架构

### 1.1 官方桌面的组成

```text
Electron 主进程（apps/desktop）
  ├─ applicationUrl = dsh-desktop://app/
  ├─ BrowserWindow 加载打包的 dsh-web-frontend/dist
  ├─ dsh-desktop://app/ 的其它请求 ──forwardWebRequest──> Host（127.0.0.1:<port>）
  ├─ WebSocket 只对主窗口附加 Host cookie
  └─ DesktopBackendController
       └─ DesktopHostProcess
            └─ spawn Electron 可执行文件（Node 模式）
                 └─ @deepseek-ai/dsh-desktop-host/lib/index.js
                      ├─ 等待主进程 IPC 送来 desktop-auth secret
                      ├─ runProfile({ profile: 'desktop',
                      │               args: ['--no-open', '--host', '127.0.0.1', '--port', '0'] })
                      ├─ 注册 dsh-host-authentication-desktop
                      └─ IPC ready { url, injections }

Host 内部
  ├─ DSH Web 应用（apps/web + packages/client/*）
  ├─ dsh-api-gateway（会话 HTTP/WebSocket API）
  ├─ 用户 profile：$DSH_HOME/profiles/desktop
  └─ 插件 / 工具 / 模型 provider（与 dsh web 相同）
```

关键事实：

- **桌面端不是独立前端**，而是 Electron 壳 + 完整 DSH Web 应用。UI 资源来自 `@deepseek-ai/dsh-web-frontend/dist`，主进程通过自定义协议提供。
- **Host 是完整 DSH 应用**，不是 Moss 的 `DshRuntimeFactory` 那种“每 session 一个子进程”。它自己持有 profile、session store、插件和模型配置。
- **认证是父子进程私有握手**：主进程生成 32 字节 secret，经 `desktop-auth` IPC 交给 Host；Host 建立 owner Peer 并注册桌面认证 provider；主进程把 `dsh-desktop-session=<secret>` 作为 Cookie 头附加到所有 Host 请求，renderer 拿不到。
- **Host URL 被限制在回环**：`isOwnedHostUrl` 只接受 `http(s)://127.0.0.1[:port]/`，无 query、无凭据、无路径。
- **启动门控在 Welcome**：Host ready 后，主进程先 `connectDesktopWelcome(hostUrl, cookie)` 读账号/主题/语言/API key 状态；需要登录或没有 key 时显示 Welcome，否则进入工作区。
- **更新与遥测是桌面壳自己的**：`electron-updater`、`dsh-api-gateway` 的账号流、`product-analytics`；Moss 不能直接继承这些默认值。

### 1.2 启动与握手时序

```text
main                          host process                     Electron renderer
 │                                  │                                  │
 │ spawn(host, IPC)                 │                                  │
 │                                  │ send {type:'starting', runId}    │
 │ send {type:'desktop-auth',secret}│                                  │
 │                                  │ runProfile(desktop)              │
 │                                  │ register desktop auth provider   │
 │                                  │ send {type:'ready', url,         │
 │                                  │        injections}               │
 │ hostUrl/hostCookie/injections ←──┘                                  │
 │ connectDesktopWelcome(url,cookie)                                   │
 │ readWelcomeState()                                                  │
 │ enterWorkspace() ── navigateMain(dsh-desktop://app/) ──────────────> │
 │                                  │  <── HTTP / WebSocket ───────────│
 │ forwardWebRequest(url, cookie) ──┘                                  │
 │ boot IPC { injections, streamBaseUrl } ────────────────────────────>│
```

### 1.3 Moss 当前入口与差距

| 面 | Moss 现状 | 桌面 Host 期望 | 差距 |
|---|---|---|---|
| 运行时 | 每个 Moss session 一个 `DshRuntimeFactory.start` 子进程 | 一个长驻 DSH Host 管全部 session | **模型不同**：不能直接把 `DshRuntimeFactory` 塞进桌面 Host |
| Web 入口 | `moss serve` 只有飞书渠道，没有 HTTP/Web 前端 | 必须提供 DSH Web 页面 + HTTP/WS API + 认证 | Moss 没有 `moss web` |
| 身份 | Principal/Workspace + 平台会话 | 单 owner + 桌面 secret | 需要 Principal 选择/绑定和授权桥 |
| Profile | 每次运行写 patch，插件进共享 `baseHome/plugins` | 固定 `$DSH_HOME/profiles/desktop` | 需要决定 profile 归属和插件安装策略 |
| 工具治理 | v7 `tools/execute` 插件 + Moss 授权端点 | Host 内同样可挂插件 | 可复用，但 Host 生命周期与 token 绑定方式要重做 |
| 审计 | Moss 侧 `tool_authorizations`/`tool_dispatches` | 桌面默认无 Moss 审计 | 必须由 Moss Host 适配层接回 |

**结论性约束**：桌面壳本身可以复用；但“复用壳”不等于“复用 Host”。只要桌面端点的是自带 DSH Host，就会绕开 Moss 的 Principal、Workspace、审计和 Tool Guard。Moss 必须在 Host 层或 Web 入口层补一个适配面。

### 1.4 接缝清单

| 接缝 | 位置（上游） | 现状 | Moss 插入方式 |
|---|---|---|---|
| 应用 URL / 静态资源 | `apps/desktop/src/main.ts:493`、`:834` | `dsh-desktop://app/` 由 Shell 提供，其余转发 Host | 保留；Moss 只需提供兼容的 Host 或替换静态资源 |
| Host 启动 | `apps/desktop/src/host-process.ts:254-270` | 硬编码 spawn `@deepseek-ai/dsh-desktop-host` | fork：换成 Moss host entry，或加“外部 Host”模式 |
| Host URL 校验 | `host-process.ts:86` `isOwnedHostUrl` | 只允许 `127.0.0.1` 根路径 | 远程 Host 需要放宽，但会改变安全边界；优先本地适配 |
| Ready 契约 | `host-process.ts:161` `DesktopHostReady` | `url` + `injections` + `authenticationCookie` | Moss host 必须实现同一 IPC 契约 |
| 父子认证 | `apps/desktop/src/parent-authentication.ts`；`apps/desktop-host/src/authentication.ts` | 随机 secret + `dsh-desktop-session` Cookie | 可原样复用；Moss host 接受同一 secret |
| Host profile | `apps/desktop/src/project-manager.ts:82-89`；`paths.ts:17` | `$DSH_HOME/profiles/desktop`，web bundle 集 | Moss host 决定 profile 内容；可能改为 Moss 专属 bundle |
| Welcome / 账号 | `main.ts:1540-1555`、`welcome-backend.ts` | 读 Host 的 welcome 端点，缺 key 时拦到登录页 | Moss host 要么实现 welcome 端点，要么 fork 掉门控 |
| Locale / onboarding | `main.ts:927` `localeBootstrap`、`:1005` `onboardingApiKey`、`preload-app.ts:138` | 预加载的 `__DSH_LOCALE__.read` 与 onboarding 都调用 welcome backend | Moss host 必须提供 locale/API-key 状态，或外部模式显式兜底 |
| WebSocket origin | `main.ts:884-894` | 只接受 `origin: dsh-app://app` 并重写为 Host origin | 保留打包 UI 时必须匹配该 origin；直接加载外部页面则要改过滤 |
| Boot injections | `apps/desktop-host/src/index.ts:176-179` | `ctx.webServer.collectIndexInjections(peer)` | Moss Web 入口必须产生等价注入；空数组无法启动 |
| WebSocket 认证 | `main.ts` 的 `webRequest`/`webContents` 过滤 | 只对主窗口附加 Cookie | 复用；Moss Host 校验同一 Cookie |
| 更新 | `apps/desktop/package.json` electron-updater；`main.ts` 更新流 | 指向 DSH 官方发布源 | fork 后必须换成 Moss 发布源或关闭 |
| 遥测 | `product-analytics`、`welcomeBackend.report` | 默认采集，受设置控制 | fork 后默认关闭或换成 Moss 策略 |
| 模型/provider | `$DSH_HOME/profiles/desktop` + DSH 设置 | 用户自行配置 | Moss 需要平台配置注入，不能依赖用户手配 |

## 2. 数据模型与证据产物

本单元不新增 Moss 数据表，也不改 `core/domain`。需要固定的是**构建/运行事实**和**证据产物**，保证 spike 可复现。

### 2.1 构建与运行事实

| 事实 | 记录方式 |
|---|---|
| 上游提交 | `841f76d3`；构建前 `git rev-parse HEAD` 写入证据 |
| Node / pnpm / Electron | `node -v`、`pnpm -v`、`apps/desktop/package.json` 的 `electron` 版本 |
| macOS 架构 | `uname -m`（预期 arm64） |
| 构建命令 | `pnpm install` + `pnpm run build:desktop`（或 `build:web` 前置，以实际失败/成功为准） |
| 产物路径 | `apps/desktop/dist` / `apps/desktop/release` 下实际产物 |
| 启动方式 | `pnpm --filter @deepseek-ai/dsh-desktop run dev` 或打包产物 |
| 模型配置 | Xiaomi provider 的 profile/patch 位置；密钥只记录“已配置”，不记录值 |
| Host 端口 | 启动日志中的 `127.0.0.1:<port>`；不要写死 |
| 外部 Host 原型 | 环境变量、命令、Host URL、Cookie 获取方式、一次往返的请求/响应摘要 |

### 2.2 证据目录

证据不进入 Moss 仓库，放在 spike 工作区的 `docs/versions/v8-dsh-desktop-entry/evidence/`（或所有者指定的私有位置）：

```text
evidence/
  build.log
  versions.txt
  desktop-startup.png
  chat-xiaomi.png / chat-xiaomi.log
  seam-prototype/
    commands.txt
    host.log
    roundtrip.json
  blockers.md
```

`blockers.md` 只记录**实际失败点**：文件、行号、错误、已尝试的替代路径。未执行项写“未执行”，不写成通过。

### 2.3 外部 Host 原型状态

原型只验证接缝，不进入产品代码：

```text
IDLE
  └─ 设置 MOSS_DESKTOP_EXTERNAL_HOST_URL / COOKIE
       └─ DesktopHostProcess.start() 跳过 spawn，返回 DesktopHostReady
            ├─ 成功：renderer 加载，HTTP 往返 1 次
            └─ 失败：记录在 isOwnedHostUrl / welcome / injections 哪一步
```

约束：

- 外部 URL 仍必须是 `127.0.0.1` 根路径；不在此原型里放宽远程访问（ADR 0005 仍有效）。
- Cookie 由原型脚本通过 `dsh web` 的 `?token=` → `303 set-cookie` 换取；不把 token 写进日志。
- `injections` 不能为空：实测空数组会在 `web boot` 报 `window.__ModuleLoader__ bootstrap facade is missing`。必须从外部 Host 的 index HTML 重建注入表（见 `evidence/blockers.md` B1），或由 Moss Host 自己产生等价注入。
- 原型补丁只存在于外部 clone；Moss PR 只含文档、测试方案和证据索引。

## 3. 接口

### 3.1 Desktop Host IPC 契约（必须兼容）

主进程 → Host：

```json
{"type":"desktop-auth","secret":"<base64url>"}
{"type":"shutdown"}
```

Host → 主进程：

```json
{"type":"starting","runId":"<uuid>"}
{"type":"ready","url":"http://127.0.0.1:<port>/","injections":[...]}
{"type":"fatal","message":"...","diagnostic":"..."}
{"type":"shutdown-complete"}
```

约束：

- `ready.url` 必须通过 `isOwnedHostUrl`：`http(s)`、hostname `127.0.0.1`、无 path/query/hash/凭据。
- `ready` 之前必须先收到 `desktop-auth`；否则主进程拒绝。
- `fatal` 后 Host 进程退出；主进程把失败上报为启动失败。
- 控制消息（`update-tasks`、`quit-inspection`、`file-drag-resource`）可按需实现；Moss host 第一版可以只实现启动/停止/ready。

### 3.2 HTTP / WebSocket 转发契约

- renderer 请求 `dsh-desktop://app/<path>`，主进程把非静态路径转发到 `hostUrl + path`，并注入 `cookie: <hostCookie>`。
- 主进程丢弃 `set-cookie`，renderer 不接触 Host cookie。
- WebSocket 只对主窗口的主 frame 附加 cookie；其它窗口/子 frame 不附加。
- Host 必须提供 DSH Web 前端所需的 HTTP 与 WebSocket 端点，以及 `boot` IPC 所需的 `injections` 与 `streamBaseUrl`。

Moss 如果要做自己的 Host，必须满足以上协议；否则只能走“复用 UI、另建 Web 入口”的路线。

### 3.3 外部 Host 原型接口（spike 专用）

在 `apps/desktop/src/host-process.ts` 增加开发期分支：

```text
MOSS_DESKTOP_EXTERNAL_HOST_URL=http://127.0.0.1:<port>/
MOSS_DESKTOP_EXTERNAL_HOST_COOKIE=dsh-auth-<...>=<...>
MOSS_DESKTOP_EXTERNAL_INJECTIONS=[]
```

行为：

1. `start()` 发现 URL 存在：校验 `isOwnedHostUrl`（允许去掉 query 后的根 URL），不 spawn，直接返回 `DesktopHostReady`。
2. `stop()` 为空操作；不杀外部进程。
3. `main.ts` 在该模式下跳过 `readWelcomeState` / `showWelcome`，直接 `enterWorkspace`。
4. 原型脚本先启动 `dsh web`，从其输出取 `?token=`，用 `curl -i` 换取 `set-cookie`，再启动桌面。
5. 验证一次 UI → Host 的往返：发送一条消息，Host 日志出现对应 session/turn；或打开设置页触发一次 API 读取。

若第 1 步就因 `isOwnedHostUrl`、`injections` 或 welcome 失败，按阻塞点记录，并改用“替换 host entry”的替代原型（见 §4.3）。

### 3.4 Moss 正式接入需要的新接口（不在本单元实现）

至少需要以下之一：

- **Moss Desktop Host**：实现 §3.1 的 IPC 契约，内部启动 DSH Host（带 Moss profile/插件），把 Principal 绑定到桌面 secret，并把 Tool Guard/审计接回 Moss。
- **Moss Web 入口**：提供 DSH Web 兼容的 HTTP/WS 入口，由浏览器或薄壳访问；需要 session API 与认证适配。
- **Principal 选择/登录**：桌面单 owner 与 Moss 多 Principal 之间的绑定；不能在壳里静默选择。

这些接口必须先有 ADR/技术设计，不能在本 spike 里改 `core` 端口。

## 4. 分期

### 4.1 P0 构建与启动（A1）

1. 在外部 clone 安装依赖；记录 Node/pnpm/Electron 与失败日志。
2. 构建 `apps/desktop`；如果 `build:desktop` 依赖 `build:web`，按实际顺序执行。
3. 启动开发模式或打包产物；截取窗口；记录 Host 端口与日志。
4. 失败时记录具体包/脚本/错误，不把“构建脚本存在”当成构建成功。

### 4.2 P1 真实模型对话（A2）

1. 在桌面 profile（`$DSH_HOME/profiles/desktop`）配置 Xiaomi provider；密钥只在私有环境。
2. 完成至少一轮对话；如果模型支持工具，触发一次工具调用。
3. 记录截图/日志；没有 key 或 provider 不可用时写“未执行”。

### 4.3 P2 接缝原型（A4）

优先顺序：

1. **外部 Host 模式**：按 §3.3 打最小补丁，指向独立 `dsh web`；完成一次 UI → Host 往返。
2. **替换 host entry**：如果外部模式被 `isOwnedHostUrl`/welcome/boot injections 卡死，改为把 `DesktopHostProcess` 的 entry 指向一个最小 `moss-desktop-host` 假进程；该进程实现 `starting`/认证/`ready`，返回一个静态页面或转发到 `dsh web`，验证 IPC 契约。
3. **只复用 UI**：如果前两者都不可行，记录桌面壳对 Host 的硬依赖，转为“复用 `dsh-web-frontend` + Moss Web 入口”的路线评估。

每种尝试都记录：改了哪些文件、命令、日志、失败点、是否完成一次往返。

### 4.4 P3 决策（A5）

用一张对比表收口：

| 维度 | fork 桌面壳 | 复用 UI + Moss 后端 | 自研薄壳 |
|---|---|---|---|
| 改动面 | Electron 主进程 + Host 适配 + 打包/更新 | Moss 新增 Web 入口 + 前端复用 | 新 Electron/Web 壳 |
| 维护成本 | 跟随上游 fork 合并 | 跟随 DSH Web 协议 | 自己维护 UI/原生能力 |
| 升级风险 | 高（上游快速迭代） | 中（协议兼容） | 低（但功能少） |
| 安全边界 | 需重做多 Principal/远程 | 可复用 Moss 认证 | 可复用 Moss 认证 |
| 首期速度 | 最快看到界面 | 中等 | 慢 |
| 推荐条件 | 只做单 owner、能接受 fork | 要长期多租户 | 只要最小可用 |

决策产物：技术设计结论节 + 必要时 `docs/decisions/0008-*.md`。ADR 编号在写之前用 `python3 scripts/next_number.py` 确认。

## 5. spike 结果与路线建议

### 5.1 实测结果

| 项 | 结果 |
|---|---|
| 官方桌面构建 | `pnpm install` → `build:artifacts` → `build:desktop` 全绿；首次直接 `build:desktop` 因缺少生成物失败，记录在 `evidence/build.log` |
| 官方桌面启动 | `Harness Dev` 窗口出现；Host 在 `127.0.0.1` 随机端口 ready；退出后无残留 |
| 真实模型 | 官方桌面完成 1 轮 Xiaomi `MiMo V2.6 Flash` 对话；`bash` 工具执行 `echo v8-desktop-spike` 并返回输出。外部 Host 原型另完成 1 轮往返 |
| 外部 Host 原型 | 桌面壳指向独立 `dsh web` Host；用户消息 `外部 Host 往返测试...`，助手回复 `EXTERNAL-HOST-OK`；桌面无 `dsh-desktop-host` 子进程 |
| 接缝成本 | 需要 4 类补丁：外部 Host 模式、注入表、Welcome 绕过、locale/onboarding 兜底；控制通道（更新/退出检查/拖拽）不可用 |

证据见 `evidence/`：`desktop-startup.png`、`chat-xiaomi.png`、`chat-xiaomi-tool.png`、`seam-prototype/external-host-roundtrip.png`、`seam-prototype/prototype.patch`、`blockers.md`。

### 5.2 关键结论

1. **桌面壳可以被指向外部 DSH Host**，但“保留打包 UI、只换 Host”不是零成本：外部 Host 必须提供与 `collectIndexInjections` 等价的注入表，桌面壳还必须绕过 Welcome、locale 和 onboarding 后端。
2. **真正的工作量在 Host 适配，不在 Electron 壳**：无论 fork 壳还是薄壳，Moss 都要提供 DSH Web 兼容的 Host/入口、Principal 绑定、Tool Guard/审计接回。
3. **桌面壳的产品假设与 Moss 不同**：单 owner、官方账号、官方更新与遥测、Welcome 引导；这些在 fork 后都要拆掉或替换。

### 5.3 推荐路线

**先做 Moss 自己的 Web 入口（复用 `dsh-web-frontend` 与 DSH client 插件），不 fork 完整桌面壳；桌面原生能力留到后续薄壳单元。**

理由：

- Web 入口是桌面壳和浏览器共同的前提；先做它，桌面壳以后可以作为一个薄 Electron 包装复用同一入口。
- 不 fork 上游壳，避免跟随 Electron/更新/账号/遥测的快速迭代；Moss 只需要跟随 DSH Web 协议。
- 多 Principal、Workspace 选择、Tool Guard/审计都必须由 Moss Host/入口提供，这部分在 Web 路线里同样要做；fork 壳不会省掉它。
- 如果首期必须交付桌面 App，可以在 `moss web` 稳定后加一个只加载本地/远程 URL 的薄壳；它不需要 DSH Desktop 的 Welcome/更新/Host IPC。

**不建议现在 fork 完整桌面壳**：原型已证明需要改 Welcome、locale、onboarding、Host 启动与控制通道，且这些改动会随上游变化；收益主要是现成 UI，而 UI 本身可以直接复用 `dsh-web-frontend`。

**不建议现在自研完整薄壳 UI**：没有 UI 收益，且会重复实现聊天/会话/文件/设置；薄壳应只包已有 Web UI。

### 5.4 后续单元建议

- **v9（建议）`moss web entry`**：提供 DSH Web 兼容的 HTTP/WS 入口，复用 `dsh-web-frontend`；先单 Principal，再扩多 Principal。
- **v9 备选 `moss desktop host`**：如果所有者坚持原生桌面优先，则实现 §3.1 的 IPC 契约，并用同一个 Moss Web 入口作为 Host。
- 两者都需要新的 ADR/技术设计；本 spike 不修改 `core` 端口。

## 6. 开放问题

1. **Q1：桌面壳能否接受“外部 Host 模式”作为正式接缝？** 当前倾向：不能直接作为产品方案，因为 `isOwnedHostUrl` 和父子 secret 是为本地单 owner 设计的；它只用于 spike 验证。正式方案优先“Moss Desktop Host”本地适配，保持回环与 secret 边界。
2. **Q2：Moss 是否需要自己的 `moss web`？** 当前倾向：需要。桌面壳和浏览器都依赖 DSH Web 入口；如果只做桌面，会重复实现一套入口。`moss web` 应作为正式实现单元。
3. **Q3：Principal 在桌面上如何选择？** 当前倾向：桌面启动时显式选择/登录一个 Principal，不做静默默认；多 Principal 切换放到后续单元。
4. **Q4：Tool Guard 在桌面 Host 里如何绑定 turn？** 当前倾向：复用 v7 插件与授权端点，但 Host 是长驻进程，token 不能按 session 一次性签发；需要按 Principal/Workspace 签发并在 turn 生命周期内有效。该问题留给正式实现单元。
5. **Q5：上游更新/遥测怎么处理？** 当前倾向：fork 后关闭 DSH 官方更新与遥测，换成 Moss 发布与策略；spike 阶段记录默认行为即可，不修改。
