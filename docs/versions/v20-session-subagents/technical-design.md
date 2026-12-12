# v20 会话树：持久会话统一为根会话 + 临时子代理 · 技术设计

> 状态：技术设计草稿（2026-12-12），待 C3 确认。
>
> 输入：[v20 需求](prd.md)（C1 与结构方向已确认）、[v20 界面说明](interface.md)（C2 已确认）。
>
> 关联：[ADR 0024](../../decisions/0024-persistent-sessions-as-roots.md)（持久会话统一为根会话）、[ADR 0025](../../decisions/0025-helper-subagent-preset.md)（临时子代理 preset）、[ADR 0023](../../decisions/0023-session-role-tool-visibility.md)（会话角色）、[v19 技术设计](../v19-main-tool-surface/technical-design.md)、DSH `0.2.3-alpha.3` 的 `dsh-api-session-controller` / `dsh-subagent` / `dsh-agent-preset` / `dsh-workspace`。

## 1. 两层会话树

产品树和 DSH 执行树分开，事实各归各家：

```text
Moss 产品树（Session ledger，归属/项目/结果的唯一事实）
  主会话 MAIN（特殊根）
  └─ 项目子会话 WORKER ×N（人创建、task_spawn 创建；parentSessionId = 主会话）
       每个持久会话自己的直接子级：
       ├─ 项目子会话（只有主会话有；人创建 + task_spawn）
       └─ 临时子代理（不写 ledger）

DSH 执行树（session header / subagent catalog）
  主会话：root session（无 parentSession）
  项目子会话：root session（无 parentSession；cwd = tasks/<taskId>）
  临时子代理：subagent session（origin=subagent、parentSession、delegationDepth、agentPreset=moss-helper）
```

规则：

- **持久会话 = DSH 根会话**。主会话、人创建 worker、`task_spawn` worker 都是根会话，`sessionController.create` 创建。
- **临时委派 = DSH 子代理会话**。只由 `agent_spawn` 创建，是叶子，不进 ledger。
- 产品树以 ledger 为准；DSH 树只负责执行与 helper 生命周期。两边不互相复制事实（红线 4）。

### 1.1 判定规则

| 会话 | ledger | DSH header |
|---|---|---|
| 主会话 | `role=MAIN`，无 task/parent | root，cwd = workspace 根 |
| 项目子会话（人创建） | `role=WORKER`，task + parent | root，cwd = `tasks/<taskId>` |
| 项目子会话（`task_spawn`） | 同上 | root，cwd = `tasks/<taskId>` |
| 旧版 `task_spawn` worker | 同上 | `origin=subagent`（兼容） |
| 临时子代理 | 无 | `origin=subagent` + `agentPreset=moss-helper` |

工具面第一帧只读 session 形状：`agentPreset=moss-helper` → HELPER；否则 `cwd` 在 `<workspace>/tasks/` 下 → WORKER；旧 `origin=subagent` → WORKER；`isSeeded=true` 的普通分支 → WORKER；其余有 cwd 的根会话 → MAIN。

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
- 按 `workspaceId` 创建（不是 cwd）：仅 cwd 的会话在客户端会落到「选择工作区」页；`workspaceId` 让 worker 从侧栏点开就是普通会话页（与 v15 人创建一致）。
- **cwd 统一为项目目录 `tasks/<taskId>/`**，与 v15 人创建一致。`task_spawn` 删除 `name` 参数（不再分配 `sessions/<name>/`），`resolveChildCwd` 删除；`E_DIR_EXISTS` 不再是用户可见错误。
- `sessionController.create` 用 `{ sessionId }` 指定 id，create 内部 `claim` 生成同名会话；`workspace.attachSession` 把它挂进 workspace。返回值 `{sessionId}` 必须与预留 id 一致；不一致时把预留的 ledger 行标 ENDED（`spawn-failed`）并返回 `E_SPAWN_ID_MISMATCH`。create 实际返回的额外会话不登记、也不由 Moss 删除。
- `prompt` 立即返回 `{accepted:true}`，worker 在独立会话里跑自己的 turn；主会话不等结果（与 v19 的异步 `startActivation` 一致）。

### 2.2 归属与采纳的竞态

- 先 `task/reserve` 落 ledger 行，再 `sessionController.create`。
- `session/created` 采纳到达时，`adoptRoot` 发现该 id 已有 `taskId`，直接返回现有行，不再升 MAIN、不产生 `SESSION_ADOPTED(ROOT)`。
- 与人创建相反的顺序（人创建是先 create 再 link）都收敛到同一行：`adoptWorker` 幂等，`adoptRoot` 不覆盖 `task_id`（`SessionStore` 契约已写明）。
- 并发风险：workspace 失败发生在 reserve 之前，只发 `SPAWN_REJECTED {outcome:'workspace-failed'}`，没有 ledger 行可清理；create 失败 → `spawn-failed` 把预留行标 ENDED；create 成功但 prompt 失败 → `spawn-failed` + `E_SPAWN_PROMPT_FAILED`，DSH 侧保留一条空白根会话。`spawn-failed` 只把 ledger 行标成 ENDED（不物理删除），项目列表会保留一条 ENDED 历史行。

### 2.3 完成与结果

- worker 的 `turn/end` 照旧由 Control 的 `deriveWorkerOutcome` 写 ResultPack、点亮完成未读；主会话用 `task_get` / 待处理收口。
- 不再依赖 DSH 的 `delivery:'parent'`：根会话不是任何人的子代理。
- 旧 worker（子代理）的结果路径不变；`result_submit` 仍是 WORKER 的唯一显式收口工具。

### 2.4 兼容旧 worker

- ledger 不迁移；工具面按 `origin=subagent` 兜底识别为 WORKER。
- 旧 worker 不能被 `sessionController.prompt`（stock 控制器对 subagent-owned 会话抛 `session/agent-busy`，reason `use subagent delivery for this child session`）；`message_agent` 按“owned by subagent routing”把它映射为 `E_LEGACY_SUBAGENT`。
- Host 重启后旧 worker 不能当普通根会话 resume（subagent-owned）；它能否被父会话重新激活由 DSH 子代理恢复决定，v20 不改这条路径。新 worker 不受影响。

## 3. 直接子级：读取与消息

### 3.1 Control 新增只读端点

`GET /moss/web/session/{sessionId}/children`：

- 校验 `sessionId` 属于当前 Principal；不属于/未知一律 404（不泄露是否存在）；
- 遍历 `tasks.list(tenant, principal, ALL)`，对每个 task 用 `sessions.listByTask` 取会话，保留 `parentSessionId == sessionId` 的行；
- 返回 `{ children: [ sessionView + taskTitle + archived ] }`。

不新增表、不改端口：`TaskService.list` + `SessionService.listByTask` 组合即可。会话数受项目数约束；后续有性能需求再加 `listByParent` 端口。

### 3.2 `list_my_agents`（Moss 工具，MAIN/WORKER）

- 调用方是 v20 根会话；旧子代理 worker 也允许（它的 helper 仍挂在原树）。helper 不注册这个工具。
- 项目子级：`GET /moss/web/session/<caller>/children`；状态用 `ctx.agents.get(id) !== undefined` 判活，活动时间用 `lastActiveAt`。
- 临时子级：`ctx.subagents.rootOf(agent)`（**传调用者 Agent，不是 Session**）→ `ctx.subagents.listDescendants(root.id)`，保留 `parentId === agent.session.id` 的行（排除 diagnostic）。catalog 读不到时返回 `E_CATALOG_UNAVAILABLE`，不能静默当成空列表。
- 合并返回：

```json
{ "agents": [
  { "id": "...", "label": "...", "kind": "project", "taskId": "t_1", "live": true, "lastActiveAt": "..." },
  { "id": "...", "name": "reader", "kind": "helper", "depth": 1, "activity": "running", "hasChildren": false }
] }
```

helper 字段直接取 catalog 行（`id` / `name` / `depth` / `activity` / `hasChildren`），`label` 回退到 name/id，不自己发明状态。旧子代理 worker 同时在 ledger 与 catalog 时按 id 去重，保留 project 行并把 catalog 的 name 合并到该行。

- 主会话看到所有人创建/工具创建的 worker + 自己的 helper；项目子会话的 ledger 子级为空，只看到自己的 helper；helper 不调用。

### 3.3 `message_agent`（Moss 工具，MAIN/WORKER）

- 参数 `agent`（直接子级的 id 或 name）、`message`。
- 先用 3.2 的合并列表校验目标是直接子级；不是 → `E_NOT_DIRECT_CHILD`。
- 项目子级：`sessionController.prompt({ sessionId, requestId: randomUUID(), mode: 'queue', content: [{ type:'text', text: prefixed }] }, exec.signal)`。消息文本固定前缀 `【来自父会话】\n\n<message>`；完成后 worker 的新 turn 由它自己的工具面执行。冷会话会被 resume。
  - 旧子代理 worker → `E_LEGACY_SUBAGENT`（映射 `session/agent-busy` + "owned by subagent routing"）。
- 临时子级：`ctx.subagents.sendMessage(caller, targetId, [{type:'text',text}], { signal })`。
- 返回 `{ messageId }`（prompt 用 requestId；helper 用 sendMessage 的返回值）。

### 3.4 `wait_agent`（保留原生）

- 原生 `wait_agent` 只等**调用者自己的收件箱**：helper 的完成/消息会进来，项目子级不会（根会话不向任何人投递）。
- 项目子级的完成看结果包/完成未读，用 `task_get`；这是 v14 起人创建 worker 的既有语义，v20 只是把它扩展到工具创建。
- `wait_agent` 从 MAIN_ONLY 移出，MAIN 与 WORKER 都可用；helper 的 preset 不挂 `tool-subagent-control`，deny 再兜一层。

## 4. 第二部分：临时子代理

### 4.1 `moss-helper` agent preset

在 `web/src/cordis.patch.yml` 用 `@deepseek-ai/dsh-agent-preset` 声明（不进 dsh-web-app 的 preset 列表）：

```yaml
- insert:
    - id: preset-moss-helper
      name: '@deepseek-ai/dsh-agent-preset'
      config:
        id: moss-helper
        order: 50
        plugins:
          - id: persona
            name: '@deepseek-ai/dsh-persona'
            config:
              prefix: >-
                You are a delegated helper subagent. Finish one brief and return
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
- `tool-bash` 关掉 `run_in_background` 与超时转后台：helper 没有 `job_*` 工具，后台任务拿不到结果还会留下孤儿进程。
- `tool-fs-search.sampleOverCapGlobResults` 与 `tool-todo.allowParallelInProgress` 是必填、无默认值；漏写会让整个 preset 在真实 Host 挂载失败（本地走查发现，见证据文件）。
- `agentPreset` 写进 session header，Host 重启后仍可分类；preset 是组合边界，不只是可见性。
- `moss-role-tools` 仍兜底隐藏挂在 Host 组合层的全局 Moss 工具（`task_*`、`result_submit`、`agent_spawn` 等）。

### 4.2 `agent_spawn`（Moss 工具，MAIN/WORKER）

| 项 | 内容 |
|---|---|
| 参数 | `brief`（必填）、`name`（可选，小写英文，字母开头，≤32）、`label`（可选，展示标题） |
| 结果 | 只在调用方提供 `name` 时返回 `name`；DSH 自动分配的名字不回传 |
| 拒绝 | 调用者是 helper（`agentPreset='moss-helper'`）或 `delegationDepth >= 2` → `E_HELPER_LEAF`；`brief` 空 → `E_BAD_ARGS`；`name` 不合法 → `E_BAD_NAME`；DSH `ACTIVATION_LIMIT_REACHED` → `E_CAPACITY`；`DUPLICATE_AGENT_NAME`/`DUPLICATE_CHILD` → `E_NAME_TAKEN`；`DEPTH_EXCEEDED`/`INVALID_DEPTH` → `E_DEPTH`；`agent-preset/*` → `E_HELPER_PRESET` |
| 审批 | 无 |
| 控制面 | 不写 Control、不建项目、不写结果包 |

```js
const parent = exec.agent.session
const depth = parent.header.delegationDepth ?? 0
if (parent.header.agentPreset === 'moss-helper' || depth >= 2) {
  fail('E_HELPER_LEAF', '临时子代理不能再开下一级')
}
const childId = randomUUID()
const cwd = ctx.get('workingDirectory')?.get(exec.agent.session) ?? parent.header.cwd
await ctx.subagents.startActivation({
  provider: 'spawn',
  childId,
  label,
  ...name === undefined ? {} : { name },
  prompt: [{ type: 'text', text: brief }],
  parent: exec.agent,
  ...cwd === undefined ? {} : { cwd },
  maxDepth: 2,
  agentPreset: 'moss-helper',
  delivery: 'parent',
  signal: exec.signal,
})
```

- 根会话父（深度 0）→ helper 深度 1；旧子代理 worker 父（深度 1）→ helper 深度 2。`maxDepth: 2` 同时支持两类父；叶子由 preset（没有委派工具）+ 工具拒绝保证。
- 结果异步回流：helper 完成后 DSH 把最终回答投递到父会话收件箱；父会话用 `wait_agent` 等，或在下一个 step 看到。

### 4.3 `moss-role-tools` 的 HELPER 角色

- 分类顺序：`header.agentPreset === 'moss-helper'` → HELPER；其余按 §1.1。
- `HELPER_DENY = MAIN_ONLY ∪ WORKER_ONLY ∪ REMOVED ∪ MOSS_AGENT_TOOLS ∪ {wait_agent}`；不注册主会话路径 context，不查 Control。Goal/present/wait_agent 等只在持久 preset 里注册的名字对 helper 是缺失的，放入 `OPTIONAL_REMOVED` 避免每步重复 restrict。
- `MOSS_AGENT_TOOLS = {agent_spawn, list_my_agents, message_agent}`：MAIN/WORKER 可见，PENDING 与 HELPER 显式 deny。
- 原生 `list_agents` / `send_message` 加入 `REMOVED`（两个持久角色都看不到）；`wait_agent` 从 MAIN_ONLY 移出。
- 工具面预期增量（相对 v19，按本地 `standard` preset 口径）：MAIN −2（原生 list/send）+3 = +1；WORKER +1（wait）+3 = +4；HELPER 为 11（含 `web_search`，取决于 web seam）。helper preset 不挂的工具由组合保证不可见；deny 只兜底全局 Moss 工具与持久 preset 名字。

## 5. 工作台

- helper 不写 ledger；侧栏/项目列表来自 ledger，天然不出现。
- 搜索**已经**按 ledger 归属过滤：`client.js` 的 `visibleContentHits` 只保留主会话与项目会话（`snapshot.tasks[].sessions`），标题命中也只遍历同一组；helper 不写 ledger，因此不会出现在搜索结果里。本版不改客户端搜索代码，走查确认即可。
- 待处理不产生 helper 项（没有提问/审批工具）。
- 旧 subagent worker 仍在 ledger 里，搜索与侧栏行为不变（它们本来就是项目会话）。
- 父会话的 DSH 子代理切换器保留，不拦截。

## 6. 改动面

| 文件 / 面 | 改动 |
|---|---|
| `web/src/moss-task-tools.mjs` | `task_spawn` 改用 workspace + `sessionController.create` + `prompt`；`inject` 增加 `sessionController`/`workspaceRegistry`；删 `resolveChildCwd`/`E_DIR_EXISTS`/`name` 参数 |
| `web/src/moss-agent-tools.mjs` | 新增：`agent_spawn`、`list_my_agents`、`message_agent`；`inject` 含 `tools`/`subagents`/`agents`/`sessionController`/`workingDirectory` |
| `web/src/moss-role-tools.mjs` | HELPER 角色；`list_agents`/`send_message` 进 `REMOVED`；`wait_agent` 两边可用；新增工具 deny 规则；路径 context 文案（不再提 sessions/<name>） |
| `web/src/cordis.patch.yml` | 插入 `preset-moss-helper` 与 `moss-agent-tools` |
| `web/src/install-profile.mjs` | 插件列表加 `moss-agent-tools` |
| `web/src/moss-workbench-client/client.js` | 无代码改动；走查确认既有 ledger 过滤覆盖 helper |
| `core/harness/.../MossWebControl.java` | 新增 `GET /moss/web/session/{id}/children` |
| `core/harness/src/main/resources/tool-catalog.json` | +3 条，48 → 51 |
| `core/portal/src/main/resources/application.yml` | `tool-guard-allow` 加三条（Tool Guard 仍默认关） |
| `.github/workflows/*-deploy.yml` | 工具循环加三条 |
| `docs/decisions/0024-*.md`、`0025-*.md`、v20 文档 | 新增/更新 |
| `web/test/…`、`core/…/test` | 创建路径/角色/直接子级/过滤/catalog 用例 |

不改数据库 schema、不改 Control 现有路径语义、不改 `core/domain` / `core/application/port`。

## 7. 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | `task_spawn` 根会话化 + 直接子级端点 + 兼容 | 两种 worker 同类；能打开、能继续对话、结果包不变 |
| 2 | helper preset + `agent_spawn` + HELPER 角色 | helper 第一帧只有干活工具；不能开下一级；结果回到父会话 |
| 3 | `list_my_agents` / `message_agent` + 原生 list/send 隐藏、wait 放宽 | 直接子级合并正确；非直接目标拒绝 |
| 4 | 工作台走查确认（既有 ledger 过滤覆盖 helper） | helper 不出现在侧栏/项目/待处理/搜索；父会话切换器可见 |

## 8. 失败模式

| 情况 | 行为 |
|---|---|
| `sessionController.create` 失败 | `spawn-failed` 把 ledger 行标 ENDED + `E_SPAWN_FAILED`；不产生新的 DSH 会话 |
| workspace 不可用 | `SPAWN_REJECTED {outcome:'workspace-failed'}` + `E_WORKSPACE_UNAVAILABLE`；不 reserve、不 create |
| `create` 返回的 id 与预留不一致 | `spawn-failed` + `SPAWN_REJECTED {outcome:'id-mismatch'}` + `E_SPAWN_ID_MISMATCH` |
| create 成功、prompt 失败 | `spawn-failed` + `E_SPAWN_PROMPT_FAILED`；DSH 侧保留空白根会话，ledger 行标 ENDED |
| 参数不合法 | `E_BAD_ARGS` / `E_BAD_NAME` |
| 目标不是直接子级 | `E_NOT_DIRECT_CHILD` |
| 目标是旧子代理 worker | `E_LEGACY_SUBAGENT`（按 id 或 name 都走同一条） |
| 缺少 stock controller | `E_NO_SESSION_CONTROLLER`，先 `spawn-failed` |
| catalog 读不到 | `E_CATALOG_UNAVAILABLE`，不静默当成空列表 |
| 给项目子级发消息失败 | `E_MESSAGE_FAILED` |
| helper preset 没装上 | `startActivation` 报错 → `E_HELPER_PRESET`，不产生半成品会话 |
| helper `name` 与同父下的名字冲突 | DSH 拒绝 → `E_NAME_TAKEN`，不产生半成品会话 |
| DSH 并发满 | `E_CAPACITY`，父会话可重试 |
| helper 崩溃/超时 | 结果/错误投递回父会话；父会话继续 |
| Host 重启 | helper 结束；项目 worker 是根会话，可正常 resume；旧子代理 worker 不再可 resume |
| 旧 profile（无 helper preset） | `agent_spawn` 返回 `E_HELPER_PRESET`；MAIN/WORKER 其余工具面不变 |

## 9. 安全与边界

- 所有会话与 helper 同 Principal UID、同进程；文件访问边界仍是 Principal，不是新的隔离。
- `task_spawn` 仍是唯一能创建项目 worker 的工具（仅主会话 + 审批）；Control 的 role/task/parent 校验不变。
- helper 拿不到 `result_submit`、`task_*`、agent 管理；伪造调用会被 Control 按 WORKER + actor 同 id + task 归属拒绝。
- `message_agent` 只对直接子级；越权目标在校验层拒绝。
- 深度由 preset（没有委派工具）+ 工具拒绝 + DSH `maxDepth` 三层约束。

## 10. 开放问题（C3）

1. **Q1 · 完成信号**：项目 worker（两类）都靠 `turn/end` → ResultPack/完成未读；主会话不收到 DSH 父子投递。当前倾向：接受，与 v15 人创建 worker 一致。可以吗？

已确认：worker 工作目录统一为项目目录；`task_spawn` 删除 `name` 参数；`web_search` 允许；保留原生 `wait_agent`。
