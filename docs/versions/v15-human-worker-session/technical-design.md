# v15 人创建项目会话 · 技术设计

> 状态：技术设计确认中。
>
> 前置：[PRD](prd.md)、[界面](interface.md)、[v14 技术设计](../v14-personal-workbench/technical-design.md)（SessionService / MossWebControl / Remote）、[ADR 0016](../../decisions/0016-personal-workbench-runtime.md)、[ADR 0017](../../decisions/0017-dsh-web-product-surface.md)、[ADR 0018](../../decisions/0018-v14-audit-corrections.md)；决策反转与取代关系见 [ADR 0020](../../decisions/0020-human-created-project-worker.md)。

## 1. 方案一句话

项目行 `+` 由浏览器调用 DSH 原生 `ctx.sessions.create({ workspaceId | cwd })` 创建空白会话，再调用 Host Remote `linkTaskSession` 把这条例会话登记成该项目下的 WORKER。服务端复用 `SessionService.adoptWorker` 的校验，不经过审批，记录 `actor=HUMAN` 审计。本文的 `workspace/tasks/<task>` 均指 `<principal>/workspace/tasks/<task>`。

不新增对话框；DSH 会话由浏览器先建、Control 只在链接时校验与登记；不引入新的审批通道。

## 2. 创建流程

```text
浏览器                         Host 插件                         Control
  │                              │                                │
  │ 1. getTask(taskId) ─────────→│ GET /moss/web/tasks/{id} ─────→│
  │←── task { status, cwd } ─────│←───────────────────────────────│
  │                              │                                │
  │ 2. ctx.sessions.create      │（DSH 原生，Host 生成 session）   │
  │    ({ workspaceId | cwd })   │                                │
  │    → sessionId               │                                │
  │                              │                                │
  │ 3. linkTaskSession ─────────→│ POST /moss/web/task/session ──→│
  │    { taskId, sessionId, cwd }│  { taskId, sessionId, cwd }    │
  │                              │                                │
  │                              │  adoptWorker(task, main)       │
  │                              │  markActive + WORKER_CREATED   │
  │←── sessionView ──────────────│←───────────────────────────────│
  │                              │                                │
  │ 4. refresh + openSession     │                                │
```

失败处理：

- 没有 MAIN 时客户端直接拒绝，不创建 DSH 会话；`session/created` 若已把空白会话升成 MAIN，Control 返回 `E_SESSION_BECAME_MAIN`，客户端不归档、不 discard，提示用户回主会话。
- `ctx.sessions.create` 失败：什么都不产生，显示可读错误。
- `linkTaskSession` 失败：客户端先调 `discardTaskSession` 对账——返回已丢弃才归档 DSH 会话并显示错误；返回 `E_SESSION_LINKED` 说明 link 实际已提交（响应丢失），按成功处理并打开会话。
- discard 早于 `session/created` 采纳时，Control 记短期墓碑；迟到的采纳若是未归属 Task、非 MAIN 的会话，直接结束，不在收件箱留下半成品。
- 任一步失败都不留在项目树下、不打开半成品会话。

## 3. 数据与校验

### 3.1 复用 `SessionService.adoptWorker`

`POST /moss/web/task/session` 在 Control 内：

1. 墓碑检查：该 sessionId 已被 discard 放弃时返回 409 `E_SESSION_DISCARDED`，不做任何写入。
2. 校验 Task 属于当前 principal；不存在或不属于当前 principal 返回 404 `E_TASK_NOT_FOUND`。如果 sessionId 已在 ledger 里，它的 scope 必须等于当前 Control 的归属链，否则 404 `E_SESSION_NOT_FOUND`，绝不结束或改写别的 Principal 的会话。
3. 如果 DSH 的 `session/created` 已经抢先把这条例会话升成 MAIN，返回 409 `E_SESSION_BECAME_MAIN`；这次创建已失败，把刚升格、尚未归属 Task 的会话结束（原 MAIN 之后仍可恢复）。
4. 校验 Task 状态为 `INBOX` / `ACTIVE`；归档 / DONE / WAITING 返回 409 `E_TASK_NOT_ACTIVE`。
5. 校验 `cwd` 等于 `workspaceRoot.resolve(task.relativePath())`；不匹配 400 `E_TASK_CWD`。
6. 取当前 principal 的 MAIN Session；没有则记墓碑、结束未归属的会话并返回 409 `E_NO_MAIN_SESSION`，避免迟到的采纳把它升成新的 MAIN。
7. Task 为 `INBOX` 时先 `markActive` 并写 `TASK_UPDATED`；并发迁移失败时重读状态，只有 `ACTIVE` 才继续，否则 409。
8. 落库前再确认一次任务仍是 `INBOX` / `ACTIVE`，挡住 markActive 之后被并发归档 / 完成的窗口。
9. 调 `SessionService.adoptWorker(scope, sessionId, taskId, mainSessionId, null, now)`：
   - 复用现有的 Task 归属、parent 必须是未结束 MAIN、MAIN 不能改写等校验；
   - `subagentLabel = null`；它不是 subagent；已有非空 label 不会被抹掉。
10. 若会话此前未归属该 Task，写 `WORKER_CREATED` 事件，payload `{ actor: "HUMAN", taskId, sessionId, cwd }`；eventId 为 `evt-worker-created-<taskId>-<sessionId>`，并发重复链接由 `session_events.event_id` 唯一约束去重。

会话已经在 `session/created` 被采纳成 entry Worker 时，`adoptWorker` 会把它从 `taskId=null` 更新为 `taskId=<task>`（`SessionService` 允许 `existing.taskId == null`）；反过来，链接先到时，迟到的 `session/created` 不会覆盖已链接的 Worker——`SessionStore.adoptRoot` 在 `task_id IS NULL` 时才更新。两条顺序都幂等。

已知副作用：第 7 步成功、第 9 步失败时（会话在窗口内变成 MAIN / 被别的请求链接 / DB 错误），Task 可能已经 `INBOX→ACTIVE` 并留下 `TASK_UPDATED`，但没有 Worker。这是可恢复的状态迁移，不会产生项目树会话行；v15 不为此加补偿事务。

### 3.2 新增 `WORKER_CREATED`

`SessionEventType` 增加 `WORKER_CREATED`；`session_events.type` 只有非空约束，不需要迁移。Agent 的 `task_spawn` 现有事件保持不变（`SPAWN_PROPOSED` / `SPAWN_APPROVED` / `SPAWN_REJECTED`，payload 无 actor），人创建不写 APPROVAL。

### 3.3 ResultPack 派生范围

`deriveWorkerOutcome` 当前要求 `session.subagentLabel() != null`。改为要求 `session.role == WORKER && session.taskId() != null`：所有归属项目的 Worker（Agent 创建或人创建）都参与 ResultPack / REVIEW / BLOCKED；entry Worker（`taskId=null`）不参与。这推翻 [ADR 0018](../../decisions/0018-v14-audit-corrections.md) §4。

已知取舍：人创建的 Worker 是交互式会话，每轮正常完成且有最终文本都会按 turn 产生一条 REVIEW。v15 接受这点以保持「人与 Agent 创建的 Worker 无差别」；若成为噪音，后续改为按会话去重或显式 `result_submit`。

### 3.4 Task 视图补 `cwd`

`taskView` 增加 `cwd = workspaceRoot.resolve(task.relativePath()).toString()`。`workspaceRoot` 未绑定时 `cwd` 为 `null`，链接端点返回 503 `E_WORKSPACE_UNAVAILABLE`，不返回猜测路径。Remote `getTask` 还会按 `MOSS_WORKSPACE_PATH` 覆盖 `cwd`，并把任务目录登记成 DSH workspace、回填 `workspaceId`。

浏览器用 Remote `getTask` 的结果建会话：有 DSH `workspaceId` 时按 `workspaceId` 创建（与原生会话一致，打开后落在普通会话页），否则退回 `cwd`；`linkTaskSession` 始终带上 `cwd` 供 Control 校验。

## 4. Remote 与 Control API

### 4.1 Remote `mossWorkbench`

新增两个方法：

```text
linkTaskSession({ taskId, sessionId, cwd }) -> SessionView
discardTaskSession({ sessionId }) -> { discarded: boolean, pending?: boolean }
```

`linkTaskSession` 转发 `POST /moss/web/task/session`；`discardTaskSession` 转发 `POST /moss/web/task/session/discard`。

### 4.2 Control 端点

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/moss/web/task/session` | 人创建：校验 Task / cwd / MAIN，`adoptWorker`，写 `WORKER_CREATED` |
| POST | `/moss/web/task/session/discard` | 链接失败清理：只允许当前 principal 名下、`taskId=null`、非 MAIN 的 WORKER；结束 ledger 行 |

错误码（主要业务码）：

| 码 | HTTP | 场景 |
|---|---|---|
| `E_TASK_NOT_FOUND` | 404 | 项目不存在或不属于当前 principal（缺 taskId 时为 400） |
| `E_SESSION_ID_REQUIRED` | 400 | 缺少 sessionId |
| `E_TASK_NOT_ACTIVE` | 409 | 归档 / DONE / WAITING，或并发迁移失败 |
| `E_NO_MAIN_SESSION` | 409 | 没有可用的 MAIN |
| `E_SESSION_BECAME_MAIN` | 409 | 这条例会话已被 `session/created` 升成 MAIN |
| `E_TASK_CWD` | 400 | cwd 与项目目录不匹配 |
| `E_WORKSPACE_UNAVAILABLE` | 503 | 未绑定 workspace 根 |
| `E_SESSION_DISCARDED` | 409 | 该会话已被 discard 放弃，迟到的 link 被拒绝 |
| `E_SESSION_IS_MAIN` | 409 | discard 遇到 MAIN（与已归属 Task 区分） |
| `E_SESSION_LINKED` | 409 | discard 遇到已归属 Task 的会话 |
| `E_SESSION_NOT_FOUND` | 404 | discard 的会话存在但不属于当前 principal |
| `E_ACCESS_DENIED` | 403 | Session/Task 归属校验失败 |

- 两个端点都要求 Host service token，只绑 127.0.0.1。
- 不接受浏览器直接调用；浏览器只能经 Remote。
- `discard` 不删 DSH 会话文件，只结束 ledger；DSH 侧由 `archiveSession` 归档。
- discard 的会话尚未进 ledger 时返回 200 `{discarded:true, pending:true}`，并记 TTL 墓碑；`session/created` 迟到采纳时结束它，迟到 link 被 `E_SESSION_DISCARDED` 拒绝。
- 状态细分（归档 / 已完成 / 等待中）由客户端按 `task.status` 显示文案；服务端对三者统一返回 `E_TASK_NOT_ACTIVE`。

## 5. 浏览器侧

`moss-workbench-client/client.js`：

- 新增 `actions.createTaskSession(taskId)`：
  1. 没有 `mainSessionId`、或项目不是 INBOX/ACTIVE 时直接显示可读错误，不建 DSH 会话。
  2. `getTask`；状态不是 INBOX/ACTIVE 直接抛对应状态错误（归档 / 已完成 / 等待中）。
  3. `const created = await ctx.sessions.create(task.workspaceId != null ? { workspaceId: task.workspaceId } : { cwd: task.cwd })`，兼容字符串或 `{sessionId}` 返回值。
  4. `await remote.linkTaskSession({ taskId, sessionId, cwd: task.cwd })`。
  5. 失败：先 `remote.discardTaskSession` 对账：
     - discard 成功（已丢弃 / pending）：`archiveSession` 并显示错误；
     - `E_SESSION_LINKED`：`getTask` 确认该会话真的在本项目 `sessions` 里，才转为成功；否则按 `E_SESSION_LINKED_OTHER` 报错；
     - `E_SESSION_IS_MAIN`、网络错误、未知错误：状态未知，不归档，显示可读错误。
  6. 成功：`refresh()`，`openSession(sessionId)`，展开父项目。
- 项目树维护 `creatingTaskId`：
  - 点 `+` 设置 `creatingTaskId=taskId` 并立即展开项目；期间所有项目的 `+` 都禁用，当前行显示 spinner，重复点击忽略；
  - 失败时在项目行下显示一行短错误（2–3 秒后消失），`+` 恢复；
  - 只有可写项目（INBOX/ACTIVE 且有 MAIN）渲染 `+`；没有 MAIN 时侧栏与详情空态显示「主会话还没有准备好，暂时不能新建项目会话」。
- 项目详情空态「新建会话」调用同一个 `createTaskSession`；失败提示也显示在详情页。
- 单列表分组在列表顶部显示同一条失败提示。
- 不新增对话框 / Modal；不请求用户输入。
- 会话标题继续走 `sessionLabel`：无 `subagentLabel` 时读 DSH `displayTitle`；没有标题或等于 taskId 时显示「新会话」。

## 6. 兼容与影响

- 不新增数据库列；只新增事件枚举值。
- 旧会话不变；旧 `tasks/` 目录不变。
- v14 的「`+` 打开主会话」被本设计替换；`task_spawn`、主会话入口、审批卡全部保留。
- 人创建的 Worker 与 Agent 创建的 Worker 在结果、状态点、待处理上无差别；区别只在审计事件 actor 和没有 APPROVAL。

## 7. 安全

- 归属仍由 Host 的固定 Principal 决定；浏览器不能传 tenant/principal。
- Task / parent / cwd 在 Control 校验；跨 Principal、归档 Task、cwd 越界都拒绝。
- sessionId 来自浏览器；共享 PG 下 Control 先校验该会话的 scope 是否等于当前归属链，不等返回 404，不做任何写入（包括 `abandonUnlinked` 的结束操作）。
- cwd 校验的是 Host 回传的请求字段，不是 DSH 会话的真实目录；这是同一 Principal 自有 UI 的信任边界，不作为跨 Principal 隔离手段。文件隔离仍是 Principal UID + POSIX；本功能不改变文件边界。
- 人创建不经过 Tool Guard（不是工具调用）；审计写 `WORKER_CREATED`。

## 8. 备选与取舍

| 方案 | 结论 |
|---|---|
| 保留 `+` 打开主会话 | 否决；人被迫绕主会话 |
| 弹表单收集名称/brief | 否决；所有者要求与 DSH 原生新会话一致 |
| 浏览器先建 DSH 会话再 link | 采用；与 v14 删除的 `linkTaskSession` 相同骨架，但补 MAIN parent、cwd 校验、审计、幂等与清理 |
| Host 内创建 Session | 需要新的 Host 创建服务；浏览器原生 `ctx.sessions.create` 已足够 |
| 人创建也弹审批 | 否决；人点击创建就是确认 |

## 9. 已定事项

- `discard` 不在 DSH 侧删除空白会话文件：只归档 + 结束 ledger，文件留作 DSH 归档记录。
- 限流不在 v15 做；靠全局 `creatingTaskId` 单飞锁防连点，同一时间只允许一个创建请求。
- 无 MAIN 时不提供创建入口；`session/created` 抢先升格的情况由 `E_SESSION_BECAME_MAIN` 兜底：结束刚升格的空白会话、记 TTL 墓碑，客户端不归档它，原 MAIN 之后仍可恢复。link 先到、采纳后到（`E_NO_MAIN_SESSION`）同样记墓碑并结束，避免迟到的采纳把它升成新的 MAIN。
