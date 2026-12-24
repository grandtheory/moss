# v26 登录入口 · 技术设计

> 输入：[需求](prd.md)。本设计只回答“怎么做”；范围与验收以 PRD 为准。

## 架构

### 组件与边界

```text
浏览器 / TWA
   │  GET / 或 /portal（无 Moss 会话）
   ▼
MossAuthenticationEntryPoint / MossTokenRefreshFilter / MossSessionAbsoluteTimeoutFilter
   │  写入 moss.loginTarget / moss.silentLogin，清 silentAttempted
   ▼
/oauth2/authorization/grandtheory
   │  SilentAwareAuthorizationRequestResolver 读取 silentLogin，附加 prompt=none
   ▼
Grand Theory（Spring Authorization Server 7.1.1）
   ├─ GT 会话有效 ── code ──▶ Moss callback ──▶ MossAuthenticationSuccessHandler
   │                                            silent=true → /（Host 自动启动）
   └─ GT 无会话 ── error=login_required ──▶ MossAuthenticationFailureHandler
                                               清 silentLogin、置 silentAttempted
                                               → /oauth2/authorization/grandtheory（普通授权）
                                               → 飞书 → Moss callback → /portal
```

- **入口**：`MossAuthenticationEntryPoint` 负责未登录的 HTML 请求；`MossTokenRefreshFilter` 负责 refresh 失败；`MossSessionAbsoluteTimeoutFilter` 负责绝对超时。三者统一调用新的 `MossLoginRedirects.beginLogin`，避免三套规则漂移。`PortalController` 里 `user == null` 的守卫在安全链下不可达，不纳入登录入口统一逻辑。
- **静默标记**：`MossSessionAttributes` 新增 `moss.loginTarget`、`moss.silentLogin`、`moss.silentAttempted`。会话属性只用于本次登录流程，成功后清除。
- **授权请求**：新增 `SilentAwareAuthorizationRequestResolver`，包装 `DefaultOAuth2AuthorizationRequestResolver`；只在 `moss.silentLogin=true` 时给 `additionalParameters` 加 `prompt=none`，保留原有 PKCE 参数。`MossSecurityConfig` 仍用 `OAuth2AuthorizationRequestCustomizers.withPkce()` 配置 delegate。
- **成功落点**：`MossAuthenticationSuccessHandler` 读取三个会话属性后清除，按规则跳转；不再无条件跳 `/portal`。
- **失败回退**：`MossAuthenticationFailureHandler` 在 `silentLogin=true` 且错误码是 `login_required`、`interaction_required` 或 `consent_required` 时，只回退一次到普通授权，不写 `LOGIN_DENIED`；其它错误保持现有 403/错误页。`silentAttempted=true` 时普通登录失败直接进错误页，不再回到静默探测。
- **工作台入口**：`PortalController.root` 已有 `ensureStarted` + `/portal/starting` 轮询；静默成功跳 `/` 即可自动启动 Host，无需改 Host 生命周期。`starting.html` 的会话失效兜底改为回到 `/`；`403/logged-out/error` 的重登链接改为 `/portal`，让这些路径都经过 `beginLogin`，不再直接访问授权端点。
- **GT**：GT 仓 `platform/src/main/resources/application.yml` 把 `server.servlet.session.timeout` 设为 `24h`，`server.servlet.session.cookie.max-age` 设为 `24h`。GT 的 `JSESSIONID` 因此成为 24h 持久 Cookie。不改 GT 业务逻辑、不新增 claim。

### 为什么不直接“看前置页面”

Moss 服务端只能看到 GT 的回调，看不到浏览器是否经过飞书页面；浏览器同源策略也不允许 Moss 读取跨域历史。`prompt=none` 是等价的可观测信号：GT 能无交互完成，说明没走飞书；返回 `login_required`，说明需要飞书。

### Spring Security 7.x 的 `prompt=none` 顺序问题

Spring Security 7.x 把 `OAuth2AuthorizationEndpointFilter` 排在 `AuthorizationFilter` 之后（MFA 相关改动，上游 issue #18647）。GT 的授权链是 `anyRequest().authenticated()` + 飞书 `LoginUrlAuthenticationEntryPoint`，所以未登录的 `prompt=none` 请求会先被 `AuthorizationFilter` 拒绝并跳飞书，SAS 根本来不及返回 `login_required`。不处理这一点，Moss 会永远走飞书，静默探测与“人工登录落 Portal”的区分全部失效。

GT 授权链因此增加一条窄放行规则（`OidcConfig.silentAuthorizationProbe()`）：

```java
.authorizeHttpRequests(requests -> requests
        .requestMatchers(silentAuthorizationProbe()).permitAll()
        .anyRequest().authenticated())
```

- 只匹配 `GET /oauth2/authorize` 且 `prompt=none` 的请求。
- 未登录的探测请求放行到 SAS，由 `OAuth2AuthorizationCodeRequestAuthenticationProvider` 返回 `login_required`，再由授权端点过滤器重定向回 Moss 的 `redirect_uri`。
- 不带 `prompt=none` 的未登录授权请求仍被 `AuthorizationFilter` 拦下，走飞书登录，既有登录行为不变。
- 这是 GT 安全配置改动，不是业务逻辑；`OidcConfigTest` 断言匹配范围。

## 数据模型

不改数据库、不改表结构、不新增迁移。

### Moss 会话属性

| 属性 | 值 | 写入 | 读取/清除 |
|---|---|---|---|
| `moss.loginTarget` | `/` 或 `/portal` | 入口/refresh 失败/绝对超时 | 登录成功清除 |
| `moss.silentLogin` | `true` / `false` | 每次开始登录时置 `true` | resolver 读取；成功/失败回退时清除 |
| `moss.silentAttempted` | `true` / `false` | `login_required` / `interaction_required` / `consent_required` 回退前置 `true` | 登录成功清除；普通登录最终失败清除；新登录开始时清除 |

- 目标只允许 `/` 和 `/portal`，其它路径一律归一到 `/`，避免开放重定向。
- `/portal` 与 `/portal/` 保留 `/portal`；`/portal/starting`、`/portal/**` 等归一到 `/`，回到工作台入口重新启动。
- `MossSessionAttributes` 只新增常量，不改变已有 `PRINCIPAL_ID` / `SUBJECT` / `NAME` / `LOGIN_AT`。

### 审计

- 成功：`LOGIN_SUCCEEDED` 的 `detail` 写 `silent`（静默探测成功）、`fallback`（`login_required`/`interaction_required`/`consent_required` 回退后普通授权成功）或 `manual`（直接普通授权成功）。
- 失败：沿用 `LOGIN_DENIED`，`detail` 是稳定错误码；静默探测的 `login_required` 是正常中间态，不写 `LOGIN_DENIED`。
- 不新增 `PortalEventType`，不改 `portal_events` 表；不记录 token、Cookie、`sub` 以外的敏感值。

### GT

- 无表、无实体变更。
- `JSESSIONID` 由容器写入 `Max-Age=86400`；会话空闲 24h 后失效。
- 该配置对所有 GT 客户端生效（管理面、CLI、Moss），是 PRD 已确认的取舍。

## 接口

### 对外路径

不新增公开端点。沿用：

| 路径 | 变化 |
|---|---|
| `/` | 不变：已登录且 Host READY 直接反代；否则自动启动并转 `/portal/starting` |
| `/portal` | 不变：显式访问时仍是控制页，登录成功后按 `loginTarget=/portal` 留在原地 |
| `/oauth2/authorization/grandtheory` | 内部按会话标记决定是否附加 `prompt=none`；URL 形状不变 |
| `/login/oauth2/code/grandtheory` | 不变；成功/失败落点由处理器决定 |
| `/portal/starting` | 不变；轮询 READY 后 `location.replace('/')` |

### 授权请求

- `SilentAwareAuthorizationRequestResolver` 在 `moss.silentLogin=true` 时给授权请求加：
  - `prompt=none`
- 普通授权不带 `prompt` 参数。
- PKCE 参数（`code_challenge`、`code_challenge_method`）保持不变。

### 落点矩阵

| `moss.loginTarget` | 本次结果 | 落点 |
|---|---|---|
| `/` | 静默成功 | `/`（Host 未启动则自动启动） |
| `/` | `login_required` → 普通授权成功 | `/portal` |
| `/portal` | 静默成功 | `/portal` |
| `/portal` | `login_required` → 普通授权成功 | `/portal` |
| 任意 | `access_denied` / `invalid_grant` | `/403` |
| 任意 | 其它登录失败 | `/error?code=<稳定错误码>` |
| 任意 | 无会话标记（直接访问授权端点/测试） | `/portal`（保持现有默认） |

### 错误处理

- `login_required` / `interaction_required` / `consent_required` 且 `moss.silentLogin=true`：清 `silentLogin`、置 `silentAttempted=true`，302 到 `/oauth2/authorization/grandtheory`；最多一次。GT 7.1.1 实际会返回 `login_required` / `consent_required`；`interaction_required` 是防御性兼容分支。
- `silentAttempted=true` 的普通登录失败：清标记，按现有 `access_denied`/`invalid_grant` → `/403`，其它 → `/error`。
- 非 `login_required`/`interaction_required`/`consent_required` 的静默失败：只有 GT 把 OAuth2 错误码回调给 Moss 时才进现有错误页；浏览器到 GT 段的网络失败/5xx 不经过 Moss 回调，Moss 不介入，也不会形成循环。
- 所有重定向目标来自白名单常量，不接受请求参数拼接。

### GT 配置契约

```yaml
server:
  servlet:
    session:
      timeout: 24h
      cookie:
        max-age: 24h
```

- `timeout` 是空闲超时；`cookie.max-age` 让 `JSESSIONID` 在 Chrome/TWA 被杀后仍保留 24h。
- 生产/预发由 GT 仓的同一份 `application.yml` 生效；不改部署脚本和 workflow。
- 授权链另有一条窄放行规则：`GET /oauth2/authorize` + `prompt=none` 允许未登录进入 SAS；普通授权仍跳飞书。
- 合并/部署顺序：先合 GT 配置与窄放行规则并部署，再合/部署 Moss。Moss 先上线也不会坏：GT 没有窄放行规则时，Moss 的探测会被飞书入口接走，用户仍能登录，只是落点与审计区分不准确；因此 GT 必须同批上线。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| P1 | GT `application.yml` session 24h、窄放行规则 + 配置/匹配断言测试；Moss 入口/成功/失败处理器、resolver、refresh/绝对超时入口、`starting`/错误页重登入口、单元测试 | A5–A9、A11–A13；A1–A4 的处理器/落点单测；GT 配置与放行规则测试 |
| P2 | 真实 GT/飞书 + 浏览器/TWA 走查：24h 内静默、24h 后飞书、显式 `/portal`、防循环、既有重登入口 | A1–A13 中需要真实环境的端到端部分；证据存 `evidence/` |

本单元不新建表、不改部署环境变量、不改 DSH/Host 协议。两个仓各一个 PR，PR 描述互相链接。

## 开放问题

1. **Q1**：静默探测是否也用于 JSON/API 请求？（已定：不。API 仍返回 401 JSON，由 SPA 刷新页面后走 HTML 入口；避免 API 请求触发浏览器级重定向。）
2. **Q2**：`consent_required` 是否按 `login_required` 回退？（已定：是，见 A6 与“错误处理”。GT `moss-web` 已关闭 consent，出现它说明配置漂移；回退一次给用户可见的登录，比直接错误页更可恢复。）
3. **Q3**：静默 `login_required` 是否写审计？（已定：不写 `LOGIN_DENIED`，只在最终成功写 `LOGIN_SUCCEEDED detail=silent/fallback/manual`，见“审计”。）
4. **Q4**：`/portal/starting` 作为登录目标时怎么落？（已定：归一到 `/`，让 `/` 重新 `ensureStarted`，见“数据模型”。）
5. **Q5**：Moss 登出后 24h 内再打开，GT 会话仍有效，会静默登回并进工作台；是否本版处理？（已定：不处理，保持“Moss 登出不结束 GT”的既有语义；写进测试方案的已知问题，真正全局登出另立版本。）
