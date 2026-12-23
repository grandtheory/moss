# v35 Android App 会话完成通知 · 技术设计

> 状态：已确认（2026-12-16 所有者确认；第 3/4 关锁定）。
>
> 关联：[v35 需求](prd.md)（第 1 关已锁定）、[v35 界面](interface.md)（第 2 关已锁定）、[ADR 0036](../../decisions/0036-android-completion-notifications.md)。
>
> 本文的接口形状是权威：实现按它写，改形状必须回写本文，不在代码里偷偷改。

## 架构

### 1.1 组件与边界

v35 不修改、不 fork 任何 `@deepseek-ai/*` DSH 包。能力按独立模块落在 Moss 自己的三层：

```text
DSH Host（moss-runtime-plugin.mjs）
  │  session/event: turn/end（子会话回传标记 payload.trigger=CHILD_REPORT）
  ▼
MossWebControl.workbenchEvents / deriveWorkerOutcome
  │  正常完成事件 → NotificationService.recordCompletion(...)
  ▼
NotificationService（application）
  ├─ NotificationStore（PG: JdbcNotificationStore / 内存: InMemoryNotificationStore）
  └─ NotificationDeliveryPort（Portal: PortalNotificationDelivery / CLI: NOOP）
        │  SSE 连接 + 在线/断线 + Web 前台抑制
        ▼
Portal
  ├─ NotificationApiController        /portal/notifications/api/**     （Moss 会话 cookie 鉴权）
  ├─ NotificationDeviceController     /portal/notifications/device/**  （设备 token Bearer 鉴权）
  ├─ PortalOpenController             /portal/open?session=...         （登录保留目标会话）
  ├─ MossSecurityConfig               permitAll / CSRF / Origin 规则
  ├─ MossAuthenticationSuccessHandler 登录后回到 ?moss_open_session=...
  └─ MossLogoutSuccessHandler         退出时解绑当前设备并清 cookie
        │
        ├─ 浏览器设置：web/src/moss-notifications-client（独立客户端模块）
        ├─ 会话打开：web/src/moss-workbench-client（?moss_open_session=）
        └─ Android 壳：deploy/android-twa/overlay/
              NotificationPairingActivity（intent:// → 权限/配对/系统设置/恢复服务）
              NotificationRelayService（前台服务 + SSE 长连接 + 系统通知）
```

- **同 JVM 事实**：`core/portal/.../host/DshHostLauncher.launch` 在 portal JVM 内创建 `MossWebControl`；`core/portal/.../config/MossRuntimeConfig.mossAssembly` 创建 `MossAssembly`。因此 `MossWebControl` 直接持有 `NotificationService`，`PortalNotificationDelivery` 作为 `NotificationDeliveryPort` 传给 `MossAssembly.open(config, delivery)`，无需额外进程/消息队列。
- **独立 `moss web`**（`core/harness/.../MossWeb.run`）：沿用 `MossAssembly.open(config)` 的存储选择——未配置数据库时用内存 `NotificationStore`，配置数据库时用 `JdbcNotificationStore`（需 V12）；投递始终是 `NotificationDeliveryPort.NOOP`，不提供手机推送；不影响 CLI/本地 Web 入口。
- **无新增密钥/环境变量**：沿用 `MOSS_PORTAL_BASE_URL` 与 `MOSS_PORTAL_ANDROID_PACKAGE_NAME`（`MossPortalProperties.baseUrl()` / `android().packageName()`）；配对码、设备 token 随机生成并只存哈希；不使用 VAPID/FCM/厂商密钥。`application.yml` 与部署 workflows 不新增配置项。

### 1.2 扩展点（真实文件/符号）

| 现有面 | 现有符号 | 本单元改动 |
|---|---|---|
| `web/src/moss-runtime-plugin.mjs` | `apply(ctx)`、`ctx.on('session/event', ...)`、`deliverTurnReport(...)` 中 `requestId = main-report-${session.id}-${turn}` | 识别 `main-report-*` 的 claim/pre-step；在 `TURN_ENDED` payload 加 `trigger: 'CHILD_REPORT'`；dispose 清理 |
| `core/harness/.../MossWebControl.java` | `workbenchEvents(HttpExchange)`、`deriveWorkerOutcome(...)`、现有构造函数重载 | 新增带 `NotificationService` 的完整构造；`workbenchEvents` 落库/派生后调用私有 `notifyTurnCompletion(...)`；失败只 warn 不影响事件接受 |
| `core/harness/.../MossAssembly.java` | `open(MossConfig)`、各 `*Service()` 访问器 | 新增加载 `NotificationStore`、`NotificationService`；新增 `open(MossConfig, NotificationDeliveryPort)` 重载与 `notificationService()`；原 `open(config)` 委托 `NOOP` |
| `core/portal/.../host/DshHostLauncher.java` | `launch(...)` | 构造 `MossWebControl` 时传 `assembly.notificationService()` |
| `core/portal/.../config/MossRuntimeConfig.java` | `mossAssembly(MossPortalProperties)` | 注入 `PortalNotificationDelivery` bean，调 `MossAssembly.open(config, delivery)` |
| `core/portal/.../security/MossSecurityConfig.java` | `mossPortalSecurityFilterChain(...)`、`isDshRequest(...)` | `/portal/notifications/device/**`、`/portal/open` permitAll；`/portal/notifications/**` 忽略 Spring CSRF，由控制器做同源/令牌校验；构造 logout handler 时传 `NotificationService` |
| `core/portal/.../security/MossAuthenticationSuccessHandler.java` | `onAuthenticationSuccess(...)`、`landing(...)` | 读/清 `MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN`，优先重定向 `/?moss_open_session=...` |
| `core/portal/.../security/MossLogoutSuccessHandler.java` | `onLogoutSuccess(...)` | 读取并解绑 `MOSS_NOTIFY_DEVICE` 对应设备；下发过期 cookie |
| `core/portal/.../security/MossSessionAttributes.java`、`MossLoginRedirects.java` | 会话属性常量、`beginLogin(...)` | 新增 `OPEN_SESSION_AFTER_LOGIN`；不改 `/` 与 `/portal` 白名单 |
| `core/portal/.../web/ProxyController.java` | `originAllowed(HttpServletRequest)`、`proxy(...)` | 页面代理失败跳 `/error?from=proxy` 时保留校验过的 `moss_open_session`；通知 API 在 `NotificationHttp.requireOrigin` 按同一规则独立做同源判断（`POST/DELETE` 必须 `Origin == baseUrl`） |
| `core/portal/.../web/WorkbenchForwardController.java` | `isMossPath(String)` | 无需改：`/portal` 前缀已保留 |
| `core/portal/.../web/PortalController.java`、`templates/portal/{starting,entry,error}.html` | `root`、`enter`、`starting.html` | Host 冷启动/入口/错误页保留 `moss_open_session` 查询参数 |
| `core/portal/.../security/MossAuthenticationEntryPoint.java`、`MossLoginRedirects.java`、`MossAuthenticationFailureHandler.java` | `wantsJson`、`commence`、`beginLogin`、`onAuthenticationFailure` | 通知 API JSON 401；登录启动时捕获合法的 `moss_open_session` 查询参数；终态失败清理 `OPEN_SESSION_AFTER_LOGIN` |
| `core/harness/.../MossWeb.java`、`core/portal/.../host/DshHostLauncher.java` | `run`、`launch` | 把 `assembly.notificationService()` 传给 `MossWebControl` |
| `web/src/moss-workbench-client/client.js` | `apply(ctx)`、`actions.openMain`、`actions.openSession`、`actions.notify`、`initialNavDone` 效果 | 新增 `?moss_open_session=` 首次加载跳转（与默认主会话导航互斥；不可用回退主会话并提示） |
| `web/src/install-profile.mjs`、`web/src/cordis.patch.yml` | 插件复制列表、`moss-workbench-client` 之后 | 登记新的独立客户端包 `moss-notifications-client` |
| `deploy/android-twa/build.sh`、`README.md`、`twa-manifest.template.json`、`twa-manifest.staging.template.json` | 现有构建/初始化说明 | 构建前执行 overlay 注入；说明原生壳与通知权限；`enableNotifications` 保持 `false`（不走 Chrome Web Push/Delegation）；预发模板固定红色壳与预发域名 |

新增文件（实现时创建）：

- `core/domain/.../NotificationDevice.java`、`NotificationPairing.java`、`NotificationEvent.java`、`NotificationDelivery.java`、`NotificationPairingStatus.java`、`NotificationEventKind.java`、`NotificationTargetType.java`、`NotificationDeliveryState.java`、`NotificationDeviceStatus.java`
- `core/application/.../NotificationService.java`、`NotificationMessage.java`、`NotificationException.java`、`port/NotificationStore.java`、`port/NotificationDeliveryPort.java`
- `core/adapters/postgres/.../JdbcNotificationStore.java`、`db/migration/V12__android_notifications.sql`
- `core/harness/.../memory/InMemoryNotificationStore.java`
- `core/portal/.../web/NotificationApiController.java`、`NotificationDeviceController.java`、`PortalOpenController.java`、`NotificationExceptionHandler.java`、`NotificationHttp.java`、`PortalNotificationDelivery.java`
- `web/src/moss-notifications-client/{package.json,index.mjs,client.js}`
- `deploy/android-twa/apply-overlay.py`、`deploy/android-twa/overlay/**`

### 1.3 关键数据流

#### 1.3.1 完成事件产生与投递

1. `moss-runtime-plugin.mjs` 在 `session/event` 的 `turn/end` 后向 `POST /moss/web/events` 上报 `TURN_ENDED`（`payload.lastAssistantMessage` 等）；主会话被 `deliverTurnReport` 的 `main-report-*` requestId 唤醒的轮次，其 `TURN_ENDED` payload 额外带 `trigger: 'CHILD_REPORT'`。
2. `MossWebControl.workbenchEvents` 正常 `events.append(...)`、`deriveWorkerOutcome(...)`（WORKER 正常完成且有摘要时写 ResultPack）之后调用 `notifyTurnCompletion(who, sessionId, eventId, payload)`：
   - 仅 `TURN_ENDED`；仅 `reason.kind` 为空/`completed`（与 `deriveWorkerOutcome` 相同判据）；
   - `payload.trigger == "CHILD_REPORT"` 跳过；
   - 等待输入/审批不通知：该会话存在 OPEN `Attention`，或 `result_submit` 在本轮提交了非空 `openQuestions`（`MossWebControl` 按会话记录并在下一次 `TURN_ENDED` 消费；主会话回退看最新 `ResultPack.openQuestions`）时跳过；下一轮省略/清空 `openQuestions` 后恢复通知；
   - `sessions.find(sessionId)`：`SessionRole.MAIN` → `MAIN_COMPLETED`；`SessionRole.WORKER` 且 `taskId != null` → `PROJECT_COMPLETED`（任务已归档则跳过，按用户隐藏语义）；其他/不存在跳过；
   - `label = session.subagentLabel() == null || blank ? session.sessionId() : session.subagentLabel()`（与 `MossWebControl` 现有 `label` 派生一致）；项目名用 `Task.title()`；
   - 摘要归属：`MossWebControl` 只把 `lastAssistantMessage` 作为 `lastAssistantMessage` 参数传入；`NotificationService.recordCompletion` 负责最终摘要解析：`PROJECT_COMPLETED` 优先 `ResultPackService.findBySession(sessionId).map(ResultPack::summary)`，否则用传入消息；`MAIN_COMPLETED` 用传入消息；空则归一化为 `本轮已完成。`，折叠空白并截断到 120 个 Unicode code point，超出追加 `…`（省略号不计入 120）；
   - 调用 `NotificationService.recordCompletion(...)`；任何异常捕获 `log.warn`，不影响事件已接受。
3. `NotificationService.recordCompletion`：
   - `sourceKey = eventId`（同 Principal 唯一，幂等）；`store.createEvent(event, deliveries)` 在一个事务/原子操作里写事件 + 目标设备投递行，重复 sourceKey 直接返回；
   - 目标设备 = 事件发生时刻该 Principal 所有未解绑设备；对每个设备：
     - `deliveryPort.isWebForeground(deviceId)` 为真 → `SKIPPED`（reason `FOREGROUND`），不进入待发送；
     - 否则 `PENDING`；
   - 对 `PENDING` 设备调用 `deliveryPort.deliver(deviceId, message)`：在线则发送并 `markSent`；离线保持 `PENDING`，重连补发；
   - 清理超过 24 小时的旧事件（级联删除投递行）与过期配对记录。
4. 通知事件内容严格按 [界面 §2.2/§5](interface.md)：主会话标题 `主会话已完成`；项目会话标题 `《{项目}》/《{会话}》已完成`；正文最多 120 code point；目标 `targetType` + `sessionId` + `taskId`。

#### 1.3.2 设备配对与开启（Web → 原生壳 → Portal）

1. 设置页独立加载本机状态与设备列表：`GET /portal/notifications/api/state` 得到 `supported`、`localDevice`（按 `MOSS_NOTIFY_DEVICE` cookie 匹配）、`actions`（另含 `devices` 兼容字段，客户端设备区只读 `/devices`）；`GET /portal/notifications/api/devices` 得到 `devices`（设备区失败只显示 `无法读取设备，请重试。`，不影响本机卡片）。只有 standalone 显示模式且 `supported=true` 时才预生成一次配对（`POST /portal/notifications/api/pairings`），并把配对响应（`pairingId/code/expiresAt/intentUri`）存到本浏览器 `localStorage` 的 `moss-notifications-pairing-claim` 作为配对 claim；为 `开启本机通知` 渲染 `<a href="{intentUri}">`（保留用户手势）；页面可见且空闲时（配对/关闭/解绑/测试等操作进行中跳过）每 3s 静默刷新两接口。
2. 用户点击 → Chrome 处理显式包名 `intent://notifications/pair?code=...#Intent;scheme=mossnotify;package=<pkg>;end` → 启动 `NotificationPairingActivity`。
3. 原生 Activity：
   - Android 13+ 请求 `POST_NOTIFICATIONS`；拒绝则 `POST /portal/notifications/device/pair-denied` `{code, reason:"permission-denied"}` 并把代码记为待重试，结束；Web 轮询显示 `权限未授权`。
   - 允许则 `POST /portal/notifications/device/pair` `{code, deviceName}`（HTTPS）；成功后把 `deviceId`/`deviceToken` 用 Android Keystore AES/GCM 加密存 SharedPreferences；启动 `NotificationRelayService`；结束返回 TWA。
   - 用户之后点 `重新授权`/`打开系统设置`：Activity 获得权限后若存有待重试 code 则重新配对（服务端允许 `DENIED` 且未过期的配对再次 `PAIRED`），否则用已存 token 启动服务；若已存 token 但权限不可用（含 Activity resume 或 `/resume`），上报 `POST /device/status {notificationsEnabled:false}`。重新授权/打开系统设置只拉起 intent，不启动配对轮询或 60s 超时；返回后由可见性刷新与 3s 周期状态同步更新。
4. 首次开启在点击后每 1s 轮询 `GET /portal/notifications/api/pairings/{pairingId}`（最多 60s 或直到状态离开 `PENDING`），请求带 `X-Moss-Pairing-Code: <配对码>`（服务端校验 SHA-256 与归属，缺失/不匹配返回 403 `E_FORBIDDEN`）：
   - `PAIRED` → 仅当 claim 校验通过且 device 存在时服务端在响应上写 `MOSS_NOTIFY_DEVICE` cookie（HttpOnly、Secure 按 https、SameSite=Lax、Path=`/`、365 天）并返回 `device`；前端清除本浏览器 claim，同时刷新 `state` 与 `/devices` 进入 `已开启`/`重新连接中…`。
   - `DENIED` → `权限未授权`，保留 claim；`EXPIRED`/超时/失败 → 清除 claim、恢复 `未开启` + `开启失败，请重试。`，预取新配对。
   - 刷新/重载或重新授权/系统设置返回后，若 `/state` 显示 `localDevice=null` 且本浏览器存在 claim，客户端带 `X-Moss-Pairing-Code` 查询该 claim 的 `GET /pairings/{pairingId}`：`PENDING`/`DENIED` 恢复对应状态（`DENIED` 显示 `权限未授权`），`PAIRED` 且 device 存在时由响应领取 `Set-Cookie` 并重读 `state`，`EXPIRED`/404/403 清除 claim。没有 claim 的浏览器不会领取其他设备的 cookie，也不会显示其他设备的 `DENIED` 状态；各浏览器只预生成并跟踪自己的配对。sync 轮询仅在 `PAIRED`（含无 device 的失效配对）、`EXPIRED`、404/403 时清除 claim；成功领取 cookie（`/state` 出现 `localDevice`）、配对成功、关闭/解绑本机时也会清除 claim；`failEnable` 清除旧 claim 后新建配对。临时网络/5xx 错误保留 claim 并在后续 3s 刷新中重试，不覆盖现有 claim 生成新配对。
5. 服务端 `POST /device/pair` 校验 `code` 的 SHA-256、`PENDING` 或 `DENIED` 且未过期；生成 `deviceId` 与高熵 token（32 bytes Base64URL），仅存 `token_hash`，配对原子更新为 `PAIRED` 并返回明文 token 一次。

#### 1.3.3 长连接、补发、确认与设备状态

1. `NotificationRelayService` 前台服务启动后：
   - 检查 `NotificationManager.areNotificationsEnabled()`；不可用则 `POST /device/status {notificationsEnabled:false}` 并停服务；
   - 创建常驻通知（渠道 `后台通知`）并 `startForeground`，type `specialUse`；
   - 在独立线程用 `HttpURLConnection` 打开 `GET /portal/notifications/device/stream`，携带 `Authorization: Bearer <token>`、`Accept: text/event-stream`、`X-Moss-Notifications-Enabled: 1`；读超时 35s（服务端 15s 心跳）；先 `POST /device/status {notificationsEnabled:true}`（或在连接成功时由 controller 记录）。
2. `NotificationDeviceController.stream`：
   - 解析 Bearer token → 设备；无效返回 401 JSON `{"error":"E_DEVICE_UNAUTHORIZED"}`；
   - header `X-Moss-Notifications-Enabled` 必须为 `1`（否则 403 `E_NOTIFICATIONS_DISABLED`）；
   - `notificationService.deviceConnected(deviceId)` 更新 `lastSeenAt`、清 `lastDisconnectedAt`、置 `notificationsEnabled=true`；
   - `PortalNotificationDelivery.attach(deviceId, emitter, pendingSupplier, sentSink, onDisconnected)` 在同一把每设备锁下：注册连接、查询该设备所有 `PENDING`/`SENT` 且 24h 内的事件（按 `created_at,event_id`）、发送、调用 `sentSink` 持久化 `SENT`，再释放锁使实时投递可进入同一把锁发送；`deliver(deviceId,msg)` 也在该锁下发送，避免重连快照与并发完成事件丢失或乱序；
   - 心跳由 `PortalNotificationDelivery` 的 `@Scheduled(fixedDelay=15s)` 对所有连接发注释 `:ping\n\n`；发出失败即 detach；
   - `SseEmitter` completion/timeout/error → 若仍是当前连接则 detach，并调用 `notificationService.deviceDisconnected(deviceId)` 写 `lastDisconnectedAt`。
3. 原生收到 `event:notification`：
   - `eventId` 在本地 SharedPreferences 已见集合（上限 200，FIFO）中则跳过弹通知但仍 ACK；
   - 否则用渠道 `会话完成`（IMPORTANCE_HIGH、默认提示音/振动、锁屏公开）发系统通知，`PendingIntent` 打开目标 URL（见 §3.4），把 `eventId` 写入已见集合，再 `POST /portal/notifications/device/ack {eventIds:[eventId]}`。
   - 断线/网络异常：关闭连接，指数退避（1s,2s,4s,8s,16s,30s + jitter）重连；仅 Token 401 时清本地 token 并停服务；持续权限被关时（每次连接前/收到事件检查 `areNotificationsEnabled()`，并有 30s 周期检查）`POST /device/status {notificationsEnabled:false}` 并停服务。
4. 设备状态映射（`NotificationService` 派生，供 state API）：
   - `notificationsEnabled == false` → `PERMISSION_DENIED`（界面 `权限未授权`）
   - `deliveryPort.isConnected(deviceId)` → `CONNECTED`（界面 `已开启`）
   - 不在线且以下最近时间在 2 分钟内：`lastDisconnectedAt`，否则 `lastSeenAt`，否则 `createdAt`（兼容刚配对尚未连上）→ `RECONNECTING`（界面 `重新连接中…`）
   - 否则 `OFFLINE`（界面 `未连接`）
5. 24h 保留：`NotificationStore` 只查询 `created_at >= now - 24h` 的事件；`NotificationService` 在写事件/取待发送/连接时调用 `prune(now)`；超过 24h 未 ACK 的事件丢弃。

#### 1.3.4 Web 前台抑制

- 仅当 Web 处于独立显示模式（`matchMedia('(display-mode: standalone)').matches === true`）时，`moss-notifications-client` 启动 presence 上报：
  - 首次确认 `localDevice` 存在后开始；每 5s 在可见时 `POST /portal/notifications/api/presence {visible:true}`（`credentials: 'same-origin'`）；
  - `visibilitychange`/`pagehide` 立即用 `keepalive` 上报当前可见性；`hidden` 后停止定时器直到重新 `visible`。
- 服务端 `PortalNotificationDelivery.markWebPresent(deviceId, visible)` 用当前时间戳存内存（每设备一条）；`isWebForeground(deviceId)` 仅当 `visible && now - at <= 15s` 为真；超过 15s 自动失效（防丢隐藏 beacon 长期误抑制）。
- `NotificationService.recordCompletion` 只对**完成事件**应用前台抑制（`SKIPPED`，不创建待投递）；**测试通知**不受抑制（用户主动点击测试必须弹出）。
- 非 standalone 浏览器 tab 不上报；同一账号多设备时仅对应 cookie 设备会被抑制。

#### 1.3.5 点击通知与目标会话

1. 服务端事件 `target.sessionId`（主会话或项目会话；无会话时为空）；原生通知 `PendingIntent` 为 `Intent(ACTION_VIEW, url).setPackage(pkg)`，`url = baseUrl + "portal/open?session=" + encode(sessionId)`（无 session 时 `baseUrl`）。
2. `PortalOpenController`（`GET /portal/open`，permitAll）校验 `session` 为 `[A-Za-z0-9_-]{1,128}`：
   - 已登录：302 到 `/?moss_open_session=<encoded>`；
   - 未登录：把 `session` 写入 `MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN`，调用 `MossLoginRedirects.beginLogin(request, response)`（保留静默探测与失败回退普通登录）；此外 `beginLogin` 会在属性为空时校验并保存请求参数 `moss_open_session`，覆盖 Host 启动中会话过期（`starting.html` 的 401 回根）等入口；`MossAuthenticationSuccessHandler.onAuthenticationSuccess` 成功时优先重定向该目标并清除属性；最终登录失败跳 `/error` 时也把校验过的目标附带在查询参数里，错误页 `重试登录` 链路继续携带它。
3. 工作台页面加载后，`moss-workbench-client/client.js` 的深链逻辑读取 `moss_open_session`：
   - 等 `sessions.phase === 'ready'` 与工作台快照加载完成（与 `initialNavDone` 互斥，不先执行默认回主会话）；
   - `id === snapshot.mainSessionId` → `actions.openMain()`；`sessions.byId[id]` 存在、不在 `archivedSessionIds`、且属于 `current.tasks` 中未归档任务 → `actions.openSession(id)`；
   - 找不到/DSH 归档/Moss 项目已归档/无归属任务 → `actions.openMain()`（以实时快照判断可用）并 `actions.notify?.('目标会话不可用，已打开主会话。')`；若任务列表/目标任务详情暂时读取失败，先保留待打开目标继续等待（不提前清除 URL/参数），错误恢复后重试，最多到 15s 超时再回退并提示；
   - 成功调用 `actions.openSession`/`actions.openMain` 复用其现有逻辑（含 `seenDone` 打开即已看、展开项目、选中面板），不新增未读状态；
   - 用 `history.replaceState` 删除查询参数，防止刷新重复跳转；15s 未就绪则清理并回退提示。

#### 1.3.6 退出登录与解绑

- `DELETE /portal/notifications/api/devices/{deviceId}` 或设备行解绑：校验归属 → 删除设备（投递行级联）→ `deliveryPort.close(deviceId)`（SSE 立即关闭）→ 如匹配 cookie 则清 cookie；原生重连获 401 后清 token 并停止前台服务。
- 退出登录：`MossLogoutSuccessHandler` 读取 `MOSS_NOTIFY_DEVICE` cookie（`Path=/` 确保 `/logout` 能收到），调用 `NotificationService.unbind(tenantId, principalId, deviceId)`（仅当设备属于该 principal），并在已认证登出时始终下发清除 cookie；其他设备不受影响。
- 当前账号切换或旧账号事件：旧设备已删除，事件按 principal 隔离，不会投递给新账号。

### 1.4 Android TWA 原生 overlay 与构建

- Bubblewrap 生成工程仍在 `deploy/android-twa/build/<target>/`（不进 git）；新增 overlay 源文件在 `deploy/android-twa/overlay/`，由 `deploy/android-twa/apply-overlay.py` 在 `build.sh` 执行 `npx @bubblewrap/cli build` 前注入：
  1. 复制 `overlay/java/cn/grandtheory/moss/notifications/*.java` 到生成工程 `app/src/main/java/cn/grandtheory/moss/notifications/`；
  2. 复制 `overlay/res/drawable/ic_moss_notification.xml` 等资源；
  3. 按 `twa-manifest.json` 的 `host` 生成 `res/values/moss_notification_config.xml`：`moss_notify_base_url = https://<host>/`；target packageId 与 `build.sh` 一致由 `build.sh` 在调用脚本前校验（脚本只要求 `packageId` 非空）；
  4. 解析 `app/src/main/AndroidManifest.xml`：添加权限 `POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`、`WAKE_LOCK`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE`，确保 `INTERNET`；设置 `<application android:name="cn.grandtheory.moss.notifications.MossNotificationApplication">`（接收 Bubblewrap 默认 `Application` / `<packageId>.Application` 并替换；若已有其它自定义 application name 则失败，不静默覆盖；自定义 `Application.java` 不受支持）；添加 `NotificationRelayService`（`exported=false`、`foregroundServiceType="specialUse"`、`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`、`stopWithTask=false`）与 `NotificationPairingActivity`（`exported=true`，scheme `mossnotify` host `notifications`，透明无标题主题、`excludeFromRecents=true`）。
  - 脚本幂等（重复运行不重复添加）；对 manifest 锚点缺失/冲突 fail loudly。`build.sh` 中 manifest 校验后调用该脚本；`README.md` 更新通知说明与重建步骤。`twa-manifest.template.json` 的 `enableNotifications` 保持 `false`（不使用 Chrome Web Push/Notification Delegation）。
  - 预发壳与线上区分：预发 `twa-manifest.json` 使用红色主题/启动/导航色 `#b3261e` 与红色图标 `/icons/icon-512-staging.png`（Portal 公开静态路由 `<host>/icons/icon-512-staging.png`）；`build.sh` 按 target 校验配色与图标，生产维持 `#f3f5f1` 与 `/icons/icon-512.png`。
  - 后台可靠性：`NotificationRelayService` 在前台服务存活期间持有 `PARTIAL_WAKE_LOCK` 与 `WifiLock`（API 29+ 低延迟模式），注册 `ConnectivityManager.NetworkCallback` 在网络可用/丢失时关闭当前 SSE 并立即重连；`SseStreamClient` 读超时 35s（服务端 15s 心跳）；客户端先展示通知再标记已见并 ACK，展示异常时保持未确认等待重连补发。Manifest 增加 `WAKE_LOCK`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE` 权限与 Service `stopWithTask=false`。OEM 白名单仍是保活前置：vivo / iQOO 须在「设置 → 电池 → 后台耗电管理 → Moss → 允许后台耗电」（默认「智能控制」会在切后台数秒后冻结进程），并在系统通知设置开启「熄屏通知 / 锁屏通知 / 悬浮通知」及声音/振动（否则系统只静默展示，不顶部弹出）；2026-12-23 真机验证记录见 test-plan T4 与证据文件。
- 原生类：
  - `MossNotificationApplication`：创建通知渠道；注册 `ActivityLifecycleCallbacks`，任意 Activity resume 时若已存 token 且通知权限可用则确保前台服务运行；已存 token 但权限不可用则后台 `POST /device/status {notificationsEnabled:false}`。
  - `NotificationPairingActivity`：解析 `mossnotify://notifications/...` 路径：
    - `/pair?code=`：请求通知权限（Android 13+）→ 允许后配对；拒绝调用 pair-denied 并保存待重试 code。
    - `/permission`：请求权限；授予后若有待重试 code 则配对，否则若有已存 token 则启动服务；拒绝且有 token 时 `POST /device/status false`。
    - `/settings`：API 26+ 用 `Settings.ACTION_APP_NOTIFICATION_SETTINGS`（`EXTRA_APP_PACKAGE`），API 24–25 回退 `Settings.ACTION_APPLICATION_DETAILS_SETTINGS`；返回 `onResume` 检查权限并恢复服务/待配对。
    - `/resume`：已存 token 且权限可用则启动/确保前台服务；权限不可用则上报 `notificationsEnabled:false`。
    - 所有网络请求只发往 `moss_notify_base_url`（仅 https）；不把 token/代码写日志。
  - `NotificationRelayService`：前台服务（`START_STICKY`）；常驻通知用渠道 `后台通知`（IMPORTANCE_LOW、无声、无振动、`VISIBILITY_SECRET`、不可清除）；完成通知用渠道 `会话完成`（IMPORTANCE_HIGH、默认声音/振动、`VISIBILITY_PUBLIC`、顶部弹出）；渠道不写额外 description 文案；SSE 客户端 + 退避重连 + 去重集合 + ACK + 权限检查；`onDestroy` 持锁停线程关连接，`SseStreamClient.connect` 在赋值连接前后检查 closed；`openUrl` 用 API 24 可用的 `Uri.encode`。
  - `NotificationStorage`：`SharedPreferences("moss_notifications")`；device token/pending pairing code 用 Android Keystore AES/GCM 加密（别名 `moss_notify_key`）；已见 eventId 数组（≤200）FIFO；提供清除方法。
  - `NotificationApiClient`：`HttpURLConnection` HTTPS JSON helper；`SseStreamClient`：逐行解析 SSE；`NotificationTargets`：生成 `/portal/open?session=` 或根 URL、构造 `PendingIntent`。
- 构建/安装边界：同一包名、同一签名可覆盖安装旧版；`minSdk 24` 保持；Android 14+ 用 `specialUse`（避免 Android 15 `dataSync` 6 小时限制）；无需新增 Gradle 依赖（仅 Android framework + 已有 BrowserHelper/AndroidX 基础环境；Java 8 语法兼容）。
- 已知真机验证项见开放问题 Q1–Q5。

## 数据模型

### 2.1 领域记录与端口

- `NotificationDevice`：`deviceId, tenantId, principalId, name, tokenHash, notificationsEnabled, lastSeenAt, lastDisconnectedAt, createdAt`
- `NotificationPairing`：`pairingId, tenantId, principalId, codeHash, status(PENDING|PAIRED|DENIED|EXPIRED), deviceId, createdAt, expiresAt, completedAt`
- `NotificationEvent`：`eventId, tenantId, principalId, sourceKey, kind(MAIN_COMPLETED|PROJECT_COMPLETED|TEST), title, body, targetType(MAIN|PROJECT), sessionId, taskId, createdAt`
- `NotificationDelivery`：`eventId, deviceId, state(PENDING|SENT|ACKED|SKIPPED), reason, createdAt, sentAt, ackedAt`
- 端口 `NotificationStore`（application/port）：配对增查改（`savePairing` 仅在该 pairing 尚未 `PAIRED` 时覆盖）；设备保存/查找（按 id、按 tokenHash）/按 Principal 列出/删除；`PairOutcome pairDevice(device, pairing, now)` 原子消费 `PENDING`/`DENIED` 且未过期的配对并创建设备，返回 `PAIRED|NOT_PENDING|EXPIRED`；`findLatestPairing(tenantId, principalId)` 仅作内部/契约查询（设置页恢复态改用浏览器 claim）；`createEvent(event, deliveries)` 原子幂等；`pendingForDevice(deviceId, notBefore)` 返回未 ACK 的 `NotificationMessage` 列表；`markSent`、`markAcked`、`markSkipped`、`prune(eventCutoff, pairingCutoff)`。PG 实现用 `JdbcConnections.inTransaction`；内存实现与 PG 共用契约测试。
- 端口 `NotificationDeliveryPort`（application/port）：
  ```java
  public interface NotificationDeliveryPort {
      boolean deliver(String deviceId, NotificationMessage message);
      boolean isConnected(String deviceId);
      boolean isWebForeground(String deviceId);
      void close(String deviceId);
      NotificationDeliveryPort NOOP = ...;
  }
  ```
- `NotificationService`（application）依赖 `NotificationStore`、`ResultPackService`、`NotificationDeliveryPort`、`Clock`、`IdGenerator`；常量：配对 TTL 5 分钟、事件保留 24 小时、重连宽限 2 分钟、摘要上限 120 code point、配对/事件清理；对 token/code 明文不落库不记日志。

### 2.2 Flyway `V12__android_notifications.sql`

```sql
CREATE TABLE notification_pairings (
    pairing_id   TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    code_hash    TEXT NOT NULL UNIQUE CHECK (length(code_hash) = 64),
    status       TEXT NOT NULL CHECK (status IN ('PENDING', 'PAIRED', 'DENIED', 'EXPIRED')),
    device_id    TEXT,
    created_at   TIMESTAMPTZ NOT NULL,
    expires_at   TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ
);
CREATE INDEX notification_pairings_principal_idx
    ON notification_pairings (tenant_id, principal_id, created_at DESC);

CREATE TABLE notification_devices (
    device_id              TEXT PRIMARY KEY,
    tenant_id              TEXT NOT NULL,
    principal_id           TEXT NOT NULL,
    name                   TEXT NOT NULL CHECK (name <> ''),
    token_hash             TEXT NOT NULL UNIQUE CHECK (length(token_hash) = 64),
    notifications_enabled  BOOLEAN NOT NULL DEFAULT TRUE,
    last_seen_at           TIMESTAMPTZ,
    last_disconnected_at   TIMESTAMPTZ,
    created_at             TIMESTAMPTZ NOT NULL
);
CREATE INDEX notification_devices_principal_idx
    ON notification_devices (tenant_id, principal_id, created_at);

CREATE TABLE notification_events (
    event_id     TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    source_key   TEXT NOT NULL CHECK (source_key <> ''),
    kind         TEXT NOT NULL CHECK (kind IN ('MAIN_COMPLETED', 'PROJECT_COMPLETED', 'TEST')),
    title        TEXT NOT NULL CHECK (title <> ''),
    body         TEXT NOT NULL CHECK (body <> ''),
    target_type  TEXT NOT NULL CHECK (target_type IN ('MAIN', 'PROJECT')),
    session_id   TEXT,
    task_id      TEXT,
    created_at   TIMESTAMPTZ NOT NULL,
    UNIQUE (tenant_id, principal_id, source_key)
);
CREATE INDEX notification_events_created_idx ON notification_events (created_at);

CREATE TABLE notification_deliveries (
    event_id   TEXT NOT NULL REFERENCES notification_events (event_id) ON DELETE CASCADE,
    device_id  TEXT NOT NULL REFERENCES notification_devices (device_id) ON DELETE CASCADE,
    state      TEXT NOT NULL CHECK (state IN ('PENDING', 'SENT', 'ACKED', 'SKIPPED')),
    reason     TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    sent_at    TIMESTAMPTZ,
    acked_at   TIMESTAMPTZ,
    PRIMARY KEY (event_id, device_id)
);
CREATE INDEX notification_deliveries_device_idx
    ON notification_deliveries (device_id, state, event_id);
```

- 设备删除级联删除投递行；`notification_events` 按 24h 清理（应用层 `prune`）；`notification_pairings` 过期后保留到清理阈值（默认 24h）。
- 幂等：`createEvent` 冲突 `(tenant_id, principal_id, source_key)` 时不插入新投递；`markSent` 只从 `PENDING` 迁移；`markAcked` 接受 `PENDING|SENT`；`SKIPPED` 不参与待发送也不响应 ack。
- `NotificationMessage`（端口/SSE 共用）：`{eventId, kind, title, body, target:{type,sessionId,taskId}}`，JSON 字段名即接口形状。

## 接口

### 3.1 Web 设置 API（Moss 会话 cookie + 同源 Origin 校验）

所有 `/portal/notifications/api/**` 需要已登录 Moss 会话（Spring Security `/portal/**` authenticated）；非安全方法（POST/DELETE）缺少同源 `Origin == baseUrl` 时返回 403 `E_ORIGIN_DENIED`（`NotificationHttp.requireOrigin` 按 `ProxyController.originAllowed` 同一规则实现）。错误体统一 `{"error":"E_..."}`。

| 方法与路径 | 入参 | 成功响应 | 主要错误 |
|---|---|---|---|
| `GET /portal/notifications/api/state` | — | `200 {"supported":true\|false, "localDevice": DeviceView\|null, "devices":[DeviceView...], "actions":{"requestPermission":uri,"openSystemSettings":uri,"resumeService":uri}}`；packageName 未配置时 `supported=false` 且 `actions={}`，仍返回可读设备 | 未登录 401 |
| `GET /portal/notifications/api/devices` | — | `200 {"devices":[DeviceView...]}`（设备区独立加载/重试） | 未登录 401 |
| `POST /portal/notifications/api/pairings` | 空 body | `200 {"pairingId":"pr_...","code":"...","expiresAt":"ISO","intentUri":"intent://notifications/pair?code=...#Intent;scheme=mossnotify;package=<pkg>;end"}` | `E_NOTIFICATIONS_UNSUPPORTED` 503（packageName 未配置）、`E_BAD_ARGS` |
| `GET /portal/notifications/api/pairings/{pairingId}` | 头 `X-Moss-Pairing-Code: <创建配对时的明文 code>` | `200 {"pairingId":"...","status":"PENDING\|PAIRED\|DENIED\|EXPIRED","deviceId":null\|"dev_...","device":DeviceView\|null,"expiresAt":"ISO"}`；claim 校验通过且 `PAIRED` 时 `Set-Cookie: MOSS_NOTIFY_DEVICE=<deviceId>` | `E_PAIRING_NOT_FOUND` 404、`E_FORBIDDEN` 403（非归属或 claim 缺失/不匹配） |
| `DELETE /portal/notifications/api/devices/{deviceId}` | — | `200 {"unbound":true}`；匹配本地设备时清 cookie 并关闭 SSE | `E_DEVICE_NOT_FOUND` 404（含跨 Principal） |
| `POST /portal/notifications/api/devices/{deviceId}/test` | 空 body | `202 {"accepted":true}`（创建 TEST 事件并在线投递） | `E_DEVICE_NOT_FOUND` 404、`E_DEVICE_OFFLINE` 409 |
| `POST /portal/notifications/api/presence` | `{"visible":boolean}` | `204`（无 cookie/无效设备时 no-op） | `E_ORIGIN_DENIED` 403 |

`DeviceView`：`{"deviceId","name","status":"CONNECTED|RECONNECTING|OFFLINE|PERMISSION_DENIED","lastSeenAt":string|null,"lastDisconnectedAt":string|null,"createdAt":string}`。

`MOSS_NOTIFY_DEVICE` cookie：`HttpOnly; Secure`（baseUrl 为 https 时）`; SameSite=Lax; Path=/; Max-Age=31536000`（`Path=/` 让 `/logout` 能读取并解绑/清除）。

### 3.2 设备 API（Bearer token，无浏览器 cookie，CSRF 不适用）

`/portal/notifications/device/**` 在 `MossSecurityConfig` permitAll；控制器自行解析 `Authorization: Bearer <token>`，只比较 token 的 SHA-256 哈希；无效/缺失/已解绑返回 `401 {"error":"E_DEVICE_UNAUTHORIZED"}`。不处理浏览器 Origin；不写任何 token 日志。

| 方法与路径 | 入参 | 成功响应 | 主要错误 |
|---|---|---|---|
| `POST /portal/notifications/device/pair` | `{"code":"...","deviceName":"Android 手机"}` | `200 {"deviceId":"dev_...","deviceToken":"..."}`（token 仅此一次返回） | `E_PAIRING_NOT_FOUND` 404、`E_PAIRING_NOT_PENDING` 409、`E_PAIRING_EXPIRED` 410、`E_BAD_ARGS` 400 |
| `POST /portal/notifications/device/pair-denied` | `{"code":"...","reason":"permission-denied"}` | `200 {"denied":true}`（幂等；不撤销 code，允许过期前重试 pair） | `E_PAIRING_NOT_FOUND` 404 |
| `POST /portal/notifications/device/status` | `{"notificationsEnabled":boolean}` | `200 {"notificationsEnabled":boolean}`；false 时服务端关闭该设备 SSE | 401 |
| `POST /portal/notifications/device/ack` | `{"eventIds":["..."]}`（1–50） | `200 {"acked":number}` | 401、`E_BAD_ARGS` 400 |
| `GET /portal/notifications/device/stream` | 头 `Authorization: Bearer ...`、`Accept: text/event-stream`、`X-Moss-Notifications-Enabled: 1` | `200 text/event-stream`；连接后先补发未 ACK 事件再实时推送 | 401、403 `E_NOTIFICATIONS_DISABLED` |

SSE 帧格式（`data` 单行 JSON）：

```text
:connected

event:notification
id:ntf_<uuid>
data:{"eventId":"ntf_<uuid>","kind":"PROJECT_COMPLETED","title":"《本地服务验证》/《本地验证会话》已完成","body":"结论：LOCAL_V34_OK。…","target":{"type":"PROJECT","sessionId":"42cdf6b8-...","taskId":"t_c0187fdb7451"}}

:ping
```

响应头：`Content-Type: text/event-stream;charset=UTF-8`、`Cache-Control: no-cache`、`X-Accel-Buffering: no`（反向代理关闭缓冲）。重连补发范围为 `created_at >= now-24h` 且状态 `PENDING|SENT` 的投递；发送后 `SENT`，客户端 ACK 后 `ACKED`；客户端按 `eventId` 去重。

配对交换状态转换：`PENDING`（或上次被拒的 `DENIED`）且 `now < expiresAt` → `PAIRED`；`PENDING`/`DENIED` 在 `expiresAt` 后、且配对记录仍在保留期内（清理阈值 24h）时，读取/交换记为 `EXPIRED`；超过保留期记录已被清理，读取/交换返回 404；`PAIRED` 状态不再随过期回退，再次 pair 返回 409 `E_PAIRING_NOT_PENDING`。

### 3.3 Intent URI 与原生 Activity 约定

所有 `intent://` URL 都由服务端用 `MossPortalProperties.android().packageName()` 生成；packageName 为空时 `state` 返回 `200 supported:false`（不抛 503，设备列表仍可读），Web 进入「不支持」态。Web 客户端另要求 `matchMedia('(display-mode: standalone)').matches === true` 且 `supported=true` 才显示开启入口；普通桌面浏览器同样进入「不支持」态。旧版 APK（无 v35 壳能力）仍可正常使用网页，但无法开启通知，需升级 APK。

| 动作 | URI |
|---|---|
| 配对 | `intent://notifications/pair?code=<urlencoded>#Intent;scheme=mossnotify;package=<pkg>;end` |
| 重新授权 | `intent://notifications/permission#Intent;scheme=mossnotify;package=<pkg>;end` |
| 打开系统设置 | `intent://notifications/settings#Intent;scheme=mossnotify;package=<pkg>;end` |
| 重新开启通知服务 | `intent://notifications/resume#Intent;scheme=mossnotify;package=<pkg>;end` |

原生 `NotificationPairingActivity` 的 intent-filter：`<data android:scheme="mossnotify" android:host="notifications"/>`（`exported=true`）；按 path 路由 `/pair`、`/permission`、`/settings`、`/resume`。Activity 不显示自定义 UI；只请求系统权限/打开系统设置/完成配对/启动服务。`deviceName` 由原生发送厂商+型号（如 `OPPO Find X8`），服务端 `NotificationService.normalizeDeviceName` 统一折叠空白、截断到 80 个 Unicode code point，空则回落 `Android 手机`。

### 3.4 点击通知 URL 与登录保留

- 通知点击目标 URL：`<baseUrl>portal/open?session=<urlencoded sessionId>`；测试通知在存在主会话时带主会话 id（`NotificationApiController` 通过 `SessionService.findMain` 解析），没有 `sessionId`（常驻，或测试时无主会话）用 `<baseUrl>`。
- `GET /portal/open?session=<id>`（`PortalOpenController`；permitAll）：
  - `session` 不匹配 `^[A-Za-z0-9_-]{1,128}$` → 400；
  - 已认证 → `302` 到 `/?moss_open_session=<urlencoded id>`；
  - 未认证 → `session.setAttribute(MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN, id)` 后调用 `MossLoginRedirects.beginLogin(request, response)`；
  - `MossAuthenticationSuccessHandler.onAuthenticationSuccess`：读到 `OPEN_SESSION_AFTER_LOGIN` 则移除属性并 `302` 到 `/?moss_open_session=<urlencoded id>`（优先于普通 `/`、`/portal` 落点；静默失败后普通登录成功同样生效）。
- 工作台客户端读取 `moss_open_session` 的规则见 §1.3.5；打开成功后立即清除该查询参数。若目标不可用，`actions.openMain()` 并 `actions.notify?.('目标会话不可用，已打开主会话。')`。
- Host 冷启动 `starting.html`、入口/错误页保留 `moss_open_session`；会话过期落入登录入口时由 `MossLoginRedirects.beginLogin` 校验并写入 `OPEN_SESSION_AFTER_LOGIN`，登录成功后仍回到目标会话。

### 3.5 内部事件契约（Control ↔ runtime plugin）

- `TURN_ENDED` payload 新增可选字段 `trigger`：
  - `moss-runtime-plugin.mjs` 新增 `reportTurns = new Set()`；在 `agent/inbox/claimed` 与 `agent/pre-step`（兜底）发现 `message.source.rpcId` 以 `main-report-` 开头时记录 `turnKey(session.id, turn)`；在 `session/event` 构造 `TURN_ENDED` payload 时若命中则写 `payload.trigger = 'CHILD_REPORT'` 并删除记录；`session/disposed` 清理。
  - `MossWebControl` 的 `notifyTurnCompletion` 只认 `"CHILD_REPORT".equals(payload.path("trigger").asText(""))` 跳过；其他未知 trigger 不影响。
- 不新增 `SessionEventType`，不改 `session_events` 表结构；`TURN_ENDED` payload 多一个字段兼容现有读模型。
- `MossWebControl` 在 `TURN_ENDED` 正常完成、非 `CHILD_REPORT`、非归档项目、无 OPEN Attention 且当前轮未提交非空 `openQuestions` 时调用 `NotificationService.recordCompletion(principal, session, task, lastAssistantMessage, eventId)`；摘要的最终解析与归一化归 `NotificationService`（项目会话优先 ResultPack `summary`，主会话用 `lastAssistantMessage`），保证与 `deriveWorkerOutcome` 写入的 ResultPack 一致。

### 3.6 错误码与安全清单

- 错误码：`E_NOTIFICATIONS_UNSUPPORTED`、`E_ORIGIN_DENIED`、`E_PAIRING_NOT_FOUND`、`E_PAIRING_EXPIRED`、`E_PAIRING_NOT_PENDING`、`E_DEVICE_NOT_FOUND`、`E_DEVICE_OFFLINE`、`E_DEVICE_UNAUTHORIZED`、`E_NOTIFICATIONS_DISABLED`、`E_BAD_ARGS`、`E_FORBIDDEN`。
- `MossSecurityConfig`：
  - permitAll 增加 `/portal/notifications/device/**`、`/portal/open`；
  - `.csrf(... ignoringRequestMatchers(isDshRequest).ignoringRequestMatchers("/portal/notifications/**"))`；Web API 自己校验 `Origin`（仅非安全方法），避免依赖页面 CSRF token；
  - `/portal/notifications/api/**` 仍走 `/portal/**` authenticated；设备 API 无 cookie、Bearer 由控制器校验。
  - `MossAuthenticationEntryPoint.wantsJson` 对 `/portal/notifications/api/**` 可通过 `Accept: application/json` 返回 JSON 401；客户端 fetch 固定带 `Accept: application/json`。
- 存储与日志：只存 `code_hash`/`token_hash`（SHA-256 hex）；token/code 不写日志；设备记录不含账号密码；事件摘要最多 120 个 Unicode code point（超出追加 `…`）、不含文件/transcript；结构化日志只含设备/配对/事件 id、principal id、状态、计数与原因（不输出 token/code/正文）：`NotificationService` 记录配对创建/配对/解绑/连接/断开/事件入队（devices/pending/skipped 计数）/发送/排队/ACK/测试通知；`PortalNotificationDelivery` 记录 SSE 连接/补发数/实时投递/断开/presence 过期；`NotificationDeviceController`/`NotificationApiController` 记录设备状态/测试请求；完成事件前台跳过在入队日志带 `skippedReason=FOREGROUND`；测试通知离线跳过记录 `reason=OFFLINE`；24h 过期清理由 `prune` 在查询/写入时执行，不单独记录裁剪计数；`JdbcNotificationStore` 不记录敏感参数。
- 同源：`POST/DELETE /portal/notifications/api/**` 要求 `Origin` 等于 `properties.baseUrl()`（去掉末尾 `/`），否则 403 `E_ORIGIN_DENIED`；测试使用 MockMvc 带 `Origin` 头。
- 跨 Principal：所有 Web API 校验设备/配对属于当前 `MossOidcUser.identity().principal()`；设备 API 只通过 token 解析设备，不接受客户端传 tenant/principal。
- 解绑/退出：删设备行级联清投递；`PortalNotificationDelivery.close(deviceId)` 主动断开 SSE；原生重连 401 清 token 停服务。

## 分期

### P1 · 服务端通知链路（先于 UI/壳）

- 交付（已实现，验证结果见测试方案）：domain/application 模型、`NotificationStore`（PG + 内存 + V12）、`NotificationService`、`NotificationDeliveryPort`、`MossAssembly` 装配、`MossWebControl` `TURN_ENDED` 钩子、`moss-runtime-plugin.mjs` `CHILD_REPORT` 标记、Portal API（Web/Device/SSE）、`PortalNotificationDelivery`、`PortalOpenController` + 登录保留、`MossSecurityConfig`/登出改动、测试（store contract、服务单测、Control/plugin/Portal MockMvc/SSE）。
- 验收：A1 的服务端条件、A2 的幂等/自动回执抑制、A3 的补发、A5 的配对/解绑/跨 Principal 安全、A6 的 `/portal/open` 登录保留，A9 的迁移/自动检查。

### P2 · Web 设置与跳转

- 交付（已实现，验证结果见测试方案）：独立 `web/src/moss-notifications-client` 包（设置分区、配对轮询、独立设备列表、测试通知、presence 上报、3s 状态刷新）、`moss-workbench-client` 深链打开、`install-profile.mjs`/`cordis.patch.yml` 注册、前端单测与契约同步测试。
- 验收：A2 的前台抑制（Web 侧上报 + 服务端单测）、A4 设置状态、A6 点击后打开/回退提示，A9。

### P3 · Android 原生壳、真机走查与文档

- 交付（overlay 与脚本已实现；预发红色 APK 已重建并在 Android 15 模拟器与 vivo V2337A / Android 17 真机完成主会话前后台/锁屏/点击部分走查，真机走查包 `7ce91c86…`；2026-12-23 审计修复后重建包 `c27da008…` 仅通过构建/签名校验；生产 APK 重建与小米/OPPO/华为等其余走查待执行）：`deploy/android-twa/apply-overlay.py` + `overlay/**` Java/资源/Manifest patch、`build.sh`/README 更新、ADR 0036/架构文档更新；预发/生产 APK 重建（keystore 所有者执行），按测试方案做真机走查与证据。
- 验收：A4 权限/常驻通知、A7 APK 覆盖安装/回归、A8 小米/OPPO/华为/vivo 真机，A9 全量验证。

## 开放问题

1. **Q1**：在目标 Android 机（小米/OPPO/华为 + Chrome）上，TWA 页面里的 `<a href="intent://notifications/pair?...#Intent;scheme=mossnotify;package=...;end">` 是否能不弹出异常、稳定拉起 `NotificationPairingActivity` 并返回 TWA？当前倾向：用显式 package 的 intent URI + 预生成配对；若 Chrome/TWA 拦截，改用 Custom Tabs + PKCE/App Link 回调（敏感 token 不经过自定义 scheme）。
2. **Q2**：通知点击的 `PendingIntent(ACTION_VIEW, /portal/open?session=...)` 在 App 冷启动、后台、Android 12+ 上是否稳定打开 TWA 并落到目标会话？当前倾向：`setPackage` + `resolveActivity`，必要时新增原生 `NotificationOpenActivity` 显式启动 `LauncherActivity`/TWA。
3. **Q3**：Web presence 抑制依赖 TWA 的 `display-mode: standalone` 与 `visibilitychange` 是否在所有目标机生效？当前倾向：仅 standalone 上报、5s 心跳、15s TTL；真机不准则调整 TTL 或增加原生 Activity 生命周期上报。
4. **Q4**：不同 Bubblewrap 版本/重新 init 生成的 `AndroidManifest.xml` 锚点是否稳定？当前倾向：`apply-overlay.py` 用 XML 解析并在锚点缺失/冲突时失败退出；离线 fixture 测试 + 构建前检查。
5. **Q5**：`foregroundServiceType="specialUse"` 前台服务在小米/OPPO/华为 Android 14+/15 上锁屏与划掉任务后的保活表现如何？当前倾向：`specialUse` + 永久通知 + 设置页 OEM 电池白名单指引；真机逐品牌记录，不宣称用户强停/系统深度清理后必达。
