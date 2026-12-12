# v18 常驻会话与断线自愈 · 需求

> 状态：需求已确认（C1，2026-12-11）。
>
> 前置：v17 已上线（生产 `1023a63`）。
>
> 关联：[ADR 0009](../../decisions/0009-moss-portal-bff.md)（Host 生命周期）、[v17 需求](../v17-session-ownership/prd.md)（刷新回主会话）。

## 用户与场景

**用户**：每天在工作台里连续处理项目会话的员工。

**场景**：白天打开工作台，可能离开一段时间再回来；也可能把标签页放在后台，期间没有操作。回来后期望会话还在、连接还在，不需要理解“进程被回收”这件事。

**现在用什么替代**：v18 之前 Host 空闲 30 分钟被回收。回收后浏览器里的 DSH 连接断开，DSH 自带的自动重连只会反复握手 `/api/remote.mux`；但 portal 的 WebSocket 握手只接受已经 READY 的 Host，不会顺手启动 Host。于是左下角一直停在“重新连接中…”/“没有连接”，用户必须手动刷新页面（访问 `/` 才会触发 Host 重启）才能恢复。

## 范围

### 做

1. **空闲回收默认值改为 8 小时**
   - `moss.portal.host.idle` 的默认值从 `30m` 改为 `8h`；`application.yml`、`MossPortalProperties.Host` 的 `@DefaultValue` 与 null 兜底、`MossConfig` 的 `--idle-timeout` 默认值保持一致。
   - `MOSS_PORTAL_HOST_IDLE` 仍可覆盖；本次不改生产环境变量，改的是代码默认值。
   - 该值作用于 portal 的 Host 进程回收（`HostManager`），并由 `toMossConfig()` 显式传给 portal JVM 内 `MossAssembly` 的 `IdleRuntimeReaper`。`--idle-timeout` 的 CLI 默认值只作用于独立 `moss serve` / `moss web` / `moss harness`；portal 不读 CLI 默认值。
   - portal 模式下 DSH Web Host 的会话随 Host 进程存活，本版不单独修改 DSH 的会话回收。
2. **前端断线自愈**
   - 工作台客户端订阅 DSH 的连接状态（`ctx.connection.state`）。
   - 连接丢失（DSH 在已连接后进入 `connecting` 或 `disconnected`）时，浏览器在线则 2 秒后显示一条简短提示（如页面顶部提示“连接已断开，正在尝试恢复…”）；持续 5 秒未恢复时自动刷新当前地址一次，刷新前 0.8 秒把文案切为“正在重新进入工作台…”。
   - 刷新当前地址而不是硬编码 `/`：本地入口带 `?token=`，刷新要保留；生产根地址仍会经过 `PortalController.root` 的 `ensureStarted`，Host 会被重新拉起并回到工作台。
   - 如果 5 秒内恢复为 `connected`，取消刷新。
   - 浏览器 `offline` 时不刷新；等待 `online` 后重新计时。
   - 在浏览器允许 `sessionStorage` 时，同一 60 秒窗口内最多自动刷新一次：从刷新时刻起 60 秒内即使再断开也不刷新，避免 Host 反复失败时刷新风暴；60 秒后仍断线才允许下一次。
   - 首次加载、状态尚未有结果（`undefined`）、以及首次连接尚未建立（从未 `connected`）时不触发刷新；已连接后进入 `connecting` 视为断线并开始计时。
3. **回归**
   - 正常已连接页面加载不触发刷新。
   - 不改变 DSH 自身的连接重试、Cookie、鉴权与 Host 启动流程。
   - v17 的“刷新回主会话”规则不变。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 在 WebSocket 握手时启动 Host | 握手是短连接，Host 启动可长达数分钟；把启动塞进握手会让重试语义和超时更复杂，本期先用页面刷新回到根入口 | DSH 提供可等待的 Host 启动握手，且需要免刷新恢复时 |
| 跨标签页协调自动刷新 | 每个标签页独立检测、独立刷新即可；协调需要额外的跨页通信与领导者选举 | 多标签页同时断开造成可见问题时 |
| 刷新后回到断线前的项目会话、滚动位置 | v17 已定“刷新回主会话”；本版不改变这条规则 | 有会话深链恢复能力时 |
| 浏览器离线时自动刷新 | 离线刷新只会得到错误页；DSH 已经会暂停重试并在恢复在线后继续 | 不做 |
| 延长登录会话或预启动 Host | 登录会话是独立策略（24h 空闲 / 7d 绝对）；预启动会改变容量模型 | 有明确需求时 |
| 按 Principal 配置空闲时长 | 当前只有一个生产 Principal，全局默认足够 | 多租户需要不同保活策略时 |
| 修改 DSH 连接组件的重试参数 | 本版只在 Moss 工作台客户端加恢复行为，不 fork 上游 | 上游提供稳定配置项时 |
| 自动重试启动失败的 Host | `/portal/starting` 已有状态与重试入口；本期不另做后台重启 | 有常驻守护需求时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/portal/src/main/resources/application.yml`：`host.idle` 默认值 | 否（部署配置） | portal |
| `core/portal/.../config/MossPortalProperties.java`：`Host` 默认值与兜底 | 是（portal 配置契约） | HostManager、DshHostLauncher、测试 |
| `core/harness/.../MossConfig.java`：`--idle-timeout` 默认值 | 是（harness 配置契约） | 独立 `moss serve` / `moss web` / `moss harness`；portal 经 `toMossConfig()` 显式传值 |
| `web/src/moss-workbench-client/client.js`：连接状态订阅、提示、自动刷新与守卫 | 是（用户界面契约） | Web 用户 |
| `core/portal/src/main/resources/templates/portal/{entry,logged-out}.html`：去掉写死的 30 分钟 | 否（用户文案） | Web 用户 |
| `deploy/online/README.md`：容量说明改为 8 小时，并补常驻内存影响 | 否（运维文档） | SRE / 部署 |
| `web/test/moss-workbench-client.test.mjs` | 否 | CI |
| `core/portal/src/test/...`：配置默认值与覆盖 | 否 | CI |
| `core/harness/src/test/.../MossConfigTest`：兜底值 | 否 | CI |
| `docs/versions/v18-host-recovery/`、必要时 ADR 0009 的指针 | 是（文档权威） | 所有人 |

不改 `core/application` 端口签名，不改数据库，不改 Control API。

## 多面对应

| 操作 | 界面 | 配置 / 其他面 |
|---|---|---|
| 空闲保活 | 无新控件；Host 在工作日内保持就绪 | `MOSS_PORTAL_HOST_IDLE`（默认 `8h`） |
| 断线恢复 | 顶部提示 → 自动刷新 → 启动页 → 工作台 | 无 API 变化；刷新仍走根入口 |
| 离线 | 提示网络断开，不刷新 | 浏览器 `online` / `offline` |
| 恢复失败 | 进入 `/portal/starting` 或错误页，沿用现有重试 | 现有 portal 错误页 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | `moss.portal.host.idle` 默认 8 小时；`MOSS_PORTAL_HOST_IDLE` 仍可覆盖 | T1/T2 配置测试 |
| A2 | 同一空闲值同时传给 Host 回收与 portal JVM 内 `MossAssembly` 的 reaper（配置同源） | T2 配置同源断言 |
| A3 | 断开持续 5 秒且在线时，自动刷新当前地址一次（2 秒显示提示、刷新前 0.8 秒切文案） | T3、T3b web 单测 |
| A4 | 5 秒内恢复为 connected，不刷新 | T4 web 单测 |
| A5 | 离线不刷新（包括已排定的刷新被取消）；恢复在线后重新计时并刷新 | T5、T5b web 单测 |
| A6 | 同一 60 秒窗口内最多自动刷新一次，不产生刷新风暴（`sessionStorage` 可用时） | T6、T6b、T6c web 单测 |
| A7 | 正常已连接加载不刷新；首次 `connecting` / `disconnected` 不触发刷新；初始离线只显示提示 | T7、T7b、T7c、T7d、T7e web 单测 |
| A8 | 刷新保留当前地址的查询参数（本地 `?token=` 不丢） | T8 web 单测 |
| A9 | 真实 Host 断开后页面自动刷新回入口；portal 侧重启 Host 后能回到工作台 | T9 本地（浏览器侧）+ T9b 预发（portal 侧） |
| A10 | v17 及既有工作台行为回归通过 | T10 `mvn verify` + web tests |

每条验收在测试方案里对应至少一个用例；A3–A8 必须有自动化测试，A9 必须有本地浏览器侧 + 预发 portal 侧记录。

## 依赖与前置

- v17 已合并；工作台刷新仍走 v17 的“新标签页 / 根地址回主会话”规则。
- DSH 客户端 `ctx.connection.state` 提供 `connected` / `connecting` / `disconnected` 与订阅；`navigator.onLine` 可用于离线判断。
- portal 根入口 `/` 已经承担 `ensureStarted`；刷新当前地址即可重新拉起 Host。
- 假设 DSH Web Host 子进程由 `HostManager` 管理，Host 进程内的 DSH 会话随 Host 存活；本版不单独验证 DSH 自身的会话 GC，只在预发确认 Host 重启后能回到工作台。
- 不新增数据库列，不改 Control API，不改 DSH 连接组件。
- v6/v10/v12 版本文档里的“30 分钟”是历史存档，不修改；当前默认值以本版与 ADR 0009 状态行为准。

## C1 已确认（2026-12-11）

1. 空闲回收默认改为 **8 小时**。实现口径：8h 作用于 Host 进程，Host 进程内的 DSH 会话随 Host 存活；未单独修改 DSH 自己的会话回收。**确认。**
2. 断线后自动刷新回入口，不需要用户手动刷新。**确认。**
3. 断线提示 + 等 5 秒 + 60 秒冷却（同一窗口最多自动刷新一次）。**确认。**
