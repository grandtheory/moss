# v9 Moss Web 入口最小切片 · 需求

- 状态：需求 v2 已确认（2026-12-02；DSH Web Host 架构见 [ADR 0008](../../decisions/0008-dsh-web-host.md)）；2026-12-05 收口决定：本单元按 P0–P3 最小切片交付，T4b/T5–T8（含 A7 UI 收敛）随 P4 单元，不在本 PR 验收
- 交付单元：`v9-moss-web-entry`
- 前置：[v8 DSH Desktop 复用 spike](https://github.com/grandtheory/moss/pull/9)（未合并时以 PR 为准；合并后改为相对链接）、[v7 工具治理执行面](../v7-tool-guard-execution/prd.md)、[ADR 0001 安全边界](../../decisions/0001-security-boundary.md)、[ADR 0008 DSH Web Host](../../decisions/0008-dsh-web-host.md)

## 术语

- **Workspace**：一个 Principal 的存储边界；用户文件夹在 Workspace 下面，新增文件夹不会产生新的 Workspace。
- **Session**：DSH 的会话/执行线程；一个 Workspace 下可以有多个 Session。Moss 采纳 DSH 的 `session-...` 作为 ledger id。
- **Turn**：一次 Agent 执行；本文的 **Task** 指一次 Turn，v9 不引入独立 Task 实体/表。如果后续要“Task → 多个 Session”的产品层，另开单元。

## 用户与场景

- **所有者 / 内部开发者**：已经能用 `dsh --profile web` 和 Agent 对话，但那条路径绕开 Moss 的 Principal、Workspace、Session、Tool Guard 与审计。现在希望用同一个 DSH Web 界面，实际跑在 Moss 的身份和会话体系上。
- **后续产品用户**：希望从浏览器或手机浏览器使用 Moss 管理的 Agent；本期先不交付这个产品能力，只验证“浏览器 → DSH Host → Moss 策略/审计”的最小闭环。
- **现在的替代**：`dsh --profile web`（绕开 Moss）；飞书渠道（只有聊天，没有完整 Web UI）；官方 DSH Desktop（单 owner，绕开 Moss）。
- **本单元要回答的问题**：Moss 能否在不 fork DSH 前端、不替换 DSH session/workspace controller 的前提下，提供一个 DSH Web 兼容入口，把浏览器里的“固定身份 → Workspace → 多会话 → 一轮对话 → 工具治理”接到 Moss 自己的策略与审计上。

成功标准是**一个可在浏览器里走通的单 Principal 垂直切片 + 可复核的证据**，不是发布完整 Web 产品。

## 范围

### 做

1. **`moss web` 入口**：在回环地址启动 stock DSH Web Host（`dsh-base` + `dsh-web-app`），并在启动时打印带 launch token 的访问 URL。默认随机端口，只绑定 `127.0.0.1`。
2. **单 Web 身份**：启动参数固定一个 Moss 身份（`--account-provider` / `--account`）。浏览器 token 由 DSH `authentication-token` 生成；Moss 不新增 Web token，不接受 Host 或浏览器自报 Principal。
3. **身份到 Workspace**：启动时按 `Tenant → Principal → Workspace → Agent` 解析并 provision；一个 Principal 只有一个 Workspace。Session 由 DSH 标准 controller 创建，插件把 `session-...` 采纳进 Moss ledger，不生成 `s_...`。
4. **一轮对话**：UI 能发送一条消息，Turn 由 DSH 执行；Moss 通过 `agent/pre-step` 授权、通过 DSH 事件审计。刷新页面后仍能看到 DSH 会话历史。
5. **新建会话**：UI 的“新会话”走 DSH 标准 `session/create`；旧会话保留在 DSH 历史里，不强制结束。Moss ledger 记录所有被采纳的 Web 会话。
6. **工具治理接回**：guard on 时，一轮中的工具调用经过 v7 Tool Guard；允许的工具执行并写审计，拒绝的工具不执行；guard off 时行为与现有渠道一致。子 agent 的工具调用归到 root session。
7. **界面收敛（P4）**：复用 DSH Web UI，但隐藏/禁用 Moss 首期不支持的面（多账号、Principal/Workspace 新增/切换、插件市场、自动化入口、远程访问、更新/支付等）；具体清单见 [interface.md](interface.md)。不能留下点了会报错的假入口。
8. **证据**：浏览器截图/会话 ID、无效 token 的 401、工具允许/拒绝的审计行、启动命令与日志；未执行项写清楚。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 多 Principal 选择、账号密码登录、OIDC/SSO、注册/找回 | 首期只验证单身份到 Turn 的链路；身份体系是独立产品面。架构仍按“一 Principal 一 Host”保留多实例扩展（技术设计 §5.3） | 单 Principal 切片稳定后，另开身份单元 |
| Task 实体、Task → 多 Session 的产品层 | v9 只到 Workspace → Session；Task 仍指一次 Turn | 需要任务编排时另开单元 |
| Workspace/Agent 切换、Agent 市场 | 现有自动 provision 只保证一个主 Workspace/Agent | 多 Workspace/Agent 产品化时 |
| 手机 App、PWA、桌面安装包 | 先验证浏览器闭环；桌面薄壳可在 Web 入口稳定后复用 | Web 入口稳定后 |
| 飞书审批卡、跨 Principal/外部审批 | v7 一期审批关闭，guard 的 would-be ask 直接 deny | C2b/审批单元 |
| 插件市场、插件安装/升级、远程访问、账号计费、自动更新 | 这些是 DSH Web/Desktop 的产品面，不是 Moss 首期链路 | 对应产品单元 |
| 公网部署、TLS、反向代理、配额 | 首期只绑回环，安全边界沿用 ADR 0001/0005 | 部署单元 |
| 除 V4/V5 外的新数据库表/迁移 | V4（`web_turns`）与 V5（`sessions.source` / 部分唯一索引）用于 Web 审计与多会话；其余复用现有 stores | 需要持久化新事实时 |
| 修改 `core/domain`；修改既有端口签名 | 共享面。v9 允许新增端口（`TurnEvent`、`WebTurnStore`）和新增 default 方法，必须在技术设计列明 | 需要破坏性变更时，升重并先定 ADR |
| 文件上传、浏览器控制、终端等重型 UI | 首期只验证聊天/会话/Tool Guard 链路 | 按需另开单元 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `docs/versions/v9-moss-web-entry/`（PRD、技术设计、测试方案、interface） | 否 | 本单元 |
| `core/harness/` 的 `MossWeb`、`MossWebControl`、`MossWebConfig`、`MossAssembly` | **是**（组合根） | 所有入口/渠道 |
| `web/`（profile 安装器、两个 DSH 插件、契约测试） | 否（Web 运行时资产） | Web 入口 |
| `core/application/` 的 `PrincipalContext`、`SessionService`、`TenancyService` 编排 | **是**（应用层） | 渠道/CLI/Web |
| `core/application/port/` 新增 `TurnEvent`、`WebTurnStore`；`SessionStore`/`TurnObserver`/`ToolPermissionStore` 新增 default 方法 | **是**（共享面；只做增量） | 所有模块 |
| `core/adapters/postgres/` 的 `JdbcSessionStore`、`JdbcWebTurnStore`、V4/V5 迁移 | **是**（持久化） | 所有模块 |
| `dsh-web-frontend` 静态资源/协议 | 外部（DSH 包） | Web 入口 |
| `docs/architecture/`、`docs/decisions/` 指针 | 是（架构事实） | 后续实现 |

共享面只做增量：不修改 `core/domain`，不删除既有端口方法；新增端口/default 方法在本单元技术设计与 ADR 中记录。

## 多面对应

| 操作 | 界面 | API / 其他面 |
|---|---|---|
| 打开 Web | 浏览器加载 DSH Web UI | `GET /?token=...` → Cookie；静态资源 |
| 身份解析 | 无登录页；token URL 进入 | 启动时固定 Principal；无效 token 401 |
| 会话列表 | DSH 历史会话（一个 Workspace 下多个） | DSH `list/create`；Moss ledger 采纳 `session-...` |
| 新建会话 | “新会话”按钮 | DSH `session/create`；旧会话保留 |
| 发送消息 | 聊天输入框 | DSH 执行；Moss `agent/pre-step` 授权；`web_turns` 审计 |
| 工具调用 | 聊天中的工具结果 | DSH 插件 → Tool Guard authorize/dispatched |
| 不支持的设置 | 隐藏/禁用（P4） | 不提供对应 Moss API |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | `moss web` 在回环启动，浏览器能加载 DSH Web UI | 命令退出/进程存活；启动日志有 URL；截图显示聊天界面；只监听回环地址（默认 `127.0.0.1`） |
| A2 | 无效/缺失 token 被拒绝，有效 token 只能进入启动时固定的 Principal Host | 无 token/错 token 返回 401 或等价拒绝；有效 token 进入后 Moss 日志/审计中的 principalId 等于配置值；不接受 Host 或浏览器自报 Principal；launch token 只允许出现在一次性 stdout URL 行，不写入持久化日志/证据 |
| A3 | 身份链解析为 Principal → Workspace → Agent，DSH Session 被采纳 | 首次访问后存储中存在该 Principal 的 Workspace/Agent；session id 为 `session-...` 且 ledger scope 正确；刷新后仍是同一会话 |
| A4 | 新建会话保留旧会话并创建新会话 | 新旧 session id 不同；旧会话仍在 DSH 历史中；Moss ledger 记录两条（可为 ACTIVE） |
| A5 | 一轮对话完成，助手回复出现在 UI | 发送固定文本，UI 出现对应 assistant 内容；`web_turns` 有该轮审计；无 500/连接断开 |
| A6 | 工具调用经过 Tool Guard 并可审计 | guard on：允许工具执行且审计有 allow 行；拒绝工具不执行且返回失败/拒绝；guard off 对照不产生 guard 审计 |
| A7 | 不支持的界面入口被隐藏/禁用，不留假按钮（P4） | 按 [interface.md](interface.md) §1 清单逐项检查：不可见或 disabled；点击不会产生未处理错误 |
| A8 | 回归与文档 | `python3 scripts/check_docs.py` 退出 0；`mvn -B -f core/pom.xml verify` 全绿；`core/domain` 未改，端口增量已在技术设计/ADR 记录 |

## 依赖与前置

- **架构决策**：[ADR 0008](../../decisions/0008-dsh-web-host.md) 取代 ADR 0006 的 SDK-only / 一 Session 一进程决策；ADR 0007 的 allow/deny/审计语义不变，token 绑定调整为按 Principal。
- **DSH Web**：版本 `0.2.3-alpha.3-841f76d` / 提交 `841f76d3`；Host profile 使用 `dsh-base` + `dsh-web-app`，不替换 session/workspace controller。
- **身份**：`--account-provider` / `--account` 在启动时固定；浏览器 launch token 由 DSH `authentication-token` 生成。
- **工具治理**：Web 插件 `moss-tool-guard` 挂 `tools/execute`；Turn 授权插件 `moss-runtime-plugin` 挂 `agent/pre-step`。
- **存储**：PG 使用现有 `sessions`/`tool_*` 表，并新增 V4 `web_turns`、V5 `sessions.source` 与部分唯一索引。
- **环境**：本机 macOS + JDK 25 + Maven 3.9+；本地 PG16 可执行 PG 用例；Docker/Testcontainers 不可用时 PG 测试记 skipped，以 CI 为准。
- **文件隔离**：生产目标仍是每 Principal UID + POSIX；v9 Web Host 尚未实现 per-Principal UID/`DSH_HOME`，默认 `required` 下 `moss web` fail-closed，macOS UAT 必须显式 `--file-isolation off`。
