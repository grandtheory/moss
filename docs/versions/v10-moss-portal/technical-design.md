# v10 Moss 门户 · 技术设计（M1：Grand Theory 登录 + BFF 反代）

- 状态：技术设计 v1.0（2026-12-05），已确认（第 3 关）；测试方案见 [test-plan.md](test-plan.md)
- 需求：[prd.md](prd.md)
- 界面：[interface.md](interface.md)（v1.1，已锁定）
- 设计源：[design/README.md](design/README.md)、[design/portal.html](design/portal.html)
- 决策：[ADR 0009](../../decisions/0009-moss-portal-bff.md)（本单元）、[ADR 0008](../../decisions/0008-dsh-web-host.md)、[ADR 0001](../../decisions/0001-security-boundary.md)、[ADR 0002](../../decisions/0002-identity-mapping.md)
- 前置：[v9 技术设计](../v9-moss-web-entry/technical-design.md)（`feat/v9-moss-web-entry@715a133`）

## 1. 结论

1. **身份只来自 Grand Theory**。Moss 不接飞书 OAuth、不建员工账号/密码/注册/找回；BFF 只做 OIDC client。Grand Theory 在登录链路里是服务端 302，不渲染页面。
2. **一个 Moss 服务、一个 JVM**。新增 `core/portal`（Spring Boot）承载 BFF + Host 管理器；Host 仍是按 Principal 启动的 Node 子进程。不单独部署 Moss BFF。
3. **Principal 映射**：`provider=grandtheory`、`externalId=sub`；首次登录经 `TenancyService.resolve` provision Tenant/Principal/Workspace/Agent，之后复用。M1 只允许一个测试 `sub`，且 access token 必须带 `moss` 角色。
4. **Host 按 Principal 懒启动**：登录只建 Moss 会话；首次访问 `/`（含从 `/portal` 点“进入工作台”）时自动启动 Host。Host 独立端口、回环、空闲 30 分钟回收；登出只清浏览器会话，不停 Host。
5. **DSH 挂在根路径**：浏览器看到的 DSH UI 是 `/`；服务端 `WorkbenchForwardController` 内部转发到 `/workbench/**`，BFF 再剥前缀转发到 Host `/`。DSH 前端自带 `<base href="./">`，并按相对路径打开 `./api/remote.mux`，支持前缀剥离代理（见 DSH `frontend-static` README）。
6. **DSH token / Cookie 只在服务端**：BFF 用 Host 打印的 launch token 换 DSH Cookie，按 Host 保存在内存 Cookie jar；浏览器只持有 `MOSS_SESSION`。DSH Cookie 不写日志、不进浏览器。
7. **会话策略**：24h 空闲 / 7d 绝对；M1 用 Tomcat 内存会话，重启后重登。OIDC access token 10 分钟、refresh 8 小时，BFF 静默刷新；refresh 失效时重新走 Grand Theory（平台会话有效则免飞书）。
8. **审计**：新增 `portal_events`（V6），记录登录成功/失败/登出、Host 启动/失败/停止/空闲回收；执行面沿用 v9 的 `sessions` / `web_turns` / `tool_*`。
9. **M1 不新增 PG Host registry / portal session 表**。Host 注册表与会话都在内存；重启后 Host 与会话一起消失，符合 M1 的重登限制。M2 再持久化。
10. **Grand Theory 跨仓改动**：新增 `moss-web` OIDC client（授权码 + PKCE、无 consent、secret、`aud=moss`、refresh 8h）。这是 v10 的前置。

## 2. 目标与非目标

目标见 [prd.md](prd.md)。本设计只解决 M1：

- 一个测试 Principal 从 Grand Theory 登录进入 Moss；
- BFF 建立会话、映射 Principal、启动/复用该 Principal 的 Host；
- 浏览器只通过 Moss 访问 Host（HTTP/WebSocket/SSE）；
- 登录、Host 生命周期、执行面审计可复核；
- 不改变 v9 的 DSH 执行语义。

不做：Moss 员工账号/密码/注册；多 Principal 并发；per-Principal UID；A2A/API 客户端；统一公司门户；P4 的全部 DSH UI 收敛；公网 TLS/反代（M1 本地或 staging 内网）；审批管理面。

## 3. 架构

```text
浏览器
  │ HTTPS；只带 MOSS_SESSION
  ▼
core/portal（Spring Boot，1 个 JVM）
  ├─ Spring Security OAuth2 Client ──OIDC──▶ Grand Theory（唯一 IdP）
  │     authorize / token / jwks / userinfo
  ├─ PortalController / HostStatus / Proxy / WebSocket bridge
  ├─ HostManager
  │    ├─ MossWebControl（每 Host 一个，回环 + service token）
  │    └─ DSH Web Host（Node 子进程，127.0.0.1:0，stock moss-web profile）
  └─ MossAssembly
        Tenancy / Session / ToolGuard / WebTurn / PortalEvent stores
```

关键边界：

- Grand Theory 只签发身份与角色；Moss 不把 Grand Theory 当 Session 存储。
- `MossWebControl` 只接受 Host 的回环调用；浏览器从不接触它。
- Host 只绑 `127.0.0.1`；BFF 是唯一入口。
- 一个 Host 只服务一个 Principal；多个浏览器会话共享同一个 Host。

## 4. 模块与代码位置

### 4.1 新增 `core/portal`

选择新模块，而不是把 Spring Boot 塞进 `core/harness`：

- `portal` 是 Web 入口 + 组合根；`harness` 保持 CLI/服务宿主与库的职责。
- Spring Web/Security/Thymeleaf 依赖隔离在 portal，不污染 `moss web` / `moss serve`。
- portal 用 `spring-boot-maven-plugin` 打成可执行 jar；harness 继续作为库/CLI。
- portal 依赖 `moss-harness`（复用 `MossAssembly`、`MossWebControl`），依赖方向仍是外层 → 内层；Domain/Application/Adapters 不依赖 portal。
- 部署物要包含 `web/src/`（`install-profile.mjs` 与两个插件）或把 `moss.portal.host.module-root` 指向它的绝对路径；portal jar 不复制这份源码，避免与 `moss web` 两份。

```text
core/portal/
  pom.xml
  src/main/java/io/github/grandtheory/moss/portal/
    MossPortalApplication.java          Spring Boot main
    config/MossPortalProperties.java    moss.portal.* 配置
    config/MossRuntimeConfig.java       打开/关闭 MossAssembly；构造 MossConfig
    security/MossSecurityConfig.java    OAuth2 client、PKCE、CSRF、logout
    security/MossOidcUserService.java   ID token + access token 校验、准入
    security/MossOidcUser.java          包装 OidcUser + PrincipalContext
    security/MossAccessTokenValidator.java
    security/MossTokenRefreshFilter.java
    security/MossSessionAbsoluteTimeoutFilter.java
    security/MossAuthenticationEntryPoint.java
    security/MossAccessDeniedHandler.java
    security/MossLogoutSuccessHandler.java
    host/HostManager.java
    host/HostRuntime.java            已 ready 的 Host（Control + Node + Cookie jar）
    host/ProxyTarget.java            反代需要的最小 Host 视图
    host/HostState.java
    host/HostLauncher.java          启动/停止 Host 的接缝；测试可替换
    host/DshHostLauncher.java      生产实现：调用 harness 的 DshWebHost
    host/DshCookieJar.java
    web/PortalController.java       页面、/、/portal、/app、/portal/enter、/portal/host-status
    web/WorkbenchForwardController.java  根路径 DSH 请求内部转发到 /workbench/**
    web/PortalAssetsController.java     /portal.css、/favicon.ico 的显式映射
    web/ProxyController.java
    web/ProxyService.java
    web/ProxyHeaders.java
    web/WebSocketConfig.java
    web/MossWebSocketHandler.java
  src/main/resources/
    application.yml
    templates/portal/{fragments,entry,starting,logged-out,403,error}.html
    static/portal.css
  src/test/java/...
```

### 4.2 `core/harness` 的内部整理

- 从 `MossWeb` 抽出 `DshWebHost` / `DshWebHostSettings`：安装 profile、启动 `dsh web`、解析 launch URL、等 `runtimeReady`、停止。`MossWeb` 改为调用它；启动/停止语义不变，新增安装超时与 `token=` 日志脱敏。
- profile 安装在 JVM 内加锁并只做一次；多个 Host 共用同一个 `DSH_HOME` 时不能并发写 profile。
- `MossAssembly` 的 `toolGuardService()`、`turnLedger()`、`webTurns()`、`grantWebTools()` 改为 public；新增 `portalAudit()`。
- `MossWeb` 仍打印 launch URL（CLI 用途）；`DshWebHost` 只把 URL 交给调用方，portal 不打印。
- `HostEnvironment.scrub` 抽出，portal 复用它并额外移除 `MOSS_OIDC_*`、`MOSS_PORTAL_*`、`SPRING_*`、`SERVER_*`。
- 这些是内部可见性/抽取，不改 v9 的端口签名与执行语义。

### 4.3 共享面增量

| 增量 | 位置 | 是否共享面 | 说明 |
|---|---|---|---|
| `PortalEvent` / `PortalEventType` | `application/audit` | 是（新应用类型） | 追加型审计事件 |
| `PortalEventStore` | `application/port` | 是（新端口） | append-only |
| `PortalAuditService` | `application/audit` | 是 | 生成 id + 写入 |
| `JdbcPortalEventStore` | `adapters/postgres` | 是 | V6 |
| `InMemoryPortalEventStore` | `harness/memory` | 否 | 无 PG 回退 |
| `PortalEventStore` 装配 | `MossAssembly` | 是 | 新 store |
| `DshWebHost` | `harness` | 否 | 内部抽取 |
| `MossAssembly` public accessors | `harness` | 否 | 供 portal 使用 |

`core/domain` 不改；既有端口方法签名不改。

### 4.4 架构测试

- `ArchitectureTest` 的“内层不依赖外层”规则加入 `..portal..`。
- portal 模块的 `PortalArchitectureTest` 检查：domain/application/adapters/harness 不得反向依赖 portal，模块间无环（portal 依赖 harness，classpath 能看到全部层）。

## 5. 登录与会话

### 5.1 时序

```text
浏览器 ── GET / ──▶ Moss
Moss ── 302 /oauth2/authorization/grandtheory ──▶ 浏览器
浏览器 ── GET /oauth2/authorize?...PKCE... ──▶ Grand Theory
Grand Theory 无平台会话 ── 302 ──▶ 飞书
飞书 ── 授权完成 ──▶ Grand Theory
Grand Theory ── 302 /login/oauth2/code/grandtheory?code=... ──▶ Moss
Moss ── 服务端换 token + 校验 + TenancyService.resolve ──▶ 会话
Moss ── 302 /portal ──▶ 浏览器
```

- Grand Theory 不渲染页面；它只做 authorize/token/jwks/userinfo。
- Grand Theory 当前 `requireAuthorizationConsent=false`，没有 consent 页；`requireProofKey=true`，Moss 必须发 PKCE。
- 已有平台会话时，Grand Theory 直接 302 回 Moss，跳过飞书。
- 用户可见页面：飞书（仅无平台会话时）→ Moss `/portal` 控制页；中间只有很短的 302，不是 Grand Theory 页面。

### 5.2 OIDC client

`spring.security.oauth2.client.registration.grandtheory`：

| 项 | 值 |
|---|---|
| `client-id` | `${MOSS_OIDC_CLIENT_ID:moss-web}` |
| `client-secret` | `${MOSS_OIDC_CLIENT_SECRET}`（confidential client） |
| `client-authentication-method` | `client_secret_basic` |
| `authorization-grant-type` | `authorization_code` |
| `redirect-uri` | `${MOSS_OIDC_REDIRECT_URI}`，staging 为 `https://<moss-host>/login/oauth2/code/grandtheory` |
| `scope` | `openid,profile` |
| `provider` | `grandtheory` |
| `issuer-uri` | `${MOSS_OIDC_ISSUER:https://id.staging.skillmasterai.com}` |

PKCE：Spring Security 默认只对 public client 自动加 PKCE。Moss 用自定义 `DefaultOAuth2AuthorizationRequestResolver`，显式调用 `OAuth2AuthorizationRequestCustomizers.withPkce()`，确保 confidential client 也带 `code_challenge` / `code_verifier`。

### 5.3 Token 校验

Grand Theory 的 token 事实：

- **ID token**：`aud` 是 client id（`moss-web`）；Spring 的 `OidcUserService` 默认校验 `iss`、`aud`、`azp`、`nonce`、`exp`。
- **Access token**：`aud` 是系统键（`moss`），并带 `principal_type=human`、`roles`、`name`、`sub`。访问令牌 10 分钟，refresh 8 小时。

Moss 在 `MossOidcUserService` 中：

1. 调 `OidcUserService` 校验 ID token；
2. 用 `NimbusJwtDecoder`（JWKS 固定取 `<issuer>/oauth2/jwks`；Spring 的 OIDC discovery 用于 ID token）+ 自定义 `OAuth2TokenValidator<Jwt>` 校验 access token：

| Claim | 规则 |
|---|---|
| `iss` | 等于配置的 issuer |
| `aud` | 包含 `moss` |
| `exp` | 未过期（允许 60 秒时钟偏差） |
| `principal_type` | `human` |
| `roles` | 包含配置的 `moss` 角色 |
| `sub` | 非空；M1 必须等于 `moss.portal.allowed-sub` |
| `name` | 可选；界面缺失时省略姓名（问候“你好”，账号显示“当前账号”），**不把 `sub` 显示到界面** |

失败一律 fail-closed，不建会话。`access_denied`（缺角色、非 human、`sub` 不在 allowlist、平台侧禁用）与 `invalid_grant` → `/403`；`aud`/issuer/签名/过期等令牌错误 → `invalid_token` → `/error`。

### 5.4 会话

| 项 | M1 |
|---|---|
| Cookie | `MOSS_SESSION`；`HttpOnly`；`SameSite=Lax`；生产 `Secure` |
| 空闲 | 24h（Tomcat `server.servlet.session.timeout`） |
| 绝对 | 7d（`MossSessionAbsoluteTimeoutFilter` 比较 `session.getCreationTime()`） |
| 存储 | Tomcat 内存；不引入 Spring Session JDBC |
| 固定 | 登录成功时 `changeSessionId` |
| 重启 | 会话丢失，重新登录（已知限制） |

会话属性：`moss.principalId`、`moss.subject`、`moss.name`、`moss.loginAt`；`PrincipalContext` 只经 SecurityContext 的 `MossOidcUser` 放内存，不单独写会话、不序列化到磁盘。空闲由 Tomcat 会话超时负责，不另存 `lastSeenAt`。

### 5.5 静默刷新

`MossTokenRefreshFilter` 在已认证请求前执行：

- 从 `OAuth2AuthorizedClientRepository` 读 `grandtheory` 的 authorized client；
- access token 在 60 秒内过期时，用 `OAuth2AuthorizedClientManager` + `RefreshTokenOAuth2AuthorizedClientProvider` 刷新；
- 刷新后重新校验 access token（`aud` / `roles` / `sub`）；角色被撤 → 清会话，403；
- refresh 失效（8h）→ 清 Moss 会话并 302 到 `/oauth2/authorization/grandtheory`；平台会话仍有效时静默重登，不弹飞书；
- 刷新失败不能形成重定向循环：本次直接回登录入口，不在同一请求重试。

### 5.6 登出

- `POST /logout`，Spring Security CSRF 保护；`invalidateHttpSession(true)`、删除 `MOSS_SESSION`；
- 自定义 `LogoutSuccessHandler` 写 `LOGOUT` 审计；
- **不调用 Grand Theory `/connect/logout`**；Moss 登出 ≠ 平台登出；
- **不停 Host**；Host 由空闲回收或管理员停止。

## 6. Principal 映射与准入

```text
sub (prn_...)  ──provider=grandtheory──▶  Principal
                                      └──▶ Workspace / Agent（首次 provision）
```

- `TenancyService.resolve(tenantId, "grandtheory", sub, name)`；
- `displayName` 取 access token `name`（来源是 Grand Theory 的 `account.display_name`，即飞书名称）；缺失时界面用固定文案，不把 `sub` 显示到界面；内部 Principal 的 displayName 仍可回退 externalId；
- 首次登录自动建 Tenant/Principal/Workspace/Agent；后续幂等复用；
- `provider=grandtheory` 写入 `principal_identities`，不与 `feishu`/`cli` 混用；
- M1 准入：
  1. access token 必须有 `moss` 角色；
  2. `sub` 必须等于 `moss.portal.allowed-sub`（启动时必填，空则 fail-fast）；
  3. 两项都在 `TenancyService.resolve` **之前**检查，避免给未授权用户 provision；
  4. `resolve` 后再由 `TenancyRules.requireRoutable` 检查 Principal/Workspace/Agent 状态。
- M2（v12 已实现）：去掉单 `allowed-sub` 必填，改为按 `moss` 角色 + 平台授权进入；`allowed-sub` 保留为可选应急收窄。契约见 [v12 技术设计 D8](../v12-online-deploy/technical-design.md)。`HostManager` 已按 `principalId` 建 map，不需要改协议。

## 7. Host 管理器

### 7.1 状态机

```text
NEW ──enter──▶ STARTING ──ready──▶ READY
                    │                 │
                    └──fail──▶ FAILED  ├──idle 30m──▶ STOPPING ──▶ 移除（状态回落 NEW）
                                      └──shutdown──▶ STOPPING
```

- READY 后 Node 进程退出：`READY --exit--> FAILED/exited`，关闭 WS/Control，下次 enter 可重试。
- 一个 Principal 一个 `HostRuntime`；M1 实际只有一个 allowed Principal。
- `STARTING` 用 `PrincipalHost` 的 `synchronized` 收敛并发 enter；同一 Principal 不会起两个 Host。
- `FAILED` 保留脱敏原因码（`capacity` / `busy` / `start_failed` / `exited`），允许重试；停止后移出 map，下一次 enter 重新启动。
- `MossRuntimeConfig` 在创建 `MossAssembly` 后调用一次 `assembly.server().start()`；`MossWebControl` 依赖这个已启动的 `MossServer`。关闭时先停所有 Host，再 `MossAssembly.close()`。
- `HostManager` 依赖 `HostLauncher` 接缝：生产是 `DshHostLauncher`（包 `DshWebHost` + `MossWebControl`），测试是 fake Host（`HostManagerTest` 只覆盖状态机；`ProxyServiceTest` 用最小 HTTP）。WS 帧桥没有本地 fake，由 T9 覆盖。

### 7.2 启动顺序

```text
POST /portal/enter
  → 校验会话/Principal/准入
  → assembly.provisionWorkspace(identity)         // 目录、权限、私有 home/tmp
  → new MossWebControl(...); start(); bind(identity, workspace)
  → assembly.grantWebTools(...)                   // 仅 M1 UAT allowlist
  → DshWebHost.start(...)                         // install profile + node 子进程
       → 捕获 "dsh web: http://127.0.0.1:<port>/?token=..."
       → 等 /moss/web/health runtimeReady=true
  → DshCookieJar.exchange(launchUrl)              // 服务端换 DSH Cookie
  → HostRuntime READY
```

- Host 绑定 `127.0.0.1:0`，由 DSH 选端口；BFF 只连回环。
- `MOSS_WEB_CONTROL_URL` / `MOSS_WEB_CONTROL_TOKEN` / `MOSS_TENANT_ID` / `MOSS_PRINCIPAL_ID` / `MOSS_WORKSPACE_PATH` 注入 Host；Control token 每 Host 随机。
- Host 环境经 `HostEnvironment.scrub`，额外去掉 portal 的 OIDC/Spring/DB 变量；只保留 `XIAOMI_API_KEY` 等运行必需项。
- launch URL 与 DSH Cookie **不打印、不写审计**；Host 日志中的 `token=` 值在落日志前脱敏。
- 启动超时默认 240 秒（属性 `moss.portal.host.start-timeout` / 环境变量 `MOSS_PORTAL_HOST_TIMEOUT`）；URL 与 `runtimeReady` 共用这一份总预算，超时杀进程、关 Control、置 `FAILED`。
- profile 安装另设独立超时 `max(start-timeout, 2min)`，不计入 URL/runtimeReady 预算；超时或中断都清进程树并置 `FAILED/start_failed`。

### 7.3 空闲与停止

- `lastUsed` 在 HTTP 代理请求、WebSocket 应用帧（文本/二进制）时更新；**ping/pong 不算用户活动**，否则一个挂着的 WS 会让 Host 永不回收。
- 每分钟 reaper 检查一次；`now - lastUsed > 30m` 且状态 `READY` → `STOPPING`：
  1. 关闭该 Host 的浏览器 WS（1001）；
  2. `DshWebHost.close()` 停进程；
  3. `MossWebControl.close()`；
  4. 写 `HOST_IDLE_REAPED` 审计；
  5. 从 map 移除。
- `STOPPING` 期间 `ensureStarted` 直接返回，不再启动第二个 Host；移除后下一次 enter 重新启动。
- 登出不触发停止；管理面禁用 Principal 时可由后续单元调用 `HostManager.stop(principalId, reason)`，M1 只保留方法。
- 启动失败 → `FAILED/start_failed`（写 `HOST_START_FAILED`）；READY 后进程退出 → `FAILED/exited`（写 `HOST_STOPPED`），下次 enter 可重试。

### 7.4 多浏览器与多 Principal

- 同一 Principal 的多个浏览器会话共享一个 Host；DSH 的标准多客户端语义不变。
- 一个浏览器登出只清自己的 Moss 会话；其它浏览器和 Host 不受影响。
- M1 只有一个 allowed Principal；HostManager 的 key 是 `principalId`，M2 不需要改接口。
- M1 不持久化 Host 注册表；JVM 重启后 Host 全部消失，用户重新登录并重新进入。

### 7.5 进程模型与容量

结论：M1/M2（1–5 人）用“1 个 Java 服务 + 每 Principal 一个 Node 子进程”是合适的；到几十个并发 Host 时再换“每 Host 一个容器/Worker”。

- 这不是新模型：v9 的 `moss web` 已经是 Java 用 `ProcessBuilder` 启动 `dsh web`，UAT 验证过一轮、401、Tool Guard 与 SIGTERM 收尾。
- DSH 文档假设有 supervisor：`web-app/README.md` 明确写 “supervisors RPC as soon as they observe the line”；容器只是把 `dsh` 当容器主进程的一种部署方式，不是运行时要求。
- Java 启动的 Node 同样是独立 OS 进程、独立 PID/内存/事件循环；区别是共享 UID/命名空间、父进程是 Java。
- 主要开销：多一次 loopback HTTP hop（亚毫秒）、WebSocket 桥一次帧复制（小帧）、每个活跃 Host 约 150–400 MB（需 staging 实测）。相比模型秒级延迟，1–5 人可忽略。
- 真正的风险是治理，不是吞吐：Node 崩溃/挂死、`bash`/工具子进程变孤儿、同时启动的 CPU 峰值、日志/文件描述符无上限。

容量边界与保护：

| 规模 | 方案 |
|---|---|
| 1–5 活跃用户（M1/M2） | 当前单 JVM + Node 子进程；懒启动、空闲回收、并发上限 |
| 10–20 活跃 Host | 仍可单 JVM，但必须加 per-Host rlimit/cgroup、进程组清理、启动队列、指标 |
| 几十到上百 Host | 每 Host 一个容器/Pod 或 Worker 池；BFF 只做路由；`HostLauncher` 接缝替换为 `ContainerHostLauncher` |

M1 实现保护：

- `moss.portal.host.max-active`（默认 5）：活跃 Host 达上限时返回 `FAILED/capacity` 并写审计，不无限起进程。
- `moss.portal.host.max-starting`（默认 2）：并发启动槽位耗尽时返回 `FAILED/busy`。
- `DshWebHost.close()` 先停 Node 的后代进程，再停 Node；Node 已死也清理后代，避免孤儿。
- Host 状态失败可重试；M1 不自动重启，M2 加健康检查/退避。
- Host 输出逐行做 `token=` 脱敏；M1 不做 principal 前缀与限流。
- T9 staging 记录单个 Host RSS、启动耗时、2–5 个 Host 并发的 CPU/内存，作为 M2 rlimit 依据。

## 8. 反代

### 8.1 挂载点

DSH UI 直接挂在 Moss 根路径；内部由 `WorkbenchForwardController` 转发到 `/workbench/**` 反代：

| 浏览器 | 服务端内部 | BFF 转发到 Host |
|---|---|---|
| `/` | `/workbench/` | `/` |
| `/assets/x.js` | `/workbench/assets/x.js` | `/assets/x.js` |
| `/api/remote.mux` | 不经 `/workbench`（WS 由 `WebSocketConfig` 直接处理） | `/api/remote.mux` |
| `/<任意>` | `/workbench/<任意>` | `/<任意>` |

- `/` 是 DSH 工作台；`/portal` 是 Moss 控制页（Host 状态、重试、退出）。`/app` → `/portal`，`/app/**` → 根路径；精确 `/workbench` 回 `/`，`/workbench/**` 是内部反代前缀（已登录可直达并反代 DSH，不属于用户入口）。`/portal/` 与未知 `/portal/**` 回 `/portal`。
- DSH 前端 `index.html` 注入 `<base href="./">`，`browser-auth.ts` 的 WebSocket 位置是 `./api/remote.mux`；DSH `frontend-static` README 明确支持“剥离前缀的代理所拥有的任一挂载”。因此不做全站路径重写。
- 如果实测发现 DSH 产生绝对 `http://127.0.0.1:<port>/...` 或 `/assets/...` 引用，再加最小重写：只替换 upstream origin 和已知绝对前缀，不改 JS 逻辑。

### 8.2 HTTP

- `ProxyService` 用 JDK `HttpClient`（HTTP/1.1），直接写 `HttpServletResponse.getOutputStream()` 并按块 flush，不整包缓冲。
- 请求头白名单：`Accept`、`Accept-Language`、`Content-Type`、`Range`、`If-None-Match`、`If-Modified-Since`、`Cache-Control`、`User-Agent`；去掉 `Host`、`Cookie`、`Connection`、`Content-Length`、`Transfer-Encoding`、`Upgrade`、`Sec-WebSocket-*`。
- 上游请求 URI 是 `http://127.0.0.1:<port>/...`，`Host` 由 URI 的 authority 自动得到，**不转发浏览器的 Host**；这也保证 DSH Cookie 的 authority 校验匹配。`Cookie` 只放该 Host 的 DSH Cookie，不放浏览器 Cookie。
- 额外带 `X-Forwarded-Host`（公开 host）、`X-Forwarded-Proto`、`X-Forwarded-For`；DSH 若不消费也不影响相对路径。
- 响应头去掉 `Set-Cookie`、`Location`（由 BFF 重写后单独设置）、`Server`、`X-Powered-By`、`Connection`、`Transfer-Encoding`、`Content-Length`（流式时）、`Keep-Alive`；保留 `Content-Type`、`ETag`、`Last-Modified`、`Cache-Control`。
- `Location` 指向上游 origin 或根相对 `/foo` 时，重写为 `MOSS_PORTAL_BASE_URL` + 路径（浏览器看到的就是根路径）；其它相对 `Location` 原样返回。只发一个 `Location`。
- SSE：`Content-Type: text/event-stream` 时不压缩、立即 flush，加 `Cache-Control: no-cache`、`X-Accel-Buffering: no`。
- 上游 401：仅 GET/HEAD 重新 exchange 一次后重试；有 body 的方法（POST/PUT/…）不重放，只刷 Cookie，直接失败，避免重复提交。仍 401：页面请求 → `/error?from=proxy`，API 请求 → 502 JSON（不把 DSH 错误页透给浏览器）。
- DSH 数据面路径（Moss 自有页面之外的请求）关闭 CSRF；非 GET/HEAD 要求 `Origin` 等于 `MOSS_PORTAL_BASE_URL`，否则 403 JSON。

### 8.3 WebSocket

- 路径：`/api/remote.mux`；Spring `WebSocketHandler` 接收浏览器连接。
- 握手时由 Spring Security 的 `MOSS_SESSION` 认证；`WebSocketConfig.setAllowedOrigins(MOSS_PORTAL_BASE_URL)` 校验 Origin，`HandshakeInterceptor` 只校验已登录并带出 principalId。
- 上游：`ws://127.0.0.1:<port>/api/remote.mux`，带 `Cookie`（DSH jar）和 `Origin: http://127.0.0.1:<port>`。
- 双向桥接文本/二进制帧；`ConcurrentWebSocketSessionDecorator` 限制发送缓冲；上游 `onText`/`onBinary` 后 `request(1)` 做背压。
- 应用帧更新 `lastUsed`；ping/pong 只维持连接，不算活动。
- Host 停止时以 1001 关闭浏览器 WS；浏览器重连/刷新后按 Host 状态重新进入。
- 不做 permessage-deflate 透传；Java WebSocket client 不协商扩展，功能不受影响。

### 8.4 DSH Cookie jar

```text
Host 启动打印 launchUrl
  → GET launchUrl（Host: 127.0.0.1:<port>，不跟随 303）
  → 捕获 Set-Cookie（可能多条）
  → 保存 name=value 列表（内存，按 Host）
  → 代理时注入 Cookie
```

- 浏览器永远看不到 launch token 或 DSH Cookie。
- DSH Cookie 不写日志、不写审计、不落 PG。
- Host 重启/换端口 → 旧 jar 丢弃，重新 exchange。
- 一个 Host 一个 jar；不同 Principal 的 Host 不共享。

### 8.5 安全

- DSH 数据面的 CSRF：Moss 自有路径之外（含根路径 `/api/**`、`/assets/**` 与内部 `/workbench/**`）Spring CSRF 忽略；靠 `SameSite=Lax` + Origin 校验 + Moss 会话。
- portal 自己的状态变更（`POST /portal/enter`、`POST /logout`）保留 CSRF token。
- 响应不暴露 `X-Powered-By`、上游 Server 头；错误页不显示堆栈、token、内部 URL。
- `X-Frame-Options: SAMEORIGIN`（DSH 可能需要 iframe；M1 先 SAMEORIGIN，实测再收紧）。
- M1 不引入 CSP；DSH stock UI 需要内联脚本/样式，收紧留给 P4。

## 9. 页面与路由

| 路径 | 方法 | 认证 | 说明 |
|---|---|---|---|
| `/` | ANY | 是 | DSH 工作台：已登录且 Host READY 直接反代；未就绪自动启动并 302 `/portal/starting`；未登录 302 `/oauth2/authorization/grandtheory` |
| `/portal` | GET | 是 | Moss 控制页：name、个人工作区、数字员工、Host 状态、进入工作台、退出 |
| `/oauth2/authorization/grandtheory` | GET | 否 | Spring OAuth2 client |
| `/login/oauth2/code/grandtheory` | GET | 否 | Spring 回调；成功 302 `/portal`，失败 `/403` 或 `/error` |
| `/workbench/` | ANY | 是 | 内部反代前缀；浏览器根路径请求由服务端转发到这里 |
| `/app`、`/app/**` | GET | 否 | 旧链接：`/app` → `/portal`，`/app/**` → 根路径；带 `Upgrade` 的旧 WS 路径返回 400 纯文本，提示改 `/api/remote.mux` |
| `/portal/enter` | POST | 是 | 启动/复用 Host；CSRF；302 `/portal/starting` 或 `/` |
| `/portal/starting` | GET | 是 | “正在准备工作台…”页；轮询 `/portal/host-status` |
| `/portal/host-status` | GET | 是 | JSON `{state, label, reason}`；不给未认证请求 |
| 其它路径 | ANY | 是 | 转发到 `/workbench/**` 后反代到 Host；非 GET/HEAD 校验同源 Origin。Moss 保留前缀（`/portal`、`/oauth2`、`/login`、`/logout`、`/error`、`/403`、`/logged-out`、`/app`、`/portal.css`、`/favicon.ico`）下未单独映射的子路径返回 404，不转发 |
| `/logout` | POST | 是 | 清 Moss 会话；CSRF；302 `/logged-out` |
| `/logged-out` | GET | 否 | “已退出 Moss”；重新登录 |
| `/403` | GET | 否 | 无 `moss` 准入/被禁用；不启动 Host |
| `/error` | GET | 否 | 平台不可达/回调失败（无 `from`）；Host 启动失败（`?from=host`）；运行中代理失败（`?from=proxy`）；无 `from` 时按容器错误状态码：4xx 显示“页面没有找到”，5xx 显示“服务暂时不可用”；重试/返回控制页/退出 |
| `/portal.css` | GET | 否 | 设计源 token 拆出的样式 |

- 设计源的 `callback` 状态在实现时改为 `/portal/starting`（Host 启动 loader）；OIDC 回调由 Spring 直接 302，不渲染页面。实现时同步更新 [design/README.md](design/README.md) 的状态映射。
- `/portal` 的 Host 状态：`未启动` / `启动中` / `已就绪` / `启动失败` / `正在停止`；按钮在 `已就绪` 时链到 `/`，否则 POST `/portal/enter`。
- 界面显示产品文案（账号 / 工作区 / 数字员工），不展示 Principal / Workspace / Agent 的技术 ID；技术 ID 只进日志与审计，不进模板。
- `/portal/starting` 轮询间隔 1 秒；READY → `location.replace('/')`；FAILED → `location.replace('/error?from=host')`，错误页给“重试进入”（POST `/portal/enter`）与退出；STOPPING 继续等待，NEW → 回 `/portal` 重新进入（避免回收窗口无限转圈）。
- 会话缺失/过期直接回登录入口；例外：`/manifest.webmanifest` 由浏览器在无凭据下获取，未登录直接 401，避免每次进入工作台都重新走登录；非准入类登录失败渲染 `/error`；`/error` 不承担会话过期。
- 错误页使用 Moss 最小页面；不显示堆栈、token、Cookie、内部 URL。

## 10. 数据模型

### 10.1 新增 `portal_events`（V6）

```sql
CREATE TABLE portal_events (
    id           TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT,
    provider     TEXT NOT NULL,
    subject      TEXT,
    event        TEXT NOT NULL CHECK (event <> ''),
    detail       TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX portal_events_principal_idx
    ON portal_events (tenant_id, principal_id, created_at DESC);
CREATE INDEX portal_events_event_idx
    ON portal_events (event, created_at DESC);
```

- 追加型；不更新、不删除。
- `principal_id` 可空：登录失败可能还没 resolve。
- `subject` 存 `sub`（`prn_...`，伪匿名）；不存邮箱、姓名、token、Cookie、DSH URL。
- `detail` 只存稳定错误码/原因：登录 `access_denied` / `invalid_token` / `invalid_grant` / `invalid_user_info_response` / `login_failed`；Host `ready` / `capacity` / `busy` / `start_failed` / `exited` / `idle` / `shutdown`。
- 事件：`LOGIN_SUCCEEDED`、`LOGIN_DENIED`、`LOGOUT`、`HOST_STARTED`、`HOST_START_FAILED`、`HOST_STOPPED`、`HOST_IDLE_REAPED`。
- 审计写入失败记 error 日志，但不阻断登录/登出（审计不可用不应把用户锁在门外）；Host 生命周期审计失败只告警。若以后合规要求 fail-closed，再单独收紧。

### 10.2 不新增的表

- **Host registry**：M1 内存；JVM 重启 Host 消失。
- **portal session**：Tomcat 内存；不做 Spring Session JDBC。
- 执行面继续用 `sessions`（`source='DSH'`）、`web_turns`、`tool_*`；v9 语义不变。
- M2 多实例/持久化时再评估 `portal_sessions` 与 `host_registry`。

## 11. 配置

### 11.1 Moss

| 配置 | 默认 | 说明 |
|---|---|---|
| `moss.portal.tenant-id` | `t_default` | Moss 租户 |
| `moss.portal.allowed-sub` | 可选 | 空=按 GT 授权开放；非空=只放行该 `sub`（应急收窄，v12 起） |
| `moss.portal.required-role` | `moss` | access token 必须包含 |
| `moss.portal.audience` | `moss` | access token `aud` |
| `moss.portal.base-url` | `http://localhost:8080` | 公开 origin；Cookie/Origin/重写 |
| `moss.portal.session-absolute` | `7d` | 绝对超时 |
| `server.servlet.session.timeout` | `24h`（`MOSS_PORTAL_SESSION_IDLE`） | Tomcat 会话空闲 |
| `server.servlet.session.cookie.secure` | `false`（`MOSS_PORTAL_COOKIE_SECURE`） | staging/生产 `true` |
| `moss.portal.host.idle` | `30m` | Host 空闲回收 |
| `moss.portal.host.reap-interval` | `1m` | reaper |
| `moss.portal.host.start-timeout` | `240s`（`MOSS_PORTAL_HOST_TIMEOUT`） | 启动总预算（URL + runtimeReady） |
| `moss.portal.host.max-active` | `5` | 活跃 Host 上限；超出 `FAILED/capacity` |
| `moss.portal.host.max-starting` | `2` | 并发启动上限；超出 `FAILED/busy` |
| `moss.portal.host.profile` | `moss-web` | DSH profile |
| `moss.portal.host.command` | `dsh` | `dsh web` 命令 |
| `moss.portal.host.cwd` / `root` | 当前目录 | DSH 工作目录/根 |
| `moss.portal.host.module-root` | 当前目录 | 含 `web/src/install-profile.mjs` 的 Moss 仓库根 |
| `moss.portal.host.port` | `0` | Host 端口（回环） |
| `moss.portal.host.tool-guard-allow` | `read,glob,grep`（`MOSS_PORTAL_TOOL_GUARD_ALLOW`） | M1 UAT 只读工具 allowlist |
| `moss.portal.storage.root` | `${user.home}/.moss/portal`（`MOSS_PORTAL_STORAGE_ROOT`） | Workspace 根 |
| `moss.portal.storage.file-isolation` | `required`（`MOSS_PORTAL_FILE_ISOLATION`） | M1 staging 只能显式 `off`，启动打印警告 |
| `moss.portal.db.*` | 空 | 复用 `MossConfig` 的 PG 参数；空则内存 |
| `moss.portal.dsh.*` | 同 `MossConfig` | DSH baseHome/provider/model/key |

### 11.2 OIDC / Grand Theory

| 配置 | 说明 |
|---|---|
| `MOSS_OIDC_ISSUER` | `https://id.staging.skillmasterai.com` |
| `MOSS_OIDC_CLIENT_ID` | `moss-web` |
| `MOSS_OIDC_CLIENT_SECRET` | 与 Grand Theory `PLATFORM_OIDC_MOSS_CLIENT_SECRET` 相同；只在私有部署环境 |
| `MOSS_OIDC_REDIRECT_URI` | `https://<moss-host>/login/oauth2/code/grandtheory` |
| `MOSS_PORTAL_BASE_URL` | `https://<moss-host>` |
| `MOSS_PORTAL_ALLOWED_SUB` | 测试用户 `prn_...` |
| `MOSS_PORTAL_COOKIE_SECURE` | staging `true` |

Spring Boot 仍使用 `server.port`、`server.forward-headers-strategy=framework`、`spring.threads.virtual.enabled=true`。M1 关闭响应压缩（`server.compression.enabled=false`），避免 SSE/流式被缓冲；DSH 静态资源小，压缩收益不值得这个风险。

## 12. Grand Theory 跨仓改动

Grand Theory 当前只注册三个 client（web/cli/admin），且 `PlatformProperties.Oidc` 是固定字段。v10 需要第四个 `moss-web` client。

### 12.1 代码

- `PlatformProperties.Oidc` 增加：`mossClientId`、`mossClientSecret`、`mossRedirectUri`、`mossSystemKey`。
- `systemKeyFor` 增加 moss → `mossSystemKey`（默认 `moss`）。
- `OidcConfig.registeredClientRepository` 增加 `client(mossClientId, mossClientSecret, mossRedirectUri, true, "PLATFORM_OIDC_MOSS_CLIENT_SECRET")`。
- 复用现有 `client()`：授权码 + PKCE、`requireAuthorizationConsent(false)`、access 10m、refresh 8h、secret required off-loopback。
- 保持现有安全约束：moss client id 不能与 web/cli/admin 重复；`mossSystemKey` 不能等于 admin system key（否则 Moss 的 `admin` 角色会穿过平台门）。
- `application.yml` 增加 `moss-client-id` / `moss-client-secret` / `moss-redirect-uri` / `moss-system-key` 的环境变量占位。
- 测试 `OidcConfigTest`：moss client 注册、PKCE/无 consent、`aud=moss`、client id 不重复。

### 12.2 staging 配置（私有仓）

```text
PLATFORM_OIDC_MOSS_CLIENT_ID=moss-web
PLATFORM_OIDC_MOSS_CLIENT_SECRET=<secret>       # 与 Moss 的 MOSS_OIDC_CLIENT_SECRET 一致
PLATFORM_OIDC_MOSS_REDIRECT_URI=https://<moss-host>/login/oauth2/code/grandtheory
PLATFORM_OIDC_MOSS_SYSTEM_KEY=moss
```

平台侧还要：登记 `moss` 系统、`moss` 角色，给测试 Principal active grant；写操作走管理 API 或 staging 运维脚本，证据入 v10 test-plan。

### 12.3 边界

- Grand Theory 仍是唯一 IdP；Moss 不接飞书。
- Moss 只消费 `iss`/`aud`/`sub`/`name`/`roles`；不查询 Grand Theory 数据库。
- Grand Theory 的 OIDC 授权码/refresh 目前是内存实现，重启丢 in-flight；M1 接受。

## 13. 安全边界

- **DSH token/Cookie 只在服务端**：launch token 只在 `DshWebHost` 与 `DshCookieJar` 内存；Cookie 不落日志/PG/浏览器。
- **浏览器只持有 `MOSS_SESSION`**：HttpOnly、SameSite=Lax、生产 Secure；不出现 DSH token。
- **Host 只绑回环**：BFF 是唯一入口；Host 不接受公网连接。
- **OIDC secret 只在部署环境**：公开仓只有占位；staging 配置在私有仓。
- **CSRF/Origin**：portal 表单有 CSRF；DSH 数据面靠 SameSite + Origin 校验；WS 握手校验 Origin。
- **错误页**：不显示堆栈、token、Cookie、内部 URL。
- **M1 文件隔离**：Host 与 portal 同 UID；portal 在 `file-isolation=required` 时 **fail-fast 拒绝启动**（与 `moss web` 同口径），staging 只能显式 `off` 并打印警告；不是生产隔离，不能宣称。
- **M1 多租户**：只允许一个 `sub`；M2 才有多 Principal 与 per-Principal UID/`DSH_HOME`。
- **审计脱敏**：`portal_events` 只存 `sub`/原因码；不存 token、Cookie、消息正文、工具参数。

## 14. 分期

| 阶段 | 内容 | 可验证 |
|---|---|---|
| P0 | `core/portal` 模块、Spring Boot 骨架、Thymeleaf 五页、ArchUnit | 应用启动、页面渲染、无 OIDC 时 302 |
| P1 | Spring Security OAuth2 client、PKCE、ID/access token 校验、Principal resolve、会话 | 本地 fake OIDC / staging 登录 |
| P2 | `DshWebHost` 抽取、HostManager、懒启动、空闲回收 | Fake Host 启停/复用/回收 |
| P3 | DSH Cookie jar、HTTP 反代、根路径挂载（内部 `/workbench/` 前缀） | DSH UI 加载、静态资源、API |
| P4 | WebSocket 桥、SSE、starting 页、错误映射 | 一轮对话、刷新恢复、断线 |
| P5 | V6 审计、staging E2E、回归、证据 | A1–A8 |

## 15. 测试接缝（第 4 关展开）

- 单元：access token validator（iss/aud/exp/roles/sub）、PKCE resolver、session absolute timeout、HostManager 状态机/并发/空闲、DshCookieJar、代理头过滤/路径剥离、WS 桥背压、Thymeleaf 页面。
- 集成：`@SpringBootTest` + 假 OIDC（或 mock validator）+ 假 Host；登录、`/portal`、根路径 DSH 代理、401/403、logout。
- PG：V6 迁移、`JdbcPortalEventStore`、内存/PG 契约。
- staging E2E：真实 Grand Theory + 飞书 + 真实 DSH；证据含登录、回调、`/portal`、根路径 DSH 一轮、登出、空闲回收。
- 回归：`mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`python3 scripts/check_docs.py`。

## 16. 验收映射

| # | 设计落点 |
|---|---|
| A1 | `/` 302 Grand Theory；页面无用户名/密码；`/portal` 只显示 `name`（缺失时固定文案），不显示 `sub`/技术 ID |
| A2 | `TenancyService.resolve` 首次 provision；第二次复用；`provider=grandtheory` |
| A3 | `POST /portal/enter` → Host READY → `/` 一轮；`web_turns` principal 正确 |
| A4 | `/logout` 只清会话；Host 仍存活；30m reaper 写 `HOST_IDLE_REAPED` |
| A5 | access token 无 `moss` 角色 / `sub` 不在 allowlist → `/403`，不启动 Host |
| A6 | launch token/DSH Cookie 只在服务端；日志/证据扫描为空；Host 只绑回环 |
| A7 | 24h 空闲 / 7d 绝对；refresh 8h；重启后重登 |
| A8 | `mvn verify`、Node 测试、`check_docs`；`core/domain` 未改 |

## 17. 风险

- **Spring Security 版本**：Boot 4.1.1 / Security 7 的 PKCE customizer、OIDC decoder API 需实现时验证；若 API 变化，退回自定义 `OAuth2AuthorizationRequestResolver`。
- **ID token vs access token audience**：ID token `aud=moss-web`，access token `aud=moss`；必须分别校验，不能只依赖默认 OIDC 校验。
- **DSH Cookie authority**：DSH Cookie 绑定 hostname:port；BFF 必须用 `Host: 127.0.0.1:<port>` 做 exchange，并固定注入同一 Cookie。若 DSH 版本改变 Cookie 语义，契约测试先红。
- **前缀代理**：DSH `frontend-static` 支持 `<base href="./">` + 相对 `./api/remote.mux`；若 stock UI 仍产生绝对路径，需最小重写，先实测再写死。
- **Host 启动时间**：URL/runtimeReady 预算默认 240 秒；profile 首次安装另设 `max(start-timeout, 2min)` 且不计入该预算，最坏总等待约 480 秒。`/portal/starting` 轮询；失败要能重试，不能把用户卡在空白页。
- **单 JVM 内存**：会话/Host 重启即丢；M1 接受，M2 再持久化。
- **Grand Theory 跨仓**：client 注册、staging 部署、测试用户授权是前置；未完成时 M1 只能用 fake OIDC 验证。
- **M1 同 UID**：Host 与 portal 同 UID；staging 只能 `MOSS_PORTAL_FILE_ISOLATION=off`（或 `moss.portal.storage.file-isolation=off`），不能当生产隔离。
- **WS 背压**：浏览器/上游任一侧慢，必须 `request(1)` + 发送缓冲上限；否则内存增长。
- **根路径自动启动**：`GET /` 会为已登录用户自动 provision/启动 Host；跨站顶层导航或浏览器预取可能替用户拉起 Host。M1 接受该自服务资源副作用（单 Principal、空闲回收），不为此增加 CSRF 或额外节流。
- **Host 空闲判定**：ping/pong 不算活动；否则挂着的 WS 永不回收。

## 18. 已决（所有者确认）

以下在 ADR 0009 与 interface v1.1 中已确认，不再是待决问题：

1. 接受 `core/portal` 新模块 + `PortalEventStore` 新端口 + V6 `portal_events`。
2. 接受 Host 懒启动：登录不启动，首次访问 `/`（含从 `/portal` 点“进入工作台”）才启动。
3. 接受 M1 不建 PG Host registry / portal session。
4. 接受 Grand Theory 用第四个固定 client（`moss-web`），不重构为通用 client 列表。
5. 接受根路径 DSH + 内部 `/workbench/` 前缀反代（不做全站路径重写）。
