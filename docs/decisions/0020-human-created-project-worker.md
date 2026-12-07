# 0020 · 人创建项目 Worker

- 状态：已接受（2026-12-07）
- 相关：[v15 需求](../versions/v15-human-worker-session/prd.md)、[v15 界面](../versions/v15-human-worker-session/interface.md)、[v15 技术设计](../versions/v15-human-worker-session/technical-design.md)、[v15 测试方案](../versions/v15-human-worker-session/test-plan.md)、[ADR 0016](0016-personal-workbench-runtime.md)、[ADR 0017](0017-dsh-web-product-surface.md)、[ADR 0018](0018-v14-audit-corrections.md)、[安全边界](0001-security-boundary.md)

## 背景

v14 审计后，[ADR 0018](0018-v14-audit-corrections.md) §2 明确移除 `/moss/web/task/session` 与 Remote `linkTaskSession`，规定「只有 MainSession 的 `task_spawn` 能在 DSH 原生审批后创建 Worker」，理由是人创建的会话难以可靠归类、审批与审计只有一条通道。

实际使用中，人在项目里已经知道要做什么，仍必须先回主会话转述、再由主会话 `task_spawn`，项目上下文多绕一层。v15 的产品决定是：**人在项目里点击创建就是本人的确认**，允许直接创建一条空白 Worker，同时保留 `task_spawn` 作为 Agent 派活入口。

本 ADR 记录这次反转，并承接 v14 三份 ADR 中被推翻的部分；0016/0017/0018 正文不改写，各加一条补记指向本文。

## 决定

### 1. 项目行 `+` 直接创建 Worker

- 项目行 hover `+` 不再打开主会话，而是直接创建一条该项目下的空白 DSH 会话。
- 不弹表单、不要求名称、不预填目标；标题先显示「新会话」，DSH 在第一条用户消息后自动命名。
- 归档、已完成、等待中的项目不显示 `+`；没有 MAIN 时不显示 `+`。
- 主会话入口保留在顶部，`task_spawn` 路径不变。

### 2. 创建链路

```text
浏览器 getTask → ctx.sessions.create({ workspaceId | cwd })
  → Remote linkTaskSession → Control POST /moss/web/task/session
  → SessionService.adoptWorker(taskId, MAIN parent, label=null)
```

- `parent_session_id` 必须是同一 Principal、未结束的 MAIN；没有 MAIN 拒绝（`E_NO_MAIN_SESSION`）。
- cwd 必须是 `workspace/tasks/<task>`；Control 校验请求里的 cwd，拒绝越界路径。
- 只允许 `INBOX` / `ACTIVE` 项目。
- 人创建不经过 DSH 审批，也不产生 APPROVAL 待处理；审计写 `WORKER_CREATED`，payload `{actor:"HUMAN", taskId, sessionId, cwd}`。
- `task_spawn` 仍走 DSH 原生审批，`SPAWN_*` 事件保持原样（payload 无 actor 字段）。

### 3. 幂等与并发

- `adoptRoot`（DSH `session/created`）不得覆盖已挂到 Task 的 Worker：存储层 upsert 只在 `task_id IS NULL` 时更新。
- 同一链接重复请求不重复写 `WORKER_CREATED`。
- 失败清理 `POST /moss/web/task/session/discard` 只结束未归属 Task、非 MAIN 的会话；清理请求早于 `session/created` 时留短期墓碑，迟到采纳的 entry 会话会被直接结束。
- 客户端在 link 响应丢失时用 discard 的结果对账：`E_SESSION_LINKED` 视为创建成功并打开会话。

### 4. 人创建的 Worker 是一等 Worker

- 所有 `role=WORKER && taskId != null` 的会话都参与 ResultPack / REVIEW / BLOCKED 派生；entry Worker（`taskId=null`）不参与。
- 这推翻 [ADR 0018](0018-v14-audit-corrections.md) §4「只有 `subagent_label` 非空才派生」。
- **已知取舍**：人创建的 Worker 是交互式会话，每一轮正常完成且有最终文本都会产生/更新一条 REVIEW（dedupe key 含 turn）。v15 接受这一点以保持「人与 Agent 创建的 Worker 无差别」；若实际使用中成为噪音，后续版本再改为按会话去重或显式 `result_submit`。

### 5. 边界

- 同 Principal，不跨租户；浏览器不能传 tenant/principal。
- sessionId 来自浏览器；link / discard 先校验该会话的 scope 是否属于当前 Control，不属于就 404，不结束或改写别的 Principal 的会话。
- cwd 校验的是 Host 回传的请求字段，不是 DSH 会话真实目录；这是同一 Principal 自有 UI 的信任边界，不作为跨 Principal 隔离手段。文件隔离仍由 Principal UID + POSIX 权限负责。
- 不新增数据库列或迁移；只新增事件枚举值与 Control/Remote 方法。

## 取代关系

- 取代 [ADR 0016](0016-personal-workbench-runtime.md) 补记中「`/moss/web/task/session` 与 Remote `linkTaskSession` 已移除，Worker 只由 `task_spawn` 创建」。
- 取代 [ADR 0017](0017-dsh-web-product-surface.md) 补记中的同一句。
- 取代 [ADR 0018](0018-v14-audit-corrections.md) §2（项目行 `+` 只打开 MainSession）与 §4（只有 `subagent_label` 非空才派生）。
- 补充 ADR 0018 §6 的事件生产者：新增 `WORKER_CREATED`；`TASK_UPDATED` 与 `SESSION_ENDED` 增加新触发场景（INBOX→ACTIVE；清理未归属会话）。
- 更新 [architecture/overview.md](../architecture/overview.md) 中「Worker 只能由 task_spawn 创建」的现状描述。

## 影响

- 新增 Control 端点 `POST /moss/web/task/session`、`POST /moss/web/task/session/discard`；新增 Remote `linkTaskSession`、`discardTaskSession`。
- 新增 `SessionEventType.WORKER_CREATED`；无 Flyway 迁移。
- 前端项目行 `+`、项目详情空态、错误提示与创建中状态按 [v15 界面](../versions/v15-human-worker-session/interface.md) 实现。
- 测试见 [v15 测试方案](../versions/v15-human-worker-session/test-plan.md)。

## 不做

- 不恢复「先建 root Session 再挂到项目」的无校验版本；本版的 link 仍要求 MAIN parent、Task 归属、状态与 cwd 校验。
- 不允许 Worker 再创建 Worker；角色边界不变。
- 不改变文件隔离与 Tool Guard 的职责。
- 不为人类创建加审批卡；人为自己的点击负责，审计留痕。
