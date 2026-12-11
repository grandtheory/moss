# v18 常驻会话与断线自愈 · 技术设计

> 状态：技术设计已确认（2026-12-11，与测试方案一起复核）。
>
> 输入：[v18 需求](prd.md)（C1 已确认）、[v18 界面](interface.md)。
>
> 关联：[ADR 0009](../../decisions/0009-moss-portal-bff.md)（Host 生命周期）、[v17 技术设计](../v17-session-ownership/technical-design.md)（刷新回主会话）。

## 1. 架构

### 1.1 组件与边界

```text
portal (Spring Boot, core/portal，同一个 JVM)
  MossPortalProperties.Host.idle
    ├─ HostManager.reapIdle()                    Host 进程回收
    └─ toMossConfig().idleTimeout
         └─ MossRuntimeConfig.mossAssembly → MossAssembly.open
              └─ IdleRuntimeReaper → SessionKernelRegistry.reapIdle()
                                                   portal JVM 内的 assembly / 独立 moss serve
                                                   （portal 模式下 DSH 会话在 Host 子进程内，
                                                    随 Host 进程存活；本参数不传给子进程）

浏览器 (DSH Web, web/src/moss-workbench-client)
  ctx.connection.state (ConnectionStateSource)
    └─ installConnectionRecovery
         ├─ 顶部提示条（DOM 浮层）
         ├─ sessionStorage: lastAutoReloadAt
         └─ window.location.reload()
              └─ GET / → PortalController.root
                   └─ HostManager.ensureStarted → /portal/starting → 工作台
```

- 后端不新增接口、不改 WebSocket 握手。`MossWebSocketHandler.afterConnectionEstablished()` 继续只接受 READY 的 Host；断线恢复靠浏览器重新请求根入口。
- 前端只使用 DSH 公开的 `ctx.connection.state`（`getSnapshot()` / `subscribe()`，见 `@deepseek-ai/dsh-client-connection` 的 `ConnectionStateSource`），不订阅私有事件、不 fork 连接组件。
- **状态语义**：DSH 在线重试时发布 `connecting`（界面显示“重新连接中…”），只有浏览器 `offline` 时才发布 `disconnected`；因此客户端必须把“已连接过之后的 `connecting`”也视为断线，否则 Host 退出后永远不会触发恢复。首次连接尚未建立时的 `connecting` / `disconnected` 不触发刷新（`disconnected` 只走离线提示）。该结论按本机 DSH `0.2.3-alpha.2` 的 `connection.ts` 与 README 核对；生产配置为 `0.2.3-alpha.3`，由预发 T9b 一并复核。
- 提示条是工作台客户端自己的 DOM 浮层，和 DSH 左下角连接状态并存；不替换 DSH 的“没有连接”。

### 1.2 为什么是“刷新当前地址”

- `PortalController.root()`（`core/portal/src/main/java/io/github/grandtheory/moss/portal/web/PortalController.java:41`）在 `HostState != READY` 时 `ensureStarted` 并重定向 `/portal/starting`；这是现成的 Host 重启入口。
- `location.reload()` 保留当前 URL 的查询参数，本地 `?token=` 不会丢；生产根地址仍是 `/`。
- 不在 WebSocket 握手里启动 Host：握手是短连接，Host 启动可长达 `start-timeout`（默认 240s）；把启动塞进握手会改变重试语义，且无法给浏览器一个可等待的“启动中”信号。

## 2. 数据模型

### 2.1 配置

| 键 | 默认 | 位置 | 作用 |
|---|---|---|---|
| `moss.portal.host.idle` | `8h` | `core/portal/src/main/resources/application.yml` | portal 绑定；HostManager 与 portal JVM 内 `MossAssembly` 共用 |
| `MOSS_PORTAL_HOST_IDLE` | 覆盖 `moss.portal.host.idle` | 环境变量 | 部署侧覆盖 |
| `--idle-timeout` | `8h` | `core/harness/.../MossConfig.java` | 独立 `moss serve` / `moss web` / `moss harness` 的 CLI 默认值 |

- `MossPortalProperties.Host` 的 `@DefaultValue("8h")` 与构造器 null 兜底 `Duration.ofHours(8)` 同步改为 8 小时。
- portal 不读 `--idle-timeout` 的 CLI 默认值：`MossRuntimeConfig` 调用 `properties.toMossConfig()`，显式把 `host().idle()` 写进 `MossConfig`，再交给 portal JVM 内的 `MossAssembly`。
- 不改 `max-active` / `max-starting` / `reap-interval`；回收检查仍每分钟一次。
- 不新增数据库列、不新增配置键。

### 2.2 客户端状态

| 状态 | 家 | 生命周期 |
|---|---|---|
| `lastAutoReloadAt` | `window.sessionStorage['moss.workbench.lastAutoReloadAt']` | 每个标签页独立；刷新后保留，用于 60 秒冷却；新标签页没有 |
| 提示条 DOM | `document.body > .mw-reconnect-banner` | 连接恢复、刷新、组件卸载时移除 |
| 计时器 | 内存 | `connected`、离线、卸载时清理 |

`sessionStorage` 读写包 `try/catch`；不可用时退化为进程内变量（冷却只管当前页面，刷新后失效）。

## 3. 接口

### 3.1 配置接口

无 HTTP 变更。行为契约：

- `MossPortalProperties.host().idle()` 默认 `PT8H`。
- `MossPortalProperties.toMossConfig().idleTimeout()` 必须等于 `host().idle()`（同一事实）。
- `MossConfig.parse(...)` 不传 `--idle-timeout` 时得到 `PT8H`；显式传 `--idle-timeout 0` 仍表示禁用会话 runtime 回收（现有语义不变）。

### 3.2 客户端状态机

输入：`ctx.connection.state.getSnapshot()` 的值与订阅回调；浏览器 `online` / `offline` 事件。

| 当前事件 | 条件 | 动作 |
|---|---|---|
| `connected` | — | 清所有计时器；移除提示条；重置 `disconnectedAt`、`reloading`；记录 `connectedOnce`；若浏览器已离线，改显示离线提示 |
| `disconnected` / `connecting` | 已连接过，尚未跟踪 | 记录 `disconnectedAt = now`；离线 → 显示离线提示；在线 → 安排 2s 显示提示、安排刷新 |
| `disconnected` / `connecting` | 已连接过，已在跟踪 | 不重置计时（DSH 在 `connecting` / `disconnected` 间抖动时仍按首次断开计时） |
| `connecting` | 从未连接过 | 忽略（首次连接中，不刷新） |
| `disconnected` | 从未连接过 | 只在浏览器离线时显示离线提示，不安排刷新 |
| `undefined` | — | 忽略状态（首次连接还没有结果）；若浏览器已离线，显示离线提示 |
| `offline` | — | 清刷新计时；显示离线提示（即使 DSH 仍报 connected） |
| `online` | 已连接过且仍是断线 | 重置 `disconnectedAt = now`，立即改回等待文案并重新安排 |
| `online` | 当前已恢复 | 移除提示条 |
| 卸载 | — | 清计时、解订阅、移除提示条、移除事件监听 |

时间常量：

| 常量 | 值 | 含义 |
|---|---|---|
| `RECONNECT_SHOW_MS` | `2000` | 断开持续 2 秒才显示提示条，避免闪烁 |
| `RECONNECT_WAIT_MS` | `5000` | 首次断开到自动刷新的确认窗口 |
| `RECONNECT_COOLDOWN_MS` | `60000` | 从上次自动刷新起算；同一窗口最多刷新一次 |
| `RECONNECT_RELOAD_DELAY_MS` | `800` | 文案切到「正在重新进入工作台…」后留给渲染的时间 |

刷新时刻：

```text
reloadAt = max(disconnectedAt + 5000, lastAutoReloadAt + 60000)
```

- 首次断开：`reloadAt = disconnectedAt + 5000`。
- 冷却中再断开：刷新时刻取 `max(disconnectedAt + 5000, lastAutoReloadAt + 60000)`。确认窗口因此至少 5 秒，提示条总在 2 秒出现、4.2 秒切文案；冷却临近结束也不会提前刷新，而是等满本次断开的 5 秒。
- 到 `reloadAt - 800ms` 把提示条文案切为「正在重新进入工作台…」；到 `reloadAt` 写 `lastAutoReloadAt = Date.now()` 并 `window.location.reload()`。
- 刷新前任何时刻收到 `connected`：全部取消，提示条消失。

### 3.3 DOM 与样式

客户端在 `apply(ctx)` 中调用 `installConnectionRecovery(ctx)`：

- `ctx.effect(() => { ... })` 注册/清理；和现有快捷键 effect（label `moss-workbench: main has no fork shortcut`）同一模式。
- 提示条：`document.createElement('div')`，`className = 'mw-reconnect-banner'`，`role="status"`，`aria-live="polite"`；内部一个 `.mw-reconnect-banner-dot` 和一个 `.mw-reconnect-banner-text`。
- 只在 `document.body` 存在时挂载；`document` 不存在（非浏览器）时跳过。
- 样式追加到 `meta().stylesheets['moss-workbench.css']`，使用 DSH token，颜色随主题；`pointer-events: none`。
- 文案常量：
  - `连接已断开，正在尝试恢复…`
  - `正在重新进入工作台…`
  - `网络已断开，恢复后将自动重连`

### 3.4 插件依赖

`exports.inject` 增加 `'connection'`（DSH 核心服务名；`dsh-api-gateway` 也注入同名服务）。这是硬依赖：服务完全缺失时插件不会加载；服务存在但 `ctx.connection.state` 缺失时（非浏览器或极简测试），安装函数直接返回，插件其余功能不受影响。

## 4. 分期

单期交付：

1. 配置默认值三处改 8h + 测试。
2. 客户端 `installConnectionRecovery` + 样式 + 测试。
3. 文档与证据。

无数据库迁移、无兼容期、无灰度开关；回滚 = 回滚本 PR。

## 5. 开放问题

| # | 问题 | 当前倾向 |
|---|---|---|
| O1 | 独立 `moss serve` / `moss web` / `moss harness` 是否也应默认 8h？ | 是。三处默认值保持一致；独立运行的用户也会遇到同样的 30 分钟过短问题。 |
| O2 | 提示条用 DSH 原生 toast 还是自绘浮层？ | 自绘。`contextMenus.notify` 是短暂 toast，断线时可能在刷新前就消失；自绘能持续显示到刷新。 |
| O3 | 冷却是否跨标签页共享？ | 不共享。`sessionStorage` 按标签页隔离；多标签页各自最多每分钟刷新一次，不会互相阻塞。 |
| O4 | 刷新会不会丢用户正在输入的内容？ | 会。自动恢复优先保证连接回来；需求「不做」已写明不恢复草稿。 |
| O5 | `navigator.onLine === true` 但实际网络不可达怎么办？ | 仍会刷新；刷新后由现有错误页 / 启动页提示，用户可重试。`navigator.onLine` 只用于避免离线时做无意义刷新。 |
| O6 | Host 在 turn 进行中被回收怎么办？ | 现有 `touch` 会在 WebSocket 消息上刷新 lastUsed，正常 turn 不会空闲回收；若进程异常退出，刷新只能重建 Host，不能恢复已中断的 turn。本版不改变 turn 生命周期。 |

## 6. 风险与不变量

- **不变量**：DSH 的 WebSocket 握手仍只接受 READY Host；本版不改 `MossWebSocketHandler`。
- **不变量**：v17 的“刷新回主会话”不变；自动刷新后不恢复断线前的项目会话。
- **风险**：5 秒窗口内 DSH 自带重连若仍在退避（最长 10 秒一档），可能还没试到恢复就被刷新；这是有意的取舍，避免用户长时间停在“没有连接”。
- **风险**：`sessionStorage` 被禁用时冷却只在当前页面有效；刷新后可能再次自动刷新。概率低，且仍受 5 秒窗口与启动页限制。
- **层级**：提示条 `z-index: 80`，高于 DSH 内容层（最高约 72），低于启动引导 900、模态框 1000、Toast 1100。
- **容量**：8 小时保活会让同时常驻的 Host 数比 30 分钟时更多；生产 `max-active` 仍按 RSS 观测调整，见 `deploy/online/README.md`。
