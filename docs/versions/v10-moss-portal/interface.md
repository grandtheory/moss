# v10 Moss 门户 · 界面（M1）

- 状态：界面权威 v1.1（2026-12-05），已锁定；主色深苔绿 `#1E6B4A`；界面文案不出现 Principal/Workspace/Agent/Grand Theory 等技术词
- 范围：Moss 门户的登录、回调、403、错误与登出页面；DSH UI 在 M1 保持 stock，由 BFF 反代。
- 原则：唯一入口是 Moss 服务；登录只跳 Grand Theory；页面不出现用户名/密码/注册/找回；不展示 DSH token。
- 设计源：[design/portal.html](design/portal.html)（静态预览与 token 源）；生产模板在 `core/portal/src/main/resources/templates/portal/`，两者共用同一套 token。
- 设计说明：[design/README.md](design/README.md)

## 1. 页面与状态

| 路径 | 状态 | 首期 | 说明 |
|---|---|---|---|
| `/` | DSH 工作台 | 保留 | 已登录：Host READY 直接反代 DSH；未就绪自动启动并 302 `/portal/starting`。未登录 302 `/oauth2/authorization/grandtheory`，再由 Spring 跳 Grand Theory `/oauth2/authorize`；**不渲染登录表单** |
| `/portal` | Moss 控制页 | 保留 | 已登录目录页（`name`、个人工作区、数字员工、Host 状态、主按钮「进入工作台」、退出）；登录回调后先落这里 |
| `/login/oauth2/code/grandtheory` | 回调 | 保留 | 校验 `code`/`state`/PKCE；成功建 Moss 会话并 302 `/portal`；准入失败 `/403`，其它失败 `/error`；不渲染页面 |
| `/workbench/` | 内部反代前缀 | 保留 | 浏览器不再使用；根路径请求由服务端转发到这里，BFF 剥前缀后反代到 Host 根 |
| `/app`、`/app/**` | 旧链接 | 保留 | `/app` → `/portal`；`/app/**` → 根路径，避免老书签 404；带 `Upgrade` 的旧 WS 路径返回 400 纯文本，提示改 `/api/remote.mux` |
| `/portal/enter` | 启动 Host | 保留 | `POST` + CSRF；302 `/portal/starting` 或 `/` |
| `/portal/starting` | 启动过渡 | 保留 | 「正在准备工作台…」；READY 进 `/`，FAILED 去 `/error?from=host`；STOPPING 继续等待，NEW 回 `/portal` 重新进入 |
| `/403` | 无权限 | 保留 | grant/Principal/角色不匹配；不启动 Host |
| `/error` | 错误 | 保留 | 平台不可达/回调失败（无 `from`）；Host 启动失败（`?from=host`）；运行中代理失败（`?from=proxy`）；无 `from` 时按容器错误状态码分 4xx“页面没有找到”与 5xx“服务暂时不可用”；提供重试/返回控制页 |
| `/logout` | 登出 | 保留 | `POST` + CSRF；清 Moss 会话；Host 不停；返回 `/logged-out` |
| `/logged-out` | 登出后 | 保留 | 「已退出 Moss」；「重新登录」按钮 |

## 2. 文案与状态

- 未登录：直接 302，不显示“请登录”空页。
- 工作台启动中：「正在准备工作台…」；超过 5 秒显示「仍在准备中；如果停留很久，可以刷新页面或重新登录。」
- 403：「请联系管理员开通 Moss 访问权限。身份已确认，无需再填密码。」
- 登录错误：「登录服务暂时不可达，或这次登录已经失效。请重试；如果一直失败，联系管理员。」
- Host 启动错误：「工作台没有启动。你的登录仍然有效，只是工作台没有启动成功。可以重试进入；如果一直失败，联系管理员。」
- 工作台代理错误：「工作台暂时不可用。你的登录仍然有效。可以返回工作台重试；如果一直失败，联系管理员。」
- 页面不存在（4xx）：「页面没有找到。这个页面不存在，或链接已经失效。请返回控制页重试。」
- 服务异常（5xx）：「服务暂时不可用。Moss 服务暂时遇到问题，请稍后重试；如果一直失败，联系管理员。」
- 登出：「已退出 Moss。退出只结束当前浏览器的登录；工作台会在空闲 30 分钟后自动休眠，不影响其他设备。」
- 会话过期：直接 302 到 `/oauth2/authorization/grandtheory`；平台会话仍有效时免飞书，不经过 `/error`。
- 所有错误页不显示堆栈、token、Cookie、内部 URL。

## 3. 不做（M1）

- Moss 本地登录、注册、找回、密码、账号菜单。
- 多 Principal 选择；切换 Principal。
- 统一公司门户/应用启动器（Grand Theory 侧后续）。
- 原生移动端/PWA；公网 TLS/反代（M1 本地或 staging 内网）。响应式窄屏（约 400px）仍要可用，不算“移动端”。
- P4 的全部 DSH UI 收敛：插件市场、自动化、设置、账号、工作区新增/切换等仍在 stock UI 中；M1 只接测试 Principal，并记录为已知限制。
- M1 不在 stock DSH 内注入 Moss 导航。从 DSH 返回控制页、查看 Host 状态或退出 Moss，需浏览器后退或直接访问 `/portal`；共享设备上应主动打开 `/portal` 退出。

## 4. DSH UI

- M1 复用 stock DSH UI；BFF 反代 HTTP/WebSocket/SSE，DSH token 只在服务端注入。
- 浏览器只持有 Moss 会话 Cookie；DSH UI 直接挂在 Moss 根路径，地址栏不出现 `/workbench` 或 Host 的内部地址。
- 工作区新增/切换的隐藏属于 P4；M1 的 Host 绑定 provision 的 Workspace。若测试用户在 stock UI 新建工作区，属于已知限制，后续用 P4 或服务端校验处理。

## 5. 多面对应

| 操作 | 界面 | API / 其他面 |
|---|---|---|
| 打开 Moss | 未登录 302 | `GET /` → `/oauth2/authorization/grandtheory` → Grand Theory `/oauth2/authorize` |
| 登录回调 | 直接 302，无页面 | `GET /login/oauth2/code/grandtheory` → `/portal`；失败 `/403` 或 `/error` |
| 进入工作台 | `/portal` → `/portal/starting` → DSH UI `/` | BFF 反代到 Host；服务端注入 DSH token |
| 无权限 | `/403` | grant/Principal/角色校验失败；`aud`/签名/过期去 `/error` |
| 会话过期 | 重新 302 | 24h 空闲 / 7d 绝对 |
| 登出 | `/logged-out` | `POST /logout`；Host 不停 |

## 6. 已确认

- 门户只有 Grand Theory 登录，没有 Moss 本地账号/密码/注册。
- 登录后进入该 Principal 的 Host；M1 只允许一个测试 Principal。
- 登出只清 Moss 会话，Host 空闲回收；A2A/API 不受影响。
- 会话 24h 空闲 / 7d 绝对；M1 重启后重登。
- DSH UI 在 M1 保持 stock；P4 收敛不在本单元。
- **登录回调先落 `/portal` 控制页**，再点“进入工作台”进 `/` 的 DSH UI；会话有效时再次打开 `/` 直接进 DSH（2026-12-05）。
- **403/错误页使用 Moss 最小页面**，不用纯文本（2026-12-05）。
- **登录链路不经过 Grand Theory 的页面**：`/oauth2/authorize` 无平台会话时直接跳飞书；已有平台会话时静默复用；成功后回 Moss 回调，再进 `/portal`（2026-12-05）。
- 主色为深苔绿 `#1E6B4A`；视觉方向见 [design/README.md](design/README.md)（2026-12-05）。

待确认：无（M1 界面锁定）。
