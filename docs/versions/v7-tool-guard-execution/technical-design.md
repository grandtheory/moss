# v7 工具治理执行面 · 技术设计

- 状态：技术设计与测试方案已定（2026-12-02）
- 需求：[prd.md](prd.md)
- 契约：[ADR 0007](../../decisions/0007-tool-guard-contract.md)
- 前置：[C2a 工具治理内核](../c2-tool-guard/technical-design.md)、[v6 运行入口与生命周期](../v6-runtime/technical-design.md)

## 1. 架构

### 1.1 组件与边界

```text
MossServer.start()
  └─ ToolGuardHttpServer（C2a，回环 127.0.0.1）
       └─ ToolGuardService（C2a，平台授权/审计/turn 绑定）

DshRuntimeFactory.start(sessionId)
  ├─ ToolGuardCredentials.issue(...)      每 Runtime 一个 token
  ├─ DshToolGuardPlugin.install(...)      把插件资源写到共享 baseHome/plugins（0444）
  ├─ DshSessionPatch.render(...)          插入 moss-tool-guard 行
  ├─ 注入 URL / TOKEN / SESSION_ID / READY_FILE
  ├─ DshRuntime.start(...)
  └─ 等插件写就绪标记；否则启动失败（DSH 会忽略插件激活失败）

DSH tool call
  → tools/pre-execute（DSH 自己的 self-consent / guards / approval）
  → tools/execute wrapper（moss-tool-guard）
       → POST /moss/tools/authorize
       → allow：POST /moss/tools/dispatched → next() → 工具体
       → deny / ask / 传输失败：throw → 工具体不执行
```

关键边界：

- **策略只在 Moss**：插件不本地放行、不缓存授权、不解释角色；它只上报 `sessionId`、`toolCallId`、`tool`、`path`、`argsDigest`。
- **DSH 的 self-consent 先行**：`tools/pre-execute` 仍由 DSH 处理；Moss 不返回 `ask` 给 DSH，也不与 DSH 审批抢同一次动作。
- **Moss 是最后一跳**：插件注册在 `tools/execute`（around-dispatch），而不是 `tools/pre-execute`。原因见 §1.2。
- **文件边界仍是 UID/POSIX**：Tool Guard 只做平台策略与审计，`bash` 等工具的文件访问由 v4 的 UID 权限兜底（[ADR 0001](../../decisions/0001-security-boundary.md) §3）。

### 1.2 为什么用 `tools/execute`，不用 `tools/pre-execute`

DSH 的 `tools/pre-execute` 是可重排的 waterfall：任何一个 listener 都可以返回 `deny`、`ask` 或直接 `next()`，后面的 listener 可能根本不执行。如果 Moss 只挂在 pre-execute：

- 另一个 hook 先返回 `ask` 并被 DSH 批准后，pipeline 会进入 guards，而不一定回到 Moss 的 listener；Moss 授权可能被绕过。
- 反过来，如果 Moss 先 ask，会和 DSH 的 self-consent 形成两张卡。

`tools/execute` 是 dispatch 前的 around wrapper，位于 pre-execute、guards、approval 之后，**每次真正要执行工具时都会经过**。在这里同步调用 Moss：

- DSH 自己的 self-consent 已完成，不会出现第二张审批卡；
- Moss 的 allow/deny 是工具体执行前的最后一道门；
- 传输失败、审计失败、审批关闭都可以在这里 fail-closed，并且不会执行工具体。

### 1.3 生命周期

- `MossServer.start()` 先启动 `ToolGuardHttpServer`，再启动 reaper；`close()` 先停止接受新 turn、停在途 drain，再停 guard，让在途 turn 的工具调用仍能授权。
- 每次 `DshRuntimeFactory.start`：
  1. `workspaceFiles.provision(location)`；
  2. `toolGuard.issue(sessionId, location, config)`；guard off 时返回 empty；
  3. 有 credential 时 `DshToolGuardPlugin.install(settings.baseHome())`，把插件写到共享 `baseHome/plugins/moss-tool-guard.mjs`（0444，目录 0755）；Principal 自己的 `DSH_HOME` 可写，不能放插件；
  4. 写 patch（有 credential 才插入插件行）；
  5. 注入 `MOSS_TOOL_GUARD_URL` / `TOKEN` / `SESSION_ID` / `READY_FILE`；
  6. 启动 DSH，等待插件写出的就绪标记；DSH 对插件激活失败只 warning，不能把“进程起来了”当成插件已生效。
- 任一步失败都 revoke 已签发 token 并关闭已启动的 Runtime；插件安装/就绪失败视为 Runtime 启动失败（fail-closed），不能无插件启动。
- guard off：不签发 token、不写插件、不插入行、不启动端点；DSH 行为与 C2a 合并后一致。

## 2. 数据模型

### 2.1 工具目录

DSH `moss-poc` 当前实际注册 38 个工具（`ctx.tools.schemas()`，2026-12-02）；真实模型请求可见 29–30 个，随 provider 配置变化。目录以**实际注册集合**为准，模型可见集合是它的子集。

目录是构建期只读资源 `core/harness/src/main/resources/tool-catalog.json`，由 `StaticToolCatalog` 加载；未知工具一律 deny。所有条目都是 `SELF`：Moss 的资源边界是 Principal/Workspace，互联网访问用 `ToolRisk.EXTERNAL` 表达，由平台 grant 控制，不触发人工审批。

| 工具 | risk | requiresPath | 路径参数 |
|---|---|---|---|
| `ask_user_question` | READ | false | — |
| `bash` | IRREVERSIBLE | false | — |
| `create_goal` | INTERNAL | false | — |
| `edit` | WRITE | true | `file_path` |
| `exit_plan_mode` | INTERNAL | false | — |
| `get_goal` | READ | false | — |
| `glob` | READ | false | — |
| `grep` | READ | false | — |
| `job_kill` | INTERNAL | false | — |
| `job_list` | READ | false | — |
| `job_output` | READ | false | — |
| `list_agents` | READ | false | — |
| `office_convert` | WRITE | true | `input` |
| `office_recalculate` | WRITE | true | `input` |
| `office_render` | READ | true | `input` |
| `plugin_manager` | IRREVERSIBLE | false | — |
| `present` | READ | false | — |
| `read` | READ | true | `file_path` |
| `read_image` | READ | true | `file_path` |
| `schedule_create` | INTERNAL | false | — |
| `schedule_edit` | INTERNAL | false | — |
| `schedule_list` | READ | false | — |
| `schedule_view` | READ | false | — |
| `send_message` | INTERNAL | false | — |
| `skill` | READ | false | — |
| `subagent` | INTERNAL | false | — |
| `subagent_fork` | INTERNAL | false | — |
| `team_task_create` | INTERNAL | false | — |
| `team_task_get` | READ | false | — |
| `team_task_list` | READ | false | — |
| `team_task_update` | INTERNAL | false | — |
| `todo_write` | INTERNAL | false | — |
| `update_goal` | INTERNAL | false | — |
| `wait_agent` | INTERNAL | false | — |
| `web_fetch` | EXTERNAL | false | — |
| `web_search` | EXTERNAL | false | — |
| `workflow` | INTERNAL | false | — |
| `write` | WRITE | true | `file_path` |

分类规则：

- 文件读写/编辑、Office 输入用 `requiresPath=true`；`file_path` 或 Office `input` 由插件上报，服务端做 `WorkspacePathPolicy` 预检。
- `glob`/`grep` 的 `path` 是可选参数：不传不要求，显式传了仍做 workspace 预检；`present` 的文件是数组；`bash` 的 `workdir`/命令不做服务端路径预检，文件边界由 UID/POSIX 兜底。这是一期明确的限制。
- `web_fetch`/`web_search` 标 `EXTERNAL` 风险；平台 grant 的 `max_risk` 必须到 `EXTERNAL` 才可用。它们仍是 `SELF` scope，不需要人工审批。
- `bash`、`plugin_manager` 是 `IRREVERSIBLE`；平台可以只给部分 Principal 授权。
- `tool-catalog.json` 的 `source` 字段记录 DSH 版本与采集方式；DSH 升级新增工具时由**手工采集**发现差异并走一次目录更新 PR。自动测试只守目录内部一致性与 38/29–30 的已记录基线，不替代 live DSH 采集。

### 2.2 审计与审批

- 不新增表；复用 C2a 的 `tool_authorizations`、`tool_approvals`、`tool_dispatches`。
- 一期审批关闭：`ToolGuardService` 在 would-be `ASK` 时直接落 `DENY`，reason `E_APPROVAL_NOT_ENABLED`，不创建 `tool_approvals` 行。
- `argsDigest`：`sha256:<hex>`，输入是插件对 `exec.arguments` 做的稳定 JSON（对象键排序、无多余空白）；服务端不重算，只存储和审计。
- 审计字段沿用 C2a：actor、session、turn、tool、scope、risk、path、digest、decision、reason、dispatched 时间；不落完整参数、密钥、文件内容。

### 2.3 设置

- `ToolGuardSettings` 增加 `boolean approvalsEnabled`；`--tool-guard-approvals` 在一期只接受 `off`（默认）；显式 `on` 直接报错，避免接上没有通道的 ASK。
- `ToolGuardService` 增加带 `approvalsEnabled` 的构造器；旧构造器保留，默认 `true`，C2a 测试不变；一期装配固定传 `false`。
- 一期 `--tool-guard=on` 时 `approvalsEnabled=false`，`--tool-guard-tenant-approver` 可以缺省；C2b 接上审批通道后再开放 `on`。
- `ToolGuardSettings.disabled()` 返回 `enabled=false, approvalsEnabled=false, 5m, null`。

## 3. 接口

### 3.1 已有内部 HTTP（不变）

```http
POST /moss/tools/authorize
Authorization: Bearer <runtime token>
{
  "sessionId": "s_...",
  "toolCallId": "call_...",
  "tool": "read",
  "path": "src/a.txt",
  "argsDigest": "sha256:..."
}
→ 200 {"decision":"allow","authorizationId":"ta_..."}
→ 200 {"decision":"deny","reason":"E_..."}
→ 200 {"decision":"ask","authorizationId":"ta_...","approvalId":"ap_..."}   // 一期不出现
```

```http
POST /moss/tools/dispatched
Authorization: Bearer <runtime token>
{"authorizationId":"ta_...","toolCallId":"call_..."}
→ 200 {"dispatched":true}
```

- 身份来自 token 绑定，插件不发送 tenant/principal/workspace/agent。
- `sessionId` 必须等于 token 绑定；否则 403 `E_TOKEN_MISMATCH`。
- 审计失败时 `authorize` 返回 200 `deny E_AUDIT_UNAVAILABLE`；插件按 deny 处理。

### 3.2 插件契约

插件是单个无依赖的 ESM 文件 `moss-tool-guard.mjs`，由 `DshToolGuardPlugin.install` 从 classpath 资源复制到共享 `baseHome/plugins/`，通过 patch 行加载。

环境变量（由 `DshRuntimeFactory` 注入）：

- `MOSS_TOOL_GUARD_URL`：必须是 `http://127.0.0.1:<port>`；否则插件加载失败。
- `MOSS_TOOL_GUARD_TOKEN`：非空；否则加载失败。
- `MOSS_TOOL_GUARD_SESSION_ID`：本 Runtime 的根 session，token/TurnLedger 绑定它；否则加载失败。
- `MOSS_TOOL_GUARD_READY_FILE`：Principal 临时目录下的就绪标记；插件 `apply()` 成功注册 listener 后写入根 session。`DshRuntimeFactory` 等不到该文件就关闭 Runtime，防止 DSH 忽略插件激活失败后裸跑。
- `MOSS_TOOL_GUARD_TIMEOUT_MS`：可选，从进程环境继承；工厂不注入，默认 3000。

插件只注册一个 Cordis listener：

```js
ctx.on('tools/execute', async (exec, next) => {
  // exec.agent.id = sessionId; exec.callId = toolCallId; exec.name = tool
  // exec.arguments = parsed args; exec.signal = cancellation
  // 1. 授权；失败/deny/ask -> throw（工具体不执行）
  // 2. dispatched；失败 -> throw
  // 3. return next()
})
```

- 没有 `exec.agent`、没有 sessionId、没有 `callId`、tool name 为空、参数不是 JSON 对象、URL/token/session 不合法：抛错（`E_NO_SESSION` / `E_CALL_ID` / `E_TOOL_NAME` / `E_BAD_ARGS` / `E_CONFIG`）。
- `exec.agent.id` 是子 session（subagent/PTC）时，仍上报根 session；`toolCallId` 用 `<childSession>:<callId>` 前缀避免跨子 session 撞唯一键。子 Agent 不新建 Principal/权限，沿用父 Principal 的策略。
- `fetch` 使用由 `exec.signal` 与超时合成的 `AbortSignal`（`AbortController` + `setTimeout`，避免依赖较新的 `AbortSignal.any`）；超时/取消抛错。
- `decision=allow` 后调用 `dispatched`，成功才 `next()`。
- `decision=deny` 抛 `MossToolGuardError(code, reason)`；DSH 把抛出的错误归一化为工具失败。
- `decision=ask` 防御性抛 `E_APPROVAL_NOT_ENABLED`；服务端一期不应返回 ask。
- 非 2xx、非法 JSON、网络错误、`dispatched` 非 200：抛错，fail-closed。
- 不打印 token；错误消息只带稳定 reason code，不带参数内容。

路径提取：

```text
file_path -> path
path -> path
office_* 且 input 是字符串 -> path
其它 -> null
```

插件不判断 `requiresPath`；服务端按目录决定是否要求/校验。

`argsDigest` 用 `node:crypto` 对稳定 JSON 做 SHA-256；不发送原始参数。

### 3.3 Patch 行

`DshSessionPatch.render` 在有插件路径时追加：

```yaml
- insert:
    - id: moss-tool-guard
      name: "/abs/path/to/shared/baseHome/plugins/moss-tool-guard.mjs"
```

- 插件路径用 YAML 双引号转义（复用 `DshSessionPatch.quote`）。
- token 只在环境变量里，不写 patch。
- 插件文件 mode `0444`、目录 `0755`，放在网关所有的共享 `baseHome/plugins`；Principal 对私有 `DSH_HOME` 有写权限，不能把可执行插件放那里。
- guard off 时不追加该行。

### 3.4 错误映射

| 来源 | 插件行为 | DSH 结果 |
|---|---|---|
| `authorize` allow | 调 dispatched，`next()` | 工具执行 |
| `authorize` deny `E_*` | throw `MossToolGuardError` | 工具失败，参数未执行 |
| `authorize` ask | throw `E_APPROVAL_NOT_ENABLED` | 工具失败，无审批 |
| 端点不可达/超时/非法响应 | throw | 工具失败，fail-closed |
| 审计失败（HTTP 200 deny） | throw `E_AUDIT_UNAVAILABLE` | 工具失败 |
| `dispatched` 失败 | throw | 工具失败，body 未执行 |
| 插件未激活（DSH 只 warning） | 不注册 listener | `DshRuntimeFactory` 等不到就绪标记，Runtime 启动失败 |
| guard off | 插件未加载 | 无变化 |

### 3.5 工具目录 JSON

```json
{
  "version": 1,
  "source": "dsh 0.2.3-alpha.2 moss-poc ctx.tools.schemas() @ 2026-12-02",
  "tools": [
    {"name": "read", "scope": "SELF", "risk": "READ",
     "requiresPath": true, "enabled": true}
  ]
}
```

`StaticToolCatalog` 从 classpath 读取该资源：`baseline()` 是生产入口；`defaults()` 保留为 C2a 测试用的最小目录，不参与生产装配。测试断言 38 个名字、唯一性、scope/risk 合法、目录覆盖模型可见 29–30 的子集。

## 4. 分期

### 4.1 一期（本单元）

1. 服务端：`ToolGuardSettings.approvalsEnabled`、`ToolGuardService` would-be ask -> deny、`StaticToolCatalog` 38 工具目录、配置解析与装配。
2. 执行面：`moss-tool-guard.mjs`、`DshToolGuardPlugin.install`、`DshSessionPatch` 插入行、`DshRuntimeFactory` 顺序调整与失败撤销。
3. 验证：Java 单测（授权、目录、设置、patch、安装、就绪、turn 生命周期）；Node 插件单测（allow/deny/ask/超时/路径/digest/故障注入）；`DshToolGuardContractTest` 在真实 DSH 进程里验证插件加载与 allow/deny 派发（默认按环境跳过）；真实 DSH headless + 假 guard 手工至少一次 allow + 一次 deny。
4. 文档：ADR 0007 的“C2b 插件”变成“v7 执行面”；README/架构/code-map 指针更新。

验收：PRD A1–A9；本机 A1–A7/A9 有脚本化证据，A8 的 PG 用例因无 Docker 记为未执行；真实 DSH 的完整 `moss serve` + PG 审计仍待有 PG 环境的一轮。

### 4.2 二期（不在本单元）

- 打开 `approvalsEnabled`，恢复 `ASK` 状态与审批状态查询；
- 飞书审批卡/回调、跨 Principal/外部审批人；
- 工具面 profile 的更细粒度启用/禁用（如果需要隐藏某些工具，而不是靠 grant deny）；
- 管理面配置角色/grant。

## 5. 开放问题

1. **Q1**：38 个工具的 `risk` 分类是否按上表锁定？当前倾向：按表；`bash`/`plugin_manager` 为 `IRREVERSIBLE`，`web_*` 为 `EXTERNAL`，其余按读写/内部划分。
2. **Q2**：Node 插件单测是否进入 CI？当前倾向：JUnit 在 `node` 可用时调用 `node --test`，不可用则跳过并在测试方案记为未执行；真实 DSH 一轮作为手工证据，不阻塞 Java CI。
3. **Q3**：`glob`/`grep`/`present`/`bash` 不做服务端路径预检是否接受？当前倾向：接受，文件边界由 UID/POSIX 负责；一期只对 `file_path` 和 Office `input` 做 workspace 预检。
4. **Q4**：DSH 升级新增工具时，`tool-catalog.json` 的更新是否必须单独提 PR？当前倾向：是；由手工 `ctx.tools.schemas()` 采集发现差异，新增工具走一次目录更新 PR，不自动放行。自动测试只守目录内部一致性和已记录基线。
