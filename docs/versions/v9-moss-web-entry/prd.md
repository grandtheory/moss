# v9 Moss Web 入口最小切片 · 需求

- 状态：需求已确认（2026-12-02）
- 交付单元：`v9-moss-web-entry`
- 前置：[v8 DSH Desktop 复用 spike](https://github.com/grandtheory/moss/pull/9)（未合并时以 PR 为准；合并后改为相对链接）、[v7 工具治理执行面](../v7-tool-guard-execution/prd.md)、[ADR 0001 安全边界](../../decisions/0001-security-boundary.md)
- 术语：本文的 **Task** 指 Moss 的一次 Turn（`TurnGateway` / `TurnResult`），不新增 Task 表；**会话**指 Moss `Session`。

## 用户与场景

- **所有者 / 内部开发者**：已经能用 `dsh --profile web` 和 Agent 对话，但那条路径绕开 Moss 的 Principal、Workspace、Session、Tool Guard 与审计。现在希望用同一个 DSH Web 界面，实际跑在 Moss 的身份和会话体系上。
- **后续产品用户**：希望从浏览器或手机浏览器使用 Moss 管理的 Agent；本期先不交付这个产品能力，只验证“浏览器 → Moss Web → Moss Session/Turn”的最小闭环。
- **现在的替代**：`dsh --profile web`（绕开 Moss）；飞书渠道（只有聊天，没有完整 Web UI）；官方 DSH Desktop（单 owner，绕开 Moss）。
- **本单元要回答的问题**：Moss 能否在不 fork DSH 前端的前提下，提供一个 DSH Web 兼容入口，把浏览器里的“登录 → Principal → 会话 → 一轮对话 → 工具治理”接到 Moss 自己的运行时上。

成功标准是**一个可在浏览器里走通的单 Principal 垂直切片 + 可复核的证据**，不是发布完整 Web 产品。

## 范围

### 做

1. **`moss web` 入口**：在回环地址启动一个 Web 服务，提供 `dsh-web-frontend` 静态资源、DSH Web 所需的 HTTP/WebSocket 入口，并在启动时打印带 token 的访问 URL。默认随机端口，只绑定 `127.0.0.1`。
2. **单 Web 身份**：启动参数配置一个 Web token 和一个 Moss 身份（`--account-provider` / `--account` 或等价配置）。token 换取 HttpOnly Cookie；Cookie 只映射到该 Principal，不接受任意 Principal 切换。
3. **身份到会话**：首次访问按 `Tenant → Principal → Workspace → Agent → Session` 解析；Workspace/Agent 沿用现有自动 provision；当前会话是 Moss `Session`，ID 形如 `s_...`。
4. **一轮对话**：UI 能发送一条消息，Moss `TurnGateway` 执行一轮，助手回复出现在界面上；刷新页面后仍能看到同一当前会话。
5. **新建会话**：UI 的“新会话”结束当前 Moss Session，并为同一 Principal 创建新的 Session；旧会话不再续跑，新会话 ID 不同。
6. **工具治理接回**：guard on 时，一轮中的工具调用经过 v7 Tool Guard；允许的工具执行并写审计，拒绝的工具不执行；guard off 时行为与现有渠道一致。
7. **界面收敛**：复用 DSH Web UI，但隐藏/禁用 Moss 首期不支持的面（多账号、Principal/Workspace 切换、插件市场、远程访问、更新/支付等）；具体清单在第 2 关定。不能留下点了会报错的假入口。
8. **证据**：浏览器截图/会话 ID、无效 token 的 401、工具允许/拒绝的审计行、启动命令与日志；未执行项写清楚。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 多 Principal 选择、账号密码登录、OIDC/SSO、注册/找回 | 首期只验证单身份到 Turn 的链路；身份体系是独立产品面 | 单 Principal 切片稳定后，另开身份单元 |
| 完整会话历史列表、搜索、归档 | 现有 `SessionStore` 只保证“当前未结束会话”；历史需要新查询/索引 | 需要多会话管理时 |
| Workspace/Agent 切换、Agent 市场 | 现有自动 provision 只保证一个主 Workspace/Agent | 多 Workspace/Agent 产品化时 |
| 手机 App、PWA、桌面安装包 | 先验证浏览器闭环；桌面薄壳可在 Web 入口稳定后复用 | Web 入口稳定后 |
| 飞书审批卡、跨 Principal/外部审批 | v7 一期审批关闭，guard 的 would-be ask 直接 deny | C2b/审批单元 |
| 插件市场、插件安装/升级、远程访问、账号计费、自动更新 | 这些是 DSH Web/Desktop 的产品面，不是 Moss 首期链路 | 对应产品单元 |
| 公网部署、TLS、反向代理、配额 | 首期只绑回环，安全边界沿用 ADR 0001/0005 | 部署单元 |
| 新增数据库表/迁移 | 首期复用现有 stores；审计可用内存 store 或现有 PG 表 | 需要持久化新事实时 |
| 修改 `core/domain` 或 `core/application/port` 签名 | 共享面；新增端口必须先有技术设计/ADR | 技术设计证明必须改时，升重并先定 ADR |
| 文件上传、浏览器控制、终端等重型 UI | 首期只验证聊天/会话/Tool Guard 链路 | 按需另开单元 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `docs/versions/v9-moss-web-entry/`（PRD、技术设计、测试方案） | 否 | 本单元 |
| 新增 `core/adapters/web/`（或技术设计定的等价模块） | 否（新适配器） | 本单元；依赖 `core/application` 端口 |
| `core/harness/` 的 Web 入口、`MossConfig`、`MossAssembly` 装配 | **是**（组合根） | 所有入口/渠道 |
| `core/adapters/pom.xml`、`core/pom.xml` 模块清单 | **是**（构建面） | 所有模块 |
| `core/application/` 的非端口方法（如“当前会话/新建会话”编排） | **是**（应用层） | 渠道/CLI/Web |
| `core/domain`、`core/application/port` | **不改**（除非先有 ADR/技术设计并升重） | — |
| `dsh-web-frontend` 静态资源/协议 | 外部（DSH 包） | Web 入口 |
| `docs/architecture/` 指针（实现后） | 是（架构事实） | 后续实现 |

共享面只有组合根、构建模块清单和应用编排；本单元不修改 `core/domain` 与端口签名。

## 多面对应

| 操作 | 界面 | API / 其他面 |
|---|---|---|
| 打开 Web | 浏览器加载 DSH Web UI | `GET /` + token→Cookie；静态资源 |
| 身份解析 | 无登录页；token URL 进入 | Cookie → Principal；无效 token 401 |
| 会话列表 | 只显示当前未结束会话 | 当前会话查询（Moss `Session`） |
| 新建会话 | “新会话”按钮 | 结束当前 Session + 创建新 Session |
| 发送消息 | 聊天输入框 | TurnGateway 一轮；回复事件 |
| 工具调用 | 聊天中的工具结果 | DSH 插件 → Tool Guard authorize/dispatched |
| 不支持的设置 | 隐藏/禁用 | 不提供对应 API |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | `moss web` 在回环启动，浏览器能加载 DSH Web UI | 命令退出/进程存活；启动日志有 URL；截图显示聊天界面；只监听 `127.0.0.1` |
| A2 | 无效/缺失 token 被拒绝，有效 token 映射到配置的 Principal | 无 token/错 token 返回 401 或等价拒绝；有效 token 进入后 Moss 日志/审计中的 principalId 等于配置值；token 不出现在日志 |
| A3 | 身份链解析为 Principal → Workspace → Agent → Session | 首次访问后存储中存在该 Principal 的 Workspace/Agent/Session；会话 ID 为 `s_...`；刷新后仍是同一会话 |
| A4 | 新建会话结束旧会话并创建新会话 | 旧 `s_...` 状态为 ENDED/不可续跑；新 ID 不同；UI 显示新会话 |
| A5 | 一轮对话完成，助手回复出现在 UI | 发送固定文本，UI 出现对应 assistant 内容；Moss 日志有该 turn；无 500/连接断开 |
| A6 | 工具调用经过 Tool Guard 并可审计 | guard on：允许工具执行且审计有 allow 行；拒绝工具不执行且返回失败/拒绝；guard off 对照不产生 guard 审计 |
| A7 | 不支持的界面入口被隐藏/禁用，不留假按钮 | 按第 2 关清单逐项检查：不可见或 disabled；点击不会产生未处理错误 |
| A8 | 回归与文档 | `python3 scripts/check_docs.py` 退出 0；`mvn -B -f core/pom.xml verify` 全绿；`core/domain`/端口签名无未批准改动 |

## 依赖与前置

- **v8 决策**：先做 Moss Web 入口，不 fork 完整桌面壳；证据与接缝结论见 v8 PR #9。v8 合并前，本文以 PR 为前置；合并后改成相对链接。
- **DSH Web**：`dsh-web-frontend` 与 DSH Web 协议版本需与所用 DSH 版本对齐；v8 已验证外部 Host 需要注入表，v9 要由 Moss Web 入口提供等价注入。
- **身份**：现有 `MossConfig` 的 `--account-provider` / `--account` 可作为单 Web 身份的配置来源；Web token 是新增配置，具体参数名在技术设计定。
- **工具治理**：v7 的 `DshRuntimeFactory` + `moss-tool-guard` 插件已可用；Web 入口仍走 `MossServer`/`TurnGateway`，不绕过 guard。
- **存储**：首期可用内存 stores 验证链路；需要审计持久化时用现有 PG 表，不新增迁移。
- **环境**：本机 macOS + JDK 25 + Maven 3.9+；浏览器（Chrome/Safari）；无 Docker 时 PG 用例记为未执行。
