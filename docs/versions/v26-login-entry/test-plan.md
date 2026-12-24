# v26 登录入口 · 测试方案

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 | T1、T2 |
| A2 | T3 |
| A3 | T4 |
| A4 | T5 |
| A5 | T6 |
| A6 | T6、T7 |
| A7 | T8 |
| A8 | T9 |
| A9 | T10 |
| A10 | T11 |
| A11 | T12 |
| A12 | T13 |
| A13 | T14 |

## 用例

### T1 · 静默成功 + Host 未启动：直接进启动页，不经过 Portal

- 前置：Moss 无会话；GT 会话有效（`prompt=none` 能成功）；`moss.loginTarget=/`；Host 为 `NEW`。
- 步骤：请求 `/`；完成 OIDC 回调；观察落点；观察 `/portal/host-status` 与最终页面。
- 期望：回调后 302 到 `/`；`/` 302 到 `/portal/starting`；Host READY 后 starting 页 `location.replace('/')` 进入工作台；全程不出现 `/portal` 控制页（允许 `/portal/starting` 启动页），不需要点击“进入工作台”。

### T2 · 静默成功 + Host 已就绪：直接进工作台

- 前置：同 T1，但 Host 为 `READY`。
- 步骤：请求 `/`；完成静默回调；观察落点。
- 期望：回调后 302 到 `/`；`/` 直接转发 `/workbench/`；不出现 `/portal` 控制页。

### T3 · GT 无会话：飞书登录后落 Portal

- 前置：Moss 无会话；GT 无会话（`prompt=none` 返回 `login_required`）；`moss.loginTarget=/`。
- 步骤：请求 `/`；观察第一次授权返回；完成飞书登录；观察落点。
- 期望：第一次授权返回 `login_required`；Moss 只回退一次到普通授权；飞书登录成功后 302 到 `/portal`；不进入 `/`，不出现循环。

### T4 · 显式 `/portal` + 静默成功：仍留 Portal

- 前置：Moss 无会话；GT 会话有效；用户直接访问 `/portal`。
- 步骤：请求 `/portal`；完成静默回调；观察落点。
- 期望：回调后 302 到 `/portal`；控制页正常渲染；不被强制送到 `/`。

### T5 · 显式 `/portal` + 飞书：仍留 Portal

- 前置：Moss 无会话；GT 无会话；用户直接访问 `/portal`。
- 步骤：请求 `/portal`；完成 `login_required` 回退与飞书登录；观察落点。
- 期望：登录成功后 302 到 `/portal`；控制页正常渲染。

### T6 · `login_required` 只回退一次，普通登录失败不循环

- 前置：Moss 无会话；GT 无会话；飞书登录会失败（或使用测试账号触发失败）。
- 步骤：请求 `/`；静默探测返回 `login_required`；普通授权失败；观察重定向次数与落点。
- 期望：`login_required` 只触发一次回退；回退过程中 `silentAttempted=true`；普通登录失败后到 `/error?code=<稳定错误码>`（或 `access_denied`/`invalid_grant` 到 `/403`），最终 `silentAttempted` 被清除；不再回到 `/oauth2/authorization/grandtheory` 形成循环。

### T7 · 静默错误分类：回退类只回退一次，非回退类进错误页

- 前置：Moss 无会话；用测试桩/故障注入让 GT 返回 `server_error`、`interaction_required` 或 `consent_required`；另准备一次浏览器直连 GT 段网络失败。
- 步骤：请求 `/`；观察静默探测结果；观察落点。
- 期望：`interaction_required`/`consent_required` 按一次回退处理；GT 返回的 `server_error` 进稳定错误页；浏览器到 GT 段的网络失败/5xx 不经过 Moss 回调，由浏览器/GT 处理，Moss 不形成循环；用户可手动重试。

### T8 · Moss 会话仍有效：不发起静默探测

- 前置：Moss 会话有效；GT 会话状态任意。
- 步骤：请求 `/`、`/portal`、`/workbench/`；观察是否出现 `/oauth2/authorization`。
- 期望：不出现授权跳转；`/` 按 Host 状态直接进工作台或启动页；`/portal` 正常渲染；原有 refresh 行为不变。

### T9 · refresh 失败触发的登录：同样走静默探测与目标页

- 前置：Moss 会话已存在但 access/refresh 已失效；用户从 `/workbench/` 发起页面请求；GT 会话有效/无效各一次。
- 步骤：触发 `MossTokenRefreshFilter` 的 `expire`；观察是否带 `prompt=none`；观察落点。
- 期望：GT 有效 → 静默成功回 `/`；GT 无效 → `login_required` → 飞书 → `/portal`；不会因为没有入口页而跳过探测。

### T10 · 审计区分静默/普通，且不含敏感值

- 前置：完成 T1、T3、T6 各一次，并直接访问 `/oauth2/authorization/grandtheory`（无会话标记）完成一次普通成功；可查询 `portal_events` 或测试用审计桩。
- 步骤：查询 `LOGIN_SUCCEEDED` / `LOGIN_DENIED` 的 `detail`；`grep` 审计/日志中的 token/Cookie。
- 期望：静默成功 `detail=silent`；回退后的普通成功 `detail=fallback`；直接普通成功 `detail=manual`；最终失败 `detail` 是稳定错误码；静默 `login_required` 不写 `LOGIN_DENIED`；审计与日志不含 token、Cookie、authorization code 明文。

### T11 · GT 会话 24h：Cookie 与配置

- 前置：GT 仓 `application.yml` 已改为 `session.timeout=24h`、`cookie.max-age=24h`；本地/预发 GT 可启动。
- 步骤：完成一次 GT 登录；用 `curl -D` 或浏览器 DevTools 查看 `JSESSIONID` 的 `Max-Age`/`Expires`；等待/模拟空闲超过 30 分钟再请求 `/oauth2/authorize`；检查 `prompt=none` 是否仍成功。
- 期望：`Set-Cookie: JSESSIONID=...; Max-Age=86400`（或等效 `Expires`）；30 分钟后 GT 会话仍有效，`prompt=none` 仍能静默返回 code；24 小时后过期需要飞书。**24 小时真实等待不在自动化内；若未等待，结果记“部分通过/未执行”，只记录配置与 Cookie 证据。**

### T12 · 回归：登出、refresh、Host、Portal 控制页

- 前置：可用测试账号；Host 可启动/回收。
- 步骤：登出；重新登录；等待/模拟 refresh；让 Host 空闲回收后从 `/` 重新进入；显式访问 `/portal` 并点退出。
- 期望：登出只清 Moss 会话；refresh 仍静默续期；Host 回收后 `/` 能自动启动；Portal 控制页状态、退出按钮与文案不变；既有登录失败路径仍工作。

### T13 · 既有重登入口走受保护入口

- 前置：本地 portal；模板已渲染。
- 步骤：渲染 `/portal/starting`、`/403`、`/logged-out`、`/error?code=server_error`；检查脚本与链接目标。
- 期望：`starting` 的会话失效分支使用 `location.replace(workbenchUrl)`（渲染值为 `/`）；脚本内所有 `const` 名称无重复，`workbenchUrl`/`entryUrl` 的渲染值分别是 `/`、`/portal`；`403`/`logged-out`/`error` 的重新登录链接指向 `/portal`；这些页面不再直接出现 `/oauth2/authorization/grandtheory`。

### T14 · GT 未登录 `prompt=none` 放行到授权端点

- 前置：GT 仓已加窄放行规则；本地或预发 GT 可启动；`moss-web` client 可用。
- 步骤：未带 GT `JSESSIONID` 请求 `GET /oauth2/authorize?...&prompt=none`；再请求同一端点但不带 `prompt=none`。
- 期望：带 `prompt=none` 的请求通过授权检查，SAS 返回 `302` 到 Moss 的 `redirect_uri`，带 `error=login_required` 与 `state`，不跳飞书；不带 `prompt=none` 的请求仍被登录入口拦下并跳飞书。

## 环境与数据

- **本地 Moss**：JDK 25、Maven 3.9+；`mvn -B -f core/pom.xml verify`；Docker 未启动时 PG 用例记“未执行”，不冒充通过。
- **本地/预发 GT**：GT 仓 `platform` 用 `./mvnw -B test`；预发 GT 部署后再做 T11 的真实 Cookie/30 分钟验证。
- **浏览器**：Chrome 无痕窗口用于“无 Moss 会话”；DevTools 删除 `JSESSIONID` 用于“GT 无会话”。
- **TWA**：生产或预发 APK；先用 `adb shell am force-stop com.android.chrome` 模拟 Chrome 被杀，再重开 Moss；记录是否出现 `/portal`。
- **数据**：使用所有者提供的 Moss 测试账号与 `v26 UAT <日期>` 项目/会话；不改/不删既有数据；结束后归档测试项目。
- **证据**：`curl -D`、浏览器 Network/DevTools、`adb logcat` 关键段、测试输出；存 `docs/versions/v26-login-entry/evidence/`；不贴 token、Cookie、authorization code、账号敏感信息。
- **清理**：关闭无痕窗口；如改了测试账号 GT 会话，按需重新登录；归档测试项目。

## 结果

实现完成后填写；未执行写“未执行”，不写“应该没问题”。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 部分通过：落点与静默标记有单测/集成覆盖；真实浏览器/TWA 未执行 | `evidence/local-2026-12-13.md` |
| T2 | 部分通过：静默成功落 `/` 有单测；真实 Host READY 转发未走查 | `evidence/local-2026-12-13.md` |
| T3 | 部分通过：真实安全链 `login_required` 回退有集成测试；真实飞书未执行 | `evidence/local-2026-12-13.md` |
| T4 | 部分通过：显式 `/portal` 静默成功落点有单测；浏览器未走查 | `evidence/local-2026-12-13.md` |
| T5 | 部分通过：显式 `/portal` 回退成功落点有单测；真实飞书未执行 | `evidence/local-2026-12-13.md` |
| T6 | 部分通过：只回退一次、回退后失败不二次回退、`access_denied`/`invalid_grant` 落 `/403` 有集成/单测；真实飞书失败未执行 | `evidence/local-2026-12-13.md` |
| T7 | 部分通过：`interaction_required`/`consent_required`/`server_error` 失败分支有单测；故障注入与浏览器网络失败未执行 | `evidence/local-2026-12-13.md` |
| T8 | 部分通过：现有会话/页面测试回归通过；真实 GT 会话未走查 | `evidence/local-2026-12-13.md` |
| T9 | 部分通过：refresh 失败入口写目标页/静默标记有单测；真实 token 过期未执行 | `evidence/local-2026-12-13.md` |
| T10 | 部分通过：审计 detail `silent`/`fallback`/`manual` 有单测；PG 审计表未验证（Docker 未启动） | `evidence/local-2026-12-13.md` |
| T11 | 未执行：GT 配置已改且 `./mvnw test` 通过；部署后的 `Set-Cookie`、30 分钟/24 小时未验证 | `evidence/local-2026-12-13.md` |
| T12 | 部分通过：现有登出/refresh/Host/Portal 测试回归通过；真实 TWA 未走查 | `evidence/local-2026-12-13.md` |
| T13 | 部分通过：模板 href 与 starting 脚本声明/取值有测试断言；真实浏览器执行未走查 | `evidence/local-2026-12-13.md` |
| T14 | 部分通过：GT 匹配规则有单测；真实 GT 的 `login_required` 回调未执行 | `evidence/local-2026-12-13.md` |

## 已知问题

- Moss 登出不结束 GT 会话：登出后 24h 内再打开仍会被 GT 静默登回来，并按本版规则进入工作台。真正全局登出（RP-initiated logout）不在本版范围。
- GT 平台部署/重启会清空 Tomcat 内存会话；即使未满 24h，`prompt=none` 也会 `login_required` 并落 Portal。GT 会话持久化不在本版范围。
- 同一浏览器多标签同时进入登录：Spring Security 的会话级 authorization request 只有一个，登录标记也是会话级；并发标签会互相覆盖，可能有一个标签落错误页。这是既有 OAuth2 会话约束，本版不改变。
- `JSESSIONID` 的 `Max-Age` 从建 Cookie 起算 24h，不随请求续期；连续在线超过 24h 的浏览器会在下一次请求丢 Cookie（服务端会话仍按 24h 空闲计时）。24h 内的空闲场景不受影响。
- Moss 空闲超时与 GT 空闲超时都是 24h：如果两端都已空闲超过 24h，`prompt=none` 会返回 `login_required` 并落 `/portal`，这是 A2 的预期行为；静默直达主要覆盖“Moss 会话丢失但 GT 仍在 24h 窗口内”（Chrome/TWA 被杀、部署重启、早于 GT 的 Moss 过期）。
- 如果静默探测在 GT 返回前被放弃（用户关标签），本次登录标记会留在 Moss 会话里；之后同一会话直接访问授权端点的边缘路径可能仍按静默处理。正常入口（`/`、`/portal` 及其重登链接）每次都会重写标记，不受影响。
- 24 小时空闲不等待测试；T11 只验证配置、Cookie 与 30 分钟后的行为，24 小时结果按实际等待情况记“部分通过/未执行”。
