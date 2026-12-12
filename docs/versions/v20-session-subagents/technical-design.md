# v20 会话树：持久会话统一为根会话 + 子代理 · 技术设计

> 状态：技术设计（2026-12-12，C3 已确认）。
>
> 输入：[v20 需求](prd.md)（C1 与结构方向已确认）、[v20 界面说明](interface.md)（C2 已确认）。
>
> 关联：[ADR 0026](../../decisions/0026-persistent-sessions-as-roots.md)（持久会话统一为根会话）、[ADR 0025](../../decisions/0025-subagent-preset.md)（子代理 preset）、[ADR 0023](../../decisions/0023-session-role-tool-visibility.md)（会话角色）、[v19 技术设计](../v19-main-tool-surface/technical-design.md)、DSH `0.2.3-alpha.3` 的 `dsh-api-session-controller` / `dsh-subagent` / `dsh-agent-preset` / `dsh-workspace`。

## 0. 术语

- **Session（会话）**：持久对话，DSH 根会话，没有 `parentSession`。主会话是 MAIN Session，项目会话是 WORKER Session。
- **Subagent（子代理）**：一次性委派，DSH 子代理会话（`origin=subagent`、有 `parentSession` 与 `delegationDepth`），由 `agent_spawn` 创建。
- `task_spawn` 建 Session，不建 Subagent；Session 之间的父子关系只记在 Moss ledger 的 `parentSessionId`。

## 1. 两层会话树

产品树和 DSH 执行树分开，事实各归各家：

```text
Moss 产品树（Session ledger，归属/项目/结果的唯一事实）
  主会话 MAIN（特殊根）
  └─ 项目会话 WORKER ×N（人创建、task_spawn 创建；parentSessionId = 主会话）
       每个持久会话自己的直接子级：
       ├─ 项目会话（只有主会话有；人创建 + task_spawn）
       └─ 子代理（不写 ledger）

DSH 执行树（session header / subagent catalog）
  主会话：root session（无 parentSession）
  项目会话：root session（无 parentSession；cwd = tasks/<taskId>）
  子代理：subagent session（origin=subagent、parentSession、delegationDepth、agentPreset=moss-subagent）
```

规则：

- **持久会话 = DSH 根会话**。主会话、人创建项目会话、`task_spawn` 项目会话都是根会话，`sessionController.create` 创建。
- **临时委派 = DSH 子代理会话**。只由 `agent_spawn` 创建，是叶子，不进 ledger。
- 产品树以 ledger 为准；DSH 树只负责执行与子代理生命周期。两边不互相复制事实（红线 4）。

### 1.1 判定规则

| 会话 | ledger | DSH header |
|---|---|---|
| 主会话 | `role=MAIN`，无 task/parent | root，cwd = workspace 根 |
| 项目会话（人创建） | `role=WORKER`，task + parent | root，cwd = `tasks/<taskId>` |
| 项目会话（`task_spawn`） | 同上 | root，cwd = `tasks/<taskId>` |
| 子代理 | 无 | `origin=subagent` + `agentPreset=moss-subagent`，有 `parentSession` |

工具面第一帧只读 session 形状，按顺序：`agentPreset=moss-subagent` 或 `origin=subagent` → SUBAGENT；`isSeeded=true` 的普通分支 → WORKER；`cwd` 在 `<workspace>/tasks/` 下 → WORKER；其余有 cwd 的根会话 → MAIN；都没有 → PENDING。

## 2. 第一部分：`task_spawn` 改为根会话

### 2.1 创建路径

```text
主会话 task_spawn
  → Control 取项目（cwd = tasks/<taskId>）
  → DSH 原生审批（不变）
  → workspaceRegistry.create(cwd, task.title)      // 项目的 DSH workspace
  → POST /moss/web/task/reserve                     // ledger: WORKER + task + parent + label
  → sessionController.create({ workspaceId, sessionId: childId })
  → sessionController.prompt({ sessionId: childId, mode: 'queue', content: [brief], requestId }, exec.signal)
```

> `mode` 是 DSH `SessionPromptRequest` 的必填字段；`prompt` 的第二个参数是 AbortSignal（stock Remote 包装直接调 `signal.throwIfAborted()`），Host 内直调必须显式传。

- `sessionController` 是 stock `dsh-api-session-controller`（v14 起 profile 不加载旧 `moss-session-controller`）。浏览器项目行 `+` 走的就是它的 `create`，本次是同一个方法在 Host 内直调。
- 按 `workspaceId` 创建（不是 cwd）：仅 cwd 的会话在客户端会落到「选择工作区」页；`workspaceId` 让项目会话从侧栏点开就是普通会话页（与 v15 人创建一致）。
- **cwd 统一为项目目录 `tasks/<taskId>/`**，与 v15 人创建一致。`task_spawn` 删除 `name` 参数（不再分配 `sessions/<name>/`），`resolveChildCwd` 删除；`E_DIR_EXISTS` 不再是用户可见错误。
- `sessionController.create` 用 `{ sessionId }` 指定 id，create 内部 `claim` 生成同名会话；`workspace.attachSession` 把它挂进 workspace。返回值 `{sessionId}` 必须与预留 id 一致；不一致时把预留的 ledger 行标 ENDED（`spawn-failed`）并返回 `E_SPAWN_ID_MISMATCH`。create 实际返回的额外会话不登记、也不由 Moss 删除。
- `prompt` 立即返回 `{accepted:true}`，项目会话在独立会话里跑自己的 turn；主会话不等结果（与 v19 的异步 `startActivation` 一致）。

### 2.2 归属与采纳的竞态

- 先 `task/reserve` 落 ledger 行，再 `sessionController.create`。
- `session/created` 采纳到达时，`adoptRoot` 发现该 id 已有 `taskId`，直接返回现有行，不再升 MAIN、不产生 `SESSION_ADOPTED(ROOT)`。
- 与人创建相反的顺序（人创建是先 create 再 link）都收敛到同一行：`adoptWorker` 幂等，`adoptRoot` 不覆盖 `task_id`（`SessionStore` 契约已写明）。
- 并发风险：workspace 失败发生在 reserve 之前，只发 `SPAWN_REJECTED {outcome:'workspace-failed'}`，没有 ledger 行可清理；create 失败 → `spawn-failed` 把预留行标 ENDED；create 成功但 prompt 失败 → `spawn-failed` + `E_SPAWN_PROMPT_FAILED`，DSH 侧保留一条空白根会话。`spawn-failed` 只把 ledger 行标成 ENDED（不物理删除），项目列表会保留一条 ENDED 历史行。

### 2.3 完成与结果

- 项目会话的 `turn/end` 照旧由 Control 的 `deriveWorkerOutcome` 写 ResultPack、点亮完成未读；主会话用 `task_get` / 待处理收口。
- 不再依赖 DSH 的 `delivery:'parent'`：根会话不是任何人的子代理。
- `result_submit` 仍是 WORKER 的唯一显式收口工具。
- v15–v19 的子代理 worker 不是 Session；v20 不迁移、不兼容，只保留只读记录。

## 3. 直接子级：读取与消息

### 3.1 Control 新增只读端点

`GET /moss/web/session/{sessionId}/children`：

- 校验 `sessionId` 属于当前 Principal；不属于/未知一律 404（不泄露是否存在）；
- 遍历 `tasks.list(tenant, principal, ALL)`，对每个 task 用 `sessions.listByTask` 取会话，保留 `parentSessionId == sessionId` 的行；
- 返回 `{ children: [ sessionView + taskTitle + archived ] }`。

不新增表、不改端口：`TaskService.list` + `SessionService.listByTask` 组合即可。会话数受项目数约束；后续有性能需求再加 `listByParent` 端口。

### 3.2 `list_my_agents`（Moss 工具，MAIN/WORKER）

- 调用方是 v20 根会话；子代理不注册这个工具。
- 项目子级：`GET /moss/web/session/<caller>/children`；状态用 `ctx.agents.get(id) !== undefined` 判活，活动时间用 `lastActiveAt`。
- 子代理子级：`ctx.subagents.rootOf(agent)`（**传调用者 Agent，不是 Session**）→ `ctx.subagents.listDescendants(root.id)`，保留 `parentId === agent.session.id` 的行（排除 diagnostic）。catalog 读不到时返回 `E_CATALOG_UNAVAILABLE`，不能静默当成空列表。
- 合并返回：

```json
{ "agents": [
  { "id": "...", "label": "...", "kind": "project", "taskId": "t_1", "live": true, "lastActiveAt": "..." },
  { "id": "...", "name": "reader", "kind": "subagent", "depth": 1, "activity": "running", "hasChildren": false }
] }
```

子代理字段直接取 catalog 行（`id` / `name` / `depth` / `activity` / `hasChildren`），`label` 优先取 catalog 的 `label`，再回退 name/id，不自己发明状态。

- 主会话看到所有人创建/工具创建的项目会话 + 自己的子代理；项目会话的 ledger 子级为空，只看到自己的子代理；子代理不调用。
- v15–v19 的旧 worker 仍在 ledger 里，会作为 project 行出现（仅展示）；它们不会因为持久化 catalog 里同 id 的行而重复出现或走子代理恢复路径。`message_agent` 对它们按 project 路由到 `sessionController.prompt`；旧 worker 不是根会话，v20 不保证可用，也不提供兼容入口。

### 3.3 `message_agent`（Moss 工具，MAIN/WORKER）

- 参数 `agent`（项目会话或子代理的 id；或子代理的 name）、`message`。项目会话没有 name 路由。
- 先用 3.2 的合并列表校验目标是直接子级；不是 → `E_NOT_DIRECT_CHILD`。
- 项目子级：`sessionController.prompt({ sessionId, requestId: randomUUID(), mode: 'queue', content: [{ type:'text', text: prefixed }] }, exec.signal)`。消息文本固定前缀 `【来自父会话】\n\n<message>`；完成后项目会话的新 turn 由它自己的工具面执行。冷会话会被 resume。
- 子代理子级：`ctx.subagents.sendMessage(caller, targetId, [{type:'text',text}], { signal })`。
- 返回 `{ messageId }`（prompt 用 requestId；子代理用 sendMessage 的返回值）。

### 3.4 `wait_agent`（保留原生）

- 原生 `wait_agent` 只等**调用者自己的收件箱**：子代理的完成/消息会进来，项目子级不会（根会话不向任何人投递）。
- 项目子级的完成看结果包/完成未读，用 `task_get`；这是 v14 起人创建项目会话的既有语义，v20 只是把它扩展到工具创建。
- `wait_agent` 从 MAIN_ONLY 移出，MAIN 与 WORKER 都可用；子代理的 preset 不挂 `tool-subagent-control`，deny 再兜一层。

## 4. 第二部分：子代理

### 4.1 `moss-subagent` agent preset

在 `web/src/cordis.patch.yml` 用 `@deepseek-ai/dsh-agent-preset` 声明（不进 dsh-web-app 的 preset 列表）：

```yaml
- insert:
    - id: preset-moss-subagent
      name: '@deepseek-ai/dsh-agent-preset'
      config:
        id: moss-subagent
        order: 50
        plugins:
          - id: persona
            name: '@deepseek-ai/dsh-persona'
            config:
              prefix: >-
                You are a delegated subagent. Finish one brief and return
                the result to the session that created you; you cannot create
                further subagents, manage other sessions, submit results, or ask
                the user questions. If the task needs a human decision, stop and
                state the question in your final answer.
          - id: time-context
            name: '@deepseek-ai/dsh-time-context'
          # Host 只跑 Linux/macOS；不挂 pwsh，避免 !!js 让只读 YAML 校验
          # （StaticModelProviderCatalogTest 的 SnakeYAML）解析失败。
          - id: tool-bash
            name: '@deepseek-ai/dsh-tool-bash'
            config:
              enableRunInBackground: false
              promoteOnTimeout: false
          - id: tool-fs
            name: '@deepseek-ai/dsh-tool-fs'
            config:
              applyPatch: false
          - id: tool-fs-search
            name: '@deepseek-ai/dsh-tool-fs-search'
            config:
              sampleOverCapGlobResults: false
          - id: skill-filesystem
            name: '@deepseek-ai/dsh-skill-filesystem'
          - id: tool-skill
            name: '@deepseek-ai/dsh-tool-skill'
          - id: tool-todo
            name: '@deepseek-ai/dsh-tool-todo'
            config:
              allowParallelInProgress: false
          - id: tool-web
            name: '@deepseek-ai/dsh-tool-web'
            config:
              fetch: true
```

- 不挂：jobs、schedule、ask-user、goal、present、office、cordis、plugin-manager、subagent、subagent-control、workflow。
- `tool-bash` 关掉 `run_in_background` 与超时转后台：子代理没有 `job_*` 工具，后台任务拿不到结果还会留下孤儿进程。
- `tool-fs-search.sampleOverCapGlobResults` 与 `tool-todo.allowParallelInProgress` 是必填、无默认值；漏写会让整个 preset 在真实 Host 挂载失败（本地走查发现，见证据文件）。
- `agentPreset` 写进 session header，Host 重启后仍可分类；preset 是组合边界，不只是可见性。
- `moss-role-tools` 仍兜底隐藏挂在 Host 组合层的全局 Moss 工具（`task_*`、`result_submit`、`agent_spawn` 等）。

### 4.2 `agent_spawn`（Moss 工具，MAIN/WORKER）

| 项 | 内容 |
|---|---|
| 参数 | `brief`（必填）、`name`（可选，小写英文，字母开头，≤32；`lead` 是保留名，不能使用）、`label`（可选，展示标题） |
| 结果 | 只在调用方提供 `name` 时返回 `name`；DSH 自动分配的名字不回传 |
| 拒绝 | 调用者是子代理（`agentPreset='moss-subagent'` 或 `origin='subagent'`）或 `delegationDepth >= 2` → `E_SUBAGENT_LEAF`；`brief` 空 → `E_BAD_ARGS`；`name` 不合法或为 `lead` → `E_BAD_NAME`；DSH `ACTIVATION_LIMIT_REACHED` → `E_CAPACITY`；`DUPLICATE_AGENT_NAME`/`DUPLICATE_CHILD` → `E_NAME_TAKEN`；`DEPTH_EXCEEDED`/`INVALID_DEPTH` → `E_DEPTH`；`agent-preset/*` → `E_SUBAGENT_PRESET` |
| 审批 | 无 |
| 控制面 | 不写 Control、不建项目、不写结果包 |

```js
const parent = exec.agent.session
const depth = parent.header.delegationDepth ?? 0
if (parent.header.agentPreset === 'moss-subagent'
    || parent.header.origin === 'subagent' || depth >= 2) {
  fail('E_SUBAGENT_LEAF', '子代理不能再开下一级')
}
const childId = randomUUID()
const cwd = ctx.workingDirectory?.get(exec.agent.session) ?? parent.header.cwd
await ctx.subagents.startActivation({
  provider: 'spawn',
  childId,
  label,
  ...name === undefined ? {} : { name },
  prompt: [{ type: 'text', text: brief }],
  parent: exec.agent,
  ...cwd === undefined ? {} : { cwd },
  maxDepth: 2,
  agentPreset: 'moss-subagent',
  delivery: 'parent',
  signal: exec.signal,
})
```

- 根会话父（深度 0）→ 子代理深度 1；子代理父（深度 1）会被工具拒绝，不会再开下一级。`maxDepth: 2` 与 preset（没有委派工具）共同保证叶子。
- 结果异步回流：子代理完成后 DSH 把最终回答投递到父会话收件箱；父会话用 `wait_agent` 等，或在下一个 step 看到。

### 4.3 `moss-role-tools` 的 SUBAGENT 角色

- 分类顺序：`header.agentPreset === 'moss-subagent'` 或 `origin=subagent` → SUBAGENT；其余按 §1.1。
- `SUBAGENT_DENY = MAIN_ONLY ∪ WORKER_ONLY ∪ REMOVED ∪ MOSS_AGENT_TOOLS ∪ {wait_agent}`；不注册主会话路径 context，不查 Control。Goal/present/wait_agent 等只在持久 preset 里注册的名字对子代理是缺失的，放入 `OPTIONAL_REMOVED` 避免每步重复 restrict。
- `MOSS_AGENT_TOOLS = {agent_spawn, list_my_agents, message_agent}`：MAIN/WORKER 可见，PENDING 与 SUBAGENT 显式 deny。
- 原生 `list_agents` / `send_message` 加入 `REMOVED`（两个持久角色都看不到）；`wait_agent` 从 MAIN_ONLY 移出。
- 相对 v19 的工具面直接改动：MAIN 去 `list_agents` / `send_message`、加三个新工具；WORKER 加 `wait_agent` 与三个新工具；SUBAGENT 为 11（含 `web_search`，取决于 web seam）。子代理 preset 不挂的工具由组合保证不可见；deny 只兜底全局 Moss 工具与持久 preset 名字。本地真实 Host 实测总数为 MAIN 39 / WORKER 30；v19 本地实测为 33 / 21。v19 本地 `standard` preset 没挂载 `web_search`、`exit_plan_mode`、`document_*`、`office_*`（见 [v19 技术设计](../v19-main-tool-surface/technical-design.md)），v20 本地 profile 挂了其中 5 个（`web_search`、`exit_plan_mode` 与三个 `office_*`），因此不按旧基线推算净增量。

## 5. 工作台

- 子代理不写 ledger；侧栏/项目列表来自 ledger，天然不出现。
- 搜索**已经**按 ledger 归属过滤：`client.js` 的 `visibleContentHits` 只保留主会话与项目会话（`snapshot.tasks[].sessions`），标题命中也只遍历同一组；子代理不写 ledger，因此不会出现在搜索结果里。本版不改客户端搜索代码，走查确认即可。
- 待处理不产生子代理项（没有提问/审批工具）。
- 父会话的 DSH 子代理切换器保留，不拦截。

## 6. 改动面

| 文件 / 面 | 改动 |
|---|---|
| `web/src/moss-task-tools.mjs` | `task_spawn` 改用 workspace + `sessionController.create` + `prompt`；`inject` 增加 `sessionController`/`workspaceRegistry`；删 `resolveChildCwd`/`E_DIR_EXISTS`/`name` 参数 |
| `web/src/moss-agent-tools.mjs` | 新增：`agent_spawn`、`list_my_agents`、`message_agent`；`inject` 含 `tools`/`subagents`/`agents`/`sessionController`/`workingDirectory` |
| `web/src/moss-role-tools.mjs` | SUBAGENT 角色；`list_agents`/`send_message` 进 `REMOVED`；`wait_agent` 两边可用；新增工具 deny 规则；路径 context 文案（不再提 sessions/<name>） |
| `web/src/cordis.patch.yml` | 插入 `preset-moss-subagent` 与 `moss-agent-tools` |
| `web/src/install-profile.mjs` | 插件列表加 `moss-agent-tools` |
| `web/src/moss-workbench-client/client.js` | 无代码改动；走查确认既有 ledger 过滤覆盖子代理 |
| `core/harness/.../MossWebControl.java` | 新增 `GET /moss/web/session/{id}/children` |
| `core/harness/src/main/resources/tool-catalog.json` | +3 条，48 → 51 |
| `core/portal/src/main/resources/application.yml` | `tool-guard-allow` 加三条（Tool Guard 仍默认关） |
| `.github/workflows/*-deploy.yml` | 工具循环加三条 |
| `docs/decisions/0026-*.md`、`0025-*.md`、v20 文档 | 新增/更新 |
| `web/test/…`、`core/…/test` | 创建路径/角色/直接子级/过滤/catalog 用例 |

不改数据库 schema、不改 Control 现有路径语义、不改 `core/domain` / `core/application/port`。

## 7. 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | `task_spawn` 根会话化 + 直接子级端点 | 两种项目会话同类；能打开、能继续对话、结果包不变 |
| 2 | 子代理 preset + `agent_spawn` + SUBAGENT 角色 | 子代理第一帧只有干活工具；不能开下一级；结果回到父会话 |
| 3 | `list_my_agents` / `message_agent` + 原生 list/send 隐藏、wait 放宽 | 直接子级合并正确；非直接目标拒绝 |
| 4 | 工作台走查确认（既有 ledger 过滤覆盖子代理） | 子代理不出现在侧栏/项目/待处理/搜索；父会话切换器可见 |

## 8. 失败模式

| 情况 | 行为 |
|---|---|
| `sessionController.create` 失败 | `spawn-failed` 把 ledger 行标 ENDED + `E_SPAWN_FAILED`；不产生新的 DSH 会话 |
| workspace 不可用 | `SPAWN_REJECTED {outcome:'workspace-failed'}` + `E_WORKSPACE_UNAVAILABLE`；不 reserve、不 create |
| `create` 返回的 id 与预留不一致 | `spawn-failed` + `SPAWN_REJECTED {outcome:'id-mismatch'}` + `E_SPAWN_ID_MISMATCH` |
| create 成功、prompt 失败 | `spawn-failed` + `E_SPAWN_PROMPT_FAILED`；DSH 侧保留空白根会话，ledger 行标 ENDED |
| 参数不合法 | `E_BAD_ARGS` / `E_BAD_NAME` |
| 目标不是直接子级 | `E_NOT_DIRECT_CHILD` |
| 缺少 stock controller | `E_NO_SESSION_CONTROLLER`，先 `spawn-failed` |
| catalog 读不到 | `E_CATALOG_UNAVAILABLE`，不静默当成空列表 |
| 给项目子级发消息失败 | `E_MESSAGE_FAILED` |
| 子代理 preset 没装上 | `startActivation` 报错 → `E_SUBAGENT_PRESET`，不产生半成品会话 |
| 子代理 `name` 与同父下的名字冲突 | DSH 拒绝 → `E_NAME_TAKEN`，不产生半成品会话 |
| DSH 并发满 | `E_CAPACITY`，父会话可重试 |
| 子代理崩溃/超时 | 结果/错误投递回父会话；父会话继续 |
| Host 重启 | 子代理结束；项目会话是根会话，可正常 resume |
| 旧 profile（无子代理 preset） | `agent_spawn` 返回 `E_SUBAGENT_PRESET`；MAIN/WORKER 其余工具面不变 |

## 9. 安全与边界

- 所有会话与子代理同 Principal UID、同进程；文件访问边界仍是 Principal，不是新的隔离。
- `task_spawn` 仍是唯一能创建项目会话的工具（仅主会话 + 审批）；Control 的 role/task/parent 校验不变。
- 子代理拿不到 `result_submit`、`task_*`、agent 管理；伪造调用会被 Control 按 WORKER + actor 同 id + task 归属拒绝。
- `message_agent` 只对直接子级；越权目标在校验层拒绝。
- 深度由 preset（没有委派工具）+ 工具拒绝 + DSH `maxDepth` 三层约束。

## 10. C3 已确认

1. **Q1 · 完成信号（已确认）**：项目会话（两类）都靠 `turn/end` → ResultPack/完成未读；主会话不收到 DSH 父子投递，与 v15 人创建项目会话一致。

已确认：项目会话工作目录统一为项目目录；`task_spawn` 删除 `name` 参数；`web_search` 允许；保留原生 `wait_agent`。
