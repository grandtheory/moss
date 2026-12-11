# v17 会话归属与工作台收口 · 技术设计

> 状态：已确认（C3，2026-12-11；按“源会话项目门禁 + 新标签页永远主会话”修订）。
>
> 输入：[需求](prd.md)、[界面](interface.md)。决策记录：[ADR 0022](../../decisions/0022-session-ownership.md)。
>
> 术语：**MAIN** 是每个 Principal 至多一条未结束的主会话；**项目会话**是 `taskId != null` 的 WORKER；**分支**是项目会话 fork 出来的、带历史前缀的项目会话；**空白 root** 是 DSH 启动时产生、Moss 没有 ledger 的 root。

## 1. 架构

### 1.1 分层

```text
DSH Host
  ├─ session/created(sessionId, parentSessionId, origin)
  │       │  moss-runtime-plugin
  │       ▼
  │  POST /moss/web/session/adopted
  │       │
  │  MossWebControl.sessionCreated
  │       ├─ 已有 ledger 行       → 幂等返回
  │       ├─ 没有 MAIN            → SessionService.adoptRoot(MAIN)
  │       └─ 已有 MAIN、无行       → 409 E_SESSION_UNASSIGNED（空白 root，不落库）
  │       （origin=subagent 由插件过滤，不上报；parent 不参与归属）
  │       ▼
  │  Session ledger（MAIN / 项目会话）
  │
  └─ 工作台 Web
       ├─ 启动：空白 root → 归档 + openMain
       ├─ 分支：GET session/{source}/project 门禁
       │        → sessions.fork
       │        → POST session/branch（source + child）
       ├─ contextMenus.open({kind:'session', ...}) → DSH 原生菜单
       ├─ sessions.fork 前置守卫（主会话 / 已归档项目）
       └─ 原生死归档 / 置顶消费
```

**权威边界**：Session 的归属、源会话项目、分支 link 都在 Moss Control；DSH 只提供 session id、原生 fork 和 Web 交互。工作台不按 cwd / parent 猜项目。

### 1.2 组件与边界

| 组件 | 位置 | 职责 |
|---|---|---|
| `Session` | `core/domain`（不改） | 维持 MAIN 不能有 task/parent、parent 必须带 task；本版不新增字段 |
| `SessionService` | `core/application`（改） | `adoptRoot` 不再创建 entry；新增 `sourceProject`、`linkBranch` |
| `SessionStore` | `core/application/port`（改） | 删除 `listEntry`；其余查询不变 |
| `MossWebControl` | `core/harness`（改） | `session/created` 简化；`GET session/{id}/project`；`POST session/branch`；移除 entry |
| `moss-runtime-plugin` | `web/src`（改） | `session/created` / 重试带 parent/origin；不依赖 cwd |
| `moss-workbench-client` | `web/src`（改） | 新标签页回主会话；fork 前项目门禁 + 子会话 link；原生右键；置顶/归档消费；主会话守卫 |
| `V8` 迁移 | `core/adapters/postgres` | **无 schema 变更**；只删 `listEntry` 查询 |
| ADR 0022 | `docs/decisions` | 记录源会话归属、无空白 root、原生右键 |

**信任边界**：Control API 仍以 Host Control token + Principal scope 为边界；`sourceSessionId` / `childSessionId` 都要做 scope 校验。`origin=subagent` 不落 ledger。

### 1.3 数据流

| 场景 | 入口 | Control 处理 | 结果 |
|---|---|---|---|
| 首启 root | `session/created`，无 MAIN | `adoptRoot` 落 MAIN | 主会话 |
| 新标签页空白 root | `session/created`，已有 MAIN | 409 `E_SESSION_UNASSIGNED`；工作台归档并回主会话 | 不落库 |
| 项目行 `+` | `ctx.sessions.create` → `linkTaskSession` | 既有 `taskSessionLink` → `adoptWorker(taskId, parent=MAIN)` | 项目会话 |
| 项目会话分支 | 门禁 → `sessions.fork` → `POST session/branch` | 读源会话 `taskId`；`adoptWorker(child, taskId, parent=MAIN)` | 项目下普通会话 |
| 主会话分支 | 门禁 → 无 task → 客户端拒绝 | 不会创建；旧客户端 Control 兜底 | 不落库 |
| 原生 subagent | `origin=subagent` | 忽略 | 不进 Moss |
| 归档项目内 fork | 门禁读 source task archived | 客户端拒绝；Control 兜底 `E_TASK_ARCHIVED` | 不落库 |

## 2. 领域与应用

### 2.1 Session 模型

本版**不改** `Session` record 的字段和构造约束：

- `MAIN`：`taskId == null && parentSessionId == null`。
- 项目会话 / 项目分支：`taskId != null`；`parentSessionId` 由 Control 填当前 MAIN（与 `taskSessionLink`、`task_spawn` 同构）。
- 主会话 fork：没有合法表示（parent 必须带 task），因此 Control 不会为它写 ledger。

不新增数据库列，不新增 `SessionRole`。**源会话的 `task_id` 是分支归属的唯一事实。**

### 2.2 SessionService

#### `adoptRoot`

```java
public Session adoptRoot(SessionScope scope, String sessionId, Instant at) {
    return sessions.find(sessionId).map(existing -> {
        if (!existing.scope().equals(scope)) {
            throw new TenancyAccessException("Session 归属不匹配: " + sessionId);
        }
        Session current = existing;
        if ((existing.role() == MAIN || existing.taskId() != null)
                && !existing.resumable()) {
            // Host 优雅停机时 DSH 会 dispose 全部会话；resume 后同一 id 会再次采纳。
            sessions.revive(sessionId, at);
            current = sessions.find(sessionId).orElse(existing);
        }
        if (current.role() == MAIN) return current;
        if (current.taskId() != null) return current;
        if (current.parentSessionId() == null
                && sessions.findMain(scope.tenantId(), scope.principalId()).isEmpty()) {
            if (!current.resumable()) {
                sessions.revive(sessionId, at);
                current = sessions.find(sessionId).orElse(current);
            }
            Session promoted = current.asMain();
            sessions.adoptRoot(promoted);
            return sessions.find(sessionId).orElse(promoted);
        }
        throw new SessionPendingException(sessionId);
    }).orElseGet(() -> adoptNewRoot(scope, sessionId, at));
}
```

`adoptNewRoot`：

```java
private Session adoptNewRoot(SessionScope scope, String sessionId, Instant at) {
    if (sessions.findMain(scope.tenantId(), scope.principalId()).isPresent()) {
        throw new SessionPendingException(sessionId);
    }
    Session main = new Session(sessionId, scope, ACTIVE, at, MAIN, null, null, null);
    try {
        sessions.adoptRoot(main);
    } catch (IllegalStateException conflict) {
        // 并发首次采纳：另一个 root 已抢先成为 MAIN；本会话停在 pending。
        // 不再回到同一事务里查 findMain：PG 唯一索引冲突后事务已 aborted，
        // 任何查询都会把 409 变成 500。
        throw new SessionPendingException(sessionId);
    }
    return sessions.find(sessionId).orElse(main);
}
```

`JdbcSessionStore` 把唯一索引的 SQLState `23505` 翻译成 `IllegalStateException`；内存实现用同步写入保证同一时刻只有一个 MAIN。

- 删除旧 entry WORKER 兜底；`SessionServiceWorkbenchTest` 的 entry 用例改为 pending。
- `SessionPendingException` 放在 `core/application`，携带 `sessionId`；Control 捕获后返回 409 `E_SESSION_UNASSIGNED`，不写事件。
- 空白 root 不落库；工作台启动时归档并回主会话。

#### `sourceProject`

```java
public SessionProject sourceProject(SessionScope scope, String sessionId) {
    Session source = sessions.find(sessionId)
            .orElseThrow(() -> new SessionBranchException(
                    "E_SESSION_NOT_FOUND", "Session 不存在: " + sessionId));
    if (!source.scope().equals(scope)) {
        throw new SessionBranchException("E_SESSION_NOT_FOUND", "Session 不存在");
    }
    if (source.role() == MAIN || source.taskId() == null) {
        return new SessionProject(sessionId, null, null, false);
    }
    if (tasks == null) {
        // 只装配了 Session 存储的测试 / 嵌入场景：退化返回 task 归属，不判断 archived。
        return new SessionProject(sessionId, source.taskId(), null, false);
    }
    Task task = tasks.find(source.taskId())
            .orElseThrow(() -> new SessionBranchException(
                    "E_SESSION_NOT_FOUND", "项目不存在: " + source.taskId()));
    return new SessionProject(sessionId, task.taskId(), task.title(), task.archived());
}
```

`SessionProject` 是 application record：`sessionId, taskId, taskTitle, archived`。它是工作台分支门禁的只读事实。

#### `linkBranch`

```java
public Session linkBranch(SessionScope scope, String sourceSessionId,
                          String childSessionId, Instant at) {
    Session source = sessions.find(sourceSessionId)
            .orElseThrow(() -> new SessionBranchException(
                    "E_SESSION_NOT_FOUND", "Session 不存在: " + sourceSessionId));
    if (!source.scope().equals(scope)) {
        throw new SessionBranchException("E_SESSION_NOT_FOUND", "Session 不存在");
    }
    if (source.role() == MAIN) {
        throw new SessionBranchException("E_SESSION_IS_MAIN", "主会话不能创建分支");
    }
    if (source.taskId() == null) {
        throw new SessionBranchException("E_SOURCE_NOT_PROJECT", "源会话没有项目");
    }
    if (tasks != null) {
        Task task = tasks.find(source.taskId())
                .orElseThrow(() -> new SessionBranchException(
                        "E_SOURCE_NOT_PROJECT", "源会话的项目不存在"));
        if (task.archived()) {
            throw new SessionBranchException("E_TASK_ARCHIVED", "源会话的项目已归档");
        }
    }
    Session main = sessions.findMain(scope.tenantId(), scope.principalId())
            .orElseThrow(() -> new SessionBranchException(
                    "E_NO_MAIN_SESSION", "没有可挂靠的主会话"));
    // child 可能尚未入 ledger（DSH fork 先创建、link 后落库），允许不存在；
    // 已存在时必须属于当前 scope，且不能是 MAIN / 已归其他项目 / 已挂其他 parent。
    Session child = sessions.find(childSessionId).orElse(null);
    if (child != null && !child.scope().equals(scope)) {
        throw new SessionBranchException("E_SESSION_NOT_FOUND", "Session 不存在");
    }
    if (child != null && child.role() == MAIN) {
        throw new SessionBranchException("E_SESSION_LINKED_OTHER", "分支会话不能是主会话");
    }
    if (child != null && child.taskId() != null
            && !child.taskId().equals(source.taskId())) {
        throw new SessionBranchException("E_SESSION_LINKED_OTHER", "子会话已归属其他项目");
    }
    if (child != null && child.parentSessionId() != null
            && !child.parentSessionId().equals(main.sessionId())) {
        throw new SessionBranchException("E_SESSION_LINKED_OTHER", "子会话已挂靠其他会话");
    }
    // 不记录源会话 id：归属只看 taskId；Control 随后写 SESSION_ADOPTED(source=BRANCH)。
    return sessions.adoptWorker(scope, childSessionId, source.taskId(),
            main.sessionId(), null, at);
}
```

- `adoptWorker` 幂等；并发重复 link 由 Control 的确定性 eventId 去重。
- `parentSessionId` 存 MAIN，不存 source；源会话 ID 只进审计 payload。
- 分支子会话的 `session/created` 可能先到：无 ledger + 已有 MAIN → 409 pending；随后 link 落库；之后重试 `session/created` 看到行 → 200。工作台在 `sessions.fork` 返回前 await link，正常打开前已完成。

### 2.3 采纳事件

`sessionCreated` 成功时写 `SESSION_ADOPTED`，payload：

| 字段 | ROOT | BRANCH |
|---|---|---|
| `sessionId` | DSH session id | DSH session id |
| `role` | `MAIN` | `WORKER` |
| `taskId` | `null` | 源会话的 taskId |
| `parentSessionId` | DSH header 的 `parentSession`（只作审计，不写 ledger） | MAIN（`Session.parentSessionId`） |
| `source` | `ROOT` | `BRANCH` |
| `sourceSessionId` | 无 | fork 源会话 id |

- eventId 固定为 `evt_session_adopted_<sessionId>`：重复 `session/created` 不会重复写。
- `BRANCH` 由 Control 在 `POST /session/branch` 成功后写；`ROOT` 只由主会话采纳写。
- 项目行 `+` / `task_spawn` 写 `WORKER_CREATED`，不写 `SESSION_ADOPTED`。插件迟到的补采纳看到已有项目行时返回 200，但 Control 不再补记 ROOT。

## 3. Control API

### 3.1 `POST /moss/web/session/adopted`

请求：

```json
{ "sessionId": "session-...", "parentSessionId": "session-...", "origin": "subagent" }
```

字段约束：

| 字段 | 必填 | 约束 |
|---|---|---|
| `sessionId` | 是 | 现有 session id 格式 |
| `parentSessionId` | 否 | 现有 id；未知 parent 按 null 处理 |
| `origin` | 否 | 只认 `subagent`；其他值按 null |

成功：

```json
{ "accepted": true, "sessionId": "...", "role": "MAIN|WORKER",
  "taskId": "t_...|null", "workspaceId": "...", "agentId": "..." }
```

失败：

| 状态 | 错误 | 何时 |
|---|---|---|
| 400 | `E_SESSION_ID_REQUIRED` | 缺 sessionId |
| 403 | `E_ACCESS_DENIED` | 已有行不属于当前 scope |
| 409 | `E_SESSION_UNASSIGNED` | 无 ledger、已有 MAIN（空白 root / 未 link 的分支 child） |

### 3.2 采纳算法

```text
sessionCreated(exchange):
  require POST; sessionId
  if origin == "subagent": 200 {accepted:false, reason:"subagent"}; return
  who = identity(); scope = currentScope()
  // parentSessionId / origin 只随请求到达，不参与归属判断。

  try:
      adopted = sessions.adoptRoot(scope, sessionId, now)
      // adoptRoot 自己处理已有行：scope 校验、ENDED 复活、MAIN / 项目会话幂等。
      // 只有主会话写 ROOT 采纳事件；项目会话已有 WORKER_CREATED / BRANCH 事件。
      if adopted.role == MAIN:
          record SESSION_ADOPTED(source=ROOT)
      return accepted(adopted)
  catch SessionPendingException:
      409 E_SESSION_UNASSIGNED
```

- 不读 cwd，不按 cwd 找 task；项目行 `+` / `task_spawn` / 分支各自通过显式 link 落库。
- 空白 root 的 `session/created` 在已有 MAIN 时返回 409；插件不标记 adopted，pre-step 拒绝。工作台启动检测到空白 root 后归档 + openMain。
- 首启并发：一个 root 成为 MAIN，另一个 pending；不产生 entry。

### 3.3 `GET /moss/web/session/{sessionId}/project`

工作台分支门禁的只读接口：

```json
{ "sessionId": "...", "taskId": "t_...|null",
  "taskTitle": "...|null", "archived": false }
```

- `MAIN` / 无 task → `taskId=null`；客户端拒绝分支。
- 项目不存在 / scope 不同 → 404 `E_SESSION_NOT_FOUND`。
- 项目已归档 → `archived=true`；客户端拒绝分支。
- 只允许 `requireWorkbench()`。

### 3.4 `POST /moss/web/session/branch`

请求：

```json
{ "sourceSessionId": "session-...", "childSessionId": "session-..." }
```

- 校验 source / child 都属于当前 scope；source 必须是项目会话；project 不能归档；child 不能是 MAIN、不能已归其他项目。
- 调 `SessionService.linkBranch`；返回 `sessionView(child)`。
- 幂等：重复 link 返回同一行；`SESSION_ADOPTED` 用确定性 eventId 去重。
- 失败：404 `E_SESSION_NOT_FOUND`（source 不存在或 scope 不同；child 已存在但 scope 不同）、409 `E_SOURCE_NOT_PROJECT`、409 `E_TASK_ARCHIVED`、409 `E_SESSION_IS_MAIN`、409 `E_SESSION_LINKED_OTHER`、409 `E_NO_MAIN_SESSION`。child **允许尚未入 ledger**：它由 `adoptWorker` 在本次 link 中落库。
- 同一「source 的 task 不存在」在门禁（`GET project`）是 404（查询事实不存在），在 link 是 409 `E_SOURCE_NOT_PROJECT`（写入被拒绝）；两者语义不同，不合并。
- `E_SESSION_ARCHIVED` / `E_CREATE_FAILED` 是工作台客户端内部错误码：fork 包装直接抛给 DSH，由 DSH 原生 fork 失败提示承接；`createTaskSession` 的未知错误落到「新建会话失败，请重试。」。两者都不在 Control API 错误表中。

### 3.5 移除 entry

- 删除 `MossWebControl` 的 `/moss/web/session/entry` 路由和 `entrySessions`。
- 删除 `SessionService.listEntry`、`SessionStore.listEntry` 及内存 / PG 实现。
- `moss-runtime-plugin.getWorkbench` 不再请求 entry，响应不再有 `inbox`。
- 工作台删除 `EMPTY.inbox`、`snapshot.inbox`、`errors.entry` 及所有渲染 / 搜索分支。

### 3.6 `task_spawn`

不改：`openApprovalAttention` 在非 MAIN 时抛 `E_NOT_MAIN_SESSION`，发生在原生审批之前；`taskReserve` 仍要求 task 存在、未归档、parent 是 MAIN。v17 只加回归用例。

## 4. Host 插件

### 4.1 `session/created`

```js
{
  sessionId: session.id,
  parentSessionId: session.header.parentSession ?? null,
  origin: session.header.origin ?? null,
}
```

- 不发送 cwd；Control 不用 cwd 归属。
- `origin=subagent` 仍由插件过滤，不上报。
- 409 是预期失败：不加入 `adoptedRoots`；pre-step 的补采纳也带同样字段，仍失败则 `{kind:'reject'}`。

### 4.2 补采纳

```js
await post('/moss/web/session/adopted', {
  sessionId: session.id,
  parentSessionId: session.header.parentSession ?? null,
  origin: session.header.origin ?? null,
})
```

- 项目行 `+` / task_spawn / 分支的 link 可能在 `session/created` 之后；补采纳看到已有 ledger 行会 200。
- 空白 root 的补采纳仍 409；pre-step 拒绝。

### 4.3 错误语义

| Control 响应 | 插件行为 |
|---|---|
| 200 | 加入 `adoptedRoots`，允许 pre-step 继续授权 |
| 409 `E_SESSION_UNASSIGNED` | 不加入；pre-step 拒绝；工作台启动时归档 + openMain |
| 401/403/5xx | 不加入；pre-step 拒绝（fail closed） |

## 5. Web 工作台

### 5.1 新标签页永远主会话

- 工作台首次加载完成后（等 DSH `restoreSelection` 落定、`sessions.phase === 'ready'`），检查当前 `focusedSession`：
  - 若是 `mainSessionId` → 不动。
  - 若是未进入任何项目、且不在 `errors.tasks` / `detailError` 状态的空白 root → `actions.archiveSession(focusedSession)` + `actions.openMain()`。
  - 其他（恢复成上次的项目会话、空选择、空白但已在项目里）→ `actions.openMain()`。
  - 只执行一次；之后用户主动打开的会话不再被拉回主会话。
- DSH 会把上次选中的会话持久化到 localStorage；这条规则保证打开根地址 / 新标签页永远先展示主会话。
- 空白 root 的 `session/created` 已被 Control 409；插件 pre-step 拒绝；归档后不再出现。
- 归档当前会话后 DSH 会停在“选择工作区”；工作台在没有打开面板、也没有焦点会话时执行一次 `openMain`，让默认页始终是主会话。
- 上述导航只在 `sessions.byId` 已包含主会话时执行；DSH catalog 未就绪时 `retain` 会抛 `unknown session`，不能提前调用。
- 没有主会话时（首启）不跳转；第一个 root 成为 MAIN。
- 新建 / 分支进行中（`internalActivity > 0`）不判定，避免误归档尚未 link 的空白 child。
- 根地址 / 新标签页即使恢复了上次的项目会话也回主会话；加载完成后用户主动打开的项目会话不会被拉回。没有单独的「深链保留」例外。

### 5.2 移除收件箱

删除 `EMPTY.inbox`、`refresh` 的 `value.inbox`、`snapshot.inbox`、`errors.entry`；删除搜索/单列表/侧栏中的收件箱分支、`sessions` id 收集中的 inbox。
保留 `sessionHits` 与单列表视图；搜索副标题 `match.task?.title ?? '收件箱'` 改为 `match.task.title`，单列表 `task?.title ?? '收件箱'` 改为 `task.title`。

### 5.3 分支门禁与 link

在 `apply(ctx)` 里包装 fork：

```js
const originalFork = ctx.sessions.fork.bind(ctx.sessions)
ctx.sessions.fork = async (options) => {
  // side chat 也走 sessions.fork，但不是项目分支；只放行已知的 side。
  if (options?.origin === 'side') return originalFork(options)
  const sourceSessionId = options?.sessionId
  const source = resultValue(await remote.getSessionProject({ sessionId: sourceSessionId }))
  if (source?.taskId == null) throw new Error('E_SESSION_IS_MAIN')
  if (source.archived === true) throw new Error('E_TASK_ARCHIVED')
  if (ctx.workspaces.list.getSnapshot().archivedSessionIds.includes(sourceSessionId)) {
    throw new Error('E_SESSION_ARCHIVED')
  }
  const child = await originalFork(options)
  const childSessionId = typeof child === 'string' ? child : child?.sessionId
  if (typeof childSessionId !== 'string' || childSessionId === '') {
    throw new Error('E_CREATE_FAILED')
  }
  try {
    resultValue(await remote.linkSessionBranch({ sourceSessionId, childSessionId }))
  } catch (error) {
    // 子会话已创建但没归属：归档，避免留下不可运行的会话。
    try { await ctx.uiWorkspace.archiveSession(childSessionId) } catch {}
    throw error
  }
  return childSessionId
}
```

- 门禁在 `fork` 之前；源会话是 MAIN / 无项目 / 项目归档 / DSH 已归档会话 → 直接拒绝，不创建。
- link 在 `fork` 返回前 await；导航打开子会话时 ledger 已有行。
- DSH 的所有分支入口（聊天尾部、原生右键、`session.fork` 快捷键）最终都走 `ctx.sessions.fork`，且不带 `origin`；`uiWorkspace.forkSession` 内部转调它，因此只需包装这一层。只有已知的 experimental side chat（`origin:'side'`）原样放行，不登记成项目会话；其他带 `origin` 的调用仍走门禁。
- 若 `ctx.sessions` 冻结导致赋值无效，记录 warn；主会话仍由 `POST /session/branch` 的 `E_SESSION_IS_MAIN` 兜底，项目会话分支会失败而不留下已归属错觉。

### 5.4 主会话不产生分支

**隐藏按钮**

- 工作台维护 `document.documentElement.dataset.mossNoBranch`：
  - 当前聚焦会话是主会话 → 设置；否则删除。已归档会话默认不显示；万一显示，fork 门禁仍会拒绝。
- CSS 按 DSH chat 全部 locale 的 `aria-label`（zh / en / ja / es / fr / de / ru / pt）隐藏原生分支按钮；新增语言时需要同步选择器。
- 这是对原生组件的 DOM 隐藏，不修改 DSH；DSH 文案改变时测试会失败。

**快捷键**

- 现有 `session.new` 捕获器旁增加 `session.fork` 捕获；当前聚焦是主会话时 `preventDefault + stopPropagation`，不调用 fork。

**兜底**

- 包 `ctx.sessions.fork` 的源项目门禁是工作台侧的最终兜底：除已知 `origin:'side'` 外，源会话 `taskId` 为空（含 MAIN）直接抛 `E_SESSION_IS_MAIN`，不会创建 child。旧客户端、非 UI 调用、原生快捷键漏网都走同一条拒绝路径；绕过客户端时由 Control 的 `E_SESSION_IS_MAIN` 兜底。side chat 不创建项目分支，也不在「主会话守卫」的承诺范围内。

### 5.5 原生会话右键

- 注入 `contextMenus`：

```js
ctx.contextMenus.open(
  { kind: 'session', value: { sessionId, displayTitle } },
  { x: event.clientX, y: event.clientY },
)
```

- 项目会话行 `<button>` 增加 `onContextMenu` 和键盘 `ContextMenu` / `Shift+F10`；`event.preventDefault()` 后调用。
- `displayTitle` 取 `sessions.byId[sessionId]?.displayTitle ?? sessionLabel(...)`。
- 主会话按钮不绑定；空白 root 不进入侧栏。
- 菜单项由 DSH `registerSessionMenus` 提供；不另写一套。
- 菜单里的「分叉会话」调用 `uiWorkspace.forkSession`，受 5.3 门禁约束。

### 5.6 置顶 / 归档状态

- 注入 `workspaces` 服务，并从 `props.useWorkspaces` 读取 `pinnedSessionIds` / `archivedSessionIds`。
- `orderedSessions` 的排序键：归档会话最后 → 置顶 → 需要处理 → 首次顺序 / 最近活动。
- 默认隐藏已归档：项目树、标题搜索、内容搜索、单列表、项目详情中的会话行都过滤 `archivedSessionIds`；待处理计数与行状态点仍按 v16 统计，不因归档过滤。
- 视图选项菜单新增「显示已归档会话」toggle（本地状态 `sessionArchived`，`hide` / `show`）：
  - 开启后，项目内已归档会话显示在末尾，行加 `is-archived`（降低透明度）。
  - 已归档行右键仍打开原生菜单，菜单项变为「取消归档」；点击行本身不打开，提示先取消归档。
- `task.sessions` 来自 Moss ledger，不因 DSH archive 改变；过滤只在客户端。
- 原生归档 toast 的「筛选已归档会话」仍只改 DSH 原生视图；Moss 侧栏的入口是视图选项。这是已知差异，待后续同步两套 filter。

### 5.7 主会话右键

- 主会话是 `MainSessionButton`，不是原生会话行；不挂 `contextMenus.open`。
- 主会话没有「分叉会话」项；项目行自己的 `…` 菜单不变。

## 6. 数据与迁移

- **无 schema 变更**：`sessions` 表继续用 `task_id` / `parent_session_id`；`MAIN` 行两列为 null，项目会话两列非空。
- 删除 `listEntry` 查询：PostgreSQL 实现删除 `WHERE task_id IS NULL` 的入口查询；内存实现删除对应方法。
- 不做数据回填；生产没有未归类会话。旧本地 entry 行保持原样但不展示；需要时手工结束。
- `SESSION_ADOPTED` payload 增加 `source` / `parentSessionId`；旧事件不改。

## 7. 兼容、边界与已知问题

| 边界 | 处理 |
|---|---|
| 新标签页空白 root | 启动时归档 + openMain；不落库 |
| 项目行 `+` 的 `session/created` 先到 | 409 pending；`linkTaskSession` 随后落库；插件重试看到行 |
| task_spawn child 的 `session/created` 先到 | 409 pending；`taskReserve` 随后落库 |
| 分支 child 的 `session/created` 先到 | 409 pending；`POST session/branch` 随后落库；fork wrapper await link |
| 分支 link 失败 | 归档 child，抛错；不留不可运行会话 |
| 主会话 fork 守卫服务不可写 | Control 409 兜底；界面可能短暂出现无法运行的 fork（风险） |
| 归档项目内 fork | 门禁 / fork 守卫拒绝；原生右键 fork 可能显示，点击失败（已知边界） |
| 原生归档后 Moss 仍保留 ledger 行 | 客户端按 `archivedSessionIds` 过滤；「显示已归档会话」找回 |
| 置顶状态 | 客户端排序，不改变 Moss 数据 |
| 生产存量未归类 | 无；不迁移 |
| DSH 升级 | 依赖 `contextMenus.open`、`useWorkspaces`、`sessions.fork` 的现有公开契约；升级时跑本地走查 |

## 8. 风险与验证点

| 风险 | 影响 | 验证 / 退路 |
|---|---|---|
| `ctx.sessions.fork` / `uiWorkspace.forkSession` 不可写 | 主会话按钮已隐藏，但快捷键 / 原生菜单仍可能创建 fork | 实现前 spike 赋值 + 调用；失败退到 Control 409（安全但体验差），PR 记录 |
| 原生按钮 DOM 隐藏依赖 aria-label | DSH 文案变更 / 非中文 locale 漏隐藏 | 维护 locale 标签表；本地走查 zh；web 测试断言选择器 |
| `sessions.fork` 包装异步门禁 | fork 前多一次 Control 请求，失败时用户看到 fork 失败 | 失败 fail closed；错误文案沿用 v15 |
| 分支 link 与 `session/created` 竞态 | child 短暂 pending | wrapper await link 后再返回；插件重试看到行 |
| 原生菜单 archive + Moss 过滤 | 归档后左栏隐藏，需找回入口 | 视图选项「显示已归档会话」；A11 覆盖 |
| 归档项目右键 fork | 菜单项点击失败 | 门禁 + fork 守卫；记录已知边界 |
| 空白 root 启动检测误伤 | 刚创建的项目会话被归档 | 只检查 `blank === true`、不在 tasks、`internalActivity === 0`；只在首次 refresh 执行 |

## 9. 测试设计

### 9.1 后端

| 用例 | 断言 |
|---|---|
| 首个 root 无 main | `MAIN`，`SESSION_ADOPTED(source=ROOT)` |
| 第二个 root 已有 main | 409 `E_SESSION_UNASSIGNED`；ledger 无行 |
| 并发两个首个 root | 一个 MAIN，一个 pending；不产生 entry |
| `GET session/{id}/project` | MAIN → taskId null；项目会话 → taskId + archived |
| `POST session/branch` | source task 写入 child；幂等；source MAIN → 409 |
| child 已归其他项目 | 409 `E_SESSION_LINKED_OTHER` |
| 归档项目 source | 409 `E_TASK_ARCHIVED` |
| origin=subagent | 忽略；无 ledger |
| entry endpoint | 404（已移除） |
| task_spawn Worker | `E_NOT_MAIN_SESSION`，无审批项 / 无 SPAWN_PROPOSED |
| task_spawn MAIN | 原路径不变 |

### 9.2 Web

| 用例 | 断言 |
|---|---|
| getWorkbench 无 inbox | 侧栏无「收件箱」、无 `errors.entry` |
| 项目会话分支 | 平铺显示，不缩进、无 `↳` |
| fork 门禁 | source MAIN / archived → 抛错，不调用 fork；项目会话 → fork + link |
| fork link 失败 | child 归档，抛错 |
| 新标签页 | 空白 root 归档 + openMain；不显示空白会话 |
| 主会话按钮隐藏 | main 聚焦时分支按钮 `display:none`；项目会话不隐藏 |
| 快捷键 | main 按下无 fork；project 触发 |
| 原生右键 | 项目会话调用 `contextMenus.open`，target 正确；主会话不调用 |
| 置顶 / 归档 | 排序、过滤、显示已归档、取消归档 |
| 搜索 | 无收件箱副标题；归档命中过滤 |

### 9.3 本地 / 预发走查

1. 新标签页打开 `moss.grandtheory.cn` → 主会话，无空白会话。
2. 项目会话点分支 → 项目下多一条平铺会话；历史前缀存在；服务门禁先查 source 项目。
3. 主会话尾部无分支按钮；快捷键无动作。
4. 项目会话右键 → 原生菜单；分叉 / 置顶 / 归档 / 显示已归档 / 取消归档走一遍。
5. 收件箱分组在侧栏 / 单列表 / 搜索中消失。
6. `mvn -B -f core/pom.xml verify`、`python3 scripts/check_docs.py`。

## 10. 不采用的设计

| 方案 | 不采用原因 |
|---|---|
| 用 cwd 或 `parentSessionId` 推断分支归属 | cwd 是目录事实、parent 普通 fork 可能缺失；源会话的 Session 行才是归属事实 |
| 把 pending root 写成 entry WORKER，只在 UI 隐藏 | 重新制造未归类数据；搜索 / 审计仍能看到 |
| 新标签页弹“选择项目 / 主会话”面板 | 产品上空白 root 不应存在；永远主会话更简单 |
| 主会话 fork 创建后归档 | 用户仍能点到、看到一条死会话；不如客户端前置拒绝 |
| 自绘一套会话右键菜单 | 与 DSH 原生注册漂移；置顶 / 归档 / 改名都要重写 |
| 分支缩进 / 分支树 | 分支只是新会话；树会引入合并 / 移动等假需求 |
| 后端新增 `pending` 列或表 | 空白 root 不需要持久归属；启动即归档 |
| 把已归档会话从 ledger 删除 | 归档可逆；删除会破坏历史和恢复 |

## 11. C3 已确认（2026-12-11）

1. **源会话项目门禁**：分支前查询源会话在 Session 表里的 `taskId`，无项目 / 主会话 / 归档项目直接拒绝；创建后 `POST session/branch` 把 child link 回同一项目。**确认。**
2. **新标签页永远主会话**：空白 root 不落库；启动时归档并 `openMain`；不做选择面板。**确认。**
3. **原生右键 + 置顶 / 归档消费**：项目会话接 `contextMenus.open`；主会话不挂菜单；归档默认隐藏、视图选项找回。**确认。**
4. **主会话守卫**：`sessions.fork` → `uiWorkspace.forkSession` → Control 409 三层；按钮 DOM 隐藏按 locale aria-label。**确认。**
