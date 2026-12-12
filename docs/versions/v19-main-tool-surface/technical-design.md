# v19 主会话工具面与项目子会话边界 · 技术设计

> 状态：技术设计已定稿（2026-12-11）；实现已按此完成，两轮独立审计发现的问题已修复。
>
> 输入：[v19 需求](prd.md)（C1 已确认，2026-12-11）。
>
> 关联：[ADR 0023](../../decisions/0023-session-role-tool-visibility.md)（会话角色决定工具可见性）、[ADR 0022](../../decisions/0022-session-ownership.md)（MAIN / 项目会话）、[v14 技术设计](../v14-personal-workbench/technical-design.md)（工作台工具与 ResultPack）、[v17 技术设计](../v17-session-ownership/technical-design.md)（分支归属）。

## 1. 架构与决策

### 1.1 组件与边界

```text
DSH Host（每 Principal 一个进程）
  ├─ moss-task-tools        注册 7 个 Moss 工具（移除 result_get）
  ├─ moss-role-tools        新增：按会话角色隐藏工具 + 主会话路径上下文
  │    ├─ agent/created     origin/cwd 预分类；未分类先只留公共工具
  │    ├─ agent/pre-step    未分类会话查 Control，下一步应用精确 deny
  │    ├─ agent/disposed    释放 restrict / context
  │    └─ GET /moss/web/session/{id}/role   ← 未分类时的兜底事实
  └─ 既有 DSH 工具          注册不变；team_task_* / workflow / plugin_manager 只隐藏

Moss Control（portal 或独立 moss serve）
  ├─ GET  /moss/web/session/{id}/role        新增：{sessionId, role, taskId}
  ├─ GET  /moss/web/tasks?actorSessionId=…   主会话校验（有 actor 才校验）
  ├─ GET  /moss/web/tasks/{id}?actorSessionId=…
  ├─ GET  /moss/web/attention?actorSessionId=…
  └─ POST /moss/web/results                  必须带 worker 自己的 actorSessionId
```

- 工具可见性用 DSH 公开的 per-agent `ctx.tools.restrict({deny})`，在 `agent.ctx` 上调用；不 fork DSH、不改工具注册、不禁用 DSH 插件。
- DSH 的步骤顺序是 `tools.resolve` → `systemPrompt.assemble` → `agent/pre-step`，所以限制必须在 **`agent/created`** 完成；pre-step 再改只能影响下一步。
- 第一帧用 session 形状预分类：`origin=subagent` 或 cwd 在 `<workspace>/tasks/` 下 → WORKER；其它有 cwd 的 root 会话 → MAIN；没有 cwd/workspace 才交 Control。cwd 只用于可见性预分类，**不是归属或授权事实**；归属仍以 Session ledger 为准，管理写工具与全局读工具由 Control 另行校验（ADR 0023）。
- 移除 `team_task_*`、`workflow`、`plugin_manager` 只做可见性收紧，不 uninstall：它们的 DSH UI 页面与注册仍在，工作台不因本版丢页面。
- 主会话的产出路径写进 `agent.ctx.systemPrompt.context`，只对 MAIN 注册；项目子会话的 cwd 本身就是 `tasks/<taskId>/sessions/<name>/`，不重复注入。

### 1.2 为什么不是三种更简单的做法

| 候选 | 不采用的原因 |
|---|---|
| 在 `moss-task-tools` 里按 `agent.session.header.origin` 注册不同工具集 | `origin=subagent` 只覆盖 `task_spawn`；人创建的项目子会话是 root，会被误判成 MAIN。工具注册是 Host 全局的，也拿不到每个 agent 的 scoped 注册面。 |
| 在 Control 里对每个工具调用做完整角色校验，不改可见性 | 用户仍会看到满屏不可用工具，模型会反复试错；需求要的是工具面本身收敛。 |
| 禁用 `tool-agent-team` / `tool-workflow` / `plugin-manager` 插件 | 会连 DSH 自带 UI 页面一起消失，超出「只移除模型工具面」的范围。 |
| 按 cwd 推断项目子会话 | cwd 是目录事实，不是归属事实；v17 已明确不靠 cwd 推断归属。 |

## 2. 角色判定

### 2.1 判定顺序

对每个 agent：

1. `agent.session.header.origin === 'subagent'` → **WORKER**（`task_spawn` 创建，确定）。
2. `agent.session.header.isSeeded === true` → **WORKER**（v17 的普通分支；主会话不可分支，seeded root 只会是项目会话分支）。`task_spawn` 子会话的 header cwd 是父会话 cwd，单靠 cwd 会把它的分支误判成 MAIN。
3. cwd 在 `<workspace>/tasks/` 下（任务根或更深）→ **WORKER**（人创建的项目子会话；它的 cwd 是任务目录）。
4. 其它有 cwd 的 root 会话 → **MAIN**（主会话的 cwd 不在任务目录下；不要求它精确等于 workspace 根，staging 的进程 cwd 可能不同）。
5. 没有 cwd / 没有 `MOSS_WORKSPACE_PATH` → **PENDING**，`agent/pre-step` 再调 `GET /moss/web/session/<id>/role`：
   - `role=MAIN` / `role=WORKER` → 记录角色，**下一步**生效；
   - `404 E_SESSION_NOT_FOUND` / 网络错误 / 超时 → 保持 PENDING，下一步重试。
5. 没有 `agent.session` 的内部 agent → 不处理（不注册/不收紧），避免影响 DSH 内部代理。

`PENDING` 不是第三种产品角色，只是「还没分类」的过渡态；它使用两边角色工具的**并集 deny**，模型只看到主会话与项目子会话都能用的公共工具。

### 2.2 为什么在 created 分类，而不是在 pre-step

DSH `AgentLoop.preStep()` 的顺序是：

```text
tools.resolve() → systemPrompt.assemble() → dispatch('agent/pre-step') → 模型请求
```

在 `agent/pre-step` 里调 `restrict` 或注册 context，当前这一步的工具集和 system prompt 已经生成，只能影响下一步。因此第一帧必须在 `agent/created` 前完成分类：

- `origin`、`isSeeded` 与 `cwd` 在 `agent/created` 已可读，分类不需要网络；
- 人创建项目子会话在 `agent/created` 时可能还没 link，但它的 cwd 已经是任务目录，能直接按 WORKER 收紧；
- 不需要为了让角色查 Control 而阻塞 session 创建，避免「等 link、link 又等 create」的死锁；
- 未分类的少数会话保持 PENDING，pre-step 查 Control 后从下一步生效。

### 2.3 session 形状只做可见性预分类

- v17 明确 cwd 不是项目归属事实；本版也不把 cwd 或 `isSeeded` 写进 ledger、不做授权判断。
- 它们只回答「这个 session 的形状像主会话还是项目子会话」，用于避免第一帧把管理工具暴露给项目子会话。
- 管理写工具仍由 Control 的 `SessionRole.MAIN` 校验；全局读工具在带 `actorSessionId` 时同样校验；`result_submit` 由 Control 校验 WORKER + 调用者一致。
- 如果预分类错了，后果是「工具面多一个/少一个」，不是越权；真正的归属与授权仍在 Control。

### 2.4 角色端点

`GET /moss/web/session/{id}/role`

| 情况 | 状态 | 响应 |
|---|---|---|
| 会话存在且属于当前 scope | 200 | `{"sessionId":"…","role":"MAIN"\|"WORKER","taskId":"…"\|null}` |
| 会话不存在 / 别的 Principal / 别的 workspace/agent | 404 | `E_SESSION_NOT_FOUND` |
| 方法不是 GET | 405 | `E_METHOD` |

- 只给未分类会话兜底；正常的主会话与项目子会话由 cwd/origin 直接分类，不发请求。
- 归属比较用 `Session.scope().equals(currentScope())`，与 `sourceProject` 一致，不泄露别的 Principal 的会话 id。
- 不新增数据库列；角色读现有 `sessions.role` / `sessions.task_id`。

## 3. 工具面矩阵

### 3.1 角色列表

```text
MAIN_ONLY = task_create, task_update, task_spawn, task_list, task_get,
            attention_list, create_goal, get_goal, update_goal,
            present, list_agents, send_message, wait_agent
WORKER_ONLY = result_submit
REMOVED  = team_task_create, team_task_get, team_task_update, team_task_list,
           workflow, plugin_manager, subagent, subagent_fork,
           result_get（可选：只在旧 profile 仍注册时隐藏）
OPTIONAL = result_get, subagent, subagent_fork（缺失不影响 applied）
```

### 3.2 每个角色的 deny 列表

| 角色 | deny | 结果 |
|---|---|---|
| MAIN | `WORKER_ONLY + REMOVED` | 看得到管理、Goal、present、原生 agent 三件套与全部干活工具；看不到 `result_submit` 和被移除工具 |
| WORKER | `MAIN_ONLY + REMOVED` | 看得到文件/执行/网络/提问/技能/Office/`schedule_*`/`job_*`/`result_submit`；看不到管理与被移除工具 |
| PENDING | `MAIN_ONLY + WORKER_ONLY + REMOVED` | 只看到公共工具；下一轮 pre-step 再解析 |

- `schedule_create/edit/list/view` 不在任何 deny 列表，两边保留。
- `subagent` / `subagent_fork` 在 profile 顶层被 `disabled: true`，但 dsh-web-app 的 per-session preset 会重新挂载同名工具，顶层禁用管不到 preset 副本（2026-12-12 本地真实 Host 走查确认两者仍在模型工具面）。因此放进 `REMOVED`，由本插件在模型工具面再隐藏一层；它们也是**可选**名：`standard` preset 有、`minimal` 之类可能没有，缺失不影响 `applied`，避免每个 step 重复 restrict。
- `result_get` 从注册面删除（见 §4.3），同时放进 `REMOVED` 作为**可选**名字：正常 profile 里它不存在，不影响 `applied`；旧 profile 仍注册时会被两边 deny。
- `task_get` 仍是结果读路径：返回项目的 `sessions` 与 `results`。

### 3.3 工具数量

| 面 | v18 | v19 MAIN | v19 WORKER |
|---|---|---|---|
| catalog 条目 | 49 | 48 | 48 |
| 本地真实 Host 模型可见（`standard` preset） | 35 | 33 | 21 |

- 49 → 48：`catalog` 移除 `result_get`。
- 本地真实 Host（DSH `0.2.3-alpha.2` + `standard` preset）第一帧实测：MAIN 35、WORKER 23；把 `subagent`/`subagent_fork` 加入 `REMOVED` 后为 MAIN 33、WORKER 21。
- catalog 里有而本地 `standard` preset 没挂载的工具：`web_search`、`exit_plan_mode`、`document_*`、`office_*` 等；因此不能直接用 catalog 数量推算模型可见数。`cordis_inspect`、`list_subagent_models` 反过来只出现在 Host 实际工具面。
- 数字是走查记录，不是产品承诺；以实际 `ctx.tools.schemas()` 与角色 deny 列表为准。

## 4. 实现

### 4.1 新插件 `moss-role-tools`

文件：`web/src/moss-role-tools.mjs`；profile 插入点：`web/src/cordis.patch.yml` 的 `insert`，排在 `moss-task-tools` 之后、`moss-attention-hooks` 之前。`install-profile.mjs` 的插件列表同步加入 `moss-role-tools`；该脚本把单文件插件复制成 `plugins/moss-role-tools/index.mjs`，所以插件必须自包含，不能 import `moss-task-tools.mjs` 或其它 Moss 插件文件。

```js
export const name = 'moss-role-tools'
export const inject = ['tools', 'agents']

const MAIN_ONLY = Object.freeze([...])
const WORKER_ONLY = Object.freeze(['result_submit'])
const REMOVED = Object.freeze([...])
const OPTIONAL_REMOVED = new Set(['result_get', 'subagent', 'subagent_fork'])
const MAIN_DENY = Object.freeze([...WORKER_ONLY, ...REMOVED])
const WORKER_DENY = Object.freeze([...MAIN_ONLY, ...REMOVED])
const PENDING_DENY = Object.freeze([...new Set([...MAIN_ONLY, ...WORKER_ONLY, ...REMOVED])])
```

状态：

| 状态 | 家 | 生命周期 |
|---|---|---|
| `resolvedRole` | `Map<Agent, 'MAIN'\|'WORKER'>` | agent 创建到 disposed；PENDING 不写缓存 |
| `restriction` | `Map<Agent, dispose>` | 每次应用先装新限制，再 dispose 旧限制（失败时旧限制仍在） |
| `applied` | `Map<Agent, boolean>` | 精确列表完整应用后为 true；有名字尚未注册时保持 false，下一 pre-step 重试 |
| `context` | `Map<Agent, dispose>` | 仅 MAIN；agent disposed / 插件卸载时释放 |

应用函数：

```js
function knownTools(agent) {
  // restrict() 接受 agent 继承链上的名字，不只全局层：
  // dsh-web-app 把大部分模型工具挂在 per-session preset（祖先 scope）。
  // view().restrictableNames 是运行时字段（类型上 private）；失败时退回
  // agent 视图的 schemas()，第一次应用时还没有本插件的限制，集合完整。
  try {
    const view = agent.ctx.tools.view(agent)
    if (view?.restrictableNames instanceof Set) return view.restrictableNames
  } catch {}
  try {
    return new Set(agent.ctx.tools.schemas(agent).map(tool => tool.name))
  } catch {
    return undefined
  }
}

function applyDeny(agent, names) {
  const known = knownTools(agent)
  if (known === undefined) { state.applied.set(agent, false); return false }
  const deny = names.filter(name => known.has(name))
  const missing = names
    .filter(name => !OPTIONAL_REMOVED.has(name))
    .filter(name => !known.has(name)).length
  // 先装新的，再摘旧的；新的失败时旧限制仍在，避免 fail-open。
  let next
  if (deny.length > 0) {
    try { next = agent.ctx.tools.restrict({ deny }) }
    catch { state.applied.set(agent, false); return false }
  }
  state.restriction.get(agent)?.()
  state.restriction.delete(agent)
  if (next !== undefined) state.restriction.set(agent, next)
  state.applied.set(agent, missing === 0)
}
```

- 先装新限制、再 dispose 旧限制：PENDING → MAIN/WORKER 是替换而不是交集叠加，且新限制失败时旧限制仍在（fail-closed）。
- `restrict({})` 是错误；deny 为空时不调用，只释放旧限制。
- 未知名字不直接交给 `restrict`：`restrict` 对任意未知名字会整体抛错。过滤后若仍有必需名字未注册，`applied=false`，下一步重试；`result_get` 是可选名字，缺失不影响 `applied`。
- **必须读 agent/preset 视图**：`ctx.tools.schemas()` 不带 scope 只返回全局层；本 profile 的 `workflow`、`plugin_manager`、Goal、`present`、agent 三件套都在 preset scope，用全局视图会把它们从 deny 列表里漏掉。
- `view()` 不可用或抛错时退回 `agent.ctx.tools.schemas(agent)`；首次应用时还没有本插件的限制，集合完整，缓存它供后续 reapply 使用；仍失败则不应用、记 debug、`applied=false`，不把异常抛给 agent 创建或 turn。

生命周期：

```js
ctx.on('agent/created', ({ agent }) => {
  try {
    const role = localRole(agent)       // origin / cwd，无网络
    if (role === undefined) applyDeny(agent, PENDING_DENY)
    else setRole(agent, role)           // 应用 deny + （MAIN）注册 context
  } catch (error) {
    // agent/created 的监听器抛错会让 agent 创建失败；这里只记日志，
    // 由 pre-step 重试。工具可见性失败不能阻断用户开会话。
    ctx.logger.warn(`moss-role-tools: baseline restrict failed: ${error?.message ?? error}`)
  }
}, { global: true })

ctx.on('agent/pre-step', async ({ agent }, next) => {
  await ensureRole(agent)   // 只对未分类会话查 Control；失败保持 PENDING
  return next()
}, { global: true })

ctx.on('agent/disposed', ({ agent }) => detach(agent), { global: true })

ctx.effect(() => () => { /* 释放所有 agent 的 restrict / context */ })

for (const agent of ctx.agents.list()) attach(agent)
```

`ensureRole(agent)`：

1. 已有 `resolvedRole` 且 `applied=true` → 返回；`MAIN` 补一次 context。
2. 已有 `resolvedRole` 但 `applied=false` → 重试 `applyDeny`（工具注册后可能补齐）。
3. 未分类：`localRole(agent)` 再判一次（origin/cwd）→ 有结果就 `setRole`。
4. 仍未分类：没有 `agent.session?.id` → 返回（内部 agent）；否则 `fetchRole(sessionId)`（2s 超时，`MOSS_WEB_CONTROL_URL` / `MOSS_WEB_CONTROL_TOKEN`，与 `moss-task-tools` 同一回环约束）：
   - `MAIN` / `WORKER` → 记录并应用，**下一步**生效；
   - `404`/超时/不可达 → 保持 PENDING；`applyDeny(PENDING_DENY)` 只在尚未应用时执行，避免每步重复 dispose。
5. 解析失败只 `logger.debug`，不抛错、不拒绝 turn：turn 的 fail-closed 由 `moss-runtime-plugin` 的授权负责。

并发：`agent/pre-step` 对同一 agent 串行；仍用一个 `Map<Agent, Promise>` 去重，防止恢复/定时轮次并发触发两次 role 请求。

### 4.2 主会话路径上下文

角色为 MAIN 时（`agent/created` 的 cwd 分类或 pre-step 的 Control 兜底），在 `agent.ctx.systemPrompt` 注册：

```js
agent.ctx.systemPrompt.context({
  name: 'moss:main-workspace-paths',
  order: agent.ctx.systemPrompt.getContextOrder('PLUGIN_CLIS'),
  interpolate: false,
  text: [
    '工作台产出检索：',
    `- 项目目录：${workspace}/tasks/<taskId>/（task_get 的 relativePath）`,
    `- 项目输入与产物：${workspace}/tasks/<taskId>/files/`,
    `- 项目子会话目录：${workspace}/tasks/<taskId>/sessions/<name>/`,
    '读项目结果用 task_get（sessions + results）；结果包的 artifacts 是相对项目 files/ 的路径。',
  ].join('\n'),
})
```

- `workspace` 取 `MOSS_WORKSPACE_PATH` 的绝对路径；主会话 cwd 在隔离模式下就是 workspace 根，但 staging 可能不同，绝对路径对两者都成立，同时保留 `tasks/<taskId>/...` 的相对形状。
- 只对 MAIN 注册，避免项目子会话把自己的 cwd 和项目根混在一起。
- `interpolate:false`：文本里的 `<...>` 不参与模板变量展开。
- 注册一次；重复 pre-step 不重复注册。disposer 存入 `state.context`。

### 4.3 移除 `result_get`

- 删除 `web/src/moss-task-tools.mjs` 的 `resultGetTool` 函数与注册项；Moss 工具从 8 个变 7 个。
- `core/harness/src/main/resources/tool-catalog.json` 删除该条目，`version` 不变（仍是 1；条目数变化由测试断言）。
- `ToolCatalogBaselineTest`：`MOSS_TOOLS` 去掉 `result_get`；`hasSize(49)` → `48`。
- `web/test/moss-task-tools.test.mjs`：工具名列表去掉 `result_get`，删除两条 result_get 用例，改为断言 `tools` 中没有该名字。
- 部署 allowlist 去掉 `result_get`：`core/portal/src/main/resources/application.yml` 的 `tool-guard-allow` 默认值、`.github/workflows/staging-deploy.yml`、`.github/workflows/online-deploy.yml` 的循环列表。
- `GET /moss/web/results/{sessionId}` 保留：`mossWorkbench.getResultPack` 仍声明该 Remote；v19 只是不再有模型工具入口。以后若确认 UI 不再使用，再单独删除。
- 历史文档（v14 PRD/技术设计、ADR 0016/0018）不回写；v19 文档是当前事实。

### 4.4 `result_submit` 绑定调用者

工具侧：

```js
const actorSessionId = exec.agent?.session?.id
if (actorSessionId === undefined) fail('E_NO_SESSION', 'result_submit 必须由项目子会话调用')
const requested = optionalText(args?.sessionId, 'sessionId')
if (requested !== undefined && requested !== actorSessionId) {
  fail('E_RESULT_SESSION_MISMATCH', '只能提交当前会话自己的结果包')
}
const sessionId = actorSessionId   // 参数可省略；绑定事实是调用者 session
body.actorSessionId = actorSessionId
```

Control 侧（`resultSubmit`）：

```java
String actorSessionId = text(request, "actorSessionId");
if (actorSessionId == null || !actorSessionId.equals(sessionId)) {
    error(exchange, 403, "E_NOT_WORKER_SESSION");
    return;
}
Session session = sessions.find(sessionId).orElse(null);
if (session == null || !session.scope().equals(currentScope())) {
    error(exchange, 404, "E_RESULT_TARGET");   // 跨 scope 不区分“不存在/别人的”
    return;
}
if (session.role() != SessionRole.WORKER) {
    error(exchange, 403, "E_NOT_WORKER_SESSION");
    return;
}
// 再查 task 是否属于当前 Principal 且 taskId == session.taskId()，否则 404
```

- 现有 404 目标检查保留（task/session 必须属于当前 Principal，`session.taskId == taskId`）。
- 新增 `session.scope().equals(currentScope())` 作为纵深防御：同 Principal 下也不接受别的 workspace/agent 的会话；跨 scope 返回 404 `E_RESULT_TARGET`，不区分「不存在」与「别人的会话」。
- `actorSessionId` 必填：`POST /moss/web/results` 只有模型工具调用；UI 与 Remote 不写结果包。若以后有别的调用方，需要显式补 actor。
- 判定顺序：actor 与 sessionId 不一致 → 403 `E_NOT_WORKER_SESSION`；session 不是 WORKER → 403；session 不在当前 scope / task 不匹配 → 404 `E_RESULT_TARGET`。
- **边界**：Control 只能校验「请求声明的 session 是 WORKER 且 actor 与它一致」，不能证明 HTTP 调用者就是该 session；Host 级服务 token 是共享的。模型路径由工具侧 `exec.agent.session.id` 绑定阻止代交；bash 直调是已知的、非本版解决的安全边界。

### 4.5 主会话只读工具校验

工具侧给三个只读 GET 带上 actor：

```js
function actorQuery(exec, params = new URLSearchParams()) {
  const actor = exec.agent?.session?.id
  if (actor !== undefined) params.set('actorSessionId', actor)
  return params
}
```

- `task_list`：`/moss/web/tasks?archived=…&actorSessionId=…`
- `task_get`：`/moss/web/tasks/{id}?actorSessionId=…`
- `attention_list`：`/moss/web/attention?actorSessionId=…`

Control 侧：

| 端点 | 位置 | 规则 |
|---|---|---|
| `GET /moss/web/tasks` | `taskCollection` GET 开头 | `String actor = queryParam(exchange,"actorSessionId"); if (!requireMainSession(actor, exchange)) return;` |
| `GET /moss/web/tasks/{id}` | `taskItem` GET 开头 | 同上 |
| `GET /moss/web/attention` | `attentionCollection` GET 开头 | 同上 |

- `requireMainSession(null)` 仍返回 true：工作台 UI、`moss-runtime-plugin.getWorkbench`、Remote `getTask` 不带 actor，行为不变。
- 带 actor 时按 `SessionRole.MAIN` + 租户/Principal/workspace/agent + `server.ownsSession` 校验；项目子会话调用得到 403 `E_NOT_MAIN_SESSION`。
- 写工具 `task_create` / `task_update` / `task_spawn` 的现有硬校验不变（`task_spawn` 还经 APPROVAL attention 的 MainSession 校验）。

### 4.6 工具描述与术语

只改 Moss 工具描述，不批量重写历史文档：

| 工具 | 变更 |
|---|---|
| `task_create` | 「创建一个项目」→ 明确「仅主会话」；「会话」→「项目子会话」 |
| `task_update` | 明确「仅主会话」 |
| `task_spawn` | 「子会话（Worker）」→「项目子会话（Worker）」；说明批准后才创建 |
| `task_list` | 明确「仅主会话」；提及 `actorSessionId` 由工具自动携带 |
| `task_get` | 明确「仅主会话」；说明 `results` 是 ResultPack 摘要 |
| `attention_list` | 明确「仅主会话」 |
| `result_submit` | 「当前子会话」→「当前项目子会话」；写明只能提交自己的 session，主会话/兄弟会话不能代交 |
| `result_get` | 删除 |

术语表放在 `prd.md`（已存在）；`tool-inventory.md` 随本版从仓库根目录移入 `docs/versions/v19-main-tool-surface/`，PRD 的相对链接同步更新。

## 5. 契约摘要

### 5.1 新增 Control 端点

```http
GET /moss/web/session/{sessionId}/role
Authorization: Bearer <control token>

200 { "sessionId": "s_x", "role": "MAIN", "taskId": null }
200 { "sessionId": "s_y", "role": "WORKER", "taskId": "t_1" }
404 { "error": "E_SESSION_NOT_FOUND" }
405 { "error": "E_METHOD" }
```

### 5.2 收紧的现有端点

| 端点 | 新增 | 兼容性 |
|---|---|---|
| `GET /moss/web/tasks` | 可选 `actorSessionId` query；有则要求 MAIN | 不带 actor 的 UI/Remote 不变 |
| `GET /moss/web/tasks/{id}` | 同上 | 同上 |
| `GET /moss/web/attention` | 同上 | 同上 |
| `POST /moss/web/results` | 必填 `actorSessionId`；必须是同 id 的 WORKER | 只有模型工具调用；旧调用方需补 actor |

## 6. 失败模式与不变量

| 场景 | 行为 |
|---|---|
| Control 不可达 | 未分类会话保持 PENDING；`moss-runtime-plugin` 的 turn 授权 fail-closed，模型 step 被拒绝 |
| 会话尚未采纳/链接（404） | 未分类会话保持 PENDING；本轮仅公共工具，下一步重试。主会话与正常项目子会话由 cwd 已分类，不受影响 |
| 首次 pre-step 仍是 PENDING | 只发生在 cwd 缺失/不在 workspace 内的会话；该步只有公共工具，下一步解析后恢复 |
| agent 恢复/重启 | `agent/created` 用持久化的 session header cwd/origin 重新分类；不需要持久化角色 |
| DSH 工具名变化 | 按 `ctx.tools.schemas()` 过滤；缺失的名字不交给 `restrict`，避免整个限制调用抛错 |
| 插件卸载 | `ctx.effect` 清理所有 restrict/context；agent disposed 也清理 |
| 工作台 UI 调用 | 不带 actor，Control 行为不变；工具面变化只影响模型 |

**不变量**：

- `moss-runtime-plugin` 的 turn 授权、Session 采纳、事件上报不变。
- `task_spawn` 仍是唯一创建项目子会话的模型入口；审批与 ledger 不变。
- 文件隔离仍是 Principal UID（[ADR 0001](../../decisions/0001-security-boundary.md)）；本版不新增按会话的 POSIX 隔离。
- `result_submit` 的 Control 404 目标检查、`ResultPack` 字段与 `task_get.results` 读取路径不变。

## 7. 安全边界

- 本版是**模型工具面收敛**：隐藏工具只降低误用，不宣称拦住恶意调用。
- Control 服务 token 仍是 Host 级；模型用 `bash` 直接请求 Control 时不受工具可见性约束。`actorSessionId` 是请求自报字段：它防的是「工具参数代交」误用，不能证明 HTTP 调用者身份，也不是持有 token 的恶意调用方的边界。
- 主会话读校验只在 `actorSessionId` 存在时生效；这是为了不破坏 UI/Remote 的 token 级调用。它不是一个独立的授权层。
- `GET /moss/web/results/{sessionId}` 仍按 Principal 可读（Remote `getResultPack` 预留），没有模型工具入口；兄弟结果读取是既有行为，不在本版收紧面。
- 真正的硬隔离需要每会话 token/UID 或独立 Host，不在本版。

## 8. 开放问题

| # | 问题 | 当前倾向 |
|---|---|---|
| O1 | 角色端点放 `/session/{id}/role` 还是复用 `/project` 加字段？ | 新端点。`/project` 是分支门禁的项目查询，角色是会话事实；分开更清楚。 |
| O2 | 人创建的项目子会话首条消息前链接未完成怎么办？ | 不影响：它的 cwd 已是任务目录，created 时直接按 WORKER 收紧。Control 的 link 只影响归属/授权，不影响工具可见性。 |
| O3 | cwd 预分类算不算第二事实源？ | 不算归属事实。它只决定可见性；管理写工具、全局读工具、结果提交仍由 Control 按 ledger 校验。ADR 0023 明确这个边界。 |
| O4 | 是否在 `agent/created` 就查一次 Control？ | 不。分类靠 origin/cwd，零网络；只有 cwd 缺失/不在 workspace 内的会话才在 pre-step 查。 |
| O5 | `result_get` 的 Remote `getResultPack` 要不要一起删？ | 不。本版只删模型工具；Remote 是否被 UI 使用另查，避免扩大范围。 |
| O6 | 是否把 `task_list`/`task_get`/`attention_list` 的 actor 改成必填？ | 不。UI/Remote 不传 actor，强制会破坏现有调用；工具侧始终携带，已覆盖模型路径。 |

## 9. 分期与回滚

单期交付：

1. `moss-role-tools` 插件 + profile 插入 + 单测。
2. Control role 端点、读校验、result 绑定 + 测试。
3. `result_get` 移除：注册、catalog、部署 allowlist、测试。
4. 工具描述术语 + 文档 + 证据。

无数据库迁移、无灰度开关。回滚 = 回滚本 PR；Host 与 Control 同版本部署，不保留旧 actor 兼容期。

## 10. 测试挂点

| 验收 | 自动化挂点 |
|---|---|
| A2 主会话可见性 | `web/test/moss-role-tools.test.mjs`：MAIN deny 列表 = `result_submit + REMOVED`；管理/Goal/present/agent 三件套不在 deny |
| A3 项目子会话可见性 | 同文件：WORKER deny = `MAIN_ONLY + REMOVED`；`result_submit` 与 `schedule_*` 不在 deny；`result_get` 不在任何注册列表 |
| A4 Control 403 | `MossWebControlTest`：worker actor 调三个只读 GET → 403；main actor → 200；不带 actor → 200 |
| A5 result 绑定 | `moss-task-tools.test.mjs`：actor 与参数不一致 → `E_RESULT_SESSION_MISMATCH`；`MossWebControlTest`：无 actor / main actor / 跨 scope → 403/404；本人 worker → 200。Control 只验证声明的 session，不证明 HTTP 调用者 |
| A6 移除工具 | 插件测试断言 `REMOVED` 全在 deny；catalog 测试断言 48 条且无 `result_get` |
| A7 schedule 回归 | 插件测试断言 `schedule_*` 不在任一 deny 列表；现有 schedule 测试不动 |
| A8 路径上下文 | 插件测试断言 MAIN 注册 `moss:main-workspace-paths` 且文本含 `tasks/<taskId>/files/` 与 `tasks/<taskId>/sessions/<name>/`；本地/预发走查记录 |
| A9 回归 | `mvn verify` + `node --test web/test` + `python3 scripts/check_docs.py` |

具体用例与证据路径见 [测试方案](test-plan.md)。
