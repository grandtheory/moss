# v10 Moss 门户 · 测试方案（M1）

- 状态：v1.0（2026-12-05），待执行（第 4 关）
- 需求：[prd.md](prd.md)
- 界面：[interface.md](interface.md)
- 技术设计：[technical-design.md](technical-design.md)
- 决策：[ADR 0009](../../decisions/0009-moss-portal-bff.md)
- 前置：v9 P0–P3 切片已通过（`mvn verify`、Node 插件测试、UAT）；Grand Theory staging 可部署 `moss-web` client

## 1. 范围

覆盖 M1：

- Grand Theory OIDC 登录、PKCE、ID/access token 校验、Moss 会话；
- `sub → Principal` 首次 provision 与后续复用；
- Host 懒启动、复用、空闲 30 分钟回收、登出不停 Host；
- 根路径 HTTP/WebSocket/SSE 反代（内部 `/workbench/` 前缀）；DSH token/Cookie 只在服务端；
- 24h 空闲 / 7d 绝对会话；access token 10m / refresh 8h；
- `portal_events`（V6）登录/登出/Host 生命周期审计；
- 产品文案与页面状态。

不覆盖：多 Principal、per-Principal UID、A2A/API、P4 的全部 DSH UI、生产公网 TLS、真实员工。

## 2. 验收映射

| 验收 | 用例 |
|---|---|
| A1 未登录不能进；登录只用 Grand Theory；页面无用户名/密码 | T0、T1、T9、T12 |
| A2 `sub` 首次 provision、后续复用；`provider=grandtheory` | T3、T9 |
| A3 登录后进入该 Principal 的 Host 并完成一轮 | T5、T6、T7、T8、T9 |
| A4 登出只结束浏览器会话；Host 不停；空闲 30 分钟停止 | T5、T8、T9 |
| A5 无 `moss` 准入/被禁用 → 403，不启动 Host | T2、T9 |
| A6 浏览器/日志/证据无 DSH token 与 OIDC secret | T2、T4、T6、T7、T10、T12 |
| A7 会话策略生效 | T4（本地单测）、T9 |
| A8 回归与文档 | T10、T11 |

## 3. 环境与数据

| 项 | 值 |
|---|---|
| 本机 | macOS Darwin 25.6.0；JDK 25；Maven 3.9+；Node 24.22.3；Chrome |
| 构建 | `mvn -B -f core/pom.xml verify`；`node --test web/test/*.test.mjs`；`python3 scripts/check_docs.py` |
| 本地 PG | `127.0.0.1:55432/moss`（PG16）；V6 迁移与审计查询 |
| Docker | 有 Docker 时跑 Testcontainers PG 用例；不可用时 PG 用例记 skipped，不冒充通过 |
| DSH | `~/.config/moss/dsh-uat/profiles/moss-web`；真实 DSH 版本以 profile 为准；staging E2E 用真实 Host |
| 模型 | Xiaomi `mimo-v2.6-flash`；`XIAOMI_API_KEY` 只从私有环境读取，不打印、不入库 |
| Grand Theory | staging `https://id.staging.skillmasterai.com`；`moss-web` client；测试用户 active `moss` grant |
| 假 OIDC | 已实现 JWKS/userinfo 子集（`MossAccessTokenValidatorTest`、`MossOidcUserServiceTest`）；完整 authorize/token/PKCE 端到端未建，由 T9 覆盖 |
| 假 Host | 已实现 `HostLauncher` fake（`HostManagerTest`）与最小 HTTP fake（`ProxyServiceTest`）；WS echo 未建，帧桥由 T9 覆盖 |
| 清理 | `@TempDir`、测试后杀进程；证据只保留脱敏输出 |

本地 fake 只用于单元/集成；**A1/A3/A4/A5/A6 的最终判定以 staging E2E（T9）为准；A2 以 T3 判定；A7 以 `MossSessionAbsoluteTimeoutFilterTest` / `MossTokenRefreshFilterTest` 单测 + T9 会话步骤判定**。

## 4. 用例

### T0 · 构建、启动与未登录入口

- 步骤：
  1. `mvn -B -f core/pom.xml verify`（含新增 `portal` 模块与 ArchUnit）；
  2. `python3 scripts/check_docs.py`；
  3. 以 fake OIDC 配置启动 portal；
  4. `GET /`（无 Cookie）；`GET /portal`（无 Cookie）；`GET /app`（无 Cookie）；`GET /portal.css`；`GET /favicon.ico`。
- 期望：构建全绿；`/`、`/portal` 均 302 `/oauth2/authorization/grandtheory`，不渲染登录表单；`/app` 302 `/portal`；静态 CSS 200；页面无 `<input type="password">`。
- 证据：`evidence/t0-build.txt`、`evidence/t0-entry.txt`。

### T1 · 本地 OIDC 登录（fake provider）

- 状态：**blocked**（完整 fake provider 的 authorize/token/PKCE 端到端未建）；本地已用 `MossOidcUserServiceTest` 的 JWKS/userinfo 子集覆盖 token 与映射，端到端由 T9 覆盖。
- 前置：fake OIDC 签发：
  - ID token：`iss=<fake>`、`aud=moss-web`、`nonce` 正确、`sub=prn_test`；
  - access token：`aud=moss`、`principal_type=human`、`roles=["moss"]`、`name=林知远`、`sub=prn_test`、`exp` 2 秒；
  - 授权码 + PKCE；token endpoint 校验 `code_verifier`。
- 步骤：
  1. 浏览器 `GET /`，跟随 302 到 `/oauth2/authorization/grandtheory`；
  2. 检查 authorize 请求带 `code_challenge` / `code_challenge_method=S256`；
  3. fake provider 回跳 `/login/oauth2/code/grandtheory?code=...`；
  4. 检查 token 请求带 `code_verifier`、`client_secret_basic`；
  5. 成功回 `/portal`；检查 `MOSS_SESSION`、页面姓名、Host 状态“未启动”；点“进入工作台”回 `/`；
  6. 再走一次，复用 Grand Theory 会话（fake 无登录页）。
- 期望：登录成功；PKCE 两端匹配；`/portal` 显示 `name`；Cookie 为 `MOSS_SESSION`（HttpOnly/SameSite=Lax；测试环境 Secure=false）；页面无 `Principal` / `Workspace` / `Agent` / `Grand Theory` / `prn_`。
- 证据：T9 的 `evidence/t9-login.txt`、`evidence/t9-app.png`、OIDC 请求日志（本地 blocked）。

### T2 · Token 校验与拒绝

- 用例（fake OIDC 逐项改 claim）：
  1. `aud=other`；
  2. `exp` 已过期；
  3. `roles=[]`（无 `moss`）；
  4. `principal_type=agent`；
  5. `sub=prn_other`（不在 `allowed-sub`）；
  6. 平台侧禁用 Principal（`TenancyService.resolve` 抛 `TenancyAccessException`）；
  7. 签名/issuer 错误。
- 期望：1/2/7 → `/error`（或 401），不建会话；3/4/5/6 → `/403`；所有失败不启动 Host；`portal_events` 写 `LOGIN_DENIED`，`subject` 可为 `prn_*`，`detail` 为稳定原因码；无 token/Cookie 入审计。
- 证据：`evidence/t2-denial.txt`、PG 查询、`MossAccessTokenValidatorTest`。

### T3 · Principal 映射与复用

- 前置：PG；`allowed-sub=prn_test`。
- 步骤：
  1. 首次登录；查询 `principals` / `principal_identities` / `workspaces` / `agents`；
  2. 第二次登录；
  3. fake OIDC 省略 `name`，检查界面回退；
  4. 停用 Principal 后再登录。
- 期望：首次创建 `provider=grandtheory`、`external_id=prn_test` 的 Principal 与 1:1 Workspace/Agent；第二次不重复；`display_name` 为飞书名称；`name` 缺失时界面显示“你好”/“当前账号”，**不显示 `prn_`**；停用后 403。
- 证据：`evidence/t3-mapping.txt`（SQL）、`evidence/t3-noname.png`。

### T4 · 会话 TTL、刷新与登出

- 状态：**blocked**（完整 fake token endpoint 未建）；A7 的本地判定由 `MossSessionAbsoluteTimeoutFilterTest`（absolute/API 401/匿名放行）与 `MossTokenRefreshFilterTest`（refresh/撤权/失败清会话）承担；idle 由 Tomcat 会话超时控制、仅 T9 步骤 9 的短会话配置覆盖；完整 HTTP TTL/refresh/logout 由 T9 的会话步骤覆盖。
- 配置：测试用短值（idle 3s / absolute 5s；access token 2s；refresh 8h）。
- 步骤：
  1. 登录后检查 Cookie 名/属性；
  2. 空闲超过 idle，请求 `/portal`；
  3. 绝对超时后持续活动，请求 `/portal`；
  4. access token 过期后请求 `/api/echo`，观察 refresh 调用；
  5. 模拟 refresh 失败；
  6. `POST /logout`（带 CSRF），检查 `/logged-out` 与 Cookie 清除；
  7. 检查 `portal_events` 的 `LOGIN_SUCCEEDED` / `LOGOUT`。
- 期望：idle/absolute 都 302 登录；refresh 成功继续；refresh 失败 302 `/oauth2/authorization/grandtheory` 且不循环；logout 清会话、Host 不受影响；Cookie `HttpOnly`、`SameSite=Lax`、生产 `Secure`。
- 证据：`evidence/t9-session.txt`（T9）、`MossSessionAbsoluteTimeoutFilterTest` / `MossTokenRefreshFilterTest` 输出、PG 查询。

### T5 · Host 管理器

- 前置：`HostLauncher` fake；`host.idle=3s`、`reap-interval=1s`、`start-timeout=3s`。
- 步骤：
  1. 登录后检查 Host 未启动；`/portal` 状态“未启动”；
  2. `POST /portal/enter`；观察 STARTING → READY；
  3. 并发两次 enter；第二次复用；
  4. 两个浏览器会话同 Principal；共享同一个 Host；
  5. logout 后立即检查 Host 进程仍在；
  6. 等待 idle，检查 Host 停止、WS 关闭、`HOST_IDLE_REAPED`；
  7. fake 不 ready，检查 timeout → FAILED；重试；
  8. portal 关闭，检查所有 Host 停止。
- 期望：懒启动；并发只起一个；登出不停；空闲回收；失败可重试；关闭清理；审计完整。
- 证据：`evidence/t5-host.txt`、进程表、PG 查询。

### T6 · HTTP 反代

- 前置：fake Host 服务：
  - `/` 返回 `<base href="./">` 的 HTML；
  - `/assets/app.js`、`/api/echo`（回显 path/Host/Cookie）、`/sse`、`/redirect`；
  - 根 token exchange 返回 303 + `Set-Cookie: dsh_auth=...`；
  - 第一次 `/api/echo` 返回 401，触发 BFF 重新 exchange。
- 步骤：
  1. `GET /`（Host READY）；检查 HTML、`base`；
  2. `GET /assets/app.js`；
  3. `GET /api/echo`；检查上游 path 为 `/api/echo`、Host 为 `127.0.0.1:<port>`、Cookie 含 `dsh_auth` 且不含 `MOSS_SESSION`；
  4. 检查浏览器响应无 `Set-Cookie: dsh_auth`、无 `token=`、无内部 URL；
  5. `GET /redirect`，检查 `Location` 重写；
  6. `GET /sse`，检查首块在结束前到达；
  7. 上游第一次 401 → 重新 exchange 后成功（GET）；第二次 401：API 请求 → 502 JSON，页面请求 → `/error?from=proxy`（二选一，不能同时）；
  8. POST body 透传。
- 期望：路径剥离正确；Cookie 只在服务端；SSE 不缓冲；重定向不泄露内网；大响应流式。
- 证据：`evidence/t6-proxy.txt`、header dump（脱敏）、SSE 时间戳。

### T7 · WebSocket 与真实 DSH 一轮

- 状态：本地无 fake WS echo；步骤 1–5 当前 blocked，步骤 6 与帧桥由 T9 覆盖。
- 前置：fake Host `/api/remote.mux` echo（未建，步骤 1–5 blocked）；真实 DSH profile 可用（T9）。
- 步骤：
  1. 浏览器 WS `/api/remote.mux`（带 `MOSS_SESSION`）；
  2. 无会话 / 错 Origin 的握手；
  3. 文本/二进制 echo；关闭传播；
  4. 上游 401 / Host 停止时的关闭码；
  5. 高频下行帧，检查背压/内存；
  6. staging/本机真实 DSH：进入 Host，发送固定文本，等待回复；刷新历史；新建会话。
- 期望：握手只接受已认证同源；帧双向；关闭正确；背压不 OOM；真实 DSH 完成一轮，`web_turns` 有行。
- 证据：T9 的 `evidence/t9-ws.txt`、`evidence/t9-turn.png`、PG 查询；本地帧桥 blocked。

### T8 · `portal_events` 审计（V6）

- 步骤：
  1. 在本地 PG 跑 V6 迁移；
  2. 触发登录成功/失败、登出、Host 启动/失败/停止/空闲回收；
  3. 查询 `portal_events`；
  4. 模拟 store 写失败，检查登录仍可完成（按设计只记 error 日志）。
- 期望：表/索引存在；事件类型正确；`principal_id` 可空；`subject` 只存 `sub`；`detail` 无 token/Cookie/URL；追加不改；写失败不阻断登录。
- 证据：`evidence/t8-audit.txt`（SQL）、`PostgresMigrationTest` / `PostgresPortalEventStoreTest`。

### T9 · staging E2E（最终判定）

- 前置：
  - Grand Theory staging 已部署 `moss-web` client（PKCE、无 consent、`aud=moss`）；
  - 测试用户有 active `moss` 角色；
  - Moss portal 以 staging 配置启动：`MOSS_OIDC_*`、`MOSS_PORTAL_ALLOWED_SUB`、`MOSS_PORTAL_BASE_URL`、`MOSS_PORTAL_COOKIE_SECURE=true`、`MOSS_PORTAL_FILE_ISOLATION=off`；
  - DSH profile + `XIAOMI_API_KEY`；PG。
- 步骤：
  1. 干净浏览器打开 `https://<moss-host>/` → 飞书（无 Grand Theory 页面）；
  2. 完成飞书 → `/portal`；姓名 = 飞书名称；无技术 ID/术语；
  3. 点“进入工作台” → `/portal/starting` → DSH UI `/`；
  4. 发送固定文本，得到回复；查 `web_turns` / `tool_*` principal；
  5. 刷新、新会话、旧会话重开；
  6. `POST /logout` → `/logged-out`；Host 进程仍存活；另一个浏览器会话不受影响；
  7. 等待空闲（短配置）或触发 reaper；Host 停止，审计 `HOST_IDLE_REAPED`；
  8. 重新登录：Grand Theory 会话有效则不弹飞书；`/portal` 显示未启动；再次进入复用/新 Host；会话有效时直接打开 `/` 应直进 DSH；
  9. 用短会话配置（idle 3s / absolute 5s）重登：空闲超时与绝对超时各回登录；access token 过期后请求 `/api/*` 自动续期；refresh 失败回登录且不循环；
  10. 撤销 `moss` grant / 禁用测试账号；登录 → 403，Host 不启动；
  11. 浏览器 DevTools、HTML、Cookie、日志、证据 grep：无 DSH token、DSH Cookie、OIDC secret。
- 期望：A1/A3/A4/A5/A6 全部通过（A2 见 T3，A7 见 T4 单测与本用例步骤 9）；页面产品文案；Host 只绑回环；DSH UI 一轮完成；登出/空闲语义正确；拒绝路径无 Host。
- 证据：`evidence/t9-*.png`、`evidence/t9-*.txt`（含 `t9-session.txt`、`t9-ws.txt`、`t9-turn.png`）、PG 查询、进程表。

### T10 · 回归、文档与安全扫描

- 步骤：
  1. `mvn -B -f core/pom.xml verify`；
  2. `node --test web/test/*.test.mjs`；
  3. `python3 scripts/check_docs.py`；
  4. `git status --short` 无 `target/`、`node_modules/`、日志、token；
  5. `git diff --stat` 确认 `core/domain` 未改；
  6. `lsof -nP -iTCP` 确认 Host 只绑 `127.0.0.1`；
  7. `grep -R "token=\\|dsh_auth\\|MOSS_OIDC_CLIENT_SECRET" evidence/` 为空；portal 自身不打印 launch URL，Host 输出逐行脱敏。
- 期望：全绿；无生成物；无敏感值；Host 回环。
- 证据：`evidence/t10-regression.txt`。

### T11 · Grand Theory 跨仓

- 步骤：
  1. Grand Theory `OidcConfigTest`：`moss-web` client 注册、PKCE、无 consent、`aud=moss`、client id 不重复；
  2. staging discovery：`curl -fsS https://id.staging.skillmasterai.com/.well-known/openid-configuration`；
  3. 用 `moss-web` 发起 authorize：无平台会话时 302 飞书；有会话时 302 回调；不出现 consent 页；
  4. token 请求带 PKCE `code_verifier` 成功。
- 期望：client 行为符合技术设计；staging 配置不泄露 secret；证据入 v10 test-plan。
- 证据：Grand Theory 测试输出、`evidence/t11-gt.txt`。

### T12 · 产品文案与界面

- 步骤：
  1. 渲染 `/portal`、`/portal/starting`、`/403`、`/error`、`/error?from=host`、`/error?from=proxy`、`/error`（`ERROR_STATUS_CODE=404` 与 `500`）、`/logged-out`；
  2. `grep -E "Principal|Workspace|Agent|Grand Theory|prn_|ws_p_"`；
  3. 检查无用户名/密码/注册/找回字段；
  4. 键盘 Tab 焦点可见；按钮为 `<button>`/`<a>`；错误不只靠颜色；
  5. 400px 宽度布局；亮/暗主题截图。
- 期望：技术词/ID 为 0；文案为产品语言；无障碍基本项通过；亮/暗都可用。
- 证据：`evidence/t12-ui.md`、`evidence/t12-*.png`。

## 5. 通过标准

- A1/A3/A4/A5/A6 以 T9 staging E2E 为准；A2 以 T3 判定；A7 以 `MossSessionAbsoluteTimeoutFilterTest` / `MossTokenRefreshFilterTest` + T9 会话步骤判定；T0–T8、T10–T12 作为本地/回归证据。
- 任一安全扫描出现 token/Cookie/secret，A6 不通过。
- 环境缺失（Docker、staging client 未部署）时用例记 **blocked/skipped**，不算通过；A1/A5 必须有 T9 staging 证据，A2 必须有 T3 的 PG 证据，A7 必须有 T9 会话步骤证据，否则 M1 不收口。
- 所有证据脱敏；日志中保留 `principal_id` / `sub` 可以，保留 token/Cookie/姓名以外的个人数据不可以。

## 6. 证据目录

```text
docs/versions/v10-moss-portal/evidence/
  t0-build.txt
  t0-entry.txt
  t2-denial.txt
  t3-mapping.txt
  t3-noname.png
  t5-host.txt
  t6-proxy.txt
  t8-audit.txt
  t9-* (staging E2E；含 login/session/ws/turn)
  t10-regression.txt
  t11-gt.txt
  t12-ui.md
  t12-*.png
```

## 7. 已知限制

- M1 只接一个测试 Principal；多 Principal、per-Principal UID/`DSH_HOME` 在 M2。
- Host 与 portal 同 UID，staging 只能 `MOSS_PORTAL_FILE_ISOLATION=off`；不能当生产隔离。
- 会话/Host 在 JVM 重启后消失，需重登；Grand Theory 的 OIDC 授权码/refresh 也是内存实现。
- 本地 fake OIDC/fake Host 只证明协议与状态机；真实 DSH UI、DSH WS、Grand Theory staging 必须由 T9 覆盖。
- DSH 前缀代理依赖 `<base href="./">` 与相对 `./api/remote.mux`；若 stock UI 版本改变，T6/T9 先红，再决定是否加重写。
- M1 不做 A2A/API、统一门户、P4 UI 收敛、公网 TLS/生产员工。
