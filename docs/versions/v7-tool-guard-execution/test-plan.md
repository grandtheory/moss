# v7 工具治理执行面 · 测试方案

- 状态：测试方案已定；结果已填（2026-12-02；T9 未执行，T10 部分通过）
- 需求：[prd.md](prd.md)
- 技术设计：[technical-design.md](technical-design.md)
- 契约：[ADR 0007](../../decisions/0007-tool-guard-contract.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 guard 开关与真实调用 | T1、T10 |
| A2 平台授权矩阵 | T2、T8 |
| A3 路径策略 | T3、T8 |
| A4 工具目录覆盖与未知/disabled deny | T2、T4 |
| A5 ASK 按 deny | T5、T8 |
| A6 turn 绑定与幂等 | T6 |
| A7 fail-closed | T7、T8 |
| A8 审计字段 | T9 |
| A9 生命周期与回归 | T1、T10 |

## 用例

### T1 · guard 启停与插件接线

- 前置：`MossAssembly` + 内存 stores；guard on/off 两种配置；一个已创建的 Session；DSH 子进程用脚本化假进程或真 DSH。
- 步骤：
  1. `--tool-guard=on` 启动 `MossServer`，取 guard URL，向 `/moss/tools/authorize` 发请求；`close()` 后再发；
  2. 检查 DSH 子进程环境含 `MOSS_TOOL_GUARD_URL` / `TOKEN` / `SESSION_ID` / `READY_FILE`；关闭后 token 失效；
  3. 检查 patch 含 `moss-tool-guard` 插入行，插件文件在共享 `baseHome/plugins/`（0444），并等就绪标记后才返回 Runtime；
  4. `--tool-guard=off` 启动，重复 1–3。
- 期望：on 时端点随宿主启停、token 签发/撤销、插件行与文件存在、插件未就绪则启动失败；off 时无端点、无插件行、无 guard 环境变量，原有行为不变。
- 证据：`MossServerTest`、`ToolGuardTokenRegistryTest`、`DshRuntimeFactoryTest`、`DshSessionPatchTest`、`DshToolGuardPluginTest`。

### T2 · 平台授权矩阵

- 前置：授权矩阵用最小测试目录（含 disabled 条目），baseline 的 38 工具目录由独立用例覆盖；actor `t_default/p_a/ws_a/main@p_a`；active 角色 `member`；`read` 授权 READ，`write` 授权 WRITE，`bash` 授权 IRREVERSIBLE；`web_fetch` 授权 EXTERNAL；`TurnLedger` 已为 `s_a` 开始 turn。
- 步骤：
  1. 逐工具 `authorize`：`read`、`write`、`bash`、`web_fetch`；
  2. 撤销 `read` grant；
  3. 角色停用；
  4. `write` grant 的 `max_risk` 设为 READ；
  5. 请求未知工具、目录中 disabled 的工具；
  6. 用只到 WRITE 的 grant 请求 `web_fetch`。
- 期望：1 全部 allow（`SELF` 不 ask）；2 `E_TOOL_NOT_GRANTED`；3 `E_ROLE_INACTIVE`；4 `E_RISK_EXCEEDED`；5 `E_TOOL_UNKNOWN` / `E_TOOL_DISABLED`；6 `E_RISK_EXCEEDED`；deny 不创建审批行。
- 证据：`ToolGuardServiceTest.platformAuthorizationMatrix`、`disabledCatalogEntryDenies`、`baselineCatalogCoversActualDshTools`、`ToolCatalogBaselineTest`。

### T3 · 路径预检

- 前置：临时 workspace `.../principals/p_a/workspace`；`a.txt`、`sub/../a.txt`、workspace 外 `outside.txt`、指向 outside 的符号链接 `link`、另一个 Principal `p_b` 的 workspace；`read`/`write`/`edit`/`read_image` 授权 READ/WRITE；`office_convert` 授权 WRITE。
- 步骤：
  1. `read`/`read_image`/`write`/`edit` 传 `file_path`：`a.txt`、`sub/../a.txt`；
  2. 传 `../outside.txt`、绝对路径、`link`、`p_b` 路径；
  3. `office_convert` 传 `input` 为 workspace 内/外路径；
  4. `glob`/`grep` 不传 path、传可选 path；
  5. 检查审批行数。
- 期望：1 allow；2 全部 `E_PATH_ESCAPE`（含另一个 Principal 的绝对路径）；3 内 allow、外 deny；4 不因缺 path 被拒；5 无审批行，`SELF` 永不 ask。
- 证据：`WorkspacePathPolicyTest`、`ToolGuardServiceTest.pathEscapeMatrixAndSelfNeverAsks`、`ToolGuardServiceTest.officeInputPathPolicy`、`moss-tool-guard.test.mjs` 的 path 提取用例。

### T4 · 工具目录覆盖与基线

- 前置：`core/harness/src/main/resources/tool-catalog.json`；当前 DSH `moss-poc` 的 `ctx.tools.schemas()` 快照；真实模型 `request/header` 快照（29–30 个）。
- 步骤：
  1. 加载目录，统计数量与名字；
  2. 检查每个工具 scope/risk/requiresPath/enabled 合法、名字唯一；
  3. 用 DSH 启动期临时插件打印 `ctx.tools.schemas()`（本次已用等价临时插件采集），和目录对比；
  4. 从真实会话 `request/header` 提取模型可见工具，检查是目录 enabled `SELF` 的子集；
  5. 故意从目录删一个工具，重跑测试。
- 期望：1 目录 38 个；2 全部合法；3 手工采集差异为空；4 子集成立；5 测试失败并指出缺失工具。
- 证据：`ToolCatalogBaselineTest`（目录内部一致性 + 38/30 已记录基线）；DSH 启动期 `ctx.tools.schemas()` 与模型 `request/header` 仍是**手工采集**，本次未提交快照文件，因此 T4 只按“目录内部一致性通过、live 快照手工记录”验收。

### T5 · 审批关闭时 ASK 转 DENY

- 前置：`ToolGuardService` 带 `approvalsEnabled=false`；目录含 `cross.session.read`（CROSS_PRINCIPAL）和 `external.mail`（EXTERNAL）；actor 有 grant；资源/审批人配置齐全；另建一个 `approvalsEnabled=true` 的对照实例。
- 步骤：
  1. 请求跨 Principal 工具；
  2. 请求外部工具；
  3. 检查 `tool_authorizations` 的 decision/reason 与 `tool_approvals` 行数；
  4. 对照实例请求同一工具。
- 期望：1/2 返回 deny `E_APPROVAL_NOT_ENABLED`；3 审计为 DENY、无审批行；4 对照实例返回 ask 并创建 pending（证明开关生效）。
- 证据：`ToolGuardServiceTest.approvalsDisabledTurnsAskIntoDeny`（含 `tool_authorizations` 的 decision/reason 与无 approval 断言）、`crossPrincipalApprovalLifecycle`、`externalApprovalRoutesAndRejectsMissingApprover`（enabled 对照）。

### T6 · turn 绑定、幂等与单次派发

- 前置：`InMemoryTurnLedger`；actor 授权 `read`；两个 session `s_a`/`s_b`；插件或测试客户端用同一 `toolCallId` 重试。
- 步骤：
  1. 没有在途 turn 时 `authorize`；
  2. `begin("s_a","t_a")` 后 `authorize`；
  3. 同一 `(t_a, call_1)` 用相同参数重试、再用不同参数重试；
  4. `end("s_a","t_a")` 后 `authorize` / `dispatched`；
  5. allow 后 `dispatched` 两次；
  6. 错误 session / 错误 toolCallId 调 `dispatched`。
- 期望：1 deny `E_NO_ACTIVE_TURN`；2 allow；3 相同返回同一 authorizationId，不同 409 `E_CONFLICT`；4 deny / 4xx `E_NO_ACTIVE_TURN`；5 第一次成功，第二次 409 `E_ALREADY_DISPATCHED`；6 拒绝。
- 证据：`TurnLedgerTest`、`ToolGuardServiceTest.turnBindingAndIdempotency`、`ToolGuardHttpServerTest.rejectsSessionOutsideTokenBinding`、`ToolGuardHttpServerTest.allowThenDispatchIsSingleUse`、`SessionKernelRegistryTest.turnLedgerStaysActiveUntilCoreReportsTurnEnd`。

### T7 · fail-closed 传输与存储

- 前置：guarded 宿主；一个会抛异常的 `ToolGuardStore`；一个返回 500/非法 JSON/超时的假端点；插件配置缺失/错误。
- 步骤：
  1. 无 token、错 token、session 与 token 不匹配；
  2. 审计写入失败；
  3. `dispatched` 返回 409/500；
  4. 端点不可达、响应非法 JSON、响应超时；
  5. 插件环境缺 URL/token，或 URL 不是回环。
- 期望：1 401/403；2 `deny E_AUDIT_UNAVAILABLE`；3 抛错/工具失败，body 未执行；4 抛错/工具失败；5 插件未激活时 `DshRuntimeFactory` 等不到就绪标记，Runtime 启动失败，不会无保护运行。
- 证据：`ToolGuardHttpServerTest`、`ToolGuardServiceTest.auditFailureDenies`、`DshRuntimeFactoryTest`（就绪标记）、`moss-tool-guard.test.mjs`（非法 JSON/网络/超时/dispatched 失败）。

### T8 · 插件单测（Node）

- 前置：Node 20+；`moss-tool-guard.mjs`；本地假 Moss HTTP 服务或注入的 `fetch`；假 `ctx` 收集 `tools/execute` listener。
- 步骤：
  1. allow：请求体含 `sessionId`、`toolCallId`、`tool`、`path`、`argsDigest`；调用 `next()` 且 `dispatched` 被调用；
  2. deny：`next()` 不被调用，抛错含 reason；
  3. ask：`next()` 不被调用，抛 `E_APPROVAL_NOT_ENABLED`；
  4. 非 2xx、超时、非法 JSON、网络错误：不调用 `next()`；
  5. `file_path`、`path`、office `input` 的 path 提取；键序不同但内容相同的 digest 稳定；
  6. 子 session（`exec.agent.id != 根 session`）仍上报根 session，`toolCallId` 带子 session 前缀；
  7. 缺 env / URL 非回环：插件加载失败；成功 `apply` 写就绪标记；
  8. 非对象参数、缺 `callId`：授权前失败；
  9. `dispatched` 失败：`next()` 不被调用。
- 期望：以上全部成立；插件不打印 token。
- 证据：`core/adapters/dsh/src/test/js/moss-tool-guard.test.mjs`（12 个用例），`node --test` 输出。

### T9 · 审计与 PG

- 前置：Testcontainers PostgreSQL（Docker 可用时）；`V3__tool_guard.sql`；guard on、approvals off；目录/角色/grant 基础行；would-be ASK 用例使用含 `CROSS_PRINCIPAL` 的测试目录（生产 baseline 全 SELF）。
- 步骤：
  1. allow 一次 `read`，deny 一次未授权工具，请求一次 CROSS_PRINCIPAL（would-be ask）；
  2. 查询 `tool_authorizations`、`tool_dispatches`、`tool_approvals`；
  3. 检查 decision/reason、actor、turn、tool、scope、risk、path、digest、dispatched 时间；
  4. 检查无完整参数/密钥/文件内容；
  5. 重复同一 `(turn_id, tool_call_id)`。
- 期望：allow/deny 各一行；跨 Principal 为 DENY `E_APPROVAL_NOT_ENABLED`；无审批行；字段完整；重试不新增行。
- 证据：复用现有 `PostgresToolGuardStoreTest`、`PostgresMigrationTest`；本次未修改 PG 测试，v7 审计字段待有 Docker 时补测。

### T10 · 真实 DSH 端到端

- 前置：JDK 25 + Maven；Node/npx；`DSH_HOME` 含 `profiles/moss-poc`；`XIAOMI_API_KEY`；临时 storage root；一个测试 Principal 的角色与 grant；`moss serve` 或 harness 可启动。
- 步骤：
  1. guard on 启动宿主，确认端点与插件行；
  2. 让模型调用 `read` 读 workspace 内文件（allow），再调用一个未授权工具（deny）；
  3. 检查 DSH 结果与 Moss 审计；
  4. 关闭宿主，确认 token 失效、插件随进程退出。
- 期望：allow 的工具真实执行；deny 的工具不执行并返回失败；审计有对应行；宿主关闭后无残留。
- 证据：`DshToolGuardContractTest`（真实 DSH 进程 + 测试插件，`MOSS_REAL_DSH=1` 时执行，已通过）；真实 DSH headless + 假 guard 的 allow/deny 日志；完整 `moss serve` + PG 审计未执行。

## 环境与数据

- **本机**：macOS，JDK 25，Maven 3.9+，Node 24，`npx` 可用；Docker 不可用，PG 用例本机跳过，以 CI 为准。
- **DSH**：`DSH_HOME=/Users/lijinzhao/.config/moss/dsh-poc`，profile `moss-poc`；`DshToolGuardContractTest` 用真实 DSH headless，不需要模型 key；模型驱动的一轮需要 `XIAOMI_API_KEY`。
- **数据**：租户 `t_default`；Principal `p_a`；Workspace 临时目录；角色 `member`；工具 grant 按用例；Session `s_a`/`s_b`；工具目录 38 项。
- **清理**：JUnit `@TempDir`；DSH 会话目录用临时 storage root；Testcontainers 自动回收；插件文件随 Principal 临时目录删除。
- **依赖**：Java 测试不引入 HTTP 客户端库（用 JDK `HttpClient`）；Node 测试用 `node:test` + 本地 `http` server 或注入 `fetch`；真实 DSH 不进入 CI。

## 结果

本机（macOS，JDK 25，Maven 3.9.16，Node 24，无 Docker）于 2026-12-02 执行：

- `mvn -B -f core/pom.xml verify`：全部模块 BUILD SUCCESS；harness 汇总 **223 run / 24 skipped / 0 failures**，DSH 适配器 **9 run / 1 skipped / 0 failures**（`DshToolGuardContractTest` 默认跳过；PG 用例因无 Docker 整类跳过）。
- `MOSS_REAL_DSH=1 DSH_HOME=... mvn ... -Dtest=DshToolGuardContractTest`：**1 pass**（真实 DSH 进程 + 测试插件，allow/deny 都经过插件）。
- `node --test core/adapters/dsh/src/test/js/moss-tool-guard.test.mjs`：**12 pass / 0 fail**。
- 真实 DSH headless + 假 guard：`read` 触发 `authorize`→`dispatched`→工具执行并返回 `DONE`；`bash` 被假 guard 拒绝，DSH 未执行命令并报告 `E_TOOL_NOT_GRANTED`。完整 `moss serve` + 真实 PG 审计未跑（本机无 Docker，且 `moss serve` 无公开控制通道）。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过 | `MossServerTest`、`ToolGuardTokenRegistryTest`、`DshRuntimeFactoryTest`（含 guard off 环境为空、就绪标记）、`DshSessionPatchTest`、`DshToolGuardPluginTest` |
| T2 | 通过 | `ToolGuardServiceTest.platformAuthorizationMatrix`、`disabledCatalogEntryDenies`、`baselineCatalogCoversActualDshTools`、`ToolCatalogBaselineTest` |
| T3 | 通过 | `WorkspacePathPolicyTest`、`ToolGuardServiceTest.pathEscapeMatrixAndSelfNeverAsks`、`ToolGuardServiceTest.officeInputPathPolicy`、`moss-tool-guard.test.mjs` path 断言 |
| T4 | 部分通过 | `ToolCatalogBaselineTest`（38 个；模型可见 30 个子集）；live `ctx.tools.schemas()`/`request/header` 快照是手工记录，未提交快照文件 |
| T5 | 通过 | `ToolGuardServiceTest.approvalsDisabledTurnsAskIntoDeny`（含审计行/无 approval 断言）、`crossPrincipalApprovalLifecycle`、`externalApprovalRoutesAndRejectsMissingApprover`、`moss-tool-guard.test.mjs` ask 用例 |
| T6 | 通过 | `TurnLedgerTest`、`ToolGuardServiceTest.turnBindingAndIdempotency`、`ToolGuardHttpServerTest.rejectsSessionOutsideTokenBinding`、`allowThenDispatchIsSingleUse`、`SessionKernelRegistryTest.turnLedgerStaysActiveUntilCoreReportsTurnEnd` |
| T7 | 通过 | `ToolGuardHttpServerTest`、`ToolGuardServiceTest.auditFailureDenies`、`moss-tool-guard.test.mjs` 非法 JSON/网络/超时/非法参数/dispatched 失败 |
| T8 | 通过 | `moss-tool-guard.test.mjs`（12 个用例；含子 session 前缀、digest 稳定性、就绪标记） |
| T9 | 未执行（本机无 Docker） | `PostgresToolGuardStoreTest`/`PostgresMigrationTest` 本机 skipped；以 CI 为准 |
| T10 | 部分通过 | `DshToolGuardContractTest`（真实 DSH + 测试插件）；`dsh headless` 的 `read` allow 与 `bash` deny 日志；完整 `moss serve`/PG 审计未执行 |

执行中发现并修复：

- 子 session（subagent/PTC）如果直接上报 `exec.agent.id`，会与 token 绑定的根 session 不符；插件改为上报 `MOSS_TOOL_GUARD_SESSION_ID`，并用子 session 前缀保证 `toolCallId` 唯一，`authorize` 与 `dispatched` 使用同一个值。
- `StaticToolCatalog.defaults()` 保留为 C2a 测试用的最小目录；生产装配改用 `baseline()` 读取 38 工具目录，避免测试替身与生产目录混用。
- `SessionKernelRegistry` 原来在 `session/prompt` 受理回执返回时就结束 turn；DSH 的工具调用发生在其后，会导致所有工具 `E_NO_ACTIVE_TURN`。改为在 `turn/end` 对应的 observer 终态时结束，并补了异步 turn 的生命周期测试。
- 实测 DSH 对插件 `apply()` 失败只打 warning 并继续执行工具；把插件改为 `apply()` 成功后写就绪标记，`DshRuntimeFactory` 等不到就失败启动，避免 fail-open。
- 插件从 Principal 可写的 `DSH_HOME/plugins` 移到网关所有的共享 `baseHome/plugins`，文件 0444、目录 0755，Principal 不能改写插件。

## 已知问题

- 一期不做人工审批；跨 Principal/外部资源的 `ASK` 在服务端直接 deny，不会出现 pending；`--tool-guard-approvals=on` 在 v7 直接报错。
- 路径预检覆盖 `file_path`、`path`（含 `glob`/`grep` 显式提供了 path 时）与 Office `input`；`present` 的数组路径、`bash` 的 `workdir`/命令不做服务端预检，文件边界由 UID/POSIX 负责。`bash` 授权等于接受 Principal 可执行任意同 UID 代码，guard 不是对抗性沙箱。
- 工具目录以 2026-12-02 的 DSH `moss-poc` 实际注册集合为准（38 个）；DSH 升级新增工具时，需要手工重新采集并走一次显式更新 PR；自动测试只守目录内部一致性。
- DSH 对插件激活失败只 warning 并继续执行工具（已实测）；v7 用 `MOSS_TOOL_GUARD_READY_FILE` 就绪标记让 Runtime 启动失败，避免裸跑，但这是新增的启动握手，需要真实 `moss serve` 环境再验证一次。
- `DshToolGuardContractTest` 已用真实 DSH 进程 + 测试插件验证插件加载和 allow/deny 派发；完整 `moss serve` + 真实 PG 审计仍需在有 Docker/PG 的环境补一轮，不能把假 guard 当成完整 Moss 审计证据。
- Node 插件测试是否进入 CI 是开放问题 Q2；本机 Node 可用，CI 侧若没有 Node 会跳过并记录。
- 就绪标记在 Principal 可写的临时目录，token 也继承进 DSH 进程环境；已经拿到 `bash`/`plugin_manager` 授权的 Principal 可以读取 token 或伪造就绪标记/替换 Principal 可写的 patch。这不是跨 Principal 提权，但意味着 Tool Guard 不是对抗同 UID 代码的沙箱；这与 ADR 0001 的“Tool Guard 拦不住 bash”边界一致。要消除它需要服务端 token 就绪端点、受限 token 传递和 gateway 所有的 patch 目录，留给后续加固单元。
