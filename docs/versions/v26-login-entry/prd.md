# v26 登录入口 · 需求

> 状态：需求已确认（2026-12-13）。
>
> 关联：[v10 Moss Portal](../v10-moss-portal/prd.md)（登录、会话、Host 生命周期）、[v18 常驻会话与断线自愈](../v18-host-recovery/prd.md)（Host 空闲回收与自动刷新）、[v23 Android TWA](../v23-android-twa/prd.md)（App 重开与会话 Cookie）。
>
> 编号说明：v25 已被活动分支 `feat/v25-custom-prompts` 预留，本单元按空号使用 v26。

## 用户与场景

**用户**：每天用 Moss 工作台处理项目的员工，主要在 Android TWA 和桌面浏览器里使用。

**场景**：用户一天内不打开 Moss，Moss 的浏览器会话可能已经丢失（主要是 Chrome/TWA 被系统杀掉或部署重启；Moss 自身的空闲超时也是 24h），但 GT 登录会话仍在 24h 窗口内。用户再次打开 App 时，系统会静默把他登回来，不显示登录页。若 Moss 与 GT 都已因空闲超过 24h 失效，则按 A2 走飞书并落 `/portal`，这是预期行为。

**现在的问题**：静默登录成功后，Moss 固定把用户送到 `/portal` 控制页；如果工作台进程已经因为 8 小时空闲被回收，控制页只显示一个“进入工作台”按钮，用户必须再点一次。用户感觉像“被踢出来”，但实际上登录态已经被 SSO 恢复，只是入口多了一步。

**现在用什么替代**：用户只能手动点“进入工作台”；没有配置或开关能跳过这一步。

## 范围

### 做

1. **静默探测**：Moss 会话失效、需要重新授权时，先带 `prompt=none` 尝试 GT 静默登录，不直接进入普通授权流程。
2. **静默成功直接进工作台**：如果 GT 仍有会话，授权在无用户交互的情况下完成（没有经过飞书认证页），登录成功后回到 `/`；Host 未启动时由 `/` 自动启动并进入工作台，不经过 `/portal`，不需要点击。
3. **确实需要飞书时落 Portal**：如果 `prompt=none` 返回 `login_required`（GT 没有可用会话，必须走飞书认证），回退一次普通授权；用户完成飞书认证后，登录成功落 `/portal` 控制页。`interaction_required`、`consent_required` 按同样的回退类错误处理。
4. **显式打开 `/portal` 仍留 Portal**：用户主动访问 `/portal` 时，无论这次是静默 SSO 还是人工飞书登录，成功后都留在 `/portal`，不强制跳到工作台。
5. **防循环与失败处理**：回退类错误（`login_required`、`interaction_required`、`consent_required`）只回退一次；回退后的普通登录失败时进错误页，不能在同一次登录里反复探测。静默探测遇到网络、GT 5xx 等非回退类错误时，不形成重定向循环，按错误页或普通登录兜底（具体由技术设计定）。
6. **GT 登录会话 24 小时**：GT 平台的浏览器登录会话空闲超时从 Spring Boot 默认 30 分钟改为 24 小时，`JSESSIONID` 的 `Max-Age` 也设为 24 小时。这样用户在 24 小时内重新打开时，`prompt=none` 仍能静默成功，不落 Portal；超过 24 小时才需要飞书并落 `/portal`。
7. **GT 允许未登录的 `prompt=none` 探测进入授权端点**：Spring Security 7.x 把授权端点过滤器排在授权检查之后，未登录请求会先被 GT 的飞书登录入口截走，SAS 永远来不及返回 `login_required`（上游 issue #18647）。GT 授权链需加一条窄规则：只放行 `GET /oauth2/authorize` 且 `prompt=none` 的未登录请求；普通授权请求仍要求登录并跳飞书。这是 GT 安全配置改动，不改 GT 业务逻辑。
8. **保留现有语义**：Moss 会话仍有效时不发起登录；登出、refresh token 静默续期、Host 懒启动与 8 小时空闲回收的既有行为不变。
9. **既有重登入口走统一入口**：`starting.html` 在轮询发现会话失效时回到受保护的 `/`；`403.html`、`logged-out.html`、`error.html` 的“重新登录/重试登录”改为受保护的 `/portal`。不再直接访问授权端点，让这些兜底也写入静默标记与目标页。不改页面结构、文案或样式。
10. **审计可区分**：登录成功/失败审计里能看出这次是静默探测成功、回退到普通登录，还是普通登录失败；不记录 token 或 Cookie 明文。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 不改 Moss 会话时长（24h 空闲 / 7d 绝对）、refresh token 8h、access token 10m、Moss Cookie `Max-Age` | 本版只把 GT 登录会话拉到 24h，保证静默探测在一天内可用；Moss 自己的会话策略不在本版改动 | 需要把免登录从“静默 SSO 不打扰”提升到“连 SSO 都不触发”时 |
| 不改 Host 空闲回收 8h，不改成 24h | Host 生命周期是容量策略，和登录落点分开；静默路径通过 `/` 自动启动即可 | 所有者确认要让 Host 常驻一天、并接受内存占用时 |
| 不改 Portal 页面结构、文案、样式，不新增页面 | 这次只改跳转和登录状态；控制页仍是显式 `/portal` 的落点 | 需要重新设计控制页或首次登录引导时 |
| 不改 GT 业务逻辑，不新增 GT claim | 本版只改 GT 的 session 配置（空闲 24h、Cookie `Max-Age` 24h）和授权链的一条 `prompt=none` 窄放行规则；不改业务代码，也不新增 claim | 需要“认证方式”claim 时 |
| 不做 GT RP-initiated logout / 全局登出 | 当前 Moss 登出只清 Moss 会话；本版不改登出语义 | 需要“退出后不被 SSO 静默登回来”时 |
| 不做多账号 `select_account` / 账号切换 | 当前只有一个业务主体模型，没有多账号 UI | 引入个人多账号或租户切换时 |
| 不改 DSH / Host 协议、数据库、`core` 共享端口 | 与登录入口无关 | 有独立需求时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/portal/.../security/MossAuthenticationEntryPoint.java` | 是（portal 登录入口） | 所有需要登录的 HTML 请求 |
| `core/portal/.../security/MossAuthenticationSuccessHandler.java` | 是（portal 登录成功落点） | 所有 OIDC 登录 |
| `core/portal/.../security/MossAuthenticationFailureHandler.java` | 是（portal 登录失败分支） | 所有 OIDC 登录 |
| `core/portal/.../security/MossSecurityConfig.java` | 是（portal 安全链、授权请求定制） | 整个 portal |
| `core/portal/.../security/MossTokenRefreshFilter.java` | 是（refresh 失败后的登录入口） | 已登录请求 |
| `core/portal/.../security/MossSessionAbsoluteTimeoutFilter.java` | 是（绝对超时后的登录入口） | 已登录请求 |
| `core/portal/.../security/MossLoginRedirects.java` | 是（新增；三个登录入口共用） | portal 登录 |
| `core/portal/.../security/SilentAwareAuthorizationRequestResolver.java` | 是（新增；授权请求静默参数） | 所有 OIDC 登录 |
| `core/portal/.../security/MossSessionAttributes.java` | 是（登录会话属性） | portal 登录/会话 |
| `core/portal/src/main/resources/templates/portal/starting.html` | 否（会话失效跳转；不改变结构/文案/样式） | 启动页用户 |
| `core/portal/src/main/resources/templates/portal/{403,logged-out,error}.html` | 否（仅重登链接，不改变结构/文案/样式） | 错误/登出页用户 |
| `core/portal/src/test/.../security/*Test.java`、`web/PortalPagesTest.java` | 否（测试） | CI |
| `docs/versions/v26-login-entry/{prd,technical-design,test-plan}.md`、`evidence/` | 否（本单元文档与证据） | 所有人 |
| GT `platform/src/main/resources/application.yml`：`server.servlet.session.timeout=24h`、`cookie.max-age=24h` | 是（GT 所有客户端的登录会话） | GT 管理面、CLI、Moss |
| GT `platform/.../token/OidcConfig.java`：未登录 `prompt=none` 授权请求的窄放行规则 | 是（GT 授权链） | Moss 静默探测、GT 管理面登录 |
| GT `platform/src/test/.../token/OidcConfigTest.java`：放行规则断言 | 否（测试） | CI |
| GT `platform/src/test/.../config/SessionSettingsTest.java`：session 24h 配置断言 | 否（测试） | CI |

**共享面说明**：`core/portal` 的登录链、GT 的 session 配置与 GT 授权链的 `prompt=none` 窄放行规则（`OidcConfig.java`）都是共享面；本版不改 `core/domain`、`core/application` 端口，也不改 GT 业务逻辑（仅安全配置）。当前没有其他分支占用 `core/portal` 登录链、GT session 配置或 GT 授权链。

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 无 Moss 会话、GT 会话有效（24h 内）、目标是 `/`：`prompt=none` 静默成功，登录后落到 `/`；Host 未启动时自动启动，进入工作台，不出现 `/portal` 控制页（允许 `/portal/starting` 启动页），不需要点击。Host 在启动页轮询期间被空闲回收、页面回到 `/portal` 的竞态除外 | T1、T2 |
| A2 | 无 Moss 会话、GT 无可用会话（超过 24h 或 GT 会话已失效）、目标是 `/`：`prompt=none` 返回 `login_required`，回退一次普通授权；用户完成飞书登录后落 `/portal` | T3 |
| A3 | 用户显式打开 `/portal`：即使 `prompt=none` 静默成功，登录后仍留 `/portal`，不被强制送到 `/` | T4 |
| A4 | 用户显式打开 `/portal` 且需要飞书：普通登录成功后留 `/portal` | T5 |
| A5 | `login_required` 只回退一次；普通登录失败时进错误页，不出现 `/oauth2/authorization` 与 callback 的循环 | T6 |
| A6 | 静默探测遇到回退类错误 `login_required` / `interaction_required` / `consent_required` 时按 A5 回退一次；遇到 GT 返回的其它 OAuth2 错误（如 `server_error`）时进稳定错误页，不循环。浏览器到 GT 段的网络失败/5xx 不属于 Moss 回调，Moss 不介入。GT 7.1.1 实际只会返回 `login_required` / `consent_required`；`interaction_required` 为防御性兼容分支 | T6、T7 |
| A7 | Moss 会话仍有效时，不发起 `prompt=none`，也不改变现有直接进入/刷新的行为 | T8 |
| A8 | refresh token 失效触发的重新登录也走同一套静默探测与落点规则，不只覆盖首次页面访问 | T9 |
| A9 | 成功审计能区分静默成功、`login_required` 回退后成功、直接普通成功；最终失败记稳定错误码，回退中间态不单独记事件；审计不含 token/Cookie 明文 | T10 |
| A10 | GT 登录会话：服务端会话空闲 24h 后失效；`JSESSIONID` 的 `Max-Age=86400` 从创建起算、不随请求续期；24h 内重新打开 Moss 时 `prompt=none` 能静默成功 | T11 |
| A11 | 现有登出、refresh 续期、Host 启动/空闲回收、Portal 控制页行为回归通过 | T12 |
| A12 | 既有重登入口走受保护入口：`starting` 会话失效回 `/`；`403`/`logged-out`/`error` 的重新登录链接指向 `/portal`，不直接访问授权端点 | T13 |
| A13 | GT 对未登录的 `GET /oauth2/authorize?...prompt=none` 放行到授权端点，由 SAS 返回 `login_required`；不带 `prompt=none` 的未登录授权请求仍跳飞书 | T14 |

每条验收在测试方案里对应至少一个用例。Moss 侧逻辑可用 MockMvc/集成测试覆盖；T1–T14 的端到端部分均可能需要真实浏览器/TWA/GT/飞书/PG，具体以测试方案的“结果”表为准。

## 依赖与前置

- GT 使用 Spring Authorization Server 7.1.1；授权码请求支持 `prompt=none`，无会话时返回 `login_required`，且 `moss-web` client 已关闭 consent。
- Spring Security 7.x 把 `OAuth2AuthorizationEndpointFilter` 排在 `AuthorizationFilter` 之后，未登录的 `prompt=none` 请求会先被 GT 的飞书登录入口截走（上游 issue #18647）。因此 GT 必须先加“只放行未登录 `prompt=none` 授权请求”的窄规则，SAS 才能返回 `login_required`；普通授权仍跳飞书。
- GT 仓先合入 session 24h 与窄放行规则并部署，Moss 侧的静默探测才能生效；两个仓用同一分支名 `feat/v26-login-entry`，合并顺序写进技术设计。
- Moss 现有 OIDC client `grandtheory` 使用授权码 + PKCE；本版不新增 scope、不改 client secret。
- 现有登录成功处理器固定跳 `/portal`；现有 `/` 已自动 `ensureStarted` 并转 `/portal/starting`，静默路径复用这条入口。
- 本机验证环境：JDK 25、Maven 3.9+；Docker 未启动时 PG 用例按规范记“未执行”。真实 GT/飞书与 TWA 走查需要所有者在可用环境执行。
- 本版不新增数据库迁移、不改部署环境变量。
