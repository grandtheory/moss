# v18 常驻会话与断线自愈 · 测试方案

> 状态：本地自动用例与本地 portal 链路已执行（2026-12-11）；T9c 预发真实身份未执行。结果按实际填写，未执行写「未执行」，不冒充通过。
>
> 关联：[v18 需求](prd.md)（A1–A10）、[v18 技术设计](technical-design.md)。

## 1. 验收映射

| 验收 | 用例 | 类型 |
|---|---|---|
| A1 默认 8 小时、环境变量可覆盖 | T1、T2 | 自动（Java） |
| A2 同一空闲值同时管 Host 与 portal JVM 内 assembly | T2 | 自动（Java） |
| A3 断开 5 秒自动刷新一次 | T3、T3b | 自动（Node） |
| A4 5 秒内恢复不刷新 | T4 | 自动（Node） |
| A5 离线不刷新、上线后刷新 | T5、T5b | 自动（Node） |
| A6 60 秒冷却、不刷新风暴 | T6、T6b、T6c | 自动（Node） |
| A7 已连接加载、首次连接中不刷新 | T7、T7b、T7c、T7d、T7e | 自动（Node） |
| A8 刷新保留查询参数 | T8 | 自动（Node） |
| A9 真实 Host 回收后自动恢复 | T9（浏览器侧）、T9b（本地 portal）、T9c（预发真实身份） | 本地走查 + 预发 |
| A10 既有行为回归 | T10 | 自动 + 文档检查 |

## 2. 环境与数据

| 项 | 值 |
|---|---|
| JDK / Maven | JDK 25 / Maven 3.9+ |
| Node | 24.x（`node --test`，`mock.timers`） |
| 本地 PG | `127.0.0.1:55433/moss_local`（PostgreSQL 16，T9b portal 链路）；LocalWeb 用内存存储 |
| 本地 OIDC | fake OIDC `127.0.0.1:9090`（本地脚本，不入库；PKCE/JWKS、`aud=moss`、`principal_type=human`、`roles=[moss]`） |
| Docker | 本机不可用；PG / Testcontainers 用例记为未执行，由 CI / 预发补 |
| 本地 Web | 临时 `LocalWeb` 启动器（T9，无 `HostManager`）+ 真实 portal v18 jar（T9b，`http://localhost:8080`） |
| 本地 Host 断开 | T9 杀 LocalWeb 的 Host，只验证浏览器侧；T9b 杀 portal 启动的 Host，验证完整重启链路 |
| 清理 | 测试结束停本地进程；不改生产、不写生产库 |

## 3. 用例

### T1 · 配置默认值

**前置**：不设置 `MOSS_PORTAL_HOST_IDLE`；`application.yml` 在 classpath。

**步骤**：
1. 用 Spring `Binder` + `YamlPropertySourceLoader` 读取 `application.yml`，绑定 `moss.portal`，读取 `host().idle()`。
2. 构造 `new MossPortalProperties.Host(..., idle = null)`。
3. 用只含 `moss.portal.host.bind` 的属性源绑定 `Host`，让 `idle` 走 `@DefaultValue`。
4. 读取 `MossConfig.parse(...)` 不传 `--idle-timeout` 的结果。

**期望**：YAML 绑定、构造器 null 兜底、`@DefaultValue`、CLI 默认值都是 `Duration.ofHours(8)`。

### T2 · 环境变量覆盖与同源配置

**前置**：属性源包含 `MOSS_PORTAL_HOST_IDLE=2h`。

**步骤**：
1. 用同一 Binder 绑定，读到 2 小时。
2. 构造完整 `MossPortalProperties`，调用 `toMossConfig()`（配置同源断言，不直接启动 HostManager）。
3. `MossConfig.parse` 显式传 `--idle-timeout 0`。

**期望**：
- 覆盖后 `host().idle()` 为 2 小时。
- `toMossConfig().idleTimeout()` 等于 `host().idle()`。
- 显式 `0` 仍表示禁用会话 runtime 回收。

### T3 · 断开 5 秒自动刷新

**前置**：Node 测试；假 `ctx.connection.state` 为 `connected`；假 `window.location.reload`、`sessionStorage`、`document`；假计时器。

**步骤**：
1. `apply(ctx)`，初始状态 `connected`。
2. 状态切到 `connecting`（DSH 已连接后重试时的真实状态）。
3. 前进 2 秒。
4. 再前进 2.2 秒（到约 4.2 秒）。
5. 再前进 0.8 秒（到约 5 秒）。

**期望**：
- 2 秒时出现 `.mw-reconnect-banner`，文案「连接已断开，正在尝试恢复…」。
- 约 4.2 秒时文案变为「正在重新进入工作台…」，此时 `location.reload()` 仍为 0 次。
- 约 5 秒时 `location.reload()` 恰好调用 1 次，`sessionStorage.lastAutoReloadAt` 已写入。

### T4 · 5 秒内恢复

**前置**：同 T3。

**步骤**：
1. 状态切到 `disconnected`。
2. 前进 2 秒，确认提示条存在。
3. 状态切到 `connected`。
4. 前进 10 秒。

**期望**：提示条被移除；`location.reload()` 0 次；计时器清理。再切到 `disconnected`：1 秒时仍无提示条，2 秒出现，5 秒刷新 1 次，证明计时从头开始。

### T3b · 状态抖动不重置 5 秒窗口

**前置**：同 T3。

**步骤**：
1. 状态切到 `connecting`。
2. 前进 2 秒，确认提示条。
3. 状态切到 `disconnected`。
4. 前进 3 秒。

**期望**：在首次断开后的第 5 秒刷新 1 次；`disconnected` 不重新计时。

### T5 · 离线与恢复在线

**前置**：同 T3；`navigator.onLine = false`。

**步骤**：
1. 状态切到 `disconnected`。
2. 前进 10 秒。
3. 触发 `online`，`navigator.onLine = true`。
4. 前进 5 秒。

**期望**：
- 离线期间文案「网络已断开，恢复后将自动重连」，不刷新。
- 上线后立即改回「连接已断开，正在尝试恢复…」，重新计时；5 秒后刷新 1 次。
- 另一个子用例：DSH 仍报 `connected` 时触发浏览器 `offline`，显示离线文案；`online` 后提示条移除，不刷新。

### T5b · 已排定刷新后离线，取消刷新

**前置**：同 T3，在线。

**步骤**：
1. 状态切到 `connecting`。
2. 前进 1 秒（刷新计时已启动）。
3. `navigator.onLine = false`，派发 `offline`。
4. 前进 6 秒（越过原定的第 5 秒）。
5. 恢复 `online`，前进 5 秒。

**期望**：离线期间 `location.reload()` 0 次，文案「网络已断开，恢复后将自动重连」；上线后重新计时，5 秒刷新 1 次。

### T6 · 60 秒冷却

**前置**：同 T3；`sessionStorage` 可用；`sessionStorage.lastAutoReloadAt = Date.now()`（刚刷新过，完整 60 秒冷却）。

**步骤**：
1. 状态切到 `disconnected`。
2. 前进 5 秒。
3. 再前进 55 秒（到冷却结束）。
4. 再前进 10 秒。

**期望**：
- 5 秒时不刷新（冷却还没结束）。
- 冷却结束时刷新 1 次；之后再等 10 秒不产生第二次刷新，不出现每 5 秒一次的连续刷新。

### T6b · 冷却在确认窗口内结束，仍等满 5 秒

**前置**：同 T6；`sessionStorage.lastAutoReloadAt = Date.now() - 58_500`（冷却只剩 1.5 秒）。

**步骤**：状态切到 `disconnected`；前进 2 秒、2.2 秒、0.7 秒、0.1 秒。

**期望**：提示条仍在 2 秒出现、4.2 秒切文案；第 4.9 秒不刷新，第 5 秒刷新 1 次（刷新时刻取“冷却结束”与“断开 + 5 秒”的较晚者）。

### T6c · 刷新被浏览器拦截后按冷却重试

**前置**：同 T3；把假 `location.reload` 改为计数后抛错。

**步骤**：
1. 状态切到 `disconnected`，前进 5 秒（第 1 次调用抛错）。
2. 前进 10 秒。
3. 再前进 50 秒。

**期望**：不会卡在 `reloading`；10 秒内不重复刷新、提示条回到等待文案；第 60 秒再尝试 1 次。

### T7 · 已连接加载不刷新

**前置**：同 T3；状态为 `connected`。

**步骤**：`apply(ctx)`；前进 10 秒。

**期望**：无提示条；`location.reload()` 0 次。

### T7b · 首次连接中不刷新

**前置**：同 T3；初始状态 `connecting`，从未 `connected`。

**步骤**：`apply(ctx)`；前进 10 秒。

**期望**：无提示条；`location.reload()` 0 次。

### T7c · 首次 disconnected 不刷新

**前置**：同 T3；初始状态 `disconnected`，`navigator.onLine = true`，从未 `connected`。

**步骤**：`apply(ctx)`；前进 10 秒。

**期望**：无提示条；`location.reload()` 0 次。

### T7d · 首次离线显示提示、上线后不刷新

**前置**：同 T3；初始状态 `disconnected`，`navigator.onLine = false`，从未 `connected`。

**步骤**：`apply(ctx)`；前进 10 秒；恢复 `online`；再前进 10 秒。

**期望**：离线时显示「网络已断开，恢复后将自动重连」；上线后提示条移除；`location.reload()` 0 次。

### T7e · 初始 connected 但浏览器离线

**前置**：同 T3；初始状态 `connected`，`navigator.onLine = false`（初始快照来自本地缓存）。

**步骤**：`apply(ctx)`；前进 10 秒；恢复 `online`；再前进 10 秒。

**期望**：初始显示离线文案，不刷新；`online` 后提示条移除；始终 `location.reload()` 0 次。

### T8 · 刷新保留查询参数

**前置**：同 T3；假 `location.href = 'http://127.0.0.1:18080/?token=abc'`。

**步骤**：触发 T3 的自动刷新。

**期望**：调用的是 `location.reload()`；`location.href` 仍带 `?token=abc`，没有被改成裸 `/`。

### T9 · 本地真实连接断开后的客户端恢复（浏览器侧）

**前置**：
- 本地 v18 `LocalWeb` + DSH profile；headless Chrome 通过 CDP 驱动。
- 工作台已加载并显示主会话。

**步骤**：
1. 记录 DSH Host 子进程 PID。
2. 在浏览器打开工作台，确认已连接。
3. 杀掉 Host 子进程（本地测试进程）。
4. 观察浏览器提示条与自动刷新。

**期望**：
- 约 2 秒出现「连接已断开，正在尝试恢复…」。
- 约 5 秒前文案切为「正在重新进入工作台…」。
- 随后当前地址自动刷新一次（导航到同一 URL）。
- 因为 `LocalWeb` 没有 portal 的 `HostManager`，Host 被杀后整个测试实例退出，刷新会落到连接错误页；本用例只证明**浏览器侧**的提示与自动刷新。portal 的 Host 重启路径由 T9b 覆盖。

### T9b · 本地 portal：Host 停止后自动回到工作台

**前置**：
- 真实 portal（v18 jar）+ 本地 fake OIDC + 本地 PG + 真实 DSH Host；`http://localhost:8080`。
- 已通过 fake OIDC 登录，并进入工作台；Host 为 READY。

**步骤**：
1. 记录 DSH Host 子进程 PID。
2. 杀掉 Host 子进程。
3. 观察浏览器：提示条 → 自动刷新 → `/portal/starting` → 工作台。
4. 再等待 10 秒，确认没有连续刷新。

**期望**：
- 约 2 秒提示、约 4.2 秒切文案、约 5 秒自动刷新。
- 刷新后 `HostManager.ensureStarted` 重新拉起 Host，自动回到工作台。
- 没有连续刷新。

**备注**：页面保持连接时，WebSocket 消息会持续 `touch` Host，把空闲回收往后推；因此把 `MOSS_PORTAL_HOST_IDLE` 调到 5 秒也不会在页面开着时自动回收。要模拟 Host 退出，直接杀掉 Host 子进程；刚才的 60 秒冷却也会把再次刷新的时刻推到上次刷新后 60 秒。

### T9c · 预发：真实身份登录后的 Host 重启

> 本地 fake OIDC 只证明 Moss 侧协议与状态机；真实 Grand Theory 登录、`moss` 角色准入与生产 DSH `0.2.3-alpha.3` 仍需预发复核。

**前置**：
- v18 PR 分支已构建并部署到预发（或已合并后部署）。
- 浏览器已登录预发工作台。

**步骤**：
1. 在预发主机停止 Host 子进程（或重启 portal，使 Host 退出）。
2. 观察浏览器：提示条 → 5 秒后自动刷新。
3. 观察刷新后：`/portal/starting` → Host 就绪 → 工作台。
4. 再等待 10 秒，确认没有连续刷新。

**期望**：
- 不需要手动刷新；自动回到工作台主会话。
- 没有刷新循环；启动页在 Host 未就绪时正常显示。
- 浏览器控制台无未捕获异常。

**备注**：本用例不修改预发默认空闲值（仍为 8h）；只验证根入口的 Host 重启链路。

### T10 · 回归

**步骤**：
1. `mvn -B -f core/pom.xml verify`
2. `node --test web/test/*.test.mjs`
3. `python3 scripts/check_docs.py`

**期望**：
- Java 全绿；31 个 Postgres / Testcontainers 用例在无 Docker 本机为 skipped，记为未执行。
- Node 测试全绿，含 v17 既有用例。
- 文档链接检查退出 0。

## 4. 结果

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过 | `MossPortalPropertiesTest` 5 条 + `MossConfigTest`；见[本地证据](evidence/local-2026-12-11.md) |
| T2 | 通过 | 同上；`toMossConfig().idleTimeout()` 同源断言 |
| T3 | 通过 | `node --test`，73 pass；见[本地证据](evidence/local-2026-12-11.md) |
| T3b | 通过 | 同上 |
| T4 | 通过 | 同上 |
| T5 | 通过 | 同上 |
| T5b | 通过 | 同上 |
| T6 | 通过 | 同上 |
| T6b | 通过 | 同上 |
| T6c | 通过 | 同上 |
| T7 | 通过 | 同上 |
| T7b | 通过 | 同上 |
| T7c | 通过 | 同上 |
| T7d | 通过 | 同上 |
| T7e | 通过 | 同上 |
| T8 | 通过 | 同上 |
| T9 | 通过（浏览器侧） | 真实 Host 被杀后 2s 提示、4.29s 切文案、5.05s 刷新同一 URL；见[本地证据](evidence/local-2026-12-11.md) |
| T9b | 通过（本地 portal） | 5.06s 刷新到 `/portal/starting`，7.07s 自动回到工作台；见[本地证据](evidence/local-2026-12-11.md) |
| T9c | 未执行（预发） | — |
| T10 | 通过 | `mvn verify` 393 tests / 0 fail / 32 skipped；web 73 pass；文档检查通过 |

## 5. 不做

- 不测生产 Host 回收（生产默认 8 小时，不在本次走查窗口内）。
- 不测多标签页协调、草稿恢复、跨设备恢复（需求「不做」）。
- 不测 DSH 自身重连参数（未改）。
