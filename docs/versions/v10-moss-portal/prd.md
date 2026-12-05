# v10 Moss 门户 · 需求（M1：登录进入 Moss）

- 状态：需求已确认（2026-12-05，所有者确认 M1 范围）
- 交付单元：`v10-moss-portal`
- 前置：[v9 Web 入口](../v9-moss-web-entry/prd.md)（`feat/v9-moss-web-entry@715a133`）、[ADR 0008 DSH Web Host](../../decisions/0008-dsh-web-host.md)、[ADR 0001 安全边界](../../decisions/0001-security-boundary.md)、[ADR 0005 远程访问边界](../../decisions/0005-remote-access-boundary.md)
- 公司身份边界：[Grand Theory ADR 0001](https://github.com/grandtheory/grandtheory/blob/main/docs/decisions/0001-three-systems-and-platform-boundary.md)、[ADR 0002](https://github.com/grandtheory/grandtheory/blob/main/docs/decisions/0002-one-principal-model-two-credential-types.md)、[平台 README](https://github.com/grandtheory/grandtheory/blob/main/platform/README.md)

## 术语

- **Grand Theory 平台**：公司唯一身份控制面；飞书登录、账号投影、系统准入、OIDC/JWKS、令牌签发。
- **Moss 服务**：一个 JVM/部署单元；内含门户/BFF、Control、Host 管理器。
- **BFF**：Moss 服务里的 Web 模块，只做 OIDC 客户端、Moss 会话、`sub → Principal` 和反代，不做员工登录。
- **Host**：一个 Principal 的 DSH Web Host（Node 子进程）；Host 内可有多个 Session。
- **M1**：单测试 Principal 的端到端切片；**M2**：多 Principal、per-Principal UID/DSH_HOME。
- **SSO**：Grand Theory 的平台会话复用；已有平台会话时不再弹飞书。

## 用户与场景

- **员工**：已有 Grand Theory / 飞书身份。打开 Moss 入口，走 Grand Theory 登录后进入自己的 Agent 工作台；不需要 Moss 用户名密码。
- **现在的替代**：`moss web` 打印带 launch token 的 URL，谁拿到谁进；没有登录页、没有 Principal 映射、没有 Host 生命周期管理。
- **M1 要回答的问题**：能否用 Grand Theory 作为 Moss 的唯一登录入口，把 `sub` 映射为 Moss Principal，并让浏览器只通过 Moss 服务访问该 Principal 的 Host。

成功标准是**一个可在 staging 走通的单 Principal 登录闭环 + 可复核证据**，不是生产多用户产品。

## 范围

### 做（M1）

1. **Grand Theory OIDC client**：在 staging 注册 `moss-web` client（授权码 + PKCE，redirect URI 指向 Moss 服务，`aud=moss`，非 loopback 配 secret）；给测试用户授 `moss` 系统准入。平台侧改 `OidcConfig`/配置并部署 staging。
2. **Moss 门户/BFF**：登录跳转、OIDC 回调、Moss 会话 Cookie、JWT 校验（`iss`/`aud=moss`/`exp`/JWKS）、401/403、登出。**不提供用户名/密码/注册/找回**。
3. **身份映射**：`provider=grandtheory`，`externalId=sub`（`prn_...`）；首次登录经 `TenancyService.resolve` provision Tenant/Principal/Workspace/Agent，之后复用；`displayName` 取 `name` claim。M1 只允许一个测试 Principal，其他 `sub` 返回 403。
4. **Host 管理器（M1 单 Principal）**：按 Principal 启动/复用 Host；独立端口与每 Principal 的 workspace；M1 的 `DSH_HOME` 仍共享（已知限制，M2 再按 Principal 隔离）；Host 的 launch token 只在服务端持有；空闲 30 分钟回收；登出不直接停 Host。
5. **门户反代**：浏览器只访问 Moss 服务；BFF 转发 HTTP/WebSocket/SSE 到该 Principal 的 Host，并在服务端注入 DSH token。浏览器地址栏与 Cookie 不出现 DSH token。
6. **会话策略**：Moss BFF 与 Grand Theory SSO 会话均为 **24h 空闲 / 7d 绝对**；OIDC access token 10 分钟、refresh 8 小时由 BFF 静默续期。M1 使用内存会话，平台/Moss 重启后重新登录；持久化会话留 M2/生产。
7. **审计**：门户登录成功/失败/登出、Host 启动/停止/空闲回收；复用 v9 的 session/turn/tool 审计，审计行带正确的 Principal。
8. **证据**：登录跳转、回调、会话、一次 turn、登出、Host 空闲回收；未执行项写清楚。

### 不做（M1）

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| Moss 员工账号、密码、注册、找回 | 身份认证只来自 Grand Theory；Moss 不建第二套身份 | 不做 |
| 多 Principal 并发、per-Principal UID/DSH_HOME | M1 只验证单 Principal 登录闭环 | M2 |
| A2A / API key 客户端接入 | 需要平台 Agent 主体与令牌链路 | 后续单元 |
| 统一公司门户/应用启动器 | 属于 Grand Theory 控制面；Moss BFF 只做产品路由 | 平台后续 |
| 真实员工/生产环境 | M1 无 per-Principal 隔离，只接 staging 测试账号 | M2 + 安全评审后 |
| P4 的全部 UI 收敛、审批、移动端、公网 TLS | 各自独立单元 | P4/后续 |
| 角色/工具策略管理 | M1 沿用现有 `web-uat`/allowlist | 权限管理单元 |
| 修改 `core/domain` 或破坏既有端口签名 | 共享面；只做增量 | 需要时先 ADR/技术设计 |

## 拥有面

| 要动的文件 / 面 | 是否共享面 | 谁在用 |
|---|---|---|
| 新 `portal/` 模块或 `core/harness` 的 BFF/反代 | 否（新 Web 入口） | Moss Web |
| `MossWeb`、`MossAssembly`、`MossConfig` 的 Host 启动/配置 | **是**（组合根） | 所有入口 |
| Host 管理器（M1 可嵌在 Moss 服务） | 否（Moss 服务内） | Moss Web |
| PG：新增 `portal_events`（V6，追加型审计） | **是**（持久化） | 所有模块 |
| PG：Host registry / portal session | **否**（M1 内存；M2 再评估） | — |
| `docs/versions/v10-moss-portal/`、新 ADR、architecture/code-map | 否/是（架构事实） | 后续实现 |
| Grand Theory `OidcConfig` / `application.yml` 的 MOSS client | 外部仓（跨仓） | Grand Theory 平台 |

## 多面对应

| 操作 | 界面 | API / 其他面 |
|---|---|---|
| 打开 Moss | 未登录 → Grand Theory 登录 | BFF 302 `/oauth2/authorization/grandtheory`，再由 Spring 跳 Grand Theory `/oauth2/authorize` |
| 登录回调 | 回到 Moss，只显示 name（缺失时固定文案） | BFF `/login/oauth2/code/grandtheory`；校验 token |
| 进入工作台 | DSH UI | BFF 反代到 Host；服务端注入 DSH token |
| 登出 | 清 Moss 会话 | `POST /logout`；Host 不停；空闲回收另算 |
| 无权限 | 403 页面 | grant/Principal/角色校验失败；`aud`/签名/过期等令牌错误去 `/error` |
| 会话过期 | 重新走 Grand Theory | 24h 空闲 / 7d 绝对 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 未登录不能进 Moss；登录只用 Grand Theory | 未登录访问 → 302 Grand Theory；页面无用户名/密码/注册；登录后只显示 `name`（缺失时固定文案），不显示 `sub`/技术 ID |
| A2 | `sub` 映射为 Moss Principal，首次 provision、后续复用 | 首次登录后 PG 有 Principal/Workspace/Agent；第二次不重复；`provider=grandtheory` |
| A3 | 登录后能进入该 Principal 的 Host 并完成一轮 | DSH UI 加载；发送固定文本出现回复；PG `web_turns`/审计 principalId 正确 |
| A4 | 登出只结束浏览器会话，Host 不停 | 登出后 Host 仍存活；再次登录复用；空闲 30 分钟后 Host 停止 |
| A5 | 无 `moss` 准入/被禁用 → 403，不启动 Host | 平台撤权/禁用后登录被拒；无 Host 进程 |
| A6 | 浏览器/日志/证据无 DSH token 与 OIDC secret | URL、Cookie、日志、evidence 扫描为空；DSH 只绑 `127.0.0.1`；Moss Cookie HttpOnly/SameSite，生产 Secure |
| A7 | 会话策略生效 | 配置 24h 空闲/7d 绝对；M1 记录“重启后重登”的限制 |
| A8 | 回归与文档 | `mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`python3 scripts/check_docs.py` 通过；`core/domain` 未改 |

## 依赖与前置

- **Grand Theory staging**：issuer `https://id.staging.skillmasterai.com`；新增 `moss-web` client 与 `moss` 系统准入；测试用户 `sub` 由所有者提供。
- **飞书**：平台 staging 的飞书登录可用；已有平台会话时 SSO 免飞书。
- **v9 基线**：`feat/v9-moss-web-entry@715a133`；v9 合并后 v10 rebase 到 main。
- **环境**：JDK 25、Maven 3.9+、Node 24、Docker（PG 用例）、本地 PG16。
- **M1 限制**：同 UID 运行 Host，不做 per-Principal UID/DSH_HOME；不接生产员工。

## 已知限制

- M1 只接一个测试 Principal；多 Principal 路由与隔离在 M2。
- 平台/Moss 会话是内存实现，重启后重新登录；真正的 7d SSO 需要持久化会话。
- Grand Theory P0 的 OIDC 授权码/refresh 是内存实现，重启会丢；access token 无主动吊销，最长 10 分钟。
- M1 的 Host 与网关同 UID；文件隔离必须显式 `MOSS_PORTAL_FILE_ISOLATION=off`（或 `moss.portal.storage.file-isolation=off`），不能当生产隔离。
- Moss 登出 ≠ Grand Theory 登出；下次进 Moss 可能仍免飞书。
- A2A/API 客户端不在 M1；Host 生命周期模型已为它保留（浏览器登出不杀 Host）。

## 与上一版的关系

- v9 已交付 stock DSH Web Host、session 采纳、turn 授权、Tool Guard 与 PG 审计；本单元**不改变**这些执行语义。
- 本单元新增的是：Grand Theory 登录、Moss 会话、`sub → Principal`、Host 生命周期与反代；v9 的 `moss web` 作为 Host 启动器复用。
- v9 的 launch-token URL 不再作为用户入口；M1 起，用户入口是 Moss 门户。
